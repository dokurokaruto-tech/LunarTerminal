package com.example.kennys_dokidoki_wallpaper

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * libtinyasr_jni.so (Rust TinyASR C API) への JNI バインディング。
 * ローカル開発ビルド等でネイティブライブラリが未同梱の場合もクラッシュせず
 * isLibraryAvailable() == false として安全にフォールバックする。
 */
internal object TinyAsrNative {
    private const val TAG = "TinyAsrNative"

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadError: String? = null

    init {
        try {
            System.loadLibrary("tinyasr_jni")
            loaded = true
            Log.i(TAG, "Loaded libtinyasr_jni.so (API v${nativeVersion()})")
        } catch (t: Throwable) {
            loaded = false
            loadError = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "libtinyasr_jni.so is not available: $loadError")
        }
    }

    fun isLibraryAvailable(): Boolean = loaded

    fun loadFailureReason(): String? = loadError

    external fun nativeVersion(): Int
    external fun nativePinToBigCores(): Int
    external fun nativeLoadFile(asrPath: String, vadPath: String, errOut: Array<String>): Long
    external fun nativeSetParaFile(modelHandle: Long, paraPath: String, errOut: Array<String>): Int
    external fun nativeSetThreads(modelHandle: Long, threads: Int)
    external fun nativeChunkMs(modelHandle: Long): Int
    external fun nativeFree(modelHandle: Long)

    external fun nativeSessionNew(
        modelHandle: Long,
        lang: String,
        beam: Int,
        lowCpu: Boolean,
        errOut: Array<String>
    ): Long

    external fun nativeSessionSetContext(
        sessionHandle: Long,
        title: String?,
        description: String?,
        caption: String?,
        score: Float
    )

    external fun nativeSessionPush(sessionHandle: Long, pcm: FloatArray, count: Int): String?
    external fun nativeSessionFinish(sessionHandle: Long): String?
    external fun nativeSessionFree(sessionHandle: Long)
}

/**
 * TinyASR ネイティブモデルをアプリ全体で共有し、
 * 遅延ロード・単一ワーカースレッド直列実行・アイドル時自動メモリ解放を行うエンジン。
 */
internal object TinyAsrEngine {

    private const val TAG = "TinyAsrEngine"

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tinyasr-worker").apply {
            priority = Thread.NORM_PRIORITY + 1
            isDaemon = true
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeSessionCount = AtomicInteger(0)

    @Volatile
    private var modelHandle: Long = 0L

    @Volatile
    private var loadedModelSignature: String? = null

    @Volatile
    private var loadedModelLabel: String? = null

    @Volatile
    private var pinnedBigCores: Boolean = false

    private val idleUnloadRunnable = Runnable {
        if (activeSessionCount.get() <= 0) {
            unloadNow()
        }
    }

    fun isModelLoadedInMemory(): Boolean = modelHandle != 0L

    fun loadedModelDisplayName(): String? = if (modelHandle != 0L) loadedModelLabel else null

    fun <T> runOnWorkerBlocking(task: () -> T): T {
        return worker.submit(Callable { task() }).get()
    }

    fun postOnWorker(task: () -> Unit) {
        worker.execute(task)
    }

    /**
     * 現在の設定に対応するモデルをメモリへロードし、ネイティブハンドルを返す（worker スレッド上で呼ぶこと）。
     */
    fun ensureModelLoadedOnWorker(context: Context): Pair<Long, String> {
        if (!TinyAsrNative.isLibraryAvailable()) {
            val detail = TinyAsrNative.loadFailureReason().orEmpty()
            throw IllegalStateException(
                "TinyASR ネイティブエンジンが APK に組み込まれていません。GitHub Actions でビルドした最新 APK を使用してください。($detail)"
            )
        }
        val app = context.applicationContext
        val langSpec = TinyAsrModelManager.activeLanguageSpec(app)
        val asrFile = TinyAsrModelManager.modelFile(app, langSpec)
        val vadFile = TinyAsrModelManager.modelFile(app, TinyAsrModelManager.MODEL_VAD)
        if (!asrFile.isFile || !vadFile.isFile) {
            throw IllegalStateException(
                "音声認識モデル（${langSpec.displayName}）が未導入です。総合設定 → AI・モデル → 音声入力モデル からダウンロードしてください。"
            )
        }
        val paraFile = TinyAsrModelManager.modelFile(app, TinyAsrModelManager.MODEL_PARAGRAPH)
        val hasPara = paraFile.isFile && paraFile.length() > 1024L
        val sig = "${asrFile.absolutePath}:${asrFile.lastModified()}|${vadFile.lastModified()}|$hasPara"

        mainHandler.removeCallbacks(idleUnloadRunnable)

        if (modelHandle != 0L && loadedModelSignature == sig) {
            return modelHandle to (langSpec.langCode ?: "ja")
        }

        // 別モデルに切替または更新された場合は一度解放
        releaseModelOnWorker()

        if (!pinnedBigCores) {
            pinnedBigCores = true
            runCatching { TinyAsrNative.nativePinToBigCores() }
        }

        val errOut = arrayOf("")
        val handle = TinyAsrNative.nativeLoadFile(asrFile.absolutePath, vadFile.absolutePath, errOut)
        if (handle == 0L) {
            throw IllegalStateException("TinyASR モデルの読み込みに失敗しました: ${errOut[0]}")
        }

        // Snapdragon 865 (Prime 1 + Big 3) 等に合わせ 4 スレッド上限で安定高速化
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        TinyAsrNative.nativeSetThreads(handle, threads)

        if (hasPara) {
            val paraErr = arrayOf("")
            val rc = TinyAsrNative.nativeSetParaFile(handle, paraFile.absolutePath, paraErr)
            if (rc != 0) {
                Log.w(TAG, "Optional tinypar load skipped: ${paraErr[0]}")
            }
        }

        modelHandle = handle
        loadedModelSignature = sig
        loadedModelLabel = langSpec.displayName
        Log.i(TAG, "Loaded TinyASR model: ${langSpec.id} (threads=$threads, chunkMs=${TinyAsrNative.nativeChunkMs(handle)})")
        return handle to (langSpec.langCode ?: "ja")
    }

    fun markSessionStarted() {
        activeSessionCount.incrementAndGet()
        mainHandler.removeCallbacks(idleUnloadRunnable)
    }

    fun markSessionEnded(context: Context) {
        val remaining = activeSessionCount.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        if (remaining == 0) {
            val idleMin = TinyAsrModelManager.loadSettings(context).idleUnloadMinutes
            mainHandler.removeCallbacks(idleUnloadRunnable)
            if (idleMin <= 0) {
                unloadNow()
            } else {
                mainHandler.postDelayed(idleUnloadRunnable, idleMin * 60_000L)
            }
        }
    }

    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && activeSessionCount.get() <= 0) {
            unloadNow()
        }
    }

    fun unloadNow() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        worker.execute {
            if (activeSessionCount.get() <= 0) {
                releaseModelOnWorker()
            }
        }
    }

    private fun releaseModelOnWorker() {
        val h = modelHandle
        modelHandle = 0L
        loadedModelSignature = null
        loadedModelLabel = null
        if (h != 0L) {
            runCatching { TinyAsrNative.nativeFree(h) }
            Log.i(TAG, "Unloaded TinyASR model from memory")
        }
    }
}
