package com.example.kennys_dokidoki_wallpaper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.ConcurrentModificationException
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Prism Gallery（VisualThemeActivity の WebView）から Modal サーバーレス GPU (L40S) の
 * エンジン切替・接続確認・Modal Volume モデル/LoRA取得・4枚並列バッチ・ガチャ連打キュー・効率可視化を制御する JS ブリッジ。
 *
 * WebView からは `window.LunarModal` として公開される。
 */
class ModalVisualBridge private constructor(
    private val appContext: Context
) {
    private data class UiCallbacks(
        val ownerToken: Int,
        val activityRef: WeakReference<AppCompatActivity>,
        val onNotifyModal: (String) -> Unit,
        val onNotifyBuilder: (String) -> Unit,
        val onLibraryUpdated: () -> Unit
    )

    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var uiCallbacks: UiCallbacks? = null

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun onNotifyModal(reason: String) {
        uiCallbacks?.onNotifyModal?.invoke(reason)
    }

    private fun onNotifyBuilder(reason: String) {
        uiCallbacks?.onNotifyBuilder?.invoke(reason)
    }

    private fun onLibraryUpdated() {
        uiCallbacks?.onLibraryUpdated?.invoke()
    }

    fun attachUi(
        activity: AppCompatActivity,
        ownerToken: Int,
        onNotifyModal: (String) -> Unit,
        onNotifyBuilder: (String) -> Unit,
        onLibraryUpdated: () -> Unit
    ) {
        uiCallbacks = UiCallbacks(
            ownerToken = ownerToken,
            activityRef = WeakReference(activity),
            onNotifyModal = onNotifyModal,
            onNotifyBuilder = onNotifyBuilder,
            onLibraryUpdated = onLibraryUpdated
        )
        // 未アップロードのディスクスプールが残っていれば自動で再開する
        scope.launch(Dispatchers.IO) {
            if (hasPendingDriveSpoolFiles()) {
                triggerDriveSpoolDrain()
            }
        }
    }

    fun detachUi(ownerToken: Int) {
        val cur = uiCallbacks
        if (cur != null && cur.ownerToken == ownerToken) {
            uiCallbacks = null
        }
    }
    private data class QueuedCloudBatch(
        val snapshot: GeneratedImageTagBinding.Snapshot,
        val preparedImages: List<GeneratedImageTagBinding.PreparedImage>,
        val seeds: List<Long?>,
        val lockToPrepared: Boolean = false,
        val lockedLoraIds: Set<String> = emptySet(),
        val initImageUris: List<String?> = emptyList(),
        val denoisingStrength: Float? = null
    )

    private class LiveLoraLockState(
        var fingerprint: String? = null,
        var lockedSnapshot: GeneratedImageTagBinding.Snapshot? = null,
        var lockedRandomIds: Set<String> = emptySet()
    )

    private data class PendingColabHdRegen(
        val preparedItems: List<GeneratedImageTagBinding.PreparedImage>,
        val targetWidth: Int,
        val targetHeight: Int,
        val targetSteps: Int,
        val initImageUris: List<String?> = emptyList(),
        val denoisingStrength: Float? = null
    )

    private val queueLock = Any()
    private val driveUploadMutex = Mutex()
    private val driveSpoolDir: File by lazy {
        File(appContext.filesDir, DRIVE_SPOOL_DIR_NAME).apply { mkdirs() }
    }
    private val spoolBatchSeq = AtomicLong(0L)
    private val isDrainingDriveSpool = AtomicBoolean(false)
    private val driveSpoolDirty = AtomicBoolean(false)
    private val driveSpoolRetryScheduled = AtomicBoolean(false)

    @Volatile
    private var pendingDriveUploadCount: Int = 0

    @Volatile
    private var lastDrainEndedWithFailure: Boolean = false

    private val burstQueue = ArrayDeque<QueuedCloudBatch>()

    init {
        scope.launch(Dispatchers.IO) {
            cleanupStaleDriveSpoolTemps()
            val pending = countPendingDriveSpoolFiles()
            pendingDriveUploadCount = pending
            if (pending > 0) {
                Log.i(TAG, "Resuming $pending pending disk-spooled Drive uploads on startup")
                triggerDriveSpoolDrain()
            }
        }
    }

    @Volatile
    private var lastProbe: ModalProbeResult? = null

    @Volatile
    private var lastProbeAtMs: Long = 0L

    @Volatile
    private var isProbing: Boolean = false

    @Volatile
    private var isLoadingCatalog: Boolean = false

    @Volatile
    private var lastCatalogError: String = ""

    @Volatile
    private var lastElapsedSec: Double? = null

    @Volatile
    private var queuedBatchesCount: Int = 0

    @Volatile
    private var completedInBurst: Int = 0

    @Volatile
    private var totalQueuedInBurst: Int = 0

    @Volatile
    private var currentAttemptInBurst: Int = 0

    @Volatile
    private var totalAttemptsInBurst: Int = 0

    @Volatile
    private var succeededBatchesInBurst: Int = 0

    @Volatile
    private var skippedAcquireBatchesInBurst: Int = 0

    @Volatile
    private var lastRunSummaryText: String = ""

    @Volatile
    private var lastRunWasCongestionSkip: Boolean = false

    @Volatile
    private var lastAppliedLoras: List<String> = emptyList()

    @Volatile
    private var lastMissingLoras: List<String> = emptyList()

    @Volatile
    private var lastLoraGroups: Int = 1

    @Volatile
    private var lastUsedCompel: Boolean = false

    @Volatile
    private var lastErrorText: String = ""

    @Volatile
    private var lastErrorUploadedToDrive: Boolean = false

    @Volatile
    private var lastErrorAtMs: Long = 0L

    @Volatile
    private var isColabRefreshing: Boolean = false

    @Volatile
    private var isColabStarting: Boolean = false

    @Volatile
    private var pendingColabAutoRepeatCount: Int = 0
    private val pendingColabAutoRepeatTaps = mutableListOf<Int>()

    @Volatile
    private var pendingColabHdRegen: PendingColabHdRegen? = null

    @Volatile
    private var lastColabDeadTunnelRecoveryMs: Long = 0L

    @Volatile
    private var colabStatusMessage: String = ""

    private var colabPollJob: Job? = null

    @Volatile
    private var thumbBatchRunning: Boolean = false

    @Volatile
    private var thumbBatchTotal: Int = 0

    @Volatile
    private var thumbBatchCompleted: Int = 0

    @Volatile
    private var thumbBatchSuccess: Int = 0

    @Volatile
    private var thumbBatchFailed: Int = 0

    @Volatile
    private var thumbBatchParallelChunks: Int = 0

    @Volatile
    private var thumbBatchSoloLoraCount: Int = 0

    @Volatile
    private var thumbBatchCurrentLabel: String = ""

    @Volatile
    private var thumbBatchLastError: String = ""

    private val thumbBatchCancelRequested = AtomicBoolean(false)
    private var thumbBatchJob: Job? = null

    private var probeJob: Job? = null
    private var catalogJob: Job? = null
    private var queueWorkerJob: Job? = null

    fun onDestroy() {
        // Activity 終了（ホームへ戻る等）でクラウドGPU生成・連打キュー・サムネ一括生成を止めない。
        // キャンセルはUI上のキャンセルボタン（cancelModalGenerationNow / cancelModalGeneration / cancelMissingThumbBatch）のみで行う。
        uiCallbacks = null
    }

    @JavascriptInterface
    fun getModalStateJson(): String {
        return try {
            val settings = ModalImageGenStore.load(appContext)
            val catalog = ModalImageGenStore.loadCachedCatalog(appContext)
            val stats = ModalImageGenStore.loadStats(appContext)
            val genState = GenerationProgressManager.state.value
            val probe = lastProbe

            val cachedColab = ModalImageGenStore.loadCachedColabEndpoint(appContext)
            val colabLive = ColabBridgePolicy.isEndpointLive(cachedColab)
            val effectiveGpuLabel = if (settings.isColabBackend) {
                settings.colabGpuLabel.ifBlank { settings.colabPreferredGpu }
            } else {
                settings.gpuTier.apiValue
            }
            val smartPlan = computeSmartParallelPlan(settings, cachedColab)
            val smartAutoEnabled = isSmartAutoParallelEnabled()
            val effectiveMaxParallel = smartPlan.maxSafe
            val effectiveParallelNow = if (smartAutoEnabled) {
                smartPlan.recommended
            } else {
                settings.parallelBatchSize.coerceIn(1, smartPlan.maxSafe)
            }

            JSONObject().apply {
                put("backend", settings.backend.prefValue)
                put("backendLabel", settings.backend.displayLabel)
                put("isModalActive", settings.isCloudGpuBackend)
                put("isModalDirectActive", settings.backend == ImageGenBackend.MODAL_SERVERLESS)
                put("isColabActive", settings.isColabBackend)
                put("isCloudGpuActive", settings.isCloudGpuBackend)
                put("configured", settings.isActiveEndpointConfigured)
                put("baseUrl", settings.activeEndpointUrl)
                put("modalBaseUrl", settings.baseUrl)
                put("hasApiToken", settings.activeApiToken.isNotBlank())
                put("timeoutSeconds", settings.timeoutSeconds)
                put("autoSaveToGallery", settings.autoSaveToGallery)
                put("parallelBatchSize", settings.parallelBatchSize)
                put("batchRandomMode", settings.batchRandomMode.prefValue)
                put("triggerMode", settings.triggerMode.prefValue)
                put("localBaselineSecPerImage", settings.localBaselineSecPerImage.toDouble())
                put("idleShutdownSeconds", settings.idleShutdownSeconds)
                put("gpuTier", effectiveGpuLabel)
                put("gpuTierLabel", if (settings.isColabBackend) "Colab $effectiveGpuLabel" else settings.gpuTier.displayLabel)
                put("gpuMaxSafeParallel", effectiveMaxParallel)
                put("smartAutoParallel", smartAutoEnabled)
                put("smartRecommendedParallel", smartPlan.recommended)
                put("smartEffectiveParallel", effectiveParallelNow)
                put("smartVramGb", smartPlan.vramGb)
                put("smartGenWidth", smartPlan.width)
                put("smartGenHeight", smartPlan.height)
                put("gpuUsdPerSec", if (settings.isColabBackend) 0.0 else settings.gpuTier.usdPerSec)
                put("gpuHourlyHint", if (settings.isColabBackend) "Google AI Pro CU" else settings.gpuTier.hourlyHint)
                put("colab", JSONObject().apply {
                    put("sharedFolderId", settings.colabSharedFolderId)
                    put("status", settings.colabEndpointStatus)
                    put("url", settings.colabEndpointUrl)
                    put("hasToken", settings.colabApiToken.isNotBlank())
                    put("gpu", settings.colabGpuLabel)
                    put("preferredGpu", settings.colabPreferredGpu)
                    put("idleTimeoutSec", settings.colabIdleTimeoutSec)
                    put("ccuBalance", settings.colabCcuBalance)
                    put("updatedAtMs", settings.colabEndpointUpdatedAtMs)
                    put("isLive", colabLive)
                    put("isRefreshing", isColabRefreshing)
                    put("isStarting", isColabStarting)
                    put("statusMessage", colabStatusMessage)
                    put("hostStatus", cachedColab?.hostStatus.orEmpty())
                    put("hostMessage", cachedColab?.hostMessage.orEmpty())
                    put("hostVersion", cachedColab?.hostVersion.orEmpty())
                    put("phase", cachedColab?.phase.orEmpty())
                    put("phaseElapsedSec", cachedColab?.phaseElapsedSec ?: 0)
                    put("requestedGpu", cachedColab?.requestedGpu.orEmpty())
                    put("errorCode", cachedColab?.errorCode.orEmpty())
                    put("strictGpuRetry", isColabStrictGpuRetryEnabled())
                    put("pendingHdRegenCount", pendingColabHdRegen?.preparedItems?.size ?: 0)
                })
                put("selectedCheckpoint", settings.selectedCheckpoint)
                put("selectedLoras", JSONArray().apply {
                    settings.selectedLoras.forEach { put(it.normalized().toJson()) }
                })
                put("summaryLabel", ModalImageGenStore.buildSummaryLabel(appContext))
                put("catalog", JSONObject().apply {
                    put("checkpoints", JSONArray(catalog.checkpoints))
                    put("loras", JSONArray(catalog.loras))
                    put("gpu", catalog.gpu)
                    put("fetchedAtMs", catalog.fetchedAtMs)
                })
                if (probe != null) {
                    put("probe", JSONObject().apply {
                        put("ok", probe.ok)
                        put("statusCode", probe.statusCode)
                        put("gpu", probe.gpu)
                        put("checkpointCount", probe.checkpointCount)
                        put("loraCount", probe.loraCount)
                        put("message", probe.message)
                        put("latencyMs", probe.latencyMs)
                        put("checkedAtMs", lastProbeAtMs)
                    })
                } else {
                    put("probe", JSONObject.NULL)
                }
                put("isProbing", isProbing)
                put("isLoadingCatalog", isLoadingCatalog)
                put("lastCatalogError", lastCatalogError)
                put("isGenerating", genState.isGenerating || (queueWorkerJob?.isActive == true))
                put("currentBatch", genState.currentBatch)
                put("totalBatch", genState.totalBatch)
                put("statusText", genState.statusText)
                put("queuedBatches", queuedBatchesCount)
                put("pendingDriveUploads", pendingDriveUploadCount)
                put("completedInBurst", completedInBurst)
                put("totalQueuedInBurst", totalQueuedInBurst)
                put("currentAttemptInBurst", currentAttemptInBurst)
                put("totalAttemptsInBurst", totalAttemptsInBurst)
                put("succeededBatchesInBurst", succeededBatchesInBurst)
                put("skippedAcquireBatchesInBurst", skippedAcquireBatchesInBurst)
                put("lastRunSummaryText", lastRunSummaryText)
                put("lastRunWasCongestionSkip", lastRunWasCongestionSkip)
                put("stats", stats.toJson())
                put("lastAppliedLoras", JSONArray(lastAppliedLoras))
                put("lastMissingLoras", JSONArray(lastMissingLoras))
                put("lastLoraGroups", lastLoraGroups)
                put("lastUsedCompel", lastUsedCompel)
                put("lastErrorText", lastErrorText)
                put("lastErrorUploadedToDrive", lastErrorUploadedToDrive)
                put("lastErrorAtMs", lastErrorAtMs)
                lastElapsedSec?.let { put("lastElapsedSec", it) }
                put("thumbBatch", JSONObject().apply {
                    put("running", thumbBatchRunning)
                    put("total", thumbBatchTotal)
                    put("completed", thumbBatchCompleted)
                    put("success", thumbBatchSuccess)
                    put("failed", thumbBatchFailed)
                    put("parallelChunks", thumbBatchParallelChunks)
                    put("soloLoraCount", thumbBatchSoloLoraCount)
                    put("currentLabel", thumbBatchCurrentLabel)
                    put("lastError", thumbBatchLastError)
                })
            }.toString()
        } catch (e: Exception) {
            Log.e(TAG, "getModalStateJson failed", e)
            JSONObject().put("error", e.message ?: "unknown").toString()
        }
    }

    @JavascriptInterface
    fun setImageGenBackend(backendPref: String): Boolean {
        return try {
            val target = ImageGenBackend.fromPref(backendPref)
            ModalImageGenStore.setBackend(appContext, target)
            if (target == ImageGenBackend.COLAB_BRIDGE) {
                ModalImageGenStore.clampParallelForColabIfNeeded(appContext)
            }
            onNotifyModal("backend_changed")
            onNotifyBuilder("modal_backend")
            if (target == ImageGenBackend.COLAB_BRIDGE) {
                val cur = ModalImageGenStore.load(appContext)
                if (cur.colabSharedFolderId.isNotBlank()) {
                    refreshColabEndpoint(false)
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "setImageGenBackend failed", e)
            false
        }
    }

    @JavascriptInterface
    fun saveColabBridgeConfig(
        sharedFolderIdOrUrl: String,
        preferredGpu: String,
        idleTimeoutSec: Int
    ): Boolean {
        return try {
            ModalImageGenStore.saveColabConfig(
                context = appContext,
                sharedFolderIdOrUrl = sharedFolderIdOrUrl,
                preferredGpu = preferredGpu,
                idleTimeoutSec = idleTimeoutSec
            )
            onNotifyModal("colab_config_saved")
            onNotifyBuilder("modal_config")
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveColabBridgeConfig failed", e)
            false
        }
    }

    @JavascriptInterface
    fun refreshColabEndpoint(showToast: Boolean) {
        scope.launch {
            isColabRefreshing = true
            colabStatusMessage = "colab_endpoint.json を同期中…"
            onNotifyModal("colab_refresh_start")
            val res = ColabBridgeClient.fetchEndpointFromDrive(appContext)
            isColabRefreshing = false
            res.onSuccess { info ->
                val live = ColabBridgePolicy.isEndpointLive(info)
                colabStatusMessage = if (live) {
                    "接続準備OK (${info.gpu})"
                } else {
                    "状態: ${info.status}${if (info.hostMessage.isNotBlank()) " · ${info.hostMessage}" else ""}"
                }
                onNotifyModal("colab_endpoint_loaded")
                if (live) {
                    val probe = ModalImageGenClient.probe(appContext)
                    lastProbe = probe
                    lastProbeAtMs = System.currentTimeMillis()
                    onNotifyModal("probe_done")
                }
                if (showToast) {
                    withContext(Dispatchers.Main) {
                        val msg = if (live) {
                            "Colab (${info.gpu}) のエンドポイントを自動適用しました"
                        } else {
                            "Colab は現在 ${info.status} です"
                        }
                        Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }.onFailure { err ->
                colabStatusMessage = err.message ?: "同期失敗"
                onNotifyModal("colab_endpoint_error")
                if (showToast) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            "Colab 同期エラー: ${err.message ?: err.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private data class SmartParallelPlan(
        val maxSafe: Int,
        val recommended: Int,
        val vramGb: Double,
        val width: Int,
        val height: Int,
        val megapixels: Double
    )

    @JavascriptInterface
    fun isSmartAutoParallelEnabled(): Boolean {
        val prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        return prefs.getBoolean("modal_smart_auto_parallel", true)
    }

    @JavascriptInterface
    fun setSmartAutoParallel(enabled: Boolean): Boolean {
        return try {
            appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("modal_smart_auto_parallel", enabled)
                .apply()
            onNotifyModal("smart_parallel_changed")
            true
        } catch (e: Exception) {
            Log.e(TAG, "setSmartAutoParallel failed", e)
            false
        }
    }

    private fun inferGpuVramGb(
        settings: ModalImageGenSettings,
        cachedColab: ColabEndpointInfo?
    ): Double {
        if (settings.isColabBackend) {
            if (cachedColab != null && ColabBridgePolicy.isEndpointLive(cachedColab) && cachedColab.vramGb > 0.0) {
                return cachedColab.vramGb
            }
            val label = settings.colabGpuLabel.ifBlank { settings.colabPreferredGpu }.uppercase()
            return when {
                label.contains("80") -> 80.0
                label.contains("A100") -> 40.0
                label.contains("L4") -> 24.0
                label.contains("T4") -> 16.0
                else -> 40.0
            }
        }
        return settings.gpuTier.vramGb.toDouble()
    }

    private fun computeSmartParallelPlan(
        settings: ModalImageGenSettings,
        cachedColab: ColabEndpointInfo? = ModalImageGenStore.loadCachedColabEndpoint(appContext)
    ): SmartParallelPlan {
        val prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val gen = BuilderGenSettingPolicy.sanitize(
            BuilderGenSettingPolicy.Settings(
                width = prefs.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH),
                height = prefs.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT),
                steps = prefs.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS),
                batch = 1,
                sampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                    ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
            )
        )
        return computeSmartParallelPlanForDimensions(settings, gen.width, gen.height, cachedColab)
    }

    private fun computeSmartParallelPlanForDimensions(
        settings: ModalImageGenSettings,
        width: Int,
        height: Int,
        cachedColab: ColabEndpointInfo? = ModalImageGenStore.loadCachedColabEndpoint(appContext)
    ): SmartParallelPlan {
        val safeW = width.coerceIn(256, 2048)
        val safeH = height.coerceIn(256, 2048)
        val vramGb = inferGpuVramGb(settings, cachedColab)
        val megapixels = (safeW.toDouble() * safeH.toDouble()) / 1_000_000.0
        // 1080x1920 = 2.0736 MP を基準(1.0)として解像度面積比で1枚あたりVRAM負荷を動的にスケーリング
        val mpFactor = (megapixels / 2.0736).coerceIn(0.28, 2.5)
        val hardwareCeiling = when {
            vramGb >= 70.0 -> 16
            vramGb >= 36.0 -> 8
            vramGb >= 20.0 -> 4
            else -> 2
        }
        val usableVram = (vramGb - 11.5).coerceAtLeast(2.0)
        val perImageVram = 4.8 * mpFactor
        val rawMax = (usableVram / perImageVram).toInt().coerceIn(1, hardwareCeiling)
        val maxSafe = when {
            rawMax >= 16 -> 16
            rawMax >= 8 -> 8
            rawMax >= 4 -> 4
            rawMax >= 2 -> 2
            else -> 1
        }
        return SmartParallelPlan(
            maxSafe = maxSafe,
            recommended = maxSafe,
            vramGb = vramGb,
            width = safeW,
            height = safeH,
            megapixels = megapixels
        )
    }

    private fun resolveEffectiveBatchSize(
        settings: ModalImageGenSettings,
        cachedColab: ColabEndpointInfo? = ModalImageGenStore.loadCachedColabEndpoint(appContext)
    ): Int {
        val plan = computeSmartParallelPlan(settings, cachedColab)
        return if (isSmartAutoParallelEnabled()) {
            plan.recommended
        } else {
            settings.parallelBatchSize.coerceIn(1, plan.maxSafe)
        }
    }

    private fun isColabStrictGpuRetryEnabled(): Boolean {
        return appContext.getSharedPreferences("modal_image_gen_prefs", Context.MODE_PRIVATE)
            .getBoolean("colab_strict_gpu_retry", true)
    }

    @JavascriptInterface
    fun setColabStrictGpuRetry(enabled: Boolean): Boolean {
        appContext.getSharedPreferences("modal_image_gen_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("colab_strict_gpu_retry", enabled)
            .apply()
        onNotifyModal("colab_config_updated")
        return true
    }

    @JavascriptInterface
    fun setPendingColabAutoRepeat(repeatCount: Int) {
        synchronized(pendingColabAutoRepeatTaps) {
            pendingColabAutoRepeatTaps.clear()
            if (repeatCount > 0) {
                val safe = repeatCount.coerceIn(1, 200)
                pendingColabAutoRepeatTaps.add(safe)
                pendingColabAutoRepeatCount = safe
            } else {
                pendingColabAutoRepeatCount = 0
            }
        }
    }

    @JavascriptInterface
    fun addPendingColabAutoRepeat(repeatCount: Int): Int {
        val add = repeatCount.coerceIn(1, 100)
        synchronized(pendingColabAutoRepeatTaps) {
            val curTotal = pendingColabAutoRepeatTaps.sum()
            val remain = (200 - curTotal).coerceAtLeast(0)
            val actualAdd = add.coerceAtMost(remain)
            if (actualAdd > 0) {
                pendingColabAutoRepeatTaps.add(actualAdd)
            }
            pendingColabAutoRepeatCount = pendingColabAutoRepeatTaps.sum()
            return pendingColabAutoRepeatCount
        }
    }

    @JavascriptInterface
    fun requestColabStart(preferredGpu: String, showToast: Boolean) {
        synchronized(pendingColabAutoRepeatTaps) {
            pendingColabAutoRepeatTaps.clear()
            pendingColabAutoRepeatCount = 0
        }
        pendingColabHdRegen = null
        requestColabStartInternal(preferredGpu, showToast)
    }

    @JavascriptInterface
    fun requestColabStartAndGenerate(preferredGpu: String, repeatCount: Int, showToast: Boolean) {
        if (isColabStarting) {
            addPendingColabAutoRepeat(repeatCount)
            return
        }
        val safe = repeatCount.coerceIn(1, 100)
        synchronized(pendingColabAutoRepeatTaps) {
            pendingColabAutoRepeatTaps.clear()
            pendingColabAutoRepeatTaps.add(safe)
            pendingColabAutoRepeatCount = safe
        }
        pendingColabHdRegen = null
        requestColabStartInternal(preferredGpu, showToast)
    }

    private fun requestColabStartInternal(preferredGpu: String, showToast: Boolean) {
        colabPollJob?.cancel()
        val targetGpu = ColabBridgePolicy.normalizePreferredGpu(
            preferredGpu.ifBlank { ModalImageGenStore.load(appContext).colabPreferredGpu }
        )
        val strictRetry = isColabStrictGpuRetryEnabled()
        val maxAttempts = if (strictRetry) 3 else 1
        val fallbackGpusForRequest = if (strictRetry) emptyList() else listOf("L4")
        val perAttemptTimeoutMs = 360_000L // 6 minutes per attempt (avoids 4-min false timeouts)

        colabPollJob = scope.launch {
            isColabStarting = true
            var becameReady = false
            var finalErrorSet = false

            for (attempt in 1..maxAttempts) {
                val attemptTag = if (maxAttempts > 1 && attempt > 1) " ($attempt/${maxAttempts}回目)" else ""
                colabStatusMessage = "親PCホストへ $targetGpu 起動指示を送信中…$attemptTag"
                onNotifyModal(if (attempt == 1) "colab_start_requested" else "colab_start_polling")

                val sentAtMs = System.currentTimeMillis()
                val sendRes = ColabBridgeClient.sendControlCommand(
                    context = appContext,
                    action = "start",
                    preferredGpu = targetGpu,
                    fallbackGpus = fallbackGpusForRequest
                )
                if (sendRes.isFailure) {
                    val errMsg = sendRes.exceptionOrNull()?.message ?: "送信失敗"
                    colabStatusMessage = "起動指示エラー: $errMsg"
                    finalErrorSet = true
                    break
                }

                if (showToast && attempt == 1) {
                    withContext(Dispatchers.Main) {
                        val strictHint = if (strictRetry) "（別GPU時は自動再取得）" else ""
                        Toast.makeText(
                            appContext,
                            "Colab ($targetGpu) の起動リクエストを送信しました$strictHint",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                val deadlineMs = System.currentTimeMillis() + perAttemptTimeoutMs
                var attemptGotWrongGpu = false
                var wrongGpuLabel = ""
                var attemptHadError = false
                var announcedTargetLoading = false

                while (System.currentTimeMillis() < deadlineMs) {
                    delay(5_000L)
                    val pollRes = ColabBridgeClient.fetchEndpointFromDrive(appContext)
                    val info = pollRes.getOrNull()
                    if (info != null) {
                        val isFresh = maxOf(info.updatedAtMs, info.startedAtMs) >= (sentAtMs - 10_000L)
                        val isLoadingPhase = info.status.equals("loading", ignoreCase = true) ||
                            info.hostMessage.contains("確保完了") ||
                            info.hostMessage.contains("読込中")
                        val loadingGpu = info.gpu.trim()
                        if (isFresh && ColabBridgePolicy.isEndpointLive(info)) {
                            val assignedGpuLabel = info.gpu.ifBlank { targetGpu }
                            val isRequestedGpu = assignedGpuLabel.uppercase(Locale.US)
                                .contains(targetGpu.uppercase(Locale.US))
                            if (!isRequestedGpu && strictRetry) {
                                attemptGotWrongGpu = true
                                wrongGpuLabel = assignedGpuLabel
                                break
                            }
                            becameReady = true
                            colabStatusMessage = if (isRequestedGpu) {
                                "GPU確保完了: Colab $assignedGpuLabel（接続OK）"
                            } else {
                                "GPU確保完了: Colab $assignedGpuLabel（希望 $targetGpu から切替）"
                            }
                            val probe = ModalImageGenClient.probe(appContext)
                            lastProbe = probe
                            lastProbeAtMs = System.currentTimeMillis()
                            runCatching { ModalImageGenClient.fetchCatalog(appContext) }
                            break
                        } else if (isFresh && (
                                info.status.equals("error", ignoreCase = true) ||
                                    info.errorCode.equals("CAPTCHA", ignoreCase = true) ||
                                    info.errorCode.equals("AUTH_REQUIRED", ignoreCase = true)
                                )
                        ) {
                            val codeTag = if (info.errorCode.isNotBlank()) "[${info.errorCode}] " else ""
                            colabStatusMessage = "起動エラー: $codeTag${info.hostMessage.ifBlank { info.stopReason }}"
                            attemptHadError = true
                            finalErrorSet = true
                            break
                        } else if (strictRetry &&
                            isLoadingPhase &&
                            info.updatedAtMs >= sentAtMs &&
                            loadingGpu.isNotEmpty() &&
                            !loadingGpu.uppercase(Locale.US).contains(targetGpu.uppercase(Locale.US))
                        ) {
                            // Fast-path: parent PC already reported actual GPU during "loading" phase -> cancel before model download finishes!
                            attemptGotWrongGpu = true
                            wrongGpuLabel = loadingGpu
                            break
                        } else {
                            if (isLoadingPhase &&
                                info.updatedAtMs >= sentAtMs &&
                                loadingGpu.isNotEmpty() &&
                                loadingGpu.uppercase(Locale.US).contains(targetGpu.uppercase(Locale.US)) &&
                                !announcedTargetLoading
                            ) {
                                announcedTargetLoading = true
                                if (showToast) {
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(
                                            appContext,
                                            "Colab $loadingGpu を確保！モデル読込中…",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                            if (info.hostMessage.isNotBlank()) {
                                colabStatusMessage = "${info.hostMessage}$attemptTag"
                            } else {
                                val elapsed = (System.currentTimeMillis() - sentAtMs) / 1000L
                                colabStatusMessage = "Colab ($targetGpu) 起動待機中… (${elapsed}秒)$attemptTag"
                            }
                        }
                        onNotifyModal("colab_start_polling")
                    }
                }

                if (becameReady || attemptHadError) {
                    break
                }

                if (attemptGotWrongGpu) {
                    // Immediately disconnect the unwanted GPU (T4/L4) so it stops consuming CU
                    val retryMsg = if (attempt < maxAttempts) {
                        "Colab $wrongGpuLabel を読込中に回避 → 即切断して $targetGpu を再取得 ($attempt/$maxAttempts)…"
                    } else {
                        "$targetGpu を ${maxAttempts}回試行しましたが確保できませんでした（$wrongGpuLabel は自動切断済）"
                    }
                    colabStatusMessage = retryMsg
                    onNotifyModal("colab_start_polling")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, retryMsg, Toast.LENGTH_LONG).show()
                    }
                    runCatching { ColabBridgeClient.shutdownColabSession(appContext, force = false) }
                    // Wait until parent PC finishes stopping the unwanted runtime (handles both "loading" and "ready" cancels)
                    val stopWaitDeadline = System.currentTimeMillis() + 35_000L
                    while (System.currentTimeMillis() < stopWaitDeadline) {
                        delay(4_000L)
                        val stopInfo = ColabBridgeClient.fetchEndpointFromDrive(appContext).getOrNull()
                        val stLower = stopInfo?.status?.lowercase(Locale.US).orEmpty()
                        val isFullyStopped = stopInfo == null ||
                            (!ColabBridgePolicy.isEndpointLive(stopInfo) &&
                                stLower != "loading" &&
                                stLower != "starting")
                        if (isFullyStopped) {
                            break
                        }
                    }
                    if (attempt < maxAttempts) {
                        // Brief cooldown before next start request so Colab doesn't throttle
                        delay(10_000L)
                        continue
                    } else {
                        finalErrorSet = true
                        break
                    }
                }

                // Timed out waiting for this attempt
                break
            }

            isColabStarting = false
            val autoRepeatTapsToRun = synchronized(pendingColabAutoRepeatTaps) {
                val copy = if (becameReady) pendingColabAutoRepeatTaps.toList() else emptyList()
                pendingColabAutoRepeatTaps.clear()
                pendingColabAutoRepeatCount = 0
                copy
            }
            if (!becameReady) {
                pendingColabHdRegen = null
                if (!finalErrorSet && !colabStatusMessage.startsWith("起動エラー")) {
                    colabStatusMessage = "起動待ちタイムアウト（親PCホストまたはColabを確認してください）"
                }
            }
            val autoRepeatsToRun = autoRepeatTapsToRun.sum()
            val hdPendingToRun = if (becameReady) {
                val p = pendingColabHdRegen
                pendingColabHdRegen = null
                p
            } else {
                null
            }
            onNotifyModal(if (becameReady) "colab_ready" else "colab_start_timeout")
            if (showToast || becameReady) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, colabStatusMessage, Toast.LENGTH_LONG).show()
                }
            }
            if (becameReady && hdPendingToRun != null && hdPendingToRun.preparedItems.isNotEmpty()) {
                delay(1_800L)
                runCatching {
                    val liveSettings = ModalImageGenStore.load(appContext)
                    val liveColab = ModalImageGenStore.loadCachedColabEndpoint(appContext)
                    val builtNow = buildHdRegenCloudBatches(
                        preparedItems = hdPendingToRun.preparedItems,
                        settings = liveSettings,
                        cachedColab = liveColab,
                        initImageUris = hdPendingToRun.initImageUris,
                        denoisingStrength = hdPendingToRun.denoisingStrength
                    )
                    if (builtNow.isNotEmpty()) {
                        enqueuePreparedCloudBatchesNow(builtNow)
                    }
                }.onFailure { Log.e(TAG, "Auto-enqueue HD regen after Colab start failed", it) }
            } else if (becameReady && autoRepeatsToRun > 0) {
                // Brief pause so the GPU-acquired toast is visible before the generation-start toast appears
                delay(1_800L)
                val taps = if (autoRepeatTapsToRun.isNotEmpty()) autoRepeatTapsToRun else listOf(autoRepeatsToRun)
                for (tapRep in taps) {
                    runCatching { triggerGachaTapRepeat(tapRep) }
                        .onFailure { Log.e(TAG, "Auto-enqueue after Colab start failed", it) }
                }
            }
        }
    }

    @JavascriptInterface
    fun cancelColabStartWait(): Boolean {
        colabPollJob?.cancel()
        colabPollJob = null
        isColabStarting = false
        synchronized(pendingColabAutoRepeatTaps) {
            pendingColabAutoRepeatTaps.clear()
            pendingColabAutoRepeatCount = 0
        }
        pendingColabHdRegen = null
        colabStatusMessage = "起動待機をキャンセルしました"
        onNotifyModal("colab_start_cancelled")
        return true
    }

    @JavascriptInterface
    fun requestColabHostUpdate(showToast: Boolean) {
        scope.launch {
            val res = ColabBridgeClient.sendControlCommand(appContext, action = "update")
            res.onSuccess {
                colabStatusMessage = "親PCホストへ最新コード更新コマンドを送信しました"
                onNotifyModal("colab_update_requested")
                if (showToast) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, colabStatusMessage, Toast.LENGTH_SHORT).show()
                    }
                }
            }.onFailure { err ->
                val msg = err.message ?: err.javaClass.simpleName
                colabStatusMessage = "更新指示エラー: $msg"
                onNotifyModal("colab_update_error")
                if (showToast) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, colabStatusMessage, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    @JavascriptInterface
    fun shutdownColabNow(showToast: Boolean) {
        colabPollJob?.cancel()
        colabPollJob = null
        isColabStarting = false
        synchronized(pendingColabAutoRepeatTaps) {
            pendingColabAutoRepeatTaps.clear()
            pendingColabAutoRepeatCount = 0
        }
        pendingColabHdRegen = null
        scope.launch {
            colabStatusMessage = "Colab GPU を切断中…"
            onNotifyModal("colab_shutdown_start")
            val res = ColabBridgeClient.shutdownColabSession(appContext, force = false)
            res.onSuccess { msg ->
                colabStatusMessage = msg
                lastProbe = null
                onNotifyModal("colab_shutdown_done")
                if (showToast) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }.onFailure { err ->
                val msg = err.message ?: err.javaClass.simpleName
                colabStatusMessage = "切断エラー: $msg"
                onNotifyModal("colab_shutdown_error")
                if (showToast) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, "Colab 切断エラー: $msg", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    @JavascriptInterface
    fun setCloudGenMode(
        parallelBatchSize: Int,
        randomModePref: String,
        triggerModePref: String
    ): Boolean {
        return try {
            val cur = ModalImageGenStore.load(appContext)
            val updated = cur.copy(
                parallelBatchSize = parallelBatchSize.coerceIn(1, 16),
                batchRandomMode = ModalBatchRandomMode.fromPref(randomModePref),
                triggerMode = ModalGenTriggerMode.fromPref(triggerModePref)
            )
            ModalImageGenStore.save(appContext, updated)
            onNotifyModal("cloud_mode_changed")
            true
        } catch (e: Exception) {
            Log.e(TAG, "setCloudGenMode failed", e)
            false
        }
    }

    @JavascriptInterface
    fun setModalGpuTier(tierRaw: String): Boolean {
        return try {
            val isRunning = GenerationProgressManager.state.value.isGenerating || (queueWorkerJob?.isActive == true)
            if (isRunning) {
                runOnUi {
                    Toast.makeText(
                        appContext,
                        "生成中はGPUを切り替えられません（完了後に切り替えてください）",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return false
            }
            val cur = ModalImageGenStore.load(appContext)
            val target = ModalGpuTier.fromApi(tierRaw)
            if (target == cur.gpuTier) {
                onNotifyModal("gpu_tier_unchanged")
                return true
            }
            val targetPlan = computeSmartParallelPlan(cur.copy(gpuTier = target), null)
            val adjustedParallel = if (isSmartAutoParallelEnabled()) {
                targetPlan.recommended
            } else {
                cur.parallelBatchSize.coerceAtMost(targetPlan.maxSafe).coerceIn(1, 16)
            }
            ModalImageGenStore.save(
                appContext,
                cur.copy(
                    gpuTier = target,
                    parallelBatchSize = adjustedParallel
                )
            )
            // 二重課金防止ガード：切り替え前のGPUが稼働していれば即スリープ送信（停止中なら課金ゼロのまま）
            ModalImageGenStore.markGpuSleptNow(appContext)
            val prevTier = cur.gpuTier.apiValue
            if (cur.isConfigured) {
                scope.launch {
                    runCatching { ModalImageGenClient.sleepGpuNow(appContext, targetGpu = prevTier) }
                }
            }
            onNotifyModal("gpu_tier_changed")
            onNotifyBuilder("modal_gpu_tier")
            runOnUi {
                val parallelNote = if (adjustedParallel != cur.parallelBatchSize) " · ${adjustedParallel}枚並列へ調整" else ""
                Toast.makeText(
                    appContext,
                    "GPUを ${target.apiValue} (${target.hourlyHint}) へ切替${parallelNote}",
                    Toast.LENGTH_SHORT
                ).show()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "setModalGpuTier failed", e)
            false
        }
    }

    @JavascriptInterface
    fun setIdleShutdownSeconds(seconds: Int): Boolean {
        return try {
            val cur = ModalImageGenStore.load(appContext)
            val clamped = seconds.coerceIn(0, 180)
            ModalImageGenStore.save(appContext, cur.copy(idleShutdownSeconds = clamped))
            onNotifyModal("idle_timeout_changed")
            true
        } catch (e: Exception) {
            Log.e(TAG, "setIdleShutdownSeconds failed", e)
            false
        }
    }

    @JavascriptInterface
    fun cancelModalGenerationNow(stopGpuToo: Boolean): Boolean {
        return try {
            synchronized(queueLock) {
                burstQueue.clear()
                queuedBatchesCount = 0
            }
            GenerationProgressManager.shouldInterrupt = true
            GenerationProgressManager.shouldStopGracefully = true
            ModalImageGenClient.cancelActiveGeneration()
            queueWorkerJob?.cancel()
            queueWorkerJob = null
            GenerationProgressManager.endGeneration(force = true)
            if (stopGpuToo) {
                ModalImageGenStore.markGpuSleptNow(appContext)
                scope.launch {
                    runCatching { ModalImageGenClient.sleepGpuNow(appContext, targetGpu = "ALL", force = true) }
                }
            }
            onNotifyModal("gen_cancelled")
            onNotifyBuilder("gen_done")
            runOnUi {
                Toast.makeText(
                    appContext,
                    if (stopGpuToo) "クラウド生成を強制中止し、GPU停止を送信しました" else "クラウド生成を中止しました",
                    Toast.LENGTH_SHORT
                ).show()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "cancelModalGenerationNow failed", e)
            false
        }
    }

    @JavascriptInterface
    fun sleepModalGpuNow(showToast: Boolean) {
        scope.launch {
            val res = ModalImageGenClient.sleepGpuNow(appContext)
            onNotifyModal("gpu_slept")
            if (showToast) {
                withContext(Dispatchers.Main) {
                    res.onSuccess { msg ->
                        Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            appContext,
                            "GPU停止エラー: ${err.message ?: err.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    @JavascriptInterface
    fun resetEfficiencyStats(): Boolean {
        return try {
            ModalImageGenStore.resetStats(appContext)
            onNotifyModal("stats_reset")
            true
        } catch (e: Exception) {
            Log.e(TAG, "resetEfficiencyStats failed", e)
            false
        }
    }

    private fun recordModalError(action: String, detail: String, extra: Map<String, Any?> = emptyMap()) {
        val settings = ModalImageGenStore.load(appContext)
        val stats = ModalImageGenStore.loadStats(appContext)
        val warmRem = if (stats.lastFinishedAtMs > 0L) {
            ((stats.warmTtlSec * 1000L - (System.currentTimeMillis() - stats.lastFinishedAtMs)) / 1000L).coerceAtLeast(0L)
        } else 0L
        val activeLoras = settings.selectedLoras.filter { it.enabled }.joinToString(", ") { "${it.name}:${it.weight}" }
        val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val formatted = buildString {
            appendLine("=== LunarTerminal ${settings.activeBackendShortName} Error ===")
            appendLine("Time: $ts")
            appendLine("Backend: ${settings.backend.prefValue}")
            appendLine("Action: $action")
            appendLine("GPU: ${settings.activeGpuLabel} (${if (settings.isColabBackend) "Google AI Pro CU" else settings.gpuTier.hourlyHint})")
            appendLine("WarmState: ${if (warmRem > 0) "WARM (${warmRem}s left)" else "COLD"}")
            appendLine("TimeoutSetting: ${settings.timeoutSeconds}s (idleShutdown=${settings.activeIdleTimeoutSec}s)")
            appendLine("Endpoint: ${settings.activeEndpointUrl}")
            appendLine("Checkpoint: ${settings.selectedCheckpoint.ifBlank { "(auto)" }}")
            appendLine("Loras: ${activeLoras.ifBlank { "(none)" }}")
            appendLine("Batch: ${settings.parallelBatchSize} (${settings.batchRandomMode.prefValue} / ${settings.triggerMode.prefValue})")
            extra.forEach { (k, v) -> if (v != null) appendLine("$k: $v") }
            appendLine("--- Detail ---")
            append(detail.trim())
        }
        lastErrorText = formatted
        lastErrorAtMs = System.currentTimeMillis()
        lastErrorUploadedToDrive = false
        onNotifyModal("error_recorded")

        scope.launch {
            val ok = ModalImageGenClient.uploadErrorLogToDrive(
                context = appContext,
                action = action,
                endpointUrl = settings.activeEndpointUrl,
                errorDetail = formatted,
                extraInfo = extra
            )
            lastErrorUploadedToDrive = ok
            onNotifyModal("error_uploaded")
        }
    }

    @JavascriptInterface
    fun copyModalLastError(): Boolean {
        val text = lastErrorText
        if (text.isBlank()) return false
        return try {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("LunarTerminal Modal Error", text))
            runOnUi {
                Toast.makeText(appContext, "エラーログをコピーしました", Toast.LENGTH_SHORT).show()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "copyModalLastError failed", e)
            false
        }
    }

    @JavascriptInterface
    fun clearModalLastError() {
        lastErrorText = ""
        lastErrorUploadedToDrive = false
        lastErrorAtMs = 0L
        onNotifyModal("error_cleared")
    }

    @JavascriptInterface
    fun clearLastRunSummary() {
        lastRunSummaryText = ""
        lastRunWasCongestionSkip = false
        onNotifyModal("summary_cleared")
    }

    @JavascriptInterface
    fun probeModalBackend(showToast: Boolean) {
        probeJob?.cancel()
        isProbing = true
        onNotifyModal("probe_start")
        probeJob = scope.launch {
            try {
                val res = ModalImageGenClient.probe(appContext)
                lastProbe = res
                lastProbeAtMs = System.currentTimeMillis()
                isProbing = false
                onNotifyModal("probe_done")
                if (showToast) {
                    val backendName = ModalImageGenStore.load(appContext).activeBackendShortName
                    withContext(Dispatchers.Main) {
                        val text = if (res.ok) {
                            "$backendName (${res.gpu}) 接続OK · ${res.latencyMs}ms"
                        } else {
                            "$backendName 接続エラー: ${res.message}"
                        }
                        Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                isProbing = false
                lastProbe = ModalProbeResult(
                    ok = false,
                    statusCode = 0,
                    message = e.message ?: e.javaClass.simpleName
                )
                lastProbeAtMs = System.currentTimeMillis()
                onNotifyModal("probe_error")
            }
        }
    }

    @JavascriptInterface
    fun refreshModalCatalog(showToast: Boolean) {
        catalogJob?.cancel()
        isLoadingCatalog = true
        lastCatalogError = ""
        onNotifyModal("catalog_start")
        catalogJob = scope.launch {
            try {
                val res = ModalImageGenClient.fetchCatalog(appContext)
                isLoadingCatalog = false
                res.onSuccess { cat ->
                    lastCatalogError = ""
                    onNotifyModal("catalog_loaded")
                    onNotifyBuilder("modal_catalog")
                    if (showToast) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                appContext,
                                "クラウドモデル取得完了: ベース ${cat.checkpoints.size}件 / LoRA ${cat.loras.size}件",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }.onFailure { err ->
                    lastCatalogError = err.message ?: err.javaClass.simpleName
                    onNotifyModal("catalog_error")
                    if (showToast) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                appContext,
                                "クラウドモデル取得失敗: $lastCatalogError",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                isLoadingCatalog = false
                lastCatalogError = e.message ?: e.javaClass.simpleName
                onNotifyModal("catalog_error")
            }
        }
    }

    @JavascriptInterface
    fun selectModalCheckpoint(checkpointName: String): Boolean {
        return try {
            val current = ModalImageGenStore.load(appContext)
            val updated = current.copy(selectedCheckpoint = checkpointName.trim())
            ModalImageGenStore.save(appContext, updated)
            onNotifyModal("checkpoint_changed")
            onNotifyBuilder("modal_checkpoint")
            true
        } catch (e: Exception) {
            Log.e(TAG, "selectModalCheckpoint failed", e)
            false
        }
    }

    @JavascriptInterface
    fun saveModalLorasJson(lorasJson: String): Boolean {
        return try {
            val parsed = ModalImageGenProtocol.decodeLorasJson(lorasJson)
            val current = ModalImageGenStore.load(appContext)
            ModalImageGenStore.save(appContext, current.copy(selectedLoras = parsed))
            onNotifyModal("loras_changed")
            onNotifyBuilder("modal_loras")
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveModalLorasJson failed", e)
            false
        }
    }

    @JavascriptInterface
    fun saveModalEndpointConfig(
        baseUrl: String,
        apiToken: String,
        keepExistingToken: Boolean,
        timeoutSeconds: Int,
        autoSaveToGallery: Boolean
    ): Boolean {
        return try {
            val current = ModalImageGenStore.load(appContext)
            val resolvedToken = if (keepExistingToken && apiToken.isBlank()) {
                current.apiToken
            } else {
                apiToken.trim()
            }
            val updated = current.copy(
                baseUrl = ModalImageGenProtocol.normalizeBaseUrl(baseUrl),
                apiToken = resolvedToken,
                timeoutSeconds = timeoutSeconds.coerceIn(30, 600),
                autoSaveToGallery = autoSaveToGallery
            )
            ModalImageGenStore.save(appContext, updated)
            onNotifyModal("config_saved")
            onNotifyBuilder("modal_config")
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveModalEndpointConfig failed", e)
            false
        }
    }

    @JavascriptInterface
    fun openNativeModalSettings() {
        runOnUi {
            val act = uiCallbacks?.activityRef?.get()
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                ModalImageGenSettingsUi.showSettingsDialog(act, fullScreen = false) {
                    onNotifyModal("native_settings_closed")
                    onNotifyBuilder("modal_config")
                }
            }
        }
    }

    @JavascriptInterface
    fun clearBurstQueue(): Boolean {
        synchronized(queueLock) {
            val droppedImages = burstQueue.sumOf { it.preparedImages.size }
            burstQueue.clear()
            queuedBatchesCount = 0
            totalQueuedInBurst = (totalQueuedInBurst - droppedImages).coerceAtLeast(completedInBurst)
        }
        onNotifyModal("queue_cleared")
        return true
    }

    @JavascriptInterface
    fun cancelModalGeneration(graceful: Boolean) {
        if (graceful) {
            clearBurstQueue()
            GenerationProgressManager.shouldStopGracefully = true
        } else {
            clearBurstQueue()
            GenerationProgressManager.shouldInterrupt = true
        }
        onNotifyModal("cancel_requested")
    }

    /**
     * 連打ガチャモード用：タップするたびに並列バッチ（1/2/4枚）を即座にキューへ積む。
     * 生成中でも画面遷移せずそのまま連打可能。
     */
    @JavascriptInterface
    fun triggerGachaTap(): String = triggerGachaTapRepeat(1)

    @JavascriptInterface
    fun triggerGachaTapRepeat(repeatCount: Int): String {
        val safeRepeats = repeatCount.coerceIn(1, 100)
        val settings = ModalImageGenStore.load(appContext)
        if (!settings.isActiveEndpointConfigured) {
            onNotifyModal("config_required")
            return JSONObject().put("ok", false).put("reason", "unconfigured").toString()
        }

        val batchSize = resolveEffectiveBatchSize(settings)
        val baseSnapshot = buildCurrentBuilderSnapshot(batchSize)
        if (baseSnapshot.selected.isEmpty() && baseSnapshot.randomEnabledCategories.isEmpty()) {
            runOnUi {
                Toast.makeText(
                    appContext,
                    "プロンプトカードを選ぶか、カテゴリランダムをONにしてください。",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return JSONObject().put("ok", false).put("reason", "no_cards").toString()
        }
        val (effectiveSnapshot, lockedRandomIds) = if (safeRepeats > 1) {
            lockLoraRandomCategoriesForRepeat(baseSnapshot)
        } else {
            baseSnapshot to emptySet()
        }

        val builtBatches = ArrayList<QueuedCloudBatch>(safeRepeats)
        var addedImagesTotal = 0
        repeat(safeRepeats) {
            val (rawPrepared, seedsList) = buildPreparedForParallelBatch(
                snapshot = effectiveSnapshot,
                count = batchSize,
                randomMode = settings.batchRandomMode
            )
            if (rawPrepared.isNotEmpty()) {
                val preparedList = if (lockedRandomIds.isNotEmpty()) {
                    rawPrepared.map { img ->
                        img.copy(
                            randomPickedIds = img.randomPickedIds + lockedRandomIds,
                            randomEnabledCategories = baseSnapshot.randomEnabledCategories
                        )
                    }
                } else {
                    rawPrepared
                }
                // Keep baseSnapshot as fallback snapshot so resolveLiveBatchIfChanged only re-rolls when the user edits cards mid-run,
                // and carry lockedRandomIds so mid-run non-LoRA edits preserve the already-loaded LoRA without reloading.
                builtBatches.add(
                    QueuedCloudBatch(
                        snapshot = baseSnapshot,
                        preparedImages = preparedList,
                        seeds = seedsList,
                        lockedLoraIds = lockedRandomIds
                    )
                )
                addedImagesTotal += preparedList.size
            }
        }
        if (builtBatches.isEmpty()) {
            return JSONObject().put("ok", false).put("reason", "empty_prompt").toString()
        }

        var newDepth = 0
        var newTotal = 0
        synchronized(queueLock) {
            if (queueWorkerJob?.isActive != true) {
                completedInBurst = 0
                totalQueuedInBurst = 0
                currentAttemptInBurst = 0
                totalAttemptsInBurst = 0
                succeededBatchesInBurst = 0
                skippedAcquireBatchesInBurst = 0
                lastRunSummaryText = ""
                lastRunWasCongestionSkip = false
            }
            builtBatches.forEach { batch ->
                burstQueue.addLast(batch)
                totalQueuedInBurst += batch.preparedImages.size
                totalAttemptsInBurst += 1
            }
            queuedBatchesCount = burstQueue.size
            newDepth = queuedBatchesCount
            newTotal = totalQueuedInBurst
            if (queueWorkerJob?.isActive != true) {
                GenerationProgressManager.shouldInterrupt = false
                GenerationProgressManager.shouldStopGracefully = false
                GenerationProgressManager.startGeneration(batchMode = true, total = newTotal.coerceAtLeast(1))
                queueWorkerJob = scope.launch { drainBurstQueue() }
            } else {
                GenerationProgressManager.updateBatchProgress(
                    current = (completedInBurst + 1).coerceAtMost(newTotal),
                    total = newTotal,
                    completedCount = completedInBurst
                )
            }
        }
        onNotifyModal("gacha_enqueued")
        onNotifyBuilder("gen_start")
        return JSONObject()
            .put("ok", true)
            .put("addedImages", addedImagesTotal)
            .put("enqueuedBatches", builtBatches.size)
            .put("lockedLoraCount", lockedRandomIds.size)
            .put("queuedBatches", newDepth)
            .put("totalQueued", newTotal)
            .toString()
    }

    private fun enqueuePreparedCloudBatchesNow(builtBatches: List<QueuedCloudBatch>): Pair<Int, Int> {
        var newDepth = 0
        var newTotal = 0
        synchronized(queueLock) {
            if (queueWorkerJob?.isActive != true) {
                completedInBurst = 0
                totalQueuedInBurst = 0
                currentAttemptInBurst = 0
                totalAttemptsInBurst = 0
                succeededBatchesInBurst = 0
                skippedAcquireBatchesInBurst = 0
                lastRunSummaryText = ""
                lastRunWasCongestionSkip = false
            }
            builtBatches.forEach { batch ->
                burstQueue.addLast(batch)
                totalQueuedInBurst += batch.preparedImages.size
                totalAttemptsInBurst += 1
            }
            queuedBatchesCount = burstQueue.size
            newDepth = queuedBatchesCount
            newTotal = totalQueuedInBurst
            if (queueWorkerJob?.isActive != true) {
                GenerationProgressManager.shouldInterrupt = false
                GenerationProgressManager.shouldStopGracefully = false
                GenerationProgressManager.startGeneration(batchMode = true, total = newTotal.coerceAtLeast(1))
                queueWorkerJob = scope.launch { drainBurstQueue() }
            } else {
                GenerationProgressManager.updateBatchProgress(
                    current = (completedInBurst + 1).coerceAtMost(newTotal),
                    total = newTotal,
                    completedCount = completedInBurst
                )
            }
        }
        onNotifyModal("gacha_enqueued")
        onNotifyBuilder("gen_start")
        return newDepth to newTotal
    }

    private fun resolveOrientationMatchedHdSize(
        origW: Int,
        origH: Int,
        targetW: Int,
        targetH: Int
    ): Pair<Int, Int> {
        val safeW = (targetW.coerceIn(512, 2048) / 8) * 8
        val safeH = (targetH.coerceIn(512, 2048) / 8) * 8
        if (origW <= 0 || origH <= 0) return safeW to safeH
        val ratio = origW.toDouble() / origH.toDouble()
        return when {
            // Square original -> square HD of equivalent pixel budget
            ratio in 0.88..1.14 -> {
                val side = (kotlin.math.sqrt(safeW.toDouble() * safeH.toDouble()).toInt()
                    .coerceIn(512, 1536) / 8) * 8
                side to side
            }
            // Landscape original with portrait target -> swap W/H to preserve composition
            origW > origH && safeH > safeW -> safeH to safeW
            // Portrait original with landscape target -> swap W/H to preserve composition
            origH > origW && safeW > safeH -> safeH to safeW
            else -> safeW to safeH
        }
    }

    private fun buildHdRegenCloudBatches(
        preparedItems: List<GeneratedImageTagBinding.PreparedImage>,
        settings: ModalImageGenSettings,
        cachedColab: ColabEndpointInfo?,
        initImageUris: List<String?> = emptyList(),
        denoisingStrength: Float? = null
    ): List<QueuedCloudBatch> {
        if (preparedItems.isEmpty()) return emptyList()
        // Group by (width, height) first because generateBatch sends one resolution per parallel chunk,
        // then sort by LoRA signature within each resolution group to minimize GPU LoRA reloads.
        val pairedItems = preparedItems.mapIndexed { idx, item ->
            item to initImageUris.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }
        }
        val byDim = pairedItems.groupBy { it.first.width to it.first.height }
        val builtBatches = mutableListOf<QueuedCloudBatch>()
        for ((dim, groupPairs) in byDim) {
            val (dimW, dimH) = dim
            val sortedPairs = groupPairs.sortedBy { extractLoraSignatureKey(it.first.prompt) }
            val hdPlan = computeSmartParallelPlanForDimensions(settings, dimW, dimH, cachedColab)
            val chunkSize = hdPlan.recommended.coerceIn(1, 16)
            val lead = sortedPairs.first().first
            val baseSnapshot = buildCurrentBuilderSnapshot(chunkSize).copy(
                width = dimW,
                height = dimH,
                steps = lead.steps,
                sampler = lead.sampler
            )
            sortedPairs.chunked(chunkSize).forEach { chunkPairs ->
                val chunk = chunkPairs.map { it.first }
                val chunkUris = chunkPairs.map { it.second }
                val seeds = chunk.map { p ->
                    p.seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
                }
                builtBatches.add(
                    QueuedCloudBatch(
                        snapshot = baseSnapshot,
                        preparedImages = chunk,
                        seeds = seeds,
                        lockToPrepared = true,
                        initImageUris = chunkUris,
                        denoisingStrength = denoisingStrength
                    )
                )
            }
        }
        return builtBatches
    }

    /**
     * 仕分け画面の「✨ HD再生成」から呼ばれる一括高画質再生成キュー投入。
     * 元画像のプロンプト・ネガティブ・シード・タグ・縦横比を維持しつつ解像度＆ステップを引き上げ、
     * 同じ解像度＆LoRA同士で自動グループ化＋実GPU＆ターゲット解像度に合わせた安全並列サイズで一括実行する。
     */
    @JavascriptInterface
    fun enqueueHdRegenBatch(
        itemsJson: String,
        targetWidth: Int,
        targetHeight: Int,
        targetSteps: Int
    ): String {
        return try {
            val settings = ModalImageGenStore.load(appContext)
            if (!settings.isCloudGpuBackend) {
                runOnUi {
                    Toast.makeText(
                        appContext,
                        "✨ HD再生成はクラウドGPU（Colab / Modal）選択時に利用できます",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return JSONObject().put("ok", false).put("reason", "cloud_backend_required").toString()
            }
            if (!settings.isActiveEndpointConfigured) {
                onNotifyModal("config_required")
                return JSONObject().put("ok", false).put("reason", "unconfigured").toString()
            }
            val arr = JSONArray(itemsJson)
            if (arr.length() == 0) {
                return JSONObject().put("ok", false).put("reason", "empty").toString()
            }
            val safeW = (targetWidth.coerceIn(512, 2048) / 8) * 8
            val safeH = (targetHeight.coerceIn(512, 2048) / 8) * 8
            val safeSteps = targetSteps.coerceIn(10, 100)
            val prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val defaultSampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
            val baseNegative = prefs.getString("gen_base_negative", "") ?: ""
            val defaultCfg = prefs.getFloat("gen_cfg_scale", BuilderGenSettingPolicy.DEFAULT_CFG_SCALE)

            val preparedItems = mutableListOf<GeneratedImageTagBinding.PreparedImage>()
            val initImageUris = mutableListOf<String?>()
            var requestedStrength: Float? = null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val prompt = obj.optString("prompt", "").trim()
                if (prompt.isEmpty()) continue
                val neg = obj.optString("negativePrompt", "").trim().ifEmpty { baseNegative }
                val sampler = obj.optString("sampler", "").trim().ifEmpty { defaultSampler }
                val cfg = obj.optDouble("cfgScale", defaultCfg.toDouble()).toFloat().coerceIn(1f, 30f)
                val seedRaw = obj.optLong("seed", -1L)
                val seedVal = if (seedRaw >= 0L) seedRaw else null
                val origW = obj.optInt("origWidth", 0)
                val origH = obj.optInt("origHeight", 0)
                val (itemW, itemH) = resolveOrientationMatchedHdSize(origW, origH, safeW, safeH)
                val itemTags = mutableListOf<String>()
                obj.optJSONArray("tags")?.let { tArr ->
                    for (tIdx in 0 until tArr.length()) {
                        val tVal = tArr.optString(tIdx, "").trim()
                        if (tVal.isNotEmpty()) itemTags.add(tVal)
                    }
                }
                val itemDenoise = obj.optDouble("denoisingStrength", 0.0)
                val itemSourceUri = if (itemDenoise > 0.0) {
                    obj.optString("sourceUri", "").trim().takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                if (itemDenoise > 0.0 && requestedStrength == null) {
                    requestedStrength = itemDenoise.toFloat().coerceIn(0.10f, 0.95f)
                }
                val itemCardStates = mutableMapOf<String, Int>()
                obj.optJSONObject("cardStates")?.let { statesObj ->
                    val keys = statesObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = statesObj.optInt(k, 0)
                        if (k.isNotBlank() && v > 0) itemCardStates[k] = v
                    }
                }
                val itemWeightOverrides = mutableMapOf<String, Double>()
                obj.optJSONObject("cardWeightOverrides")?.let { weightsObj ->
                    val keys = weightsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = weightsObj.optDouble(k, Double.NaN)
                        if (k.isNotBlank() && !v.isNaN()) itemWeightOverrides[k] = v
                    }
                }
                val itemRandomPickedIds = mutableSetOf<String>()
                obj.optJSONArray("randomPickedIds")?.let { rArr ->
                    for (rIdx in 0 until rArr.length()) {
                        val rVal = rArr.optString(rIdx, "").trim()
                        if (rVal.isNotEmpty()) itemRandomPickedIds.add(rVal)
                    }
                }
                val itemRandomCategories = mutableSetOf<String>()
                (obj.optJSONArray("randomEnabledCategories") ?: obj.optJSONArray("randomCategories"))?.let { cArr ->
                    for (cIdx in 0 until cArr.length()) {
                        val cVal = cArr.optString(cIdx, "").trim()
                        if (cVal.isNotEmpty()) itemRandomCategories.add(cVal)
                    }
                }
                val metaLookupUri = obj.optString("draftUri", "").trim()
                    .ifEmpty { obj.optString("sourceUri", "").trim() }
                if (metaLookupUri.isNotEmpty() &&
                    (itemTags.isEmpty() || itemCardStates.isEmpty() || itemWeightOverrides.isEmpty() || itemRandomPickedIds.isEmpty() || itemRandomCategories.isEmpty())
                ) {
                    val parsedLookupUri = runCatching { Uri.parse(metaLookupUri) }.getOrNull()
                    if (itemTags.isEmpty() && parsedLookupUri != null) {
                        val draftTags = runCatching {
                            GeneratedImageDraftStore.get(appContext, GeneratedImageDraftStore.keyFor(parsedLookupUri))?.tags
                        }.getOrNull()
                        if (!draftTags.isNullOrEmpty()) {
                            draftTags.forEach { t ->
                                val trimmed = t.trim()
                                if (trimmed.isNotEmpty() && trimmed !in itemTags) itemTags.add(trimmed)
                            }
                        }
                        if (itemTags.isEmpty()) {
                            val existingImgTags = runCatching {
                                DataManager.loadData(appContext)
                                DataManager.allImages.find { it.uri.toString() == metaLookupUri }?.tags
                            }.getOrNull()
                            existingImgTags?.forEach { t ->
                                val trimmed = t.trim()
                                if (trimmed.isNotEmpty() && trimmed !in itemTags) itemTags.add(trimmed)
                            }
                        }
                    }
                    val resolvedMeta = if (parsedLookupUri != null) {
                        runCatching {
                            GeneratedImagePresetFactory.resolveSource(appContext, parsedLookupUri)
                        }.getOrNull()
                    } else null
                    if (resolvedMeta != null) {
                        if (itemCardStates.isEmpty()) {
                            resolvedMeta.cardStates.forEach { (k, v) ->
                                if (k.isNotBlank() && v > 0) itemCardStates[k] = v
                            }
                        }
                        if (itemWeightOverrides.isEmpty()) {
                            itemWeightOverrides.putAll(resolvedMeta.cardWeightOverrides)
                        }
                        if (itemRandomPickedIds.isEmpty()) {
                            itemRandomPickedIds.addAll(resolvedMeta.randomPickedIds)
                        }
                        if (itemRandomCategories.isEmpty()) {
                            itemRandomCategories.addAll(resolvedMeta.randomEnabledCategories)
                        }
                    }
                }
                // 清書時にドラフト側のタグが未取得だった場合、cardStates またはプロンプト内の LoRA から PromptCard のタグを自動復元する
                if (itemTags.isEmpty()) {
                    runCatching {
                        PromptCardManager.loadCards(appContext)
                        val cardsSnapshot = PromptCardManager.promptCards.toList()
                        if (itemCardStates.isNotEmpty()) {
                            val cardsById = cardsSnapshot.associateBy { it.id }
                            itemCardStates.keys.forEach { cardId ->
                                cardsById[cardId]?.appliedTags?.forEach { t ->
                                    val trimmed = t.trim()
                                    if (trimmed.isNotEmpty() && trimmed !in itemTags) itemTags.add(trimmed)
                                }
                            }
                        }
                        if (itemTags.isEmpty() && prompt.contains("<lora:", ignoreCase = true)) {
                            val loraRegex = Regex("<\\s*(?:lora|lyco)\\s*:([^:>]+)", RegexOption.IGNORE_CASE)
                            fun normLoraKey(s: String): String =
                                s.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
                                    .lowercase(Locale.ROOT).replace(Regex("[\\s_\\-]+"), "")
                            val promptLoraKeys = loraRegex.findAll(prompt)
                                .map { normLoraKey(it.groupValues[1]) }
                                .filter { it.isNotEmpty() }
                                .toSet()
                            if (promptLoraKeys.isNotEmpty()) {
                                cardsSnapshot.forEach { card ->
                                    if (card.appliedTags.isEmpty()) return@forEach
                                    val cardLoraKeys = loraRegex.findAll(card.mainPrompt)
                                        .map { normLoraKey(it.groupValues[1]) }
                                        .filter { it.isNotEmpty() }
                                        .toSet()
                                    if (cardLoraKeys.any { it in promptLoraKeys }) {
                                        card.appliedTags.forEach { t ->
                                            val trimmed = t.trim()
                                            if (trimmed.isNotEmpty() && trimmed !in itemTags) itemTags.add(trimmed)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                preparedItems.add(
                    GeneratedImageTagBinding.PreparedImage(
                        prompt = prompt,
                        negativePrompt = neg,
                        tags = itemTags.distinct(),
                        cardStates = itemCardStates,
                        cardWeightOverrides = itemWeightOverrides,
                        randomPickedIds = itemRandomPickedIds,
                        randomEnabledCategories = itemRandomCategories,
                        width = itemW,
                        height = itemH,
                        steps = safeSteps,
                        sampler = sampler,
                        cfgScale = cfg,
                        seed = seedVal
                    )
                )
                initImageUris.add(itemSourceUri)
            }
            if (preparedItems.isEmpty()) {
                return JSONObject().put("ok", false).put("reason", "no_valid_prompts").toString()
            }

            val cachedColab = ModalImageGenStore.loadCachedColabEndpoint(appContext)
            val colabNeedsStart = settings.isColabBackend && !ColabBridgePolicy.isEndpointLive(cachedColab)
            if (colabNeedsStart) {
                pendingColabAutoRepeatCount = 0
                pendingColabHdRegen = PendingColabHdRegen(
                    preparedItems = preparedItems,
                    targetWidth = safeW,
                    targetHeight = safeH,
                    targetSteps = safeSteps,
                    initImageUris = initImageUris,
                    denoisingStrength = requestedStrength
                )
                val prefGpu = settings.colabPreferredGpu.ifBlank { "A100" }
                requestColabStartInternal(prefGpu, showToast = false)
                runOnUi {
                    Toast.makeText(
                        appContext,
                        "Colab起動後に高画質再生成（${preparedItems.size}枚・${safeW}×${safeH}・${safeSteps}st）を自動開始します",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return JSONObject()
                    .put("ok", true)
                    .put("deferredForColabStart", true)
                    .put("totalImages", preparedItems.size)
                    .toString()
            }

            val builtBatches = buildHdRegenCloudBatches(
                preparedItems = preparedItems,
                settings = settings,
                cachedColab = cachedColab,
                initImageUris = initImageUris,
                denoisingStrength = requestedStrength
            )
            val chunkSize = builtBatches.firstOrNull()?.preparedImages?.size ?: 1
            val (newDepth, newTotal) = enqueuePreparedCloudBatchesNow(builtBatches)
            runOnUi {
                Toast.makeText(
                    appContext,
                    "✨ 高画質再生成を投入: ${preparedItems.size}枚（${safeW}×${safeH}・${safeSteps}st・${chunkSize}枚並列）",
                    Toast.LENGTH_LONG
                ).show()
            }
            JSONObject()
                .put("ok", true)
                .put("deferredForColabStart", false)
                .put("totalImages", preparedItems.size)
                .put("enqueuedBatches", builtBatches.size)
                .put("chunkSize", chunkSize)
                .put("queuedBatches", newDepth)
                .put("totalQueued", newTotal)
                .toString()
        } catch (e: Exception) {
            Log.e(TAG, "enqueueHdRegenBatch failed", e)
            JSONObject().put("ok", false).put("reason", e.message ?: "error").toString()
        }
    }

    /**
     * 1タップの連続回数指定（×2回〜×100回）において、LoRAを含むランダムカテゴリ（キャラLoRA・画風LoRA等）および
     * LoRA付き個別ランダマイザーの抽選結果を1回だけ引いて全回数で固定する。
     * これによりポーズ・表情などの非LoRAカテゴリは毎回変化させつつ、GPU側でのLoRA再読み込み時間をゼロに保つ。
     */
    private fun lockLoraRandomCategoriesForRepeat(
        snapshot: GeneratedImageTagBinding.Snapshot,
        preferredLockedIds: Set<String> = emptySet()
    ): Pair<GeneratedImageTagBinding.Snapshot, Set<String>> {
        val lockedIds = linkedSetOf<String>()
        val pinnedSelected = mutableListOf<Pair<GeneratedImageTagBinding.FrozenCard, Int>>()
        val chosenIds = hashSetOf<String>()

        // 1. Roll individual-randomizer LoRA cards once so they stay consistent across all repeats
        // (preserve already-pinned LoRA cards when the user edits unrelated cards mid-run)
        snapshot.selected.forEach { (card, lv) ->
            val hasLora = card.mainPrompt.contains("<lora:", ignoreCase = true)
            if (card.useIndividualRandomizer && hasLora) {
                if (card.id in preferredLockedIds || Random.nextInt(100) < card.randomizerProbability) {
                    pinnedSelected.add(card.copy(useIndividualRandomizer = false) to lv)
                    chosenIds.add(card.id)
                    lockedIds.add(card.id)
                }
            } else {
                pinnedSelected.add(card to lv)
                chosenIds.add(card.id)
            }
        }

        // 2. For each random-enabled category that contains LoRA cards in its active pool, draw 1 card once and pin it.
        // Excluded cards are ignored, and non-LoRA-named mixed categories are only pinned when a LoRA card is actually drawn.
        val remainingRandomCats = linkedSetOf<String>()
        snapshot.randomEnabledCategories.forEach { category ->
            val inCategory = snapshot.roster.filter { it.category == category }
            val included = inCategory.filter { snapshot.randomizerIncludedIds.contains(it.id) }
            val basePool = if (included.isNotEmpty()) included else inCategory
            val isExplicitLoraCategory = category.contains("lora", ignoreCase = true)
            val hasLoraInPool = basePool.any { it.mainPrompt.contains("<lora:", ignoreCase = true) }
            if (!isExplicitLoraCategory && !hasLoraInPool) {
                remainingRandomCats.add(category)
                return@forEach
            }
            val pool = basePool.filter { !it.useIndividualRandomizer || it.id in chosenIds }
                .ifEmpty { basePool }
            if (pool.isNotEmpty()) {
                val preferred = if (preferredLockedIds.isNotEmpty()) {
                    pool.firstOrNull { it.id in preferredLockedIds }
                } else null
                val picked = preferred ?: pool[Random.nextInt(pool.size)]
                if (!isExplicitLoraCategory && !picked.mainPrompt.contains("<lora:", ignoreCase = true)) {
                    remainingRandomCats.add(category)
                    return@forEach
                }
                if (picked.id !in chosenIds) {
                    pinnedSelected.add(picked.copy(useIndividualRandomizer = false) to 1)
                    chosenIds.add(picked.id)
                }
                lockedIds.add(picked.id)
            }
        }

        val lockedSnapshot = snapshot.copy(
            selected = pinnedSelected,
            randomEnabledCategories = remainingRandomCats
        )
        return lockedSnapshot to lockedIds
    }

    private fun buildCurrentBuilderSnapshot(batchCount: Int): GeneratedImageTagBinding.Snapshot {
        val prefs = appContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val gen = BuilderGenSettingPolicy.sanitize(
            BuilderGenSettingPolicy.Settings(
                width = prefs.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH),
                height = prefs.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT),
                steps = prefs.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS),
                batch = batchCount,
                sampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                    ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
            )
        )
        val cfgScale = prefs.getFloat("gen_cfg_scale", BuilderGenSettingPolicy.DEFAULT_CFG_SCALE)
        val seedLock = if (prefs.contains("gen_seed_lock")) {
            prefs.getLong("gen_seed_lock", -1L).takeIf { it >= 0L }
        } else {
            null
        }
        val baseNegative = prefs.getString("gen_base_negative", "") ?: ""
        var cardsCopy = emptyList<PromptCard>()
        var levelsCopy = emptyMap<String, Int>()
        var randomCatsCopy = emptySet<String>()
        var includedCopy = emptySet<String>()
        var colorsCopy = emptyMap<String, CardColorPolicy.ColorConfig>()
        var weightsCopy = emptyMap<String, Double>()
        for (attempt in 0 until 3) {
            try {
                cardsCopy = ArrayList(PromptCardManager.promptCards)
                levelsCopy = HashMap(PromptCardManager.selectionLevels)
                randomCatsCopy = HashSet(PromptCardManager.randomEnabledCategories)
                includedCopy = HashSet(PromptCardManager.randomizerIncludedIds)
                colorsCopy = HashMap(PromptCardManager.cardColorConfigs)
                weightsCopy = HashMap(PromptCardManager.cardWeightOverrides)
                break
            } catch (_: ConcurrentModificationException) {
                if (attempt == 2) Log.w(TAG, "PromptCardManager concurrent read retry exhausted")
            }
        }
        val selected = cardsCopy.mapNotNull { card ->
            val lv = levelsCopy[card.id] ?: 0
            if (lv > 0) card to lv else null
        }
        return GeneratedImageTagBinding.snapshotAtStart(
            selected = selected,
            roster = cardsCopy,
            randomEnabledCategories = randomCatsCopy,
            randomizerIncludedIds = includedCopy,
            width = gen.width,
            height = gen.height,
            steps = gen.steps,
            sampler = gen.sampler,
            batchCount = batchCount,
            cfgScale = cfgScale,
            seed = seedLock,
            baseNegativePrompt = baseNegative,
            cardColorConfigs = colorsCopy,
            cardWeightOverrides = weightsCopy
        )
    }

    private fun buildPreparedForParallelBatch(
        snapshot: GeneratedImageTagBinding.Snapshot,
        count: Int,
        randomMode: ModalBatchRandomMode
    ): Pair<List<GeneratedImageTagBinding.PreparedImage>, List<Long?>> {
        val safeCount = count.coerceIn(1, 16)
        return if (randomMode == ModalBatchRandomMode.SAME_DRAW && safeCount > 1) {
            val single = GeneratedImageTagBinding.buildPreparedImages(
                snapshot.copy(batchCount = 1),
                chance = { Random.nextInt(100) },
                pickIndex = { size -> Random.nextInt(size) }
            ).firstOrNull() ?: return emptyList<GeneratedImageTagBinding.PreparedImage>() to emptyList()
            val baseSeed = single.seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
            val list = List(safeCount) { single }
            val seeds = List(safeCount) { idx -> baseSeed + idx }
            list to seeds
        } else {
            val list = GeneratedImageTagBinding.buildPreparedImages(
                snapshot.copy(batchCount = safeCount),
                chance = { Random.nextInt(100) },
                pickIndex = { size -> Random.nextInt(size) }
            )
            val seeds = list.map { p ->
                p.seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
            }
            list to seeds
        }
    }

    /**
     * キュー実行直前に現在のプロンプトビルダー状態を読み直し、
     * 予約時からカード選択・ウェイト・色・ランダム設定・生成設定が変わっていたら
     * 最新のプロンプト＆タグ・カード状態メタデータで丸ごと再構築する。
     */
    private suspend fun resolveLiveBatchIfChanged(
        fallbackBatch: QueuedCloudBatch,
        lastAppliedFingerprint: String?,
        keepLoraLockedForRepeat: Boolean,
        liveLoraLockState: LiveLoraLockState
    ): Triple<QueuedCloudBatch, String, Boolean> {
        val fallbackSnapshot = fallbackBatch.snapshot
        val fallbackPrepared = fallbackBatch.preparedImages
        val fallbackSeeds = fallbackBatch.seeds
        val count = fallbackPrepared.size.coerceIn(1, 16)
        val fallbackFp = LiveBatchPromptPolicy.fingerprint(fallbackSnapshot)
        val liveSnapshot = withContext(Dispatchers.Main.immediate) {
            buildCurrentBuilderSnapshot(count)
        }
        val liveFp = LiveBatchPromptPolicy.fingerprint(liveSnapshot)
        if (liveFp == fallbackFp && (lastAppliedFingerprint == null || lastAppliedFingerprint == liveFp)) {
            return Triple(fallbackBatch, liveFp, false)
        }
        val hasLivePromptSource =
            liveSnapshot.selected.isNotEmpty() || liveSnapshot.randomEnabledCategories.isNotEmpty()
        if (!hasLivePromptSource) {
            // 編集途中で全解除した瞬間などは安全に元のキューを使う
            return Triple(fallbackBatch, fallbackFp, false)
        }
        val (effectiveLiveSnapshot, lockedRandomIds) = if (keepLoraLockedForRepeat) {
            val preferredIds = fallbackBatch.lockedLoraIds.ifEmpty { liveLoraLockState.lockedRandomIds }
            val lockCacheKey = "$liveFp|${preferredIds.sorted().joinToString(",")}"
            if (liveLoraLockState.fingerprint == lockCacheKey && liveLoraLockState.lockedSnapshot != null) {
                liveLoraLockState.lockedSnapshot!! to liveLoraLockState.lockedRandomIds
            } else {
                val (lockedSnap, lockedIds) = lockLoraRandomCategoriesForRepeat(
                    snapshot = liveSnapshot,
                    preferredLockedIds = preferredIds
                )
                liveLoraLockState.fingerprint = lockCacheKey
                liveLoraLockState.lockedSnapshot = lockedSnap
                liveLoraLockState.lockedRandomIds = lockedIds
                lockedSnap to lockedIds
            }
        } else {
            liveSnapshot to emptySet()
        }
        val randomMode = ModalImageGenStore.load(appContext).batchRandomMode
        val (rawLivePrepared, liveSeeds) = buildPreparedForParallelBatch(
            snapshot = effectiveLiveSnapshot,
            count = count,
            randomMode = randomMode
        )
        if (rawLivePrepared.isEmpty()) {
            return Triple(fallbackBatch, fallbackFp, false)
        }
        val livePrepared = if (lockedRandomIds.isNotEmpty()) {
            rawLivePrepared.map { img ->
                img.copy(
                    randomPickedIds = img.randomPickedIds + lockedRandomIds,
                    randomEnabledCategories = liveSnapshot.randomEnabledCategories
                )
            }
        } else {
            rawLivePrepared
        }
        val isNewLiveChange = lastAppliedFingerprint != liveFp
        Log.i(
            TAG,
            "Live prompt builder change applied to next cloud GPU batch (count=$count, newChange=$isNewLiveChange, lockedLoraCount=${lockedRandomIds.size})"
        )
        return Triple(
            QueuedCloudBatch(
                snapshot = liveSnapshot,
                preparedImages = livePrepared,
                seeds = liveSeeds,
                lockedLoraIds = lockedRandomIds
            ),
            liveFp,
            isNewLiveChange
        )
    }

    private suspend fun drainBurstQueue() {
        var totalSaved = 0
        var skippedAcquireBatches = 0
        var lastError: String? = null
        var autoRestartRecoveryMessage: String? = null
        var lastAppliedLiveFingerprint: String? = null
        val liveLoraLockState = LiveLoraLockState()
        val startSettings = ModalImageGenStore.load(appContext)
        val backendShort = startSettings.activeBackendShortName
        val gpuLabel = startSettings.activeGpuLabel
        val (initParallel, initBatches, initTotalImgs) = synchronized(queueLock) {
            val firstBatchSize = burstQueue.firstOrNull()?.preparedImages?.size
                ?: resolveEffectiveBatchSize(startSettings)
            Triple(
                firstBatchSize.coerceAtLeast(1),
                totalAttemptsInBurst.coerceAtLeast(1),
                totalQueuedInBurst.coerceAtLeast(firstBatchSize.coerceAtLeast(1))
            )
        }
        withContext(Dispatchers.Main) {
            val detail = if (initBatches > 1) {
                "${initParallel}枚並列 × ${initBatches}回・計${initTotalImgs}枚"
            } else if (initParallel > 1) {
                "${initParallel}枚並列"
            } else {
                "1枚"
            }
            Toast.makeText(
                appContext,
                "生成開始: $gpuLabel（$detail）",
                Toast.LENGTH_LONG
            ).show()
        }
        try {
            while (true) {
                if (GenerationProgressManager.shouldInterrupt) break
                val rawNext = synchronized(queueLock) {
                    val item = if (burstQueue.isNotEmpty()) burstQueue.removeFirst() else null
                    queuedBatchesCount = burstQueue.size
                    if (item != null) {
                        currentAttemptInBurst += 1
                        if (totalAttemptsInBurst < currentAttemptInBurst + burstQueue.size) {
                            totalAttemptsInBurst = currentAttemptInBurst + burstQueue.size
                        }
                    }
                    item
                } ?: break

                val keepLoraLockedForRepeat = rawNext.lockedLoraIds.isNotEmpty()
                val (next, appliedFp, shouldNotifyLiveSwap) = if (rawNext.lockToPrepared) {
                    Triple(rawNext, lastAppliedLiveFingerprint ?: "", false)
                } else {
                    resolveLiveBatchIfChanged(
                        fallbackBatch = rawNext,
                        lastAppliedFingerprint = lastAppliedLiveFingerprint,
                        keepLoraLockedForRepeat = keepLoraLockedForRepeat,
                        liveLoraLockState = liveLoraLockState
                    )
                }
                lastAppliedLiveFingerprint = appliedFp
                if (shouldNotifyLiveSwap) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            "✨ 変更後の最新プロンプトを次のキューに適用しました",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                onNotifyModal("queue_batch_start")
                val outcome = executeParallelChunk(
                    snapshot = next.snapshot,
                    chunkPrepared = next.preparedImages,
                    chunkSeeds = next.seeds,
                    completedBefore = completedInBurst,
                    overallTotal = totalQueuedInBurst.coerceAtLeast(completedInBurst + next.preparedImages.size),
                    attemptIndex = currentAttemptInBurst,
                    totalAttempts = totalAttemptsInBurst.coerceAtLeast(currentAttemptInBurst),
                    skippedSoFar = skippedAcquireBatches,
                    chunkInitImageUris = next.initImageUris,
                    denoisingStrength = next.denoisingStrength
                )
                totalSaved += outcome.first
                if (outcome.first > 0) {
                    succeededBatchesInBurst += 1
                }
                completedInBurst += next.preparedImages.size
                onNotifyModal("telemetry_updated")

                val errText = outcome.second
                val isSafeAcquireSkip = outcome.third
                if (errText != null) {
                    if (isSafeAcquireSkip) {
                        // GPU混雑による安全スキップはエラー扱いせず、UIカウンターで分かりやすく可視化する
                        skippedAcquireBatches += 1
                        skippedAcquireBatchesInBurst = skippedAcquireBatches
                        val hasRemaining = synchronized(queueLock) { burstQueue.isNotEmpty() }
                        val totalAttNow = totalAttemptsInBurst.coerceAtLeast(currentAttemptInBurst)
                        if (hasRemaining && !GenerationProgressManager.shouldInterrupt && !GenerationProgressManager.shouldStopGracefully) {
                            withContext(Dispatchers.Main.immediate) {
                                GenerationProgressManager.updateState(
                                    isGenerating = true,
                                    progress = completedInBurst.toFloat() / totalQueuedInBurst.coerceAtLeast(1).toFloat(),
                                    currentImage = GenerationProgressManager.state.value.currentImage,
                                    statusText = "$gpuLabel 混雑スキップ ($currentAttemptInBurst/${totalAttNow}回目 · スキップ${skippedAcquireBatches}回) → 次の挑戦へ...",
                                    currentImageProgress = 0.0f,
                                    completedCount = completedInBurst
                                )
                            }
                            onNotifyModal("gen_progress")
                            delay(1_200L)
                        }
                    } else if (
                        startSettings.isColabBackend &&
                        isColabDeadTunnelError(errText) &&
                        (System.currentTimeMillis() - lastColabDeadTunnelRecoveryMs) > 45_000L
                    ) {
                        // Colab がアイドル終了して trycloudflare.com トンネルが落ちていた場合（HTTP 530 / error 1033 等）は
                        // 残りバッチを保持したまま自動再起動→完了後に自動再開する
                        lastColabDeadTunnelRecoveryMs = System.currentTimeMillis()
                        val remainingBatches = synchronized(queueLock) {
                            val list = mutableListOf(next)
                            while (burstQueue.isNotEmpty()) {
                                list.add(burstQueue.removeFirst())
                            }
                            queuedBatchesCount = 0
                            list
                        }
                        ModalImageGenStore.markGpuSleptNow(appContext)
                        lastErrorText = ""
                        lastErrorUploadedToDrive = false
                        val prefGpu = startSettings.colabPreferredGpu.ifBlank { "A100" }
                        if (next.lockToPrepared) {
                            val allPrepared = remainingBatches.flatMap { it.preparedImages }
                            val allInitUris = remainingBatches.flatMap { batch ->
                                List(batch.preparedImages.size) { idx -> batch.initImageUris.getOrNull(idx) }
                            }
                            val savedStrength = remainingBatches.firstNotNullOfOrNull { it.denoisingStrength }
                            val lead = allPrepared.firstOrNull()
                            pendingColabAutoRepeatCount = 0
                            pendingColabHdRegen = if (allPrepared.isNotEmpty()) {
                                PendingColabHdRegen(
                                    preparedItems = allPrepared,
                                    targetWidth = lead?.width?.takeIf { it > 0 } ?: 1080,
                                    targetHeight = lead?.height?.takeIf { it > 0 } ?: 1920,
                                    targetSteps = lead?.steps?.takeIf { it > 0 } ?: 40,
                                    initImageUris = allInitUris,
                                    denoisingStrength = savedStrength
                                )
                            } else null
                            autoRestartRecoveryMessage =
                                "Colabが自動スリープ済みでした。再起動後に高画質再生成（${allPrepared.size}枚）を自動再開します"
                        } else {
                            pendingColabHdRegen = null
                            pendingColabAutoRepeatCount = remainingBatches.size.coerceIn(1, 100)
                            autoRestartRecoveryMessage =
                                "Colabが自動スリープ済みでした。再起動後に生成（残り${remainingBatches.size}回）を自動再開します"
                        }
                        requestColabStartInternal(prefGpu, showToast = false)
                        lastError = null
                        break
                    } else {
                        // サーバー状態が未確定なエラー（タイムアウト・504・409等）は二重課金防止のため残りキューを安全停止
                        lastError = errText
                        clearBurstQueue()
                        break
                    }
                }

                if (GenerationProgressManager.shouldStopGracefully) {
                    clearBurstQueue()
                    break
                }
            }
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            lastError = err.message ?: err.javaClass.simpleName
            Log.e(TAG, "Burst queue failed", err)
        } finally {
            synchronized(queueLock) {
                burstQueue.clear()
                queuedBatchesCount = 0
            }
            val finalAttempts = totalAttemptsInBurst.coerceAtLeast(currentAttemptInBurst)
            if (skippedAcquireBatches > 0 && lastError == null) {
                if (totalSaved > 0) {
                    lastRunSummaryText = "$gpuLabel ${succeededBatchesInBurst}/${finalAttempts}回成功（${totalSaved}枚） · 混雑スキップ${skippedAcquireBatches}回"
                    lastRunWasCongestionSkip = false
                } else {
                    lastRunSummaryText = "$gpuLabel 混雑のため ${skippedAcquireBatches}/${finalAttempts}回スキップ（課金なし）"
                    lastRunWasCongestionSkip = true
                }
            } else if (totalSaved > 0 && lastError == null) {
                lastRunSummaryText = ""
                lastRunWasCongestionSkip = false
            }
            GenerationProgressManager.endGeneration(force = true)
            val endSettings = ModalImageGenStore.load(appContext)
            if (!endSettings.isColabBackend && endSettings.idleShutdownSeconds <= 0) {
                ModalImageGenStore.markGpuSleptNow(appContext)
                scope.launch {
                    runCatching { ModalImageGenClient.sleepGpuNow(appContext) }
                }
            }
            onNotifyModal("gen_end")
            onNotifyBuilder("gen_done")
        }

        withContext(Dispatchers.Main) {
            val finalAttempts = totalAttemptsInBurst.coerceAtLeast(currentAttemptInBurst)
            if (totalSaved > 0) {
                val suffix = when {
                    skippedAcquireBatches > 0 -> "（成功 ${succeededBatchesInBurst}/${finalAttempts}回 · 混雑スキップ${skippedAcquireBatches}回）"
                    lastError != null -> "（一部エラーあり）"
                    else -> ""
                }
                Toast.makeText(
                    appContext,
                    "${backendShort}並列生成完了: ${totalSaved}枚$suffix",
                    Toast.LENGTH_SHORT
                ).show()
            } else if (skippedAcquireBatches > 0 && lastError == null) {
                Toast.makeText(
                    appContext,
                    "$gpuLabel 混雑のため ${skippedAcquireBatches}/${finalAttempts}回スキップしました（課金なし）",
                    Toast.LENGTH_SHORT
                ).show()
            } else if (autoRestartRecoveryMessage != null) {
                Toast.makeText(
                    appContext,
                    autoRestartRecoveryMessage,
                    Toast.LENGTH_LONG
                ).show()
            } else if (lastError != null) {
                Toast.makeText(
                    appContext,
                    "${backendShort}生成失敗: $lastError",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * 通常バッチモード用（Prism の生成ボタン `startPcGeneration` から委譲される）。
     * 設定された並列サイズ（1〜4枚）でチャンク分割し、L40S 並列バッチで実行する。
     */
    private fun extractLoraSignatureKey(prompt: String): String {
        val matches = INLINE_LORA_REGEX.findAll(prompt).map { m ->
            val name = m.groupValues[1].trim().lowercase(Locale.US)
            val weight = m.groupValues[2].trim().ifEmpty { "0.8" }
            "$name:$weight"
        }.sorted().toList()
        return matches.joinToString("|")
    }

    suspend fun runModalGenerationBatch(
        startSnapshot: GeneratedImageTagBinding.Snapshot,
        preparedImages: List<GeneratedImageTagBinding.PreparedImage>
    ) {
        val modalSettings = ModalImageGenStore.load(appContext)
        if (!modalSettings.isActiveEndpointConfigured) {
            GenerationProgressManager.endGeneration(force = true)
            onNotifyModal("config_required")
            onNotifyBuilder("gen_end")
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    appContext,
                    if (modalSettings.isColabBackend) {
                        "Colab Bridge 共有フォルダが未設定です。クラウド設定から登録してください。"
                    } else {
                        "Modal エンドポイント URL が未設定です。クラウド設定から登録してください。"
                    },
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        val chunkSize = resolveEffectiveBatchSize(modalSettings)
        val effectivePrepared = if (modalSettings.batchRandomMode == ModalBatchRandomMode.SAME_DRAW && preparedImages.isNotEmpty()) {
            // Apply SAME_DRAW per parallel chunk so each 4-image chunk draws 1 fresh combination at full parallel speed
            preparedImages.chunked(chunkSize).flatMap { chunk ->
                val lead = chunk.first()
                List(chunk.size) { lead }
            }
        } else if (preparedImages.size > chunkSize) {
            // Group across the full batch by LoRA signature before 4-image chunking
            // so Modal runs true 4-image GPU batches with minimal LoRA switches.
            preparedImages.sortedBy { extractLoraSignatureKey(it.prompt) }
        } else {
            preparedImages
        }

        val total = effectivePrepared.size.coerceAtLeast(1)
        val totalChunks = ((effectivePrepared.size + chunkSize - 1) / chunkSize).coerceAtLeast(1)
        completedInBurst = 0
        totalQueuedInBurst = total
        currentAttemptInBurst = 0
        totalAttemptsInBurst = totalChunks
        succeededBatchesInBurst = 0
        skippedAcquireBatchesInBurst = 0
        lastRunSummaryText = ""
        lastRunWasCongestionSkip = false
        var savedCount = 0
        var skippedAcquireBatches = 0
        var lastError: String? = null
        val backendShort = modalSettings.activeBackendShortName
        val gpuLabel = modalSettings.activeGpuLabel
        onNotifyModal("gen_start")
        withContext(Dispatchers.Main) {
            val detail = if (chunkSize > 1) "${chunkSize}枚並列・計${total}枚" else "計${total}枚"
            Toast.makeText(
                appContext,
                "生成開始: $gpuLabel（$detail）",
                Toast.LENGTH_LONG
            ).show()
        }

        try {
            var offset = 0
            var lastAppliedLiveFingerprint: String? = LiveBatchPromptPolicy.fingerprint(startSnapshot)
            val liveLoraLockState = LiveLoraLockState()
            while (offset < effectivePrepared.size) {
                if (GenerationProgressManager.shouldInterrupt) break
                currentAttemptInBurst += 1
                val end = (offset + chunkSize).coerceAtMost(effectivePrepared.size)
                val fallbackChunk = effectivePrepared.subList(offset, end)
                val baseSeed = fallbackChunk.first().seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
                val fallbackSeeds = fallbackChunk.mapIndexed { i, p ->
                    if (modalSettings.batchRandomMode == ModalBatchRandomMode.SAME_DRAW) {
                        baseSeed + offset + i
                    } else {
                        p.seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
                    }
                }
                val (resolvedChunkBatch, appliedFp, shouldNotifyLiveSwap) = if (offset > 0) {
                    resolveLiveBatchIfChanged(
                        fallbackBatch = QueuedCloudBatch(startSnapshot, fallbackChunk, fallbackSeeds),
                        lastAppliedFingerprint = lastAppliedLiveFingerprint,
                        keepLoraLockedForRepeat = effectivePrepared.size > chunkSize,
                        liveLoraLockState = liveLoraLockState
                    )
                } else {
                    Triple(
                        QueuedCloudBatch(startSnapshot, fallbackChunk, fallbackSeeds),
                        lastAppliedLiveFingerprint ?: LiveBatchPromptPolicy.fingerprint(startSnapshot),
                        false
                    )
                }
                lastAppliedLiveFingerprint = appliedFp
                if (shouldNotifyLiveSwap) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            "✨ 変更後の最新プロンプトを次のバッチに適用しました",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                val outcome = executeParallelChunk(
                    snapshot = resolvedChunkBatch.snapshot,
                    chunkPrepared = resolvedChunkBatch.preparedImages,
                    chunkSeeds = resolvedChunkBatch.seeds,
                    completedBefore = offset,
                    overallTotal = total,
                    attemptIndex = currentAttemptInBurst,
                    totalAttempts = totalChunks,
                    skippedSoFar = skippedAcquireBatches
                )
                savedCount += outcome.first
                if (outcome.first > 0) {
                    succeededBatchesInBurst += 1
                }
                offset = end
                completedInBurst = offset
                onNotifyModal("telemetry_updated")
                if (outcome.second != null) {
                    if (outcome.third) {
                        skippedAcquireBatches += 1
                        skippedAcquireBatchesInBurst = skippedAcquireBatches
                        if (offset < effectivePrepared.size && !GenerationProgressManager.shouldInterrupt && !GenerationProgressManager.shouldStopGracefully) {
                            withContext(Dispatchers.Main.immediate) {
                                GenerationProgressManager.updateState(
                                    isGenerating = true,
                                    progress = completedInBurst.toFloat() / total.toFloat(),
                                    currentImage = GenerationProgressManager.state.value.currentImage,
                                    statusText = "$gpuLabel 混雑スキップ ($currentAttemptInBurst/${totalChunks}回目 · スキップ${skippedAcquireBatches}回) → 次の挑戦へ...",
                                    currentImageProgress = 0.0f,
                                    completedCount = completedInBurst
                                )
                            }
                            onNotifyModal("gen_progress")
                            delay(1_200L)
                        }
                    } else {
                        lastError = outcome.second
                        break
                    }
                }
                if (GenerationProgressManager.shouldStopGracefully) break
            }
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            lastError = err.message ?: err.javaClass.simpleName
            Log.e(TAG, "Modal batch failed", err)
        } finally {
            if (skippedAcquireBatches > 0 && lastError == null) {
                if (savedCount > 0) {
                    lastRunSummaryText = "$gpuLabel ${succeededBatchesInBurst}/${totalChunks}回成功（${savedCount}枚） · 混雑スキップ${skippedAcquireBatches}回"
                    lastRunWasCongestionSkip = false
                } else {
                    lastRunSummaryText = "$gpuLabel 混雑のため ${skippedAcquireBatches}/${totalChunks}回スキップ（課金なし）"
                    lastRunWasCongestionSkip = true
                }
            }
            GenerationProgressManager.endGeneration(force = true)
            onNotifyModal("gen_end")
            onNotifyBuilder("gen_done")
        }

        withContext(Dispatchers.Main) {
            if (savedCount > 0) {
                val suffix = when {
                    skippedAcquireBatches > 0 -> "（成功 ${succeededBatchesInBurst}/${totalChunks}回 · 混雑スキップ${skippedAcquireBatches}回）"
                    lastError != null -> "（一部エラーあり）"
                    else -> ""
                }
                Toast.makeText(
                    appContext,
                    "${backendShort}並列生成完了: $savedCount/${effectivePrepared.size}枚$suffix（完成イラストへ保存しました）",
                    Toast.LENGTH_LONG
                ).show()
            } else if (skippedAcquireBatches > 0 && lastError == null) {
                Toast.makeText(
                    appContext,
                    "$gpuLabel 混雑のため ${skippedAcquireBatches}/${totalChunks}回スキップしました（課金なし）",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    appContext,
                    "${backendShort}生成に失敗しました: ${lastError ?: "不明なエラー"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private suspend fun loadInitImageBase64ForUri(rawUri: String?): String? = withContext(Dispatchers.IO) {
        val trimmed = rawUri?.trim().orEmpty()
        if (trimmed.isEmpty()) return@withContext null
        runCatching {
            val parsed = Uri.parse(trimmed)
            val rawBytes: ByteArray? = when {
                trimmed.startsWith("content://") -> {
                    appContext.contentResolver.openInputStream(parsed)?.use { it.readBytes() }
                }
                trimmed.startsWith("file://") -> {
                    parsed.path?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }?.let { f ->
                        FileInputStream(f).use { it.readBytes() }
                    }
                }
                ImageStoragePolicy.isRemote(parsed) -> {
                    val cached = OriginalImageMemoryCache.getFileIfPresent(parsed)
                        ?: OriginalImageMemoryCache.getFile(parsed)
                    if (cached != null && cached.isFile && cached.length() > 0L) {
                        FileInputStream(cached).use { it.readBytes() }
                    } else null
                }
                else -> null
            }
            if (rawBytes == null || rawBytes.isEmpty()) return@runCatching null
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return@runCatching null
            try {
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 94, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } finally {
                bmp.recycle()
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to load init image for img2img ($trimmed): ${err.message}")
        }.getOrNull()
    }

    private suspend fun executeParallelChunk(
        snapshot: GeneratedImageTagBinding.Snapshot,
        chunkPrepared: List<GeneratedImageTagBinding.PreparedImage>,
        chunkSeeds: List<Long?>,
        completedBefore: Int,
        overallTotal: Int,
        attemptIndex: Int = 1,
        totalAttempts: Int = 1,
        skippedSoFar: Int = 0,
        chunkInitImageUris: List<String?> = emptyList(),
        denoisingStrength: Float? = null
    ): Triple<Int, String?, Boolean> {
        val modalSettings = ModalImageGenStore.load(appContext)
        val n = chunkPrepared.size.coerceAtLeast(1)
        val humanStart = completedBefore + 1
        val humanEnd = (completedBefore + n).coerceAtMost(overallTotal)
        val ckptShort = modalSettings.selectedCheckpoint
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .removeSuffix(".safetensors")
            .removeSuffix(".ckpt")
            .take(24)
        val modelHint = if (ckptShort.isNotBlank()) " · $ckptShort" else ""
        val parallelLabel = if (n > 1) "${n}枚並列" else "1枚"

        val backendShort = modalSettings.activeBackendShortName
        val activeGpu = modalSettings.activeGpuLabel
        val statusGeneratingText = if (totalAttempts > 1 || skippedSoFar > 0) {
            val skipPart = if (skippedSoFar > 0) " · スキップ${skippedSoFar}回" else ""
            "$backendShort $activeGpu ${attemptIndex}/${totalAttempts}回目挑戦中$skipPart ($parallelLabel)$modelHint"
        } else {
            "$backendShort $activeGpu $parallelLabel 生成中 ($humanStart〜$humanEnd/$overallTotal)$modelHint"
        }
        withContext(Dispatchers.Main.immediate) {
            GenerationProgressManager.updateBatchProgress(humanStart, overallTotal, completedCount = completedBefore)
            GenerationProgressManager.updateState(
                isGenerating = true,
                progress = completedBefore.toFloat() / overallTotal.coerceAtLeast(1).toFloat(),
                currentImage = GenerationProgressManager.state.value.currentImage,
                statusText = statusGeneratingText,
                currentImageProgress = 0.10f,
                completedCount = completedBefore
            )
        }
        onNotifyModal("gen_progress")

        val expectedSec = (if (n > 1) 18.0 else 8.0)
        val chunkStartMs = System.currentTimeMillis()
        val progressTickerJob = scope.launch(Dispatchers.Main.immediate) {
            while (true) {
                delay(1_200L)
                val elapsedSec = (System.currentTimeMillis() - chunkStartMs) / 1000.0
                // Smooth asymptotic ease from 0.10 -> 0.90 while waiting for Modal batch response
                val frac = (0.10 + 0.80 * (1.0 - kotlin.math.exp(-elapsedSec / expectedSec))).toFloat().coerceIn(0.10f, 0.90f)
                val overallFrac = ((completedBefore + n * frac) / overallTotal.coerceAtLeast(1).toFloat()).coerceIn(0f, 0.98f)
                GenerationProgressManager.updateState(
                    isGenerating = true,
                    progress = overallFrac,
                    currentImage = GenerationProgressManager.state.value.currentImage,
                    statusText = statusGeneratingText,
                    currentImageProgress = frac,
                    completedCount = completedBefore
                )
            }
        }

        val leadPrepared = chunkPrepared.first()
        val effectiveWidth = leadPrepared.width.takeIf { it > 0 } ?: snapshot.width
        val effectiveHeight = leadPrepared.height.takeIf { it > 0 } ?: snapshot.height
        val effectiveSteps = leadPrepared.steps.takeIf { it > 0 } ?: snapshot.steps
        val effectiveSampler = leadPrepared.sampler.ifBlank { snapshot.sampler }

        val hasMoreBurstPending = synchronized(queueLock) { burstQueue.isNotEmpty() }
        val idleOverrideBurst = if (!modalSettings.isColabBackend && hasMoreBurstPending && modalSettings.idleShutdownSeconds <= 0) 30 else null
        val resolvedInitBase64: List<String?> = if (denoisingStrength != null && chunkInitImageUris.any { !it.isNullOrBlank() }) {
            chunkPrepared.indices.map { idx -> loadInitImageBase64ForUri(chunkInitImageUris.getOrNull(idx)) }
        } else {
            emptyList()
        }
        val result = try {
            ModalImageGenClient.generateBatch(
                context = appContext,
                prompts = chunkPrepared.map { it.prompt },
                negativePrompts = chunkPrepared.map { it.negativePrompt },
                seeds = chunkSeeds,
                width = effectiveWidth,
                height = effectiveHeight,
                steps = effectiveSteps,
                cfgScale = leadPrepared.cfgScale,
                sampler = effectiveSampler,
                idleTimeoutSecondsOverride = idleOverrideBurst,
                initImagesBase64 = resolvedInitBase64,
                denoisingStrength = denoisingStrength
            )
        } finally {
            progressTickerJob.cancel()
        }

        var savedInChunk = 0
        var errMsg: String? = null
        var isSafeAcquireSkip = false

        result.onSuccess { response ->
            val elapsed = response.elapsedSec ?: 0.0
            val infSec = response.inferenceSec ?: elapsed
            val loadSec = response.modelLoadSec ?: 0.0
            lastElapsedSec = elapsed
            lastErrorText = ""
            lastErrorUploadedToDrive = false
            lastAppliedLoras = response.appliedLoras
            lastMissingLoras = response.missingLoras
            lastLoraGroups = response.loraGroups
            lastUsedCompel = response.usedCompel

            ModalImageGenStore.recordGenerationTelemetry(
                context = appContext,
                imagesCount = response.images.size,
                elapsedSec = elapsed,
                inferenceSec = infSec,
                modelLoadSec = loadSec,
                wasColdStart = response.wasColdStart,
                warmTtlSec = response.warmTtlSec,
                gpuTier = ModalGpuTier.fromApi(response.gpu),
                chargeUsd = !modalSettings.isColabBackend,
                gpuDisplayLabelOverride = if (modalSettings.isColabBackend) response.gpu else null
            )

            val gridPreviewBmp: Bitmap? = withContext(Dispatchers.Default) {
                composePipPreviewBitmap(response.images.map { it.pngBytes })
            }
            savedInChunk = response.images.size
            val imagesToUpload = response.images.toList()
            val preparedListCopy = chunkPrepared.toList()
            val autoSaveFlag = modalSettings.autoSaveToGallery
            val selectedCkptCopy = modalSettings.selectedCheckpoint
            val responseSnapshot = response

            // Build perfEntry template before spooling so RAM ByteArray references can be released immediately
            val basePerfEntry = JSONObject().apply {
                put("timestampMs", System.currentTimeMillis())
                put(
                    "timestampIso",
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date())
                )
                put("gpu", responseSnapshot.gpu)
                put("checkpoint", selectedCkptCopy)
                put("width", effectiveWidth)
                put("height", effectiveHeight)
                put("steps", effectiveSteps)
                put("sampler", effectiveSampler)
                put("cfgScale", preparedListCopy.first().cfgScale.toDouble())
                put("batchSize", responseSnapshot.batchSize)
                put("chunkOffset", completedBefore)
                put("overallTotal", overallTotal)
                put("savedCount", imagesToUpload.size)
                put("wasColdStart", responseSnapshot.wasColdStart)
                put("loraGroups", responseSnapshot.loraGroups)
                put("usedCompel", responseSnapshot.usedCompel)
                put("appliedLoras", JSONArray(responseSnapshot.appliedLoras))
                put("missingLoras", JSONArray(responseSnapshot.missingLoras))
                put("elapsedSec", elapsed)
                put("inferenceSec", infSec)
                put("modelLoadSec", loadSec)
                if (responseSnapshot.httpRoundTripSec != null) {
                    put("httpRoundTripSec", responseSnapshot.httpRoundTripSec)
                }
                put("asyncDriveUpload", true)
                put("diskSpooled", autoSaveFlag)
                put("warmTtlSec", responseSnapshot.warmTtlSec)
                responseSnapshot.timingsJson?.let { rawTimings ->
                    runCatching { JSONObject(rawTimings) }.getOrNull()?.let { obj ->
                        put("serverTimings", obj)
                    }
                }
            }

            // Persist generated images atomically to disk spool immediately so RAM is freed
            // right away (preventing OOM on large H100 queues) and zero images are lost on crash/restart.
            if (autoSaveFlag && imagesToUpload.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    enqueueBatchToDriveSpool(
                        images = imagesToUpload,
                        preparedList = preparedListCopy,
                        width = effectiveWidth,
                        height = effectiveHeight,
                        steps = effectiveSteps,
                        sampler = effectiveSampler,
                        completedBefore = completedBefore,
                        perfEntry = basePerfEntry
                    )
                }
                triggerDriveSpoolDrain()
            } else {
                scope.launch(Dispatchers.IO) {
                    basePerfEntry.put("driveUploadSec", 0.0)
                    ModalImageGenClient.appendPerfLogToDrive(appContext, basePerfEntry)
                }
            }

            val elapsedLabel = String.format(Locale.US, "%.1fs", elapsed)
            val perImgLabel = if (response.images.isNotEmpty()) {
                String.format(Locale.US, "%.2fs/枚", elapsed / response.images.size.toDouble())
            } else ""
            withContext(Dispatchers.Main.immediate) {
                GenerationProgressManager.updateState(
                    isGenerating = true,
                    progress = humanEnd.toFloat() / overallTotal.coerceAtLeast(1).toFloat(),
                    currentImage = gridPreviewBmp ?: GenerationProgressManager.state.value.currentImage,
                    statusText = "$backendShort (${response.gpu}) $humanEnd/$overallTotal 完了 $elapsedLabel ($perImgLabel)",
                    currentImageProgress = 1.0f,
                    completedCount = humanEnd
                )
            }
        }.onFailure { err ->
            if (GenerationProgressManager.shouldInterrupt || err is CancellationException) {
                Log.i(TAG, "Modal parallel chunk cancelled by user")
                return Triple(0, null, false)
            }
            isSafeAcquireSkip = (err is ModalGpuAcquireSkippedException)
            errMsg = if (err is ModalGpuAcquireSkippedException) err.detail else (err.message ?: err.javaClass.simpleName)
            val isColabTunnelSleep = modalSettings.isColabBackend &&
                isColabDeadTunnelError(errMsg) &&
                (System.currentTimeMillis() - lastColabDeadTunnelRecoveryMs) > 45_000L
            if (isSafeAcquireSkip) {
                // 混雑による正常スキップはエラーログに残さず（赤いエラー枠やDriveエラー保存を行わず）静かに次へ進む
                Log.i(TAG, "Modal GPU acquire skipped due to congestion (attempt=$attemptIndex/$totalAttempts): $errMsg")
            } else if (isColabTunnelSleep) {
                // Colab アイドル終了後の死んだトンネル（HTTP 530 / error 1033 等）は自動再起動で復帰するためエラー枠を出さない
                Log.i(TAG, "Colab tunnel appears offline (idle shutdown); delegating to auto-restart recovery: $errMsg")
            } else {
                Log.e(TAG, "Modal parallel chunk failed (safeAcquireSkip=false)", err)
                val detailedError = buildString {
                    appendLine("Exception: ${err.javaClass.name}: ${err.message ?: "(no message)"}")
                    err.cause?.let { c ->
                        appendLine("Cause: ${c.javaClass.name}: ${c.message ?: "(no message)"}")
                    }
                    val topFrames = err.stackTrace.take(6).joinToString("\n") { "  at $it" }
                    if (topFrames.isNotBlank()) {
                        appendLine("StackTrace:")
                        append(topFrames)
                    }
                }
                recordModalError(
                    action = "generate_batch",
                    detail = detailedError,
                    extra = mapOf(
                        "chunkSize" to chunkPrepared.size,
                        "width" to effectiveWidth,
                        "height" to effectiveHeight,
                        "steps" to effectiveSteps,
                        "sampler" to effectiveSampler
                    )
                )
            }
        }

        return Triple(savedInChunk, errMsg, isSafeAcquireSkip)
    }

    private fun isColabDeadTunnelError(errText: String?): Boolean {
        if (errText.isNullOrBlank()) return false
        val lower = errText.lowercase(Locale.US)
        return lower.contains("http 530") ||
            lower.contains("error code: 1033") ||
            lower.contains("argo tunnel") ||
            (lower.contains("http 502") && lower.contains("cloudflare")) ||
            lower.contains("unknownhostexception") ||
            lower.contains("connectexception")
    }

    /**
     * 並列生成で返ってきた 1〜4 枚の PNG から PiP プレビュー用の軽量 Bitmap を生成する。
     * 1枚なら縮小単体、2枚なら横並び、3〜4枚なら 2×2 グリッドに合成して一目で全枚数を確認できるようにする。
     */
    private fun cleanupStaleDriveSpoolTemps() {
        runCatching {
            val cutoffMs = System.currentTimeMillis() - 5L * 60L * 1000L
            driveSpoolDir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".tmp") && file.lastModified() < cutoffMs) {
                    file.delete()
                }
            }
        }
    }

    private fun countPendingDriveSpoolFiles(): Int {
        return runCatching {
            driveSpoolDir.listFiles { file ->
                file.isFile && file.name.endsWith(".json")
            }?.size ?: 0
        }.getOrDefault(0)
    }

    private fun hasPendingDriveSpoolFiles(): Boolean = countPendingDriveSpoolFiles() > 0

    private fun serializePreparedImage(prepared: GeneratedImageTagBinding.PreparedImage): JSONObject {
        return JSONObject().apply {
            put("prompt", prepared.prompt)
            put("negativePrompt", prepared.negativePrompt)
            put("tags", JSONArray(prepared.tags))
            put("cardStates", JSONObject().apply {
                prepared.cardStates.forEach { (k, v) -> put(k, v) }
            })
            put("cardWeightOverrides", JSONObject().apply {
                prepared.cardWeightOverrides.forEach { (k, v) -> put(k, v) }
            })
            put("randomPickedIds", JSONArray(prepared.randomPickedIds.toList()))
            put("randomEnabledCategories", JSONArray(prepared.randomEnabledCategories.toList()))
            put("width", prepared.width)
            put("height", prepared.height)
            put("steps", prepared.steps)
            put("sampler", prepared.sampler)
            put("cfgScale", prepared.cfgScale.toDouble())
            if (prepared.seed != null) {
                put("seed", prepared.seed)
            }
        }
    }

    private fun deserializePreparedImage(obj: JSONObject): GeneratedImageTagBinding.PreparedImage {
        val tags = mutableListOf<String>()
        obj.optJSONArray("tags")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "")
                if (item.isNotEmpty()) tags.add(item)
            }
        }
        val cardStates = mutableMapOf<String, Int>()
        obj.optJSONObject("cardStates")?.let { statesObj ->
            val keys = statesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                cardStates[k] = statesObj.optInt(k, 0)
            }
        }
        val cardWeightOverrides = mutableMapOf<String, Double>()
        obj.optJSONObject("cardWeightOverrides")?.let { weightsObj ->
            val keys = weightsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = weightsObj.optDouble(k, Double.NaN)
                if (!v.isNaN()) cardWeightOverrides[k] = v
            }
        }
        val randomPickedIds = mutableSetOf<String>()
        obj.optJSONArray("randomPickedIds")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "")
                if (item.isNotEmpty()) randomPickedIds.add(item)
            }
        }
        val randomEnabledCategories = mutableSetOf<String>()
        obj.optJSONArray("randomEnabledCategories")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "")
                if (item.isNotEmpty()) randomEnabledCategories.add(item)
            }
        }
        val seedVal = if (obj.has("seed") && !obj.isNull("seed")) obj.optLong("seed") else null
        return GeneratedImageTagBinding.PreparedImage(
            prompt = obj.optString("prompt", ""),
            negativePrompt = obj.optString("negativePrompt", ""),
            tags = tags,
            cardStates = cardStates,
            cardWeightOverrides = cardWeightOverrides,
            randomPickedIds = randomPickedIds,
            randomEnabledCategories = randomEnabledCategories,
            width = obj.optInt("width", 0),
            height = obj.optInt("height", 0),
            steps = obj.optInt("steps", 0),
            sampler = obj.optString("sampler", ""),
            cfgScale = obj.optDouble("cfgScale", BuilderGenSettingPolicy.DEFAULT_CFG_SCALE.toDouble()).toFloat(),
            seed = seedVal
        )
    }

    private fun writeBytesAtomically(targetFile: File, bytes: ByteArray) {
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(bytes)
            fos.fd.sync()
        }
        if (!tmpFile.renameTo(targetFile)) {
            targetFile.writeBytes(bytes)
            tmpFile.delete()
        }
    }

    private fun enqueueBatchToDriveSpool(
        images: List<ModalGeneratedImageBytes>,
        preparedList: List<GeneratedImageTagBinding.PreparedImage>,
        width: Int,
        height: Int,
        steps: Int,
        sampler: String,
        completedBefore: Int,
        perfEntry: JSONObject
    ) {
        if (images.isEmpty()) return
        driveSpoolDir.mkdirs()
        val nowMs = System.currentTimeMillis()
        val batchKey = String.format(Locale.US, "%015d_%06d", nowMs, spoolBatchSeq.incrementAndGet())
        val lastIdx = images.lastIndex

        images.forEachIndexed { idx, imgBytes ->
            val prepared = preparedList.getOrElse(idx) { preparedList.first() }
            val seqIdx = completedBefore + idx + 1
            val itemKey = "${batchKey}_${String.format(Locale.US, "%03d", idx)}"
            val imgFile = File(driveSpoolDir, "$itemKey.img")
            val metaFile = File(driveSpoolDir, "$itemKey.json")

            runCatching {
                writeBytesAtomically(imgFile, imgBytes.pngBytes)
                val metaJson = JSONObject().apply {
                    put("batchKey", batchKey)
                    put("itemIndex", idx)
                    put("batchTotal", images.size)
                    put("isBatchLast", idx == lastIdx)
                    put("enqueuedAtMs", nowMs)
                    put("dateStr", GenerationPipExpandPolicy.todayDate())
                    put("width", width)
                    put("height", height)
                    put("steps", steps)
                    put("sampler", sampler)
                    if (imgBytes.seed != null) {
                        put("seed", imgBytes.seed)
                    }
                    put("sequenceIndex", seqIdx)
                    put("prepared", serializePreparedImage(prepared))
                    if (idx == lastIdx) {
                        put("perfEntry", perfEntry)
                    }
                }
                writeBytesAtomically(metaFile, metaJson.toString().toByteArray(Charsets.UTF_8))
            }.onFailure { err ->
                Log.e(TAG, "Failed to spool generated image $itemKey to disk", err)
                imgFile.delete()
                metaFile.delete()
            }
        }
        pendingDriveUploadCount = countPendingDriveSpoolFiles()
    }

    private fun triggerDriveSpoolDrain() {
        driveSpoolDirty.set(true)
        if (!isDrainingDriveSpool.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            try {
                while (driveSpoolDirty.getAndSet(false)) {
                    drainDriveSpoolOnce()
                    if (lastDrainEndedWithFailure) {
                        break
                    }
                }
            } finally {
                isDrainingDriveSpool.set(false)
                if (!lastDrainEndedWithFailure && (driveSpoolDirty.get() || hasPendingDriveSpoolFiles())) {
                    triggerDriveSpoolDrain()
                }
            }
        }
    }

    private fun scheduleDriveSpoolRetry(delayMs: Long = 20_000L) {
        if (!driveSpoolRetryScheduled.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                delay(delayMs)
            } finally {
                driveSpoolRetryScheduled.set(false)
            }
            if (hasPendingDriveSpoolFiles()) {
                triggerDriveSpoolDrain()
            }
        }
    }

    private suspend fun refreshGeneratedFoldersAndNotify(dateStr: String = GenerationPipExpandPolicy.todayDate()) {
        runCatching {
            DriveGeneratedLibraryClient.refreshDateFolderSummary(appContext, dateStr)
        }
        withContext(Dispatchers.Main) {
            onNotifyBuilder("generated_folders")
        }
    }

    private data class SpooledUploadEntry(
        val metaFile: File,
        val imgFile: File,
        val batchKey: String,
        val dateStr: String,
        val item: DriveGeneratedLibraryClient.BatchUploadItem,
        val perfEntry: JSONObject?
    )

    private suspend fun drainDriveSpoolOnce() {
        driveUploadMutex.withLock {
            lastDrainEndedWithFailure = false
            val metaFiles = driveSpoolDir.listFiles { file ->
                file.isFile && file.name.endsWith(".json")
            }?.sortedBy { it.name }.orEmpty()

            pendingDriveUploadCount = metaFiles.size
            if (metaFiles.isEmpty()) return

            // FIFO 順を保ったまま batchKey ごとに最大8枚単位でグルーピングし、
            // WebP 直接保存 + 4並列アップロード + バッチ単位 _index.json 一括更新で爆速送信する
            val groupedMetaFiles = linkedMapOf<String, MutableList<File>>()
            for (metaFile in metaFiles) {
                val stem = metaFile.name.removeSuffix(".json")
                val parts = stem.split("_")
                val key = if (parts.size >= 3) "${parts[0]}_${parts[1]}" else stem
                groupedMetaFiles.getOrPut(key) { mutableListOf() }.add(metaFile)
            }

            var consecutiveBatchFailures = 0

            for ((batchKey, filesInBatch) in groupedMetaFiles) {
                for (chunkFiles in filesInBatch.chunked(8)) {
                    val entries = mutableListOf<SpooledUploadEntry>()
                    for (metaFile in chunkFiles) {
                        val stem = metaFile.name.removeSuffix(".json")
                        val imgFile = File(driveSpoolDir, "$stem.img")
                        val metaJson = runCatching {
                            JSONObject(metaFile.readText(Charsets.UTF_8))
                        }.getOrNull()
                        if (metaJson == null) {
                            Log.w(TAG, "Deleting corrupted spool metadata: ${metaFile.name}")
                            metaFile.delete()
                            imgFile.delete()
                            continue
                        }
                        if (!imgFile.isFile || imgFile.length() == 0L) {
                            Log.w(TAG, "Deleting orphaned spool metadata without image: ${metaFile.name}")
                            metaFile.delete()
                            continue
                        }
                        val preparedObj = metaJson.optJSONObject("prepared")
                        if (preparedObj == null) {
                            metaFile.delete()
                            imgFile.delete()
                            continue
                        }
                        val rawBytes = runCatching { imgFile.readBytes() }.getOrNull()
                        if (rawBytes == null || rawBytes.isEmpty()) {
                            metaFile.delete()
                            imgFile.delete()
                            continue
                        }
                        val dateStr = metaJson.optString("dateStr", "").ifBlank {
                            GenerationPipExpandPolicy.todayDate()
                        }
                        val item = DriveGeneratedLibraryClient.BatchUploadItem(
                            imageBytes = rawBytes,
                            prepared = deserializePreparedImage(preparedObj),
                            width = metaJson.optInt("width", 0),
                            height = metaJson.optInt("height", 0),
                            steps = metaJson.optInt("steps", 0),
                            sampler = metaJson.optString("sampler", ""),
                            seed = if (metaJson.has("seed") && !metaJson.isNull("seed")) metaJson.optLong("seed") else null,
                            sequenceIndex = metaJson.optInt("sequenceIndex", 1),
                            dateStr = dateStr
                        )
                        entries.add(
                            SpooledUploadEntry(
                                metaFile = metaFile,
                                imgFile = imgFile,
                                batchKey = metaJson.optString("batchKey", batchKey),
                                dateStr = dateStr,
                                item = item,
                                perfEntry = metaJson.optJSONObject("perfEntry")
                            )
                        )
                    }
                    if (entries.isEmpty()) continue

                    val batchStartNs = System.nanoTime()
                    val uploadedIds = DriveGeneratedLibraryClient.uploadGeneratedImageBatch(
                        context = appContext,
                        items = entries.map { it.item },
                        maxConcurrency = 4
                    )
                    val driveUploadSec = kotlin.math.round(((System.nanoTime() - batchStartNs) / 1_000_000_000.0) * 1000.0) / 1000.0

                    var savedCount = 0
                    var failedCount = 0
                    var perfObjToLog: JSONObject? = null
                    entries.forEachIndexed { idx, entry ->
                        if (uploadedIds.getOrNull(idx) != null) {
                            entry.imgFile.delete()
                            entry.metaFile.delete()
                            savedCount++
                            if (entry.perfEntry != null) {
                                perfObjToLog = entry.perfEntry
                            }
                        } else {
                            // 失敗分はディスクにそのまま保持して後で再試行
                            failedCount++
                        }
                    }

                    pendingDriveUploadCount = countPendingDriveSpoolFiles()

                    if (savedCount > 0) {
                        consecutiveBatchFailures = 0
                        refreshGeneratedFoldersAndNotify(entries.first().dateStr)
                        perfObjToLog?.let { perfObj ->
                            perfObj.put("savedCount", savedCount)
                            perfObj.put("driveUploadSec", driveUploadSec)
                            perfObj.put("diskSpooled", true)
                            perfObj.put("parallelBatchUpload", true)
                            perfObj.put("webpDirectUpload", true)
                            runCatching {
                                ModalImageGenClient.appendPerfLogToDrive(appContext, perfObj)
                            }
                        }
                    }

                    if (failedCount > 0 && savedCount == 0) {
                        consecutiveBatchFailures++
                        Log.w(TAG, "Drive batch upload failed for $batchKey ($failedCount items preserved on disk)")
                        if (consecutiveBatchFailures >= 2) {
                            lastDrainEndedWithFailure = true
                            scheduleDriveSpoolRetry(20_000L)
                            return
                        }
                    }
                }
            }

            pendingDriveUploadCount = countPendingDriveSpoolFiles()
        }
    }

    private fun ensurePngBytes(rawBytes: ByteArray): ByteArray {
        // Fast check for PNG magic header (89 50 4E 47)
        if (rawBytes.size >= 4 &&
            rawBytes[0] == 0x89.toByte() &&
            rawBytes[1] == 0x50.toByte() &&
            rawBytes[2] == 0x4E.toByte() &&
            rawBytes[3] == 0x47.toByte()
        ) {
            return rawBytes
        }
        return runCatching {
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return rawBytes
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            bmp.recycle()
            baos.toByteArray()
        }.getOrDefault(rawBytes)
    }

    private fun composePipPreviewBitmap(pngList: List<ByteArray>): Bitmap? {
        if (pngList.isEmpty()) return null
        val count = pngList.size.coerceAtMost(4)
        val maxTileDim = if (count == 1) 768 else 420

        fun decodeScaled(bytes: ByteArray): Bitmap? = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val srcW = bounds.outWidth.coerceAtLeast(1)
            val srcH = bounds.outHeight.coerceAtLeast(1)
            var sample = 1
            while ((srcW / (sample * 2)) >= maxTileDim && (srcH / (sample * 2)) >= maxTileDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull()

        if (count == 1) {
            return decodeScaled(pngList.first())
        }

        val tiles = pngList.take(4).mapNotNull { decodeScaled(it) }
        if (tiles.isEmpty()) return null
        if (tiles.size == 1) return tiles.first()

        var composed: Bitmap? = null
        return try {
            val cols = 2
            val rows = if (tiles.size <= 2) 1 else 2
            val gap = 6
            val ref = tiles.first()
            val aspect = (ref.height.toFloat() / ref.width.toFloat().coerceAtLeast(1f)).coerceIn(0.6f, 1.85f)
            val tileW = 360
            val tileH = (tileW * aspect).toInt().coerceIn(220, 640)
            val outW = cols * tileW + (cols + 1) * gap
            val outH = rows * tileH + (rows + 1) * gap

            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.parseColor("#101018"))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            tiles.forEachIndexed { idx, bmp ->
                val col = idx % cols
                val row = idx / cols
                val left = gap + col * (tileW + gap)
                val top = gap + row * (tileH + gap)
                val dst = RectF(left.toFloat(), top.toFloat(), (left + tileW).toFloat(), (top + tileH).toFloat())

                // Center-crop source rect to match tile aspect ratio cleanly
                val srcAspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
                val dstAspect = tileW.toFloat() / tileH.toFloat()
                val srcRect = if (srcAspect > dstAspect) {
                    val cropW = (bmp.height * dstAspect).toInt().coerceAtMost(bmp.width)
                    val x0 = ((bmp.width - cropW) / 2).coerceAtLeast(0)
                    Rect(x0, 0, x0 + cropW, bmp.height)
                } else {
                    val cropH = (bmp.width / dstAspect).toInt().coerceAtMost(bmp.height)
                    val y0 = ((bmp.height - cropH) / 2).coerceAtLeast(0)
                    Rect(0, y0, bmp.width, y0 + cropH)
                }
                canvas.drawBitmap(bmp, srcRect, dst, paint)
            }
            composed = out
            out
        } catch (err: Exception) {
            Log.w(TAG, "composePipPreviewBitmap failed, falling back to last tile", err)
            val fallback = tiles.lastOrNull()
            composed = fallback
            fallback
        } finally {
            tiles.forEach { bmp ->
                if (bmp !== composed && !bmp.isRecycled) {
                    runCatching { bmp.recycle() }
                }
            }
        }
    }


    private fun isCardThumbnailMissing(card: PromptCard): Boolean {
        val uri = card.thumbnailUri ?: return true
        val raw = uri.toString().trim()
        if (raw.isEmpty()) return true
        return when (uri.scheme?.lowercase(Locale.US)) {
            "file" -> {
                val path = uri.path ?: return true
                val f = File(path)
                !f.isFile || f.length() <= 0L
            }
            "content" -> {
                val ok = runCatching {
                    appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length != 0L
                    } ?: false
                }.getOrDefault(false)
                !ok
            }
            "http", "https" -> false
            else -> {
                val f = File(raw)
                !f.isFile || f.length() <= 0L
            }
        }
    }

    @JavascriptInterface
    fun getMissingThumbCardsJson(): String {
        return try {
            val settings = ModalImageGenStore.load(appContext)
            val cards = PromptCardManager.promptCards.toList()
            val missingArr = JSONArray()
            val allArr = JSONArray()
            val suggestedBaseIds = JSONArray()
            var missingNoLora = 0
            var missingLora = 0
            var missingEmptyPrompt = 0

            cards.forEach { card ->
                val mainTrim = card.mainPrompt.trim()
                val hasLora = INLINE_LORA_REGEX.containsMatchIn(mainTrim)
                val emptyPrompt = mainTrim.isEmpty()

                allArr.put(JSONObject().apply {
                    put("id", card.id)
                    put("label", card.label)
                    put("category", card.category)
                    put("hasLora", hasLora)
                    put("emptyPrompt", emptyPrompt)
                })

                val lowerLbl = (card.label + " " + card.category).lowercase(Locale.ROOT)
                if (!emptyPrompt && (lowerLbl.contains("最高品質") || lowerLbl.contains("高画質") || lowerLbl.contains("masterpiece"))) {
                    suggestedBaseIds.put(card.id)
                }

                if (isCardThumbnailMissing(card)) {
                    if (emptyPrompt) {
                        missingEmptyPrompt++
                    } else if (hasLora) {
                        missingLora++
                    } else {
                        missingNoLora++
                    }
                    missingArr.put(JSONObject().apply {
                        put("id", card.id)
                        put("label", card.label)
                        put("category", card.category)
                        put("hasLora", hasLora)
                        put("emptyPrompt", emptyPrompt)
                    })
                }
            }

            JSONObject().apply {
                put("totalCards", cards.size)
                put("missingCount", missingArr.length())
                put("missingNoLoraCount", missingNoLora)
                put("missingLoraCount", missingLora)
                put("missingEmptyPromptCount", missingEmptyPrompt)
                put("missingCards", missingArr)
                put("allCards", allArr)
                put("suggestedBaseIds", suggestedBaseIds)
                val effectiveMaxP = if (settings.isColabBackend) {
                    ModalImageGenStore.loadCachedColabEndpoint(appContext)?.maxParallel
                        ?: ColabBridgePolicy.maxParallelForGpuLabel(settings.activeGpuLabel)
                } else {
                    settings.gpuTier.maxSafeParallel
                }
                put("gpuTier", settings.activeGpuLabel)
                put("maxParallel", effectiveMaxP)
            }.toString()
        } catch (e: Exception) {
            Log.e(TAG, "getMissingThumbCardsJson failed", e)
            JSONObject().put("error", e.message ?: "unknown").toString()
        }
    }

    @JavascriptInterface
    fun startMissingThumbBatch(
        baseCardIdsJson: String,
        targetCardIdsJson: String,
        sizePx: Int,
        steps: Int
    ): Boolean {
        val settings = ModalImageGenStore.load(appContext)
        if (!settings.isActiveEndpointConfigured) {
            runOnUi {
                Toast.makeText(
                    appContext,
                    if (settings.isColabBackend) "Colab Bridge が未設定です" else "Modal エンドポイント URL が未設定です",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return false
        }
        if (thumbBatchRunning) {
            runOnUi {
                Toast.makeText(appContext, "サムネイル一括生成はすでに実行中です", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        val allCards = PromptCardManager.promptCards.toList()
        val cardById = allCards.associateBy { it.id }

        val baseIds = mutableListOf<String>()
        runCatching {
            val arr = JSONArray(baseCardIdsJson.ifBlank { "[]" })
            for (i in 0 until arr.length()) {
                val id = arr.optString(i).trim()
                if (id.isNotEmpty() && id !in baseIds) baseIds.add(id)
            }
        }
        val baseCards = baseIds.mapNotNull { cardById[it] }
        val baseMain = baseCards.map { it.mainPrompt.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
        val baseNeg = baseCards.map { it.negativePrompt.trim() }.filter { it.isNotEmpty() }.joinToString(", ")

        val requestedTargetIds = mutableListOf<String>()
        runCatching {
            val arr = JSONArray(targetCardIdsJson.ifBlank { "[]" })
            for (i in 0 until arr.length()) {
                val id = arr.optString(i).trim()
                if (id.isNotEmpty() && id !in requestedTargetIds) requestedTargetIds.add(id)
            }
        }

        val targetCards = if (requestedTargetIds.isNotEmpty()) {
            requestedTargetIds.mapNotNull { cardById[it] }.filter { it.mainPrompt.trim().isNotEmpty() }
        } else {
            allCards.filter { isCardThumbnailMissing(it) && it.mainPrompt.trim().isNotEmpty() }
        }

        if (targetCards.isEmpty()) {
            runOnUi {
                Toast.makeText(appContext, "生成対象の未設定カードがありません", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        val clampedSize = ((sizePx.coerceIn(512, 1024) + 32) / 64) * 64
        val clampedSteps = steps.coerceIn(15, 40)
        val maxParallel = (if (settings.isColabBackend) {
            ModalImageGenStore.loadCachedColabEndpoint(appContext)?.maxParallel
                ?: ColabBridgePolicy.maxParallelForGpuLabel(settings.activeGpuLabel)
        } else {
            settings.gpuTier.maxSafeParallel
        }).coerceIn(1, 16)

        // Smart LoRA-aware partitioning:
        // Cards without card-specific <lora:...> run in optimal parallel batches;
        // Cards containing <lora:...> are isolated and generated strictly 1-by-1.
        val noLoraCards = mutableListOf<PromptCard>()
        val loraSoloCards = mutableListOf<PromptCard>()
        targetCards.forEach { card ->
            if (INLINE_LORA_REGEX.containsMatchIn(card.mainPrompt)) {
                loraSoloCards.add(card)
            } else {
                noLoraCards.add(card)
            }
        }

        val parallelChunks: List<List<PromptCard>> = noLoraCards.chunked(maxParallel)
        val soloChunks: List<List<PromptCard>> = loraSoloCards.map { listOf(it) }
        val executionPlan: List<List<PromptCard>> = parallelChunks + soloChunks

        thumbBatchCancelRequested.set(false)
        thumbBatchRunning = true
        thumbBatchTotal = targetCards.size
        thumbBatchCompleted = 0
        thumbBatchSuccess = 0
        thumbBatchFailed = 0
        thumbBatchParallelChunks = parallelChunks.size
        thumbBatchSoloLoraCount = soloChunks.size
        thumbBatchCurrentLabel = "準備中..."
        thumbBatchLastError = ""
        onNotifyModal("thumb_batch_progress")

        thumbBatchJob = scope.launch(Dispatchers.IO) {
            try {
                val thumbDir = ThumbnailLocalCache.cacheDir(appContext)
                if (!thumbDir.exists()) thumbDir.mkdirs()
                val tsFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

                for ((chunkIdx, chunk) in executionPlan.withIndex()) {
                    if (thumbBatchCancelRequested.get()) break

                    val isSoloLora = chunk.size == 1 && INLINE_LORA_REGEX.containsMatchIn(chunk.first().mainPrompt)
                    val labelPreview = if (chunk.size == 1) {
                        "${if (isSoloLora) "[LoRA個別] " else ""}${chunk.first().label}"
                    } else {
                        "[${chunk.size}枚並列 ${chunkIdx + 1}/${parallelChunks.size}] ${chunk.first().label} ほか${chunk.size - 1}件"
                    }
                    thumbBatchCurrentLabel = labelPreview
                    onNotifyModal("thumb_batch_progress")

                    val prompts = chunk.map { card ->
                        val cMain = card.mainPrompt.trim()
                        if (baseMain.isNotEmpty() && !cMain.contains(baseMain)) {
                            "$baseMain, $cMain"
                        } else {
                            cMain
                        }
                    }
                    val negatives = chunk.map { card ->
                        val cNeg = card.negativePrompt.trim()
                        listOf(baseNeg, cNeg).filter { it.isNotEmpty() }.joinToString(", ")
                    }
                    val seeds = chunk.map { Random.nextLong(1L, Int.MAX_VALUE.toLong()) }

                    val hasMoreThumbChunks = chunkIdx < executionPlan.lastIndex && !thumbBatchCancelRequested.get()
                    val idleOverrideThumb = if (hasMoreThumbChunks && ModalImageGenStore.load(appContext).idleShutdownSeconds <= 0) 30 else null
                    val res = ModalImageGenClient.generateBatch(
                        context = appContext,
                        prompts = prompts,
                        negativePrompts = negatives,
                        seeds = seeds,
                        width = clampedSize,
                        height = clampedSize,
                        steps = clampedSteps,
                        cfgScale = 7.0f,
                        sampler = "Euler a",
                        idleTimeoutSecondsOverride = idleOverrideThumb
                    )

                    if (thumbBatchCancelRequested.get()) break

                    res.onSuccess { response ->
                        val curThumbSettings = ModalImageGenStore.load(appContext)
                        ModalImageGenStore.recordGenerationTelemetry(
                            context = appContext,
                            imagesCount = response.images.size,
                            elapsedSec = response.elapsedSec ?: 0.0,
                            inferenceSec = response.inferenceSec ?: (response.elapsedSec ?: 0.0),
                            modelLoadSec = response.modelLoadSec ?: 0.0,
                            wasColdStart = response.wasColdStart,
                            warmTtlSec = response.warmTtlSec,
                            gpuTier = ModalGpuTier.fromApi(response.gpu),
                            chargeUsd = !curThumbSettings.isColabBackend,
                            gpuDisplayLabelOverride = if (curThumbSettings.isColabBackend) response.gpu else null
                        )
                        var boundAny = false
                        val stamp = tsFmt.format(Date())
                        chunk.forEachIndexed { idx, card ->
                            val imgObj = response.images.getOrNull(idx)
                            if (imgObj == null) {
                                thumbBatchFailed++
                            } else {
                                val savedFile = saveThumbnailJpeg(thumbDir, stamp, chunkIdx, idx, imgObj.pngBytes)
                                if (savedFile != null) {
                                    ThumbnailBinder.replaceWithLocal(
                                        context = appContext,
                                        target = ThumbnailBindPolicy.Target.card(card.id),
                                        local = Uri.fromFile(savedFile),
                                        persist = false
                                    )
                                    thumbBatchSuccess++
                                    boundAny = true
                                } else {
                                    thumbBatchFailed++
                                }
                            }
                            thumbBatchCompleted++
                        }
                        if (boundAny) {
                            PromptCardManager.saveCards(appContext)
                            onNotifyBuilder("cards")
                        }
                    }.onFailure { err ->
                        Log.e(TAG, "startMissingThumbBatch chunk failed", err)
                        thumbBatchLastError = err.message ?: err.javaClass.simpleName
                        thumbBatchFailed += chunk.size
                        thumbBatchCompleted += chunk.size
                    }
                    onNotifyModal("thumb_batch_progress")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "startMissingThumbBatch unexpected error", e)
                thumbBatchLastError = e.message ?: e.javaClass.simpleName
            } finally {
                val cancelled = thumbBatchCancelRequested.get()
                val ok = thumbBatchSuccess
                val tot = thumbBatchTotal
                thumbBatchRunning = false
                thumbBatchCurrentLabel = ""
                val thumbEndSettings = ModalImageGenStore.load(appContext)
                if (!thumbEndSettings.isColabBackend && thumbEndSettings.idleShutdownSeconds <= 0) {
                    ModalImageGenStore.markGpuSleptNow(appContext)
                    scope.launch {
                        runCatching { ModalImageGenClient.sleepGpuNow(appContext) }
                    }
                }
                onNotifyModal("thumb_batch_done")
                onNotifyBuilder("cards")
                runOnUi {
                    val msg = if (cancelled) {
                        "サムネイル一括生成を中止しました（完了 $ok / $tot 枚）"
                    } else {
                        "サムネイル一括生成が完了しました（成功 $ok / $tot 枚）"
                    }
                    Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
        return true
    }

    @JavascriptInterface
    fun cancelMissingThumbBatch(): Boolean {
        thumbBatchCancelRequested.set(true)
        thumbBatchJob?.cancel()
        thumbBatchJob = null
        ModalImageGenClient.cancelActiveGeneration()
        thumbBatchRunning = false
        thumbBatchCurrentLabel = ""
        onNotifyModal("thumb_batch_done")
        return true
    }

    private fun saveThumbnailJpeg(
        thumbDir: File,
        stamp: String,
        chunkIdx: Int,
        itemIdx: Int,
        rawBytes: ByteArray
    ): File? {
        return try {
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
            val targetSize = 512
            val scaled = if (bmp.width > targetSize || bmp.height > targetSize) {
                val scale = targetSize.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
                val w = (bmp.width * scale).toInt().coerceAtLeast(1)
                val h = (bmp.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, w, h, true).also {
                    if (it !== bmp && !bmp.isRecycled) bmp.recycle()
                }
            } else {
                bmp
            }
            val outFile = File(thumbDir, "${stamp}_THUMB_MODAL_${chunkIdx}_${itemIdx}_${Random.nextInt(100, 999)}.jpg")
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 88, fos)
            }
            if (!scaled.isRecycled) scaled.recycle()
            if (outFile.isFile && outFile.length() > 0L) outFile else null
        } catch (e: Exception) {
            Log.e(TAG, "saveThumbnailJpeg failed", e)
            null
        }
    }

    companion object {
        private const val TAG = "ModalVisualBridge"
        private const val DRIVE_SPOOL_DIR_NAME = "pending_drive_uploads"
        private val INLINE_LORA_REGEX = Regex("""<lora:([^:>]+)(?::([^>]+))?>""", RegexOption.IGNORE_CASE)

        @Volatile
        private var sharedInstance: ModalVisualBridge? = null

        fun obtain(
            activity: AppCompatActivity,
            ownerToken: Int,
            onNotifyModal: (String) -> Unit,
            onNotifyBuilder: (String) -> Unit,
            onLibraryUpdated: () -> Unit
        ): ModalVisualBridge {
            val instance = sharedInstance ?: synchronized(this) {
                sharedInstance ?: ModalVisualBridge(activity.applicationContext).also {
                    sharedInstance = it
                }
            }
            instance.attachUi(
                activity = activity,
                ownerToken = ownerToken,
                onNotifyModal = onNotifyModal,
                onNotifyBuilder = onNotifyBuilder,
                onLibraryUpdated = onLibraryUpdated
            )
            return instance
        }
    }
}
