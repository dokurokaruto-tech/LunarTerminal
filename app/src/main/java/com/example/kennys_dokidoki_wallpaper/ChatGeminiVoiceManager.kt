package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini API voice input manager for AI character chat.
 * Supports:
 * - Mode 1 (LIVE_THEN_STYLE): Real-time WebSocket streaming transcription via gemini-transcribe-live-1
 *   followed by Few-shot style rewriting via Gemini Flash.
 * - Mode 2 (NATIVE_AUDIO_STYLE): Direct multimodal WAV audio-to-style conversion via Gemini Flash,
 *   preserving vocal tone, whispers, and excitement.
 * - Mode 3 (LIVE_RAW): Real-time transcription without LLM rewriting.
 * Includes a local keyword -> heart fallback when API safety filters block a line.
 */
object ChatGeminiVoiceManager {

    private const val TAG = "ChatGeminiVoice"
    private const val PREFS_NAME = "settings"
    private const val KEY_API_KEY = "chat_gemini_voice_api_key"
    private const val KEY_MODE = "chat_gemini_voice_mode"
    private const val KEY_STYLE_MODEL = "chat_gemini_voice_style_model"
    private const val KEY_LIVE_MODEL = "chat_gemini_voice_live_model"
    private const val KEY_AUTO_SEND = "chat_gemini_voice_auto_send"
    private const val KEY_HEART_FALLBACK = "chat_gemini_voice_heart_fallback"
    private const val KEY_HEART_KEYWORDS = "chat_gemini_voice_heart_keywords"
    private const val KEY_CUSTOM_VOCAB = "chat_gemini_voice_custom_vocab"
    private const val KEY_PRESETS_JSON = "chat_gemini_voice_presets_json"
    private const val KEY_ACTIVE_PRESET_ID = "chat_gemini_voice_active_preset_id"
    private const val KEY_SILENCE_AUTO_STOP = "chat_gemini_voice_silence_auto_stop"
    private const val KEY_SILENCE_TIMEOUT_SEC = "chat_gemini_voice_silence_timeout_sec"
    private const val KEY_MAX_RECORD_SEC = "chat_gemini_voice_max_record_sec"

    const val DEFAULT_SILENCE_TIMEOUT_SEC = 8
    const val DEFAULT_MAX_RECORD_SEC = 60
    private const val SPEECH_RMS_THRESHOLD = 350.0

    const val DEFAULT_STYLE_MODEL = "gemini-3.5-flash-lite"
    const val ALT_STYLE_MODEL = "gemini-3.8-flash"
    const val DEFAULT_LIVE_MODEL = "gemini-transcribe-live-1"
    const val DEFAULT_HEART_KEYWORDS = "可愛い,かわいい,好き,すき,えっち,えろ,エロ,触って,キス,抱きしめ,やばい,我慢できない,もっと,だめ,好きかも"

    enum class VoiceMode(val id: String, val label: String, val desc: String) {
        LIVE_THEN_STYLE(
            "live_then_style",
            "案1: リアルタイム＋例文整形",
            "話しながら Gemini Live API でリアルタイム文字起こしし、話し終えた瞬間に登録した例文フィルターで整形します"
        ),
        NATIVE_AUDIO_STYLE(
            "native_audio_style",
            "案2: 声色込み一括変換",
            "録音した音声を直接 Gemini へ渡し、声のトーン・囁き・テンション込みで ♡ や記法を付けて変換します"
        ),
        LIVE_RAW(
            "live_raw",
            "リアルタイム素文字起こし",
            "Gemini Live API のリアルタイム文字起こしをそのまま入力欄に入れます（例文整形なし）"
        );

        companion object {
            fun fromId(id: String?): VoiceMode =
                entries.firstOrNull { it.id == id } ?: LIVE_THEN_STYLE
        }
    }

    data class StylePreset(
        val id: String = UUID.randomUUID().toString(),
        val name: String,
        val systemInstruction: String,
        val examplesText: String,
        val enableRichMarkup: Boolean = true
    )

    data class VoiceConfig(
        val apiKey: String,
        val mode: VoiceMode,
        val styleModel: String,
        val liveModel: String,
        val autoSend: Boolean,
        val localHeartFallbackEnabled: Boolean,
        val localHeartKeywords: String,
        val customVocabulary: String,
        val activePresetId: String,
        val silenceAutoStopEnabled: Boolean = true,
        val silenceTimeoutSec: Int = DEFAULT_SILENCE_TIMEOUT_SEC,
        val maxRecordSec: Int = DEFAULT_MAX_RECORD_SEC
    )

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private fun defaultPresets(): List<StylePreset> = listOf(
        StylePreset(
            id = "preset_kenny_sweet_heart",
            name = "ケニー標準（甘め・♡自動）",
            systemInstruction = "ユーザー（ケニー）の話し言葉や支離滅裂な言い淀み・照れ隠し・ちょっと甘め／スケベ寄りのニュアンスを壊さず、自然なキャラチャットの発言に整形してください。照れ・甘いフレーズ・ちょっとスケベな語彙の後ろには自然に「♡」または「♥」を付け、言い淀みは「……」や「っ」で味を残してください。元の意図を変えず、整形後のセリフ本文のみを返してください。",
            examplesText = """入力: えーっと、な、なんかその…すっごい可愛いじゃん、べ、別に変な意味じゃなくて…
出力: えーっと、な、なんかその……すっごい可愛いじゃん♡ べ、別に変な意味じゃなくて……

入力: あ、いや、その、ちょっとだけ触ってもいいかなって、だめ？
出力: あ、いや、その……ちょっとだけ触ってもいいかなって♡ ~だめ……？~

入力: やばいめっちゃ好き、もう我慢できないかも
出力: やばい、**めっちゃ好き**♥ もう我慢できないかも♡""",
            enableRichMarkup = true
        ),
        StylePreset(
            id = "preset_rp_tone_action",
            name = "声色＆ト書き補完（RP重視）",
            systemInstruction = "発話内容や声のトーン（小声・興奮・照れ・焦りなど）を読み取り、キャラチャットらしい自然なセリフと短い動作描写（ト書き）に整えてください。囁きには ~...~、強い感情には **...**、甘い語尾には ♡ を使って構いません。整形後の本文のみを出力してください。",
            examplesText = """入力: ねえ、ちょっとこっち来てよ、誰にも聞こえないように言いたいことがあるんだ
出力: （そっと距離を詰めながら）ねえ、ちょっとこっち来てよ…… ~誰にも聞こえないように言いたいことがあるんだ♡~

入力: うわっ、近いってば！心臓止まるかと思ったじゃん
出力: うわっ、**近いってば！**（顔を赤くして一歩下がる）心臓止まるかと思ったじゃん……""",
            enableRichMarkup = true
        ),
        StylePreset(
            id = "preset_clean_plain",
            name = "句読点のみ（無加工）",
            systemInstruction = "話した内容をそのまま正確に書き起こし、読みやすい句読点だけを補ってください。ハートマークや過度な装飾は付けず、変換後のテキストのみを返してください。",
            examplesText = "",
            enableRichMarkup = false
        )
    )

    fun loadConfig(context: Context): VoiceConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val presets = loadPresets(context)
        val activeId = prefs.getString(KEY_ACTIVE_PRESET_ID, null)
            ?.takeIf { id -> presets.any { it.id == id } }
            ?: presets.first().id
        return VoiceConfig(
            apiKey = prefs.getString(KEY_API_KEY, "").orEmpty().trim(),
            mode = VoiceMode.fromId(prefs.getString(KEY_MODE, VoiceMode.NATIVE_AUDIO_STYLE.id)),
            styleModel = prefs.getString(KEY_STYLE_MODEL, DEFAULT_STYLE_MODEL)
                .orEmpty().trim().ifBlank { DEFAULT_STYLE_MODEL },
            liveModel = prefs.getString(KEY_LIVE_MODEL, DEFAULT_LIVE_MODEL)
                .orEmpty().trim().ifBlank { DEFAULT_LIVE_MODEL },
            autoSend = prefs.getBoolean(KEY_AUTO_SEND, false),
            localHeartFallbackEnabled = prefs.getBoolean(KEY_HEART_FALLBACK, true),
            localHeartKeywords = prefs.getString(KEY_HEART_KEYWORDS, DEFAULT_HEART_KEYWORDS)
                .orEmpty(),
            customVocabulary = prefs.getString(KEY_CUSTOM_VOCAB, "ケニー").orEmpty(),
            activePresetId = activeId,
            silenceAutoStopEnabled = prefs.getBoolean(KEY_SILENCE_AUTO_STOP, true),
            silenceTimeoutSec = prefs.getInt(KEY_SILENCE_TIMEOUT_SEC, DEFAULT_SILENCE_TIMEOUT_SEC).coerceIn(3, 30),
            maxRecordSec = prefs.getInt(KEY_MAX_RECORD_SEC, DEFAULT_MAX_RECORD_SEC).coerceIn(15, 180)
        )
    }

    fun saveConfig(context: Context, config: VoiceConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_MODE, config.mode.id)
            .putString(KEY_STYLE_MODEL, config.styleModel.trim().ifBlank { DEFAULT_STYLE_MODEL })
            .putString(KEY_LIVE_MODEL, config.liveModel.trim().ifBlank { DEFAULT_LIVE_MODEL })
            .putBoolean(KEY_AUTO_SEND, config.autoSend)
            .putBoolean(KEY_HEART_FALLBACK, config.localHeartFallbackEnabled)
            .putString(KEY_HEART_KEYWORDS, config.localHeartKeywords)
            .putString(KEY_CUSTOM_VOCAB, config.customVocabulary)
            .putString(KEY_ACTIVE_PRESET_ID, config.activePresetId)
            .putBoolean(KEY_SILENCE_AUTO_STOP, config.silenceAutoStopEnabled)
            .putInt(KEY_SILENCE_TIMEOUT_SEC, config.silenceTimeoutSec.coerceIn(3, 30))
            .putInt(KEY_MAX_RECORD_SEC, config.maxRecordSec.coerceIn(15, 180))
            .apply()
    }

    fun loadPresets(context: Context): List<StylePreset> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PRESETS_JSON, null)
        val parsed = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            StylePreset(
                                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                                name = o.optString("name").trim().ifBlank { "プリセット ${i + 1}" },
                                systemInstruction = o.optString("systemInstruction", ""),
                                examplesText = o.optString("examplesText", ""),
                                enableRichMarkup = o.optBoolean("enableRichMarkup", true)
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
        if (parsed.isEmpty()) {
            val defaults = defaultPresets()
            savePresets(context, defaults, defaults.first().id)
            return defaults
        }
        return parsed
    }

    fun savePresets(context: Context, presets: List<StylePreset>, activeId: String) {
        val list = if (presets.isEmpty()) defaultPresets() else presets
        val selected = list.firstOrNull { it.id == activeId } ?: list.first()
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("systemInstruction", p.systemInstruction)
                    put("examplesText", p.examplesText)
                    put("enableRichMarkup", p.enableRichMarkup)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESETS_JSON, arr.toString())
            .putString(KEY_ACTIVE_PRESET_ID, selected.id)
            .apply()
    }

    fun activePreset(context: Context): StylePreset {
        val presets = loadPresets(context)
        val id = loadConfig(context).activePresetId
        return presets.firstOrNull { it.id == id } ?: presets.first()
    }

    fun updatePreset(context: Context, updated: StylePreset) {
        val presets = loadPresets(context)
        val next = presets.map { if (it.id == updated.id) updated else it }
        savePresets(context, next, loadConfig(context).activePresetId)
    }

    fun addPreset(context: Context, name: String): StylePreset {
        val presets = loadPresets(context).toMutableList()
        val created = StylePreset(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "プリセット ${presets.size + 1}" },
            systemInstruction = "話し言葉を自然なキャラチャットの発言に整えてください。整形後のテキストのみを返してください。",
            examplesText = "",
            enableRichMarkup = true
        )
        presets.add(created)
        savePresets(context, presets, created.id)
        return created
    }

    fun deletePreset(context: Context, presetId: String): Boolean {
        val presets = loadPresets(context)
        if (presets.size <= 1) return false
        val remaining = presets.filterNot { it.id == presetId }
        val activeId = loadConfig(context).activePresetId
        val nextActive = if (activeId == presetId) remaining.first().id else activeId
        savePresets(context, remaining, nextActive)
        return true
    }

    fun applyLocalHeartFallback(text: String, config: VoiceConfig): String {
        if (!config.localHeartFallbackEnabled || text.isBlank()) return text
        val keywords = config.localHeartKeywords
            .split(",", "、", "\n", " ")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
        if (keywords.isEmpty()) return text
        var result = text
        for (kw in keywords) {
            val escaped = Regex.escape(kw)
            val regex = Regex("$escaped(?![♡♥])")
            result = regex.replace(result) { "${it.value}♡" }
        }
        return result
    }

    interface SessionCallbacks {
        fun onStatusChanged(status: String)
        fun onInterimText(text: String)
        fun onFinalResult(text: String, usedFallback: Boolean)
        fun onError(message: String)
        fun onAutoStopTriggered(reason: String) {}
        fun onAutoCancelled(reason: String) {}
    }

    private fun computePcm16Rms(bytes: ByteArray, length: Int): Double {
        val samples = length / 2
        if (samples <= 0) return 0.0
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val s = (hi shl 8) or lo
            sumSq += s.toDouble() * s.toDouble()
            i += 2
        }
        return kotlin.math.sqrt(sumSq / samples)
    }

    class VoiceSession(
        private val config: VoiceConfig,
        private val preset: StylePreset,
        private val extraVocab: List<String>,
        private val callbacks: SessionCallbacks
    ) {
        private val mainHandler = Handler(Looper.getMainLooper())
        private val isRecording = AtomicBoolean(false)
        private val isCancelled = AtomicBoolean(false)
        private val pcmBuffer = ByteArrayOutputStream()
        private val pcmLock = Any()

        private var audioRecord: AudioRecord? = null
        private var recordThread: Thread? = null

        // Mode 1 (Gemini Live API WebSocket) state
        private var webSocket: WebSocket? = null
        private val setupReady = AtomicBoolean(false)
        private val pendingChunks = ArrayDeque<ByteArray>()
        private val pendingLock = Any()
        private val finalizedSegments = StringBuilder()
        @Volatile private var latestInterim: String = ""
        @Volatile private var wsError: String? = null
        private var turnEndLatch: CountDownLatch? = null

        @SuppressLint("MissingPermission")
        fun start() {
            if (!isRecording.compareAndSet(false, true)) return
            isCancelled.set(false)
            synchronized(pcmLock) { pcmBuffer.reset() }
            synchronized(pendingLock) { pendingChunks.clear() }
            synchronized(finalizedSegments) { finalizedSegments.clear() }
            latestInterim = ""
            wsError = null
            setupReady.set(false)

            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(6400)

            val recorder = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            } catch (e: Exception) {
                isRecording.set(false)
                postError("マイクの初期化に失敗しました: ${e.message}")
                return
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                isRecording.set(false)
                postError("マイクを使用できません（権限または他アプリ使用中を確認してください）")
                return
            }
            audioRecord = recorder

            val useLiveWs = config.mode == VoiceMode.LIVE_THEN_STYLE || config.mode == VoiceMode.LIVE_RAW
            if (useLiveWs) {
                postStatus("Live 接続中…")
                openLiveWebSocket()
            } else {
                postStatus("録音中（声色込み変換）…")
            }

            recorder.startRecording()
            recordThread = Thread({
                val chunkBytes = ByteArray(3200) // 100ms @ 16kHz 16-bit mono
                val startedAt = System.currentTimeMillis()
                var lastSpeechAt = startedAt
                var hasHeardSpeech = false
                var lastSecUpdate = -1
                val silenceLimitMs = config.silenceTimeoutSec.coerceIn(3, 30) * 1000L
                val initialSilenceLimitMs = (config.silenceTimeoutSec.coerceIn(3, 30) + 4).coerceAtLeast(10) * 1000L
                val maxRecordMs = config.maxRecordSec.coerceIn(15, 180) * 1000L
                var autoStopReason: String? = null
                var autoCancelReason: String? = null
                try {
                    while (isRecording.get()) {
                        val read = recorder.read(chunkBytes, 0, chunkBytes.size)
                        val now = System.currentTimeMillis()
                        if (read > 0) {
                            val rms = computePcm16Rms(chunkBytes, read)
                            if (rms >= SPEECH_RMS_THRESHOLD) {
                                hasHeardSpeech = true
                                lastSpeechAt = now
                            } else if (useLiveWs && finalizedSegments.isNotEmpty()) {
                                hasHeardSpeech = true
                            }
                            val copy = chunkBytes.copyOf(read)
                            synchronized(pcmLock) {
                                // Cap buffer at ~180 seconds (~5.76MB) to keep memory safe
                                if (pcmBuffer.size() < 5_800_000) {
                                    pcmBuffer.write(copy)
                                }
                            }
                            if (useLiveWs) {
                                sendOrQueueLiveChunk(copy)
                            } else {
                                val sec = ((now - startedAt) / 1000L).toInt()
                                if (sec != lastSecUpdate) {
                                    lastSecUpdate = sec
                                    postStatus("録音中 ${sec}秒 / 最大${config.maxRecordSec}秒…")
                                }
                            }
                        }

                        // Safety timers: silence auto-stop & hard max duration cap
                        val elapsedMs = now - startedAt
                        if (elapsedMs >= maxRecordMs) {
                            if (hasHeardSpeech) {
                                autoStopReason = "最大録音時間（${config.maxRecordSec}秒）に達したため自動変換します"
                            } else {
                                autoCancelReason = "音声が検出されなかったため録音を自動終了しました"
                            }
                            break
                        }
                        if (config.silenceAutoStopEnabled) {
                            if (hasHeardSpeech && (now - lastSpeechAt) >= silenceLimitMs) {
                                autoStopReason = "無音が${config.silenceTimeoutSec}秒続いたため自動変換します"
                                break
                            } else if (!hasHeardSpeech && elapsedMs >= initialSilenceLimitMs) {
                                autoCancelReason = "無音が続いたため録音を自動キャンセルしました"
                                break
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Record loop ended: ${e.message}")
                } finally {
                    try {
                        recorder.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        recorder.release()
                    } catch (_: Exception) {
                    }
                }
                if (!isCancelled.get()) {
                    val stopReason = autoStopReason
                    val cancelReason = autoCancelReason
                    if (stopReason != null) {
                        mainHandler.post { callbacks.onAutoStopTriggered(stopReason) }
                    } else if (cancelReason != null) {
                        isCancelled.set(true)
                        isRecording.set(false)
                        closeWebSocket()
                        mainHandler.post { callbacks.onAutoCancelled(cancelReason) }
                    }
                }
            }, "GeminiVoiceRecord").apply { start() }
        }

        fun stopAndProcess() {
            if (!isRecording.compareAndSet(true, false)) return
            Thread({
                try {
                    recordThread?.join(1500)
                } catch (_: Exception) {
                }
                if (isCancelled.get()) {
                    closeWebSocket()
                    return@Thread
                }

                val pcmData = synchronized(pcmLock) { pcmBuffer.toByteArray() }
                if (pcmData.size < 1600) {
                    closeWebSocket()
                    postError("音声が短すぎるためキャンセルしました。")
                    return@Thread
                }

                when (config.mode) {
                    VoiceMode.LIVE_RAW -> finalizeLiveMode(pcmData, applyStyle = false)
                    VoiceMode.LIVE_THEN_STYLE -> finalizeLiveMode(pcmData, applyStyle = true)
                    VoiceMode.NATIVE_AUDIO_STYLE -> finalizeNativeAudioMode(pcmData)
                }
            }, "GeminiVoiceProcess").start()
        }

        fun cancel() {
            isCancelled.set(true)
            isRecording.set(false)
            closeWebSocket()
            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
        }

        private fun openLiveWebSocket() {
            val encodedKey = URLEncoder.encode(config.apiKey, "UTF-8")
            val url =
                "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$encodedKey"
            val req = Request.Builder().url(url).build()
            webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    val vocabList = buildVocabularyList(config, extraVocab)
                    val transcriptionCfg = JSONObject().apply {
                        put("languageCodes", JSONArray().put("ja-JP"))
                        if (vocabList.isNotEmpty()) {
                            val arr = JSONArray()
                            vocabList.take(1000).forEach { arr.put(it) }
                            put("customVocabulary", arr)
                        }
                    }
                    val setupMsg = JSONObject().apply {
                        put("setup", JSONObject().apply {
                            put("model", "models/${config.liveModel}")
                            put("generationConfig", JSONObject().apply {
                                put("responseModalities", JSONArray().put("TEXT"))
                            })
                            put("realtimeInputConfig", JSONObject().apply {
                                put("automaticActivityDetection", JSONObject().apply {
                                    put("disabled", true)
                                })
                            })
                            put("inputAudioTranscription", transcriptionCfg)
                        })
                    }
                    ws.send(setupMsg.toString())
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    handleLiveMessage(ws, text)
                }

                override fun onMessage(ws: WebSocket, bytes: okio.ByteString) {
                    handleLiveMessage(ws, bytes.utf8())
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    wsError = t.message ?: "WebSocket connection failed"
                    Log.w(TAG, "Live WS failure: $wsError (code=${response?.code})")
                    turnEndLatch?.countDown()
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    turnEndLatch?.countDown()
                }
            })
        }

        private fun handleLiveMessage(ws: WebSocket, raw: String) {
            try {
                val json = JSONObject(raw)
                if (json.has("setupComplete")) {
                    setupReady.set(true)
                    postStatus("リアルタイム認識中…（もう一度タップで確定）")
                    ws.send(JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("activityStart", JSONObject())
                        })
                    }.toString())
                    // Flush early buffered chunks
                    val toSend = mutableListOf<ByteArray>()
                    synchronized(pendingLock) {
                        while (pendingChunks.isNotEmpty()) {
                            toSend.add(pendingChunks.removeFirst())
                        }
                    }
                    for (chunk in toSend) {
                        sendLiveAudioChunk(ws, chunk)
                    }
                    return
                }

                val sc = json.optJSONObject("serverContent") ?: return
                val interimObj = sc.optJSONObject("interimInputTranscription")
                if (interimObj != null) {
                    val interim = interimObj.optString("text", "")
                    if (interim.isNotBlank()) {
                        latestInterim = interim
                        val combined = buildString {
                            synchronized(finalizedSegments) {
                                if (finalizedSegments.isNotEmpty()) append(finalizedSegments)
                            }
                            append(interim)
                        }
                        postInterim(combined)
                    }
                }
                val finalObj = sc.optJSONObject("inputTranscription")
                if (finalObj != null) {
                    val seg = finalObj.optString("text", "")
                    if (seg.isNotBlank()) {
                        synchronized(finalizedSegments) {
                            finalizedSegments.append(seg)
                        }
                        latestInterim = ""
                        val combined = synchronized(finalizedSegments) { finalizedSegments.toString() }
                        postInterim(combined)
                    }
                }
                if (sc.optBoolean("turnComplete", false) || sc.optBoolean("generationComplete", false)) {
                    turnEndLatch?.countDown()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Live WS parse error: ${e.message}")
            }
        }

        private fun sendOrQueueLiveChunk(pcm: ByteArray) {
            val ws = webSocket ?: return
            if (setupReady.get()) {
                sendLiveAudioChunk(ws, pcm)
            } else {
                synchronized(pendingLock) {
                    if (pendingChunks.size < 40) {
                        pendingChunks.addLast(pcm)
                    }
                }
            }
        }

        private fun sendLiveAudioChunk(ws: WebSocket, pcm: ByteArray) {
            val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
            val msg = JSONObject().apply {
                put("realtimeInput", JSONObject().apply {
                    put("audio", JSONObject().apply {
                        put("data", b64)
                        put("mimeType", "audio/pcm;rate=16000")
                    })
                })
            }
            ws.send(msg.toString())
        }

        private fun finalizeLiveMode(pcmData: ByteArray, applyStyle: Boolean) {
            postStatus("文字起こしを確定中…")
            val latch = CountDownLatch(1)
            turnEndLatch = latch
            val ws = webSocket
            if (ws != null && setupReady.get()) {
                try {
                    ws.send(JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("activityEnd", JSONObject())
                        })
                    }.toString())
                    latch.await(2800, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                }
            }
            closeWebSocket()

            var rawTranscript = synchronized(finalizedSegments) { finalizedSegments.toString().trim() }
            if (rawTranscript.isBlank() && latestInterim.isNotBlank()) {
                rawTranscript = latestInterim.trim()
            }

            // Fallback to WAV transcription via REST if Live WS returned nothing
            if (rawTranscript.isBlank()) {
                postStatus("REST 経由で文字起こし中…")
                val wavBytes = pcm16kMonoToWav(pcmData)
                val fallbackRaw = transcribeWavPlainRest(wavBytes, config, extraVocab)
                if (fallbackRaw.isNullOrBlank()) {
                    postError(
                        wsError?.let { "音声認識に失敗しました ($it)" }
                            ?: "音声を認識できませんでした。APIキーとネットワークを確認してください。"
                    )
                    return
                }
                rawTranscript = fallbackRaw.trim()
            }

            if (!applyStyle) {
                val finalOut = applyLocalHeartFallback(rawTranscript, config)
                postFinal(finalOut, usedFallback = false)
                return
            }

            postStatus("例文フィルターで整形中…")
            val styled = rewriteTextWithStyleRest(rawTranscript, config, preset)
            if (!styled.isNullOrBlank()) {
                postFinal(styled.trim(), usedFallback = false)
            } else {
                // Safety block or API error fallback -> local heart keyword dictionary
                val fallback = applyLocalHeartFallback(rawTranscript, config)
                postFinal(fallback, usedFallback = true)
            }
        }

        private fun finalizeNativeAudioMode(pcmData: ByteArray) {
            postStatus("声色込みでスタイル変換中…")
            val wavBytes = pcm16kMonoToWav(pcmData)
            val styled = convertAudioDirectStyleRest(wavBytes, config, preset, extraVocab)
            if (!styled.isNullOrBlank()) {
                postFinal(styled.trim(), usedFallback = false)
                return
            }

            // Fallback: plain transcription + local heart dictionary
            postStatus("フォールバック文字起こし中…")
            val plain = transcribeWavPlainRest(wavBytes, config, extraVocab)
            if (!plain.isNullOrBlank()) {
                val fallback = applyLocalHeartFallback(plain.trim(), config)
                postFinal(fallback, usedFallback = true)
            } else {
                postError("音声変換に失敗しました。Gemini APIキー・モデル名・接続を確認してください。")
            }
        }

        private fun closeWebSocket() {
            try {
                webSocket?.close(1000, "done")
            } catch (_: Exception) {
            }
            webSocket = null
        }

        private fun postStatus(s: String) {
            if (!isCancelled.get()) mainHandler.post { callbacks.onStatusChanged(s) }
        }

        private fun postInterim(t: String) {
            if (!isCancelled.get()) mainHandler.post { callbacks.onInterimText(t) }
        }

        private fun postFinal(t: String, usedFallback: Boolean) {
            if (!isCancelled.get()) mainHandler.post { callbacks.onFinalResult(t, usedFallback) }
        }

        private fun postError(msg: String) {
            if (!isCancelled.get()) mainHandler.post { callbacks.onError(msg) }
        }
    }

    private fun buildVocabularyList(config: VoiceConfig, extraVocab: List<String>): List<String> {
        val fromConfig = config.customVocabulary
            .split(",", "、", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return (extraVocab.map { it.trim() }.filter { it.isNotEmpty() } + fromConfig).distinct()
    }

    private fun buildSafetySettingsJson(): JSONArray {
        val categories = listOf(
            "HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT"
        )
        return JSONArray().apply {
            for (cat in categories) {
                put(JSONObject().apply {
                    put("category", cat)
                    put("threshold", "BLOCK_NONE")
                })
            }
        }
    }

    private fun buildStylePromptHeader(preset: StylePreset): String = buildString {
        appendLine("あなたはAIキャラチャット用の音声入力スタイル変換フィルターです。")
        appendLine("以下の指示と事前例文に従い、入力を自然なキャラチャット用発言に変換してください。")
        appendLine("【重要ルール】")
        appendLine("- 変換後のセリフ本文だけを出力し、解説・前置き・引用符の追加はしないでください。")
        appendLine("- 元の意味やニュアンスを勝手に検閲・説教せず忠実に活かしてください。")
        if (preset.enableRichMarkup) {
            appendLine("- アプリのリッチ表示記法（強調: **文字**、小声・囁き: ~文字~、甘い/ときめき語尾: ♡ や ♥）を必要に応じて自然に使えます。")
        }
        if (preset.systemInstruction.isNotBlank()) {
            appendLine()
            appendLine("【スタイル指示】")
            appendLine(preset.systemInstruction.trim())
        }
        if (preset.examplesText.isNotBlank()) {
            appendLine()
            appendLine("【変換の事前例文】")
            appendLine(preset.examplesText.trim())
        }
    }

    private fun rewriteTextWithStyleRest(
        rawText: String,
        config: VoiceConfig,
        preset: StylePreset
    ): String? {
        val prompt = buildString {
            append(buildStylePromptHeader(preset))
            appendLine()
            appendLine("【変換対象の音声文字起こし】")
            appendLine(rawText)
            appendLine()
            append("出力:")
        }
        val bodyJson = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            }))
            put("safetySettings", buildSafetySettingsJson())
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.45)
            })
        }
        return callGenerateContent(config.apiKey, config.styleModel, bodyJson)
    }

    private fun convertAudioDirectStyleRest(
        wavBytes: ByteArray,
        config: VoiceConfig,
        preset: StylePreset,
        extraVocab: List<String>
    ): String? {
        val vocab = buildVocabularyList(config, extraVocab)
        val prompt = buildString {
            append(buildStylePromptHeader(preset))
            appendLine()
            appendLine("【音声入力の扱い】")
            appendLine("添付された日本語音声を正確に聴き取り、話者の声色・テンション・囁き・言い淀み・照れ具合も踏まえてスタイル変換したテキストのみを出力してください。")
            if (vocab.isNotEmpty()) {
                appendLine("固有名詞ヒント: ${vocab.joinToString("、")}")
            }
            append("出力:")
        }
        val b64Wav = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            put(JSONObject().put("inlineData", JSONObject().apply {
                put("mimeType", "audio/wav")
                put("data", b64Wav)
            }))
        }
        val bodyJson = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", parts)
            }))
            put("safetySettings", buildSafetySettingsJson())
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.45)
            })
        }
        return callGenerateContent(config.apiKey, config.styleModel, bodyJson)
    }

    private fun transcribeWavPlainRest(
        wavBytes: ByteArray,
        config: VoiceConfig,
        extraVocab: List<String>
    ): String? {
        val vocab = buildVocabularyList(config, extraVocab)
        val prompt = buildString {
            append("添付された日本語音声をそのまま正確に文字起こしし、文字起こし本文のみを返してください。")
            if (vocab.isNotEmpty()) {
                append(" 固有名詞ヒント: ${vocab.joinToString("、")}")
            }
        }
        val b64Wav = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            put(JSONObject().put("inlineData", JSONObject().apply {
                put("mimeType", "audio/wav")
                put("data", b64Wav)
            }))
        }
        val bodyJson = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", parts)
            }))
            put("safetySettings", buildSafetySettingsJson())
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.1)
            })
        }
        return callGenerateContent(config.apiKey, config.styleModel, bodyJson)
    }

    private fun callGenerateContent(apiKey: String, model: String, payload: JSONObject): String? {
        val cleanModel = model.removePrefix("models/").trim().ifBlank { DEFAULT_STYLE_MODEL }
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$encodedKey"
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder().url(url).post(body).build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Gemini REST error ${resp.code}: ${raw.take(400)}")
                    return null
                }
                val json = JSONObject(raw)
                val candidates = json.optJSONArray("candidates") ?: return null
                if (candidates.length() == 0) return null
                val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return null
                val parts = content.optJSONArray("parts") ?: return null
                val sb = StringBuilder()
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val t = part.optString("text", "")
                    if (t.isNotEmpty()) sb.append(t)
                }
                sb.toString().trim().removePrefix("出力:").trim().takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gemini REST exception: ${e.message}")
            null
        }
    }

    private fun pcm16kMonoToWav(pcm: ByteArray): ByteArray {
        val sampleRate = 16000
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val dataSize = pcm.size
        val chunkSize = 36 + dataSize
        val out = ByteArrayOutputStream(44 + dataSize)
        fun writeIntLE(v: Int) {
            out.write(v and 0xff)
            out.write((v shr 8) and 0xff)
            out.write((v shr 16) and 0xff)
            out.write((v shr 24) and 0xff)
        }
        fun writeShortLE(v: Int) {
            out.write(v and 0xff)
            out.write((v shr 8) and 0xff)
        }
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        writeIntLE(chunkSize)
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        writeIntLE(16)
        writeShortLE(1) // PCM
        writeShortLE(channels)
        writeIntLE(sampleRate)
        writeIntLE(byteRate)
        writeShortLE(channels * bitsPerSample / 8)
        writeShortLE(bitsPerSample)
        out.write("data".toByteArray(Charsets.US_ASCII))
        writeIntLE(dataSize)
        out.write(pcm)
        return out.toByteArray()
    }
}
