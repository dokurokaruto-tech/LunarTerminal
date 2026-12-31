package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.sqrt

/**
 * AIキャラチャット・ステータスバークイックメニュー・設定画面テストのすべてで共有する
 * TinyASR リアルタイム音声認識セッション。
 *
 * - Producer (AudioRecord 専用スレッド) と Consumer (TinyASR 推論ワーカー) を非同期キューで分離し、
 *   Beam 探索中の CPU 負荷上昇時でもマイク音声フレームのドロップをゼロに抑える。
 * - 衣擦れや微小ノイズが「はい」と誤認識されるのを防ぐ4段対策を搭載:
 *   1. OS 標準 NoiseSuppressor (利用可能端末)
 *   2. 100Hz 1次ハイパスフィルタ（低域の擦れ・振動ノイズ除去）
 *   3. 適応型ノイズゲート＋約200msプリロール（しきい値未満の雑音を無音化しつつ語頭切れを防止）
 *   4. 短時間・低エネルギーの定番ゴースト誤認識（「はい」等）自動破棄ガード
 * - AudioFocus (AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE) を取得し、録音終了と同時に解放して音楽再生を復帰する。
 * - 他アプリ上（クイックメニュー）からの起動時は microphone ForegroundService を自動併用する。
 */
internal class VoiceInputSession(
    private val context: Context,
    private val contextTitle: String? = null,
    private val contextDescription: String? = null,
    private val contextCaption: String? = null,
    private val useMicrophoneForegroundService: Boolean = false,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onStatusChanged(status: String) {}
        fun onAudioLevel(level: Float) {}
        fun onPartialText(text: String) {}
        fun onFinalText(text: String) {}
        fun onAutoStopTriggered(reason: String) {}
        fun onError(message: String) {}
    }

    companion object {
        private const val TAG = "VoiceInputSession"
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 800 // 50ms（ゲート応答性と200msプリロール精度を両立）
        private const val CHUNK_DURATION_MS = 50L
        private const val PCM_QUEUE_CAPACITY = 160 // 最大 約8秒分のバッファ余裕
        private const val PRE_ROLL_CHUNKS = 5 // 約250ms分の語頭保護プリロール
        private const val CALIBRATION_CHUNKS = 2 // 最初の100msで環境音ベースラインを計測
        private val DUP_JA_PERIOD_DOT_REGEX = Regex("([。、！？…])\\s*\\.(?!\\.)")
        private val STRAY_JA_DOT_REGEX = Regex("(?<=[\\u3040-\\u30FF\\u4E00-\\u9FFFー])\\.(?![A-Za-z0-9.])")
        private val MULTI_JA_PERIOD_REGEX = Regex("。{2,}")
        private val MULTI_JA_COMMA_REGEX = Regex("、{2,}")
        private val LEADING_STRAY_PUNCT_REGEX = Regex("^[\\s。、]+|^(?:\\.(?!\\.))\\s*")
        private const val HPF_ALPHA = 0.9622f // 100Hz 1次ハイパスフィルタ係数 (fs = 16kHz)
        private const val SPEECH_RMS_THRESHOLD = 0.012f
        private const val EOU_PROB_THRESHOLD = 0.78
        private const val MIN_SPEECH_BEFORE_EOU_MS = 900L
        private val SENTINEL_EOF = FloatArray(0)
        private val PHANTOM_NORMALIZE_REGEX = Regex("[\\s、。,.!?！？…・ー~〜]+")
        private val PHANTOM_HALLUCINATION_WORDS = setOf(
            "はい", "あ", "あっ", "ああ", "ん", "んっ",
            "え", "えっ", "えー", "う", "うっ", "ふ", "ふっ", "は", "はっ", "ほ"
        )
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val finishing = AtomicBoolean(false)
    private val sessionEnded = AtomicBoolean(false)
    private val fgsStarted = AtomicBoolean(false)

    private val pcmQueue = LinkedBlockingQueue<FloatArray>(PCM_QUEUE_CAPACITY)

    private var recordThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    private var sessionHandle: Long = 0L

    @Volatile
    private var firstSpeechAtMs: Long = 0L

    @Volatile
    private var lastSpeechAtMs: Long = 0L

    @Volatile
    private var totalVoicedMs: Long = 0L

    @Volatile
    private var peakVoicedRms: Float = 0f

    private val committedWords = mutableListOf<String>()
    private var partialOpen: String = ""
    private var partialTail: String = ""
    private var lastEmittedText: String = ""

    fun start() {
        if (!running.compareAndSet(false, true)) return
        cancelled.set(false)
        finishing.set(false)
        sessionEnded.set(false)
        pcmQueue.clear()
        committedWords.clear()
        partialOpen = ""
        partialTail = ""
        lastEmittedText = ""
        firstSpeechAtMs = 0L
        lastSpeechAtMs = 0L
        totalVoicedMs = 0L
        peakVoicedRms = 0f

        val settings = TinyAsrModelManager.loadSettings(appContext)
        postMain { callbacks.onStatusChanged("音声モデルを準備中…") }

        if (useMicrophoneForegroundService) {
            fgsStarted.set(true)
            TinyAsrForegroundService.start(appContext)
        }

        TinyAsrEngine.markSessionStarted()
        TinyAsrEngine.postOnWorker {
            try {
                val (modelHandle, langCode) = TinyAsrEngine.ensureModelLoadedOnWorker(appContext)
                if (cancelled.get()) {
                    cleanupOnWorker()
                    return@postOnWorker
                }

                val errOut = arrayOf("")
                val sHandle = TinyAsrNative.nativeSessionNew(
                    modelHandle = modelHandle,
                    lang = langCode,
                    beam = settings.beamSize,
                    lowCpu = settings.lowCpu,
                    errOut = errOut
                )
                if (sHandle == 0L) {
                    throw IllegalStateException("認識セッションの初期化に失敗しました: ${errOut[0]}")
                }
                sessionHandle = sHandle

                // コンテキスト強調（キャラ名・ユーザー名・カスタム語彙）
                val vocabParts = buildList {
                    if (!contextCaption.isNullOrBlank()) add(contextCaption.trim())
                    if (settings.customVocabulary.isNotBlank()) add(settings.customVocabulary.trim())
                }
                val mergedCaption = vocabParts.joinToString(", ").takeIf { it.isNotBlank() }
                if (!contextTitle.isNullOrBlank() || !contextDescription.isNullOrBlank() || mergedCaption != null) {
                    TinyAsrNative.nativeSessionSetContext(
                        sessionHandle = sHandle,
                        title = contextTitle?.takeIf { it.isNotBlank() },
                        description = contextDescription?.takeIf { it.isNotBlank() },
                        caption = mergedCaption,
                        score = 1.5f
                    )
                }

                if (cancelled.get()) {
                    cleanupOnWorker()
                    return@postOnWorker
                }

                // 録音プロデューサースレッドを起動し、このワーカースレッドは推論コンシューマーとして駆動
                if (!startAudioProducer(settings)) {
                    cleanupOnWorker()
                    return@postOnWorker
                }

                runInferenceConsumerLoop(settings)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start TinyASR session", t)
                running.set(false)
                stopAudioRecordSafely()
                abandonAudioFocus()
                cleanupOnWorker()
                val msg = t.message ?: "音声認識の開始に失敗しました"
                if (!cancelled.get()) {
                    postMain { callbacks.onError(msg) }
                }
            }
        }
    }

    fun stopAndFinish() {
        if (!running.get() || cancelled.get()) return
        if (!finishing.compareAndSet(false, true)) return
        running.set(false)
        postMain { callbacks.onStatusChanged("認識を確定中…") }
        stopAudioRecordSafely()
        pcmQueue.offer(SENTINEL_EOF)
    }

    fun cancel() {
        cancelled.set(true)
        running.set(false)
        finishing.set(false)
        stopAudioRecordSafely()
        abandonAudioFocus()
        pcmQueue.clear()
        pcmQueue.offer(SENTINEL_EOF)
        stopFgsIfNeeded()
        TinyAsrEngine.postOnWorker {
            cleanupOnWorker()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioProducer(settings: TinyAsrModelManager.Settings): Boolean {
        requestAudioFocus()
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_SAMPLES * 16)

        val recorder = createRecorder(minBuf)
        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            abandonAudioFocus()
            running.set(false)
            postMain { callbacks.onError("マイクの初期化に失敗しました（他アプリがマイクを使用中か権限がありません）") }
            return false
        }

        audioRecord = recorder
        val filterLevel = settings.noiseFilterLevel
        if (filterLevel != TinyAsrModelManager.NoiseFilterLevel.OFF) {
            attachNoiseSuppressor(recorder.audioSessionId)
        }

        try {
            recorder.startRecording()
        } catch (t: Throwable) {
            stopAudioRecordSafely()
            abandonAudioFocus()
            running.set(false)
            postMain { callbacks.onError("録音を開始できませんでした: ${t.message}") }
            return false
        }

        postMain { callbacks.onStatusChanged("聞き取り中…") }

        val t = Thread({
            val shortBuf = ShortArray(CHUNK_SAMPLES)
            val startMs = SystemClock.uptimeMillis()
            lastSpeechAtMs = startMs
            firstSpeechAtMs = 0L

            val filterEnabled = filterLevel != TinyAsrModelManager.NoiseFilterLevel.OFF
            val preRollBuffer = ArrayDeque<FloatArray>(PRE_ROLL_CHUNKS + 1)
            var hpfPrevX = 0f
            var hpfPrevY = 0f
            var noiseFloorRms = 0.004f
            var calibrationSum = 0f
            var calibrationCount = 0
            var gateOpen = false
            var hangoverRemaining = 0

            try {
                while (running.get() && !cancelled.get()) {
                    val read = recorder.read(shortBuf, 0, shortBuf.size)
                    if (read <= 0) {
                        if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                            break
                        }
                        continue
                    }

                    val floatChunk = FloatArray(read)
                    var sumSq = 0.0
                    if (filterEnabled) {
                        for (i in 0 until read) {
                            val x = shortBuf[i] / 32768.0f
                            val y = HPF_ALPHA * (hpfPrevY + x - hpfPrevX)
                            hpfPrevX = x
                            hpfPrevY = y
                            floatChunk[i] = y
                            sumSq += (y * y).toDouble()
                        }
                    } else {
                        for (i in 0 until read) {
                            val f = shortBuf[i] / 32768.0f
                            floatChunk[i] = f
                            sumSq += (f * f).toDouble()
                        }
                    }
                    val rms = sqrt(sumSq / read.toDouble()).toFloat()
                    val now = SystemClock.uptimeMillis()

                    if (!filterEnabled) {
                        if (rms >= SPEECH_RMS_THRESHOLD) {
                            if (firstSpeechAtMs == 0L) firstSpeechAtMs = now
                            lastSpeechAtMs = now
                            totalVoicedMs += CHUNK_DURATION_MS
                            if (rms > peakVoicedRms) peakVoicedRms = rms
                        }
                        val level = (rms * 6.5f).coerceIn(0f, 1f)
                        postMain { callbacks.onAudioLevel(level) }
                        offerPcmChunk(floatChunk)
                    } else {
                        val clampedForFloor = rms.coerceAtMost(0.022f)
                        if (calibrationCount < CALIBRATION_CHUNKS) {
                            calibrationSum += clampedForFloor
                            calibrationCount++
                            noiseFloorRms = (calibrationSum / calibrationCount).coerceIn(0.002f, 0.022f)
                        } else if (!gateOpen) {
                            noiseFloorRms = (noiseFloorRms * 0.92f + clampedForFloor * 0.08f)
                                .coerceIn(0.002f, 0.025f)
                        }

                        val gateThreshold = max(
                            filterLevel.minGateRms,
                            noiseFloorRms * filterLevel.floorMultiplier
                        )
                        val isVoiceFrame = rms >= gateThreshold

                        if (isVoiceFrame) {
                            if (!gateOpen) {
                                gateOpen = true
                                // 語頭が切れないように直前約200ms分のプリロールを先に流す
                                while (preRollBuffer.isNotEmpty()) {
                                    offerPcmChunk(preRollBuffer.removeFirst())
                                }
                            }
                            hangoverRemaining = filterLevel.hangoverChunks
                            if (firstSpeechAtMs == 0L) firstSpeechAtMs = now
                            lastSpeechAtMs = now
                            totalVoicedMs += CHUNK_DURATION_MS
                            if (rms > peakVoicedRms) peakVoicedRms = rms
                            offerPcmChunk(floatChunk)
                        } else if (gateOpen) {
                            if (hangoverRemaining > 0) {
                                hangoverRemaining--
                                offerPcmChunk(floatChunk)
                            } else {
                                gateOpen = false
                                preRollBuffer.clear()
                                preRollBuffer.addLast(floatChunk)
                                offerPcmChunk(FloatArray(read)) // 無音チャンクでVAD/EOU時計を進める
                            }
                        } else {
                            if (preRollBuffer.size >= PRE_ROLL_CHUNKS) {
                                preRollBuffer.removeFirst()
                            }
                            preRollBuffer.addLast(floatChunk)
                            offerPcmChunk(FloatArray(read))
                        }

                        val displayLevel = if (gateOpen) {
                            (rms * 6.5f).coerceIn(0f, 1f)
                        } else {
                            (rms * 2.2f).coerceIn(0f, 0.12f)
                        }
                        postMain { callbacks.onAudioLevel(displayLevel) }
                    }

                    val elapsedSec = (now - startMs) / 1000L
                    if (elapsedSec >= settings.maxRecordSec) {
                        triggerAutoStop("最大録音時間（${settings.maxRecordSec}秒）に達したため確定しました")
                        break
                    }

                    val silentSec = (now - lastSpeechAtMs) / 1000L
                    if (settings.autoStopOnEou && silentSec >= settings.silenceTimeoutSec) {
                        val reason = if (firstSpeechAtMs > 0L) {
                            "無音が続いたため認識を確定しました"
                        } else {
                            "音声が検出されなかったため終了しました"
                        }
                        triggerAutoStop(reason)
                        break
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Audio capture loop error", t)
            } finally {
                stopAudioRecordSafely()
                abandonAudioFocus()
                stopFgsIfNeeded()
                pcmQueue.offer(SENTINEL_EOF)
            }
        }, "tinyasr-audio-capture").apply {
            priority = Thread.MAX_PRIORITY
        }
        recordThread = t
        t.start()
        return true
    }

    private fun offerPcmChunk(chunk: FloatArray) {
        // 満杯時は最古フレームを捨てて最新音声を優先（AudioRecord を絶対に止めない）
        if (!pcmQueue.offer(chunk)) {
            pcmQueue.poll()
            pcmQueue.offer(chunk)
        }
    }

    private fun attachNoiseSuppressor(audioSessionId: Int) {
        if (audioSessionId == AudioManager.ERROR) return
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(audioSessionId)?.apply {
                    enabled = true
                    noiseSuppressor = this
                }
            }
        }.onFailure {
            Log.w(TAG, "NoiseSuppressor attach skipped: ${it.message}")
        }
    }

    private fun isPhantomHallucination(
        text: String,
        filterLevel: TinyAsrModelManager.NoiseFilterLevel
    ): Boolean {
        if (filterLevel == TinyAsrModelManager.NoiseFilterLevel.OFF) return false
        val normalized = PHANTOM_NORMALIZE_REGEX.replace(text, "")
        if (normalized.isEmpty()) return false
        if (normalized !in PHANTOM_HALLUCINATION_WORDS) return false
        if (totalVoicedMs <= 0L) return true
        return totalVoicedMs <= filterLevel.phantomMaxActiveMs &&
            peakVoicedRms < filterLevel.phantomMaxPeakRms
    }

    private fun triggerAutoStop(reason: String) {
        if (!running.compareAndSet(true, false)) return
        finishing.set(true)
        postMain { callbacks.onAutoStopTriggered(reason) }
    }

    /**
     * TinyASR ワーカースレッド上でキューから音声チャンクを連続消費し、
     * 溜まっているチャンクは一括結合して推論効率を最大化する。
     */
    private fun runInferenceConsumerLoop(settings: TinyAsrModelManager.Settings) {
        val batch = ArrayList<FloatArray>(16)
        try {
            while (!cancelled.get()) {
                val first = pcmQueue.poll(150L, TimeUnit.MILLISECONDS)
                if (first == null) {
                    if (!running.get() && pcmQueue.isEmpty()) break
                    continue
                }
                if (first === SENTINEL_EOF) {
                    break
                }

                batch.clear()
                batch.add(first)
                var hitEof = false
                while (batch.size < 16) {
                    val next = pcmQueue.poll() ?: break
                    if (next === SENTINEL_EOF) {
                        hitEof = true
                        break
                    }
                    batch.add(next)
                }

                val merged = mergeChunks(batch)
                val h = sessionHandle
                if (h != 0L && merged.isNotEmpty() && !cancelled.get()) {
                    val eventsJson = TinyAsrNative.nativeSessionPush(h, merged, merged.size)
                    if (!eventsJson.isNullOrBlank()) {
                        val eouDetected = applyEventsJson(eventsJson, settings.autoStopOnEou)
                        val rawCurrentText = buildCurrentText()
                        val phantom = isPhantomHallucination(rawCurrentText, settings.noiseFilterLevel)
                        val currentText = if (phantom) "" else rawCurrentText
                        if (currentText.isNotBlank()) {
                            val now = SystemClock.uptimeMillis()
                            if (firstSpeechAtMs == 0L) firstSpeechAtMs = now
                            lastSpeechAtMs = now
                        }
                        if (currentText != lastEmittedText) {
                            lastEmittedText = currentText
                            postMain { callbacks.onPartialText(currentText) }
                        }
                        if (eouDetected && currentText.isNotBlank()) {
                            val now = SystemClock.uptimeMillis()
                            val spokeEnough = firstSpeechAtMs > 0L && (now - firstSpeechAtMs) >= MIN_SPEECH_BEFORE_EOU_MS
                            if (spokeEnough) {
                                triggerAutoStop("発話終了を検出して確定しました")
                                stopAudioRecordSafely()
                                break
                            }
                        }
                    }
                }

                if (hitEof) break
            }

            if (cancelled.get()) {
                cleanupOnWorker()
                return
            }

            // 最終確定 (tinyasr_session_finish)
            val h = sessionHandle
            if (h != 0L && !cancelled.get()) {
                val finalJson = TinyAsrNative.nativeSessionFinish(h)
                if (!finalJson.isNullOrBlank()) {
                    applyEventsJson(finalJson, checkEou = false)
                }
            }
            val rawFinalText = buildCurrentText().trim()
            val finalText = if (isPhantomHallucination(rawFinalText, settings.noiseFilterLevel)) {
                Log.d(
                    TAG,
                    "Suppressed phantom ASR hallucination '$rawFinalText' " +
                        "(voicedMs=$totalVoicedMs, peakRms=$peakVoicedRms)"
                )
                ""
            } else {
                rawFinalText
            }
            cleanupOnWorker()
            if (!cancelled.get()) {
                postMain { callbacks.onFinalText(finalText) }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Inference consumer error", t)
            cleanupOnWorker()
            if (!cancelled.get()) {
                postMain { callbacks.onError("音声認識処理でエラーが発生しました: ${t.message}") }
            }
        }
    }

    private fun mergeChunks(chunks: List<FloatArray>): FloatArray {
        if (chunks.size == 1) return chunks[0]
        var total = 0
        for (c in chunks) total += c.size
        val out = FloatArray(total)
        var offset = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, offset, c.size)
            offset += c.size
        }
        return out
    }

    private fun cleanupOnWorker() {
        val h = sessionHandle
        sessionHandle = 0L
        if (h != 0L) {
            runCatching { TinyAsrNative.nativeSessionFree(h) }
        }
        stopFgsIfNeeded()
        if (sessionEnded.compareAndSet(false, true)) {
            TinyAsrEngine.markSessionEnded(appContext)
        }
    }

    private fun stopFgsIfNeeded() {
        if (fgsStarted.compareAndSet(true, false)) {
            TinyAsrForegroundService.stop(appContext)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(bufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun stopAudioRecordSafely() {
        val ns = noiseSuppressor
        noiseSuppressor = null
        runCatching { ns?.release() }

        val rec = audioRecord ?: return
        audioRecord = null
        runCatching {
            if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
            }
        }
        runCatching { rec.release() }
    }

    private fun requestAudioFocus() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    private fun abandonAudioFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    private fun applyEventsJson(json: String, checkEou: Boolean): Boolean {
        var eouDetected = false
        runCatching {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                when (obj.optString("type")) {
                    "commit" -> {
                        val words = obj.optJSONArray("words")
                        if (words != null) {
                            for (w in 0 until words.length()) {
                                val text = words.optJSONObject(w)?.optString("text").orEmpty()
                                if (text.isNotEmpty()) {
                                    committedWords.add(text)
                                }
                            }
                        }
                        partialOpen = ""
                        partialTail = ""
                    }
                    "replace" -> {
                        val words = obj.optJSONArray("words")
                        if (words != null) {
                            committedWords.clear()
                            for (w in 0 until words.length()) {
                                val text = words.optJSONObject(w)?.optString("text").orEmpty()
                                if (text.isNotEmpty()) {
                                    committedWords.add(text)
                                }
                            }
                        }
                        partialOpen = ""
                        partialTail = ""
                    }
                    "partial" -> {
                        partialOpen = joinWordArray(obj.optJSONArray("open"))
                        partialTail = joinWordArray(obj.optJSONArray("tail"))
                    }
                    "eou" -> {
                        if (checkEou && obj.optDouble("p", 0.0) >= EOU_PROB_THRESHOLD) {
                            eouDetected = true
                        }
                    }
                }
            }
        }
        return eouDetected
    }

    private fun joinWordArray(words: JSONArray?): String {
        if (words == null || words.length() == 0) return ""
        val sb = StringBuilder()
        for (i in 0 until words.length()) {
            val text = words.optJSONObject(i)?.optString("text").orEmpty()
            if (text.isNotEmpty()) {
                appendTokenSmart(sb, text)
            }
        }
        return sb.toString()
    }

    private fun buildCurrentText(): String {
        val sb = StringBuilder()
        for (w in committedWords) {
            appendTokenSmart(sb, w)
        }
        if (partialOpen.isNotEmpty()) {
            appendTokenSmart(sb, partialOpen)
        }
        if (partialTail.isNotEmpty()) {
            appendTokenSmart(sb, partialTail)
        }
        return cleanJapaneseAsrPunctuation(sb.toString())
    }

    /**
     * TinyASR の日本語出力に混入する不要な半角ピリオド（「。 .」「。 .」や日本語直後の孤立ドット）を除去する。
     * 小数点 (3.14)・ドメイン (example.com)・三点リーダー (...) は保護する。
     */
    private fun cleanJapaneseAsrPunctuation(raw: String): String {
        if (raw.isEmpty()) return ""
        var s = raw.trim()
        s = DUP_JA_PERIOD_DOT_REGEX.replace(s, "$1")
        s = STRAY_JA_DOT_REGEX.replace(s, "")
        s = MULTI_JA_PERIOD_REGEX.replace(s, "。")
        s = MULTI_JA_COMMA_REGEX.replace(s, "、")
        s = LEADING_STRAY_PUNCT_REGEX.replace(s, "")
        return s.trim()
    }

    /**
     * 日本語など CJK 文字同士や句読点直前では不要な半角スペースを入れず、
     * 英数字トークン間のみスペースを補完する。
     */
    private fun appendTokenSmart(sb: StringBuilder, rawToken: String) {
        if (rawToken.isEmpty()) return
        val token = if (rawToken == "\n" || rawToken == "\n\n") rawToken else rawToken.trimStart(' ')
        if (token.isEmpty()) return
        if (sb.isEmpty()) {
            sb.append(token)
            return
        }
        val prev = sb[sb.length - 1]
        val next = token[0]
        val needSpace = isLatinOrDigit(prev) && isLatinOrDigit(next)
        if (needSpace) {
            sb.append(' ')
        }
        sb.append(token)
    }

    private fun isLatinOrDigit(c: Char): Boolean {
        return (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9')
    }

    private fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
