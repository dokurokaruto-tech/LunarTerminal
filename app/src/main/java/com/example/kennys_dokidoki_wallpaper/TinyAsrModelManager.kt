package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.util.Log
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * TelegramMessenger/TinyASR の外部モデル取得・展開・削除・設定管理を行うマネージャー。
 *
 * - モデルは APK には同梱せず、Hugging Face からオンデマンドで取得し filesDir/asr_models/ へ展開保存する。
 * - 言語モデル (.tzf) の導入時に必須 VAD (silero_vad.onnx) が未導入なら自動で同時取得する。
 * - ダウンロード前の空き容量チェック、キャンセル時の即時ソケット中断、最終言語削除時の VAD 自動掃除に対応。
 */
internal object TinyAsrModelManager {

    private const val TAG = "TinyAsrModelManager"
    private const val PREFS_NAME = "settings"
    private const val MODELS_DIR_NAME = "asr_models"
    private const val HF_BASE_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/"
    private const val MIN_REQUIRED_FREE_BYTES = 120L * 1024L * 1024L // 120 MB

    private const val KEY_ACTIVE_MODEL_ID = "tinyasr_active_model_id"
    private const val KEY_BEAM_SIZE = "tinyasr_beam_size"
    private const val KEY_LOW_CPU = "tinyasr_low_cpu"
    private const val KEY_AUTO_STOP_EOU = "tinyasr_auto_stop_eou"
    private const val KEY_SILENCE_TIMEOUT_SEC = "tinyasr_silence_timeout_sec"
    private const val KEY_MAX_RECORD_SEC = "tinyasr_max_record_sec"
    private const val KEY_IDLE_UNLOAD_MIN = "tinyasr_idle_unload_min"
    private const val KEY_CHAT_AUTO_SEND = "tinyasr_chat_auto_send"
    private const val KEY_CUSTOM_VOCAB = "tinyasr_custom_vocab"
    private const val KEY_QUICK_MENU_INSERT_MODE = "tinyasr_quick_menu_insert_mode"
    private const val KEY_PERSONALITY_MODE = "tinyasr_personality_mode"
    private const val KEY_PERSONALITY_APPLY_QUICK_MENU = "tinyasr_personality_apply_quick_menu"
    private const val KEY_PERSONALITY_RULE_ENDING = "tinyasr_personality_rule_ending"
    private const val KEY_PERSONALITY_RULE_REPLACEMENTS = "tinyasr_personality_rule_replacements"
    private const val KEY_PERSONALITY_AI_PROMPT = "tinyasr_personality_ai_prompt"
    private const val KEY_PERSONALITY_AI_PROVIDER = "tinyasr_personality_ai_provider"
    private const val KEY_GEMINI_API_KEY = "chat_gemini_voice_api_key"
    private const val KEY_GEMINI_STYLE_MODEL = "chat_gemini_voice_style_model"
    private const val KEY_NOISE_FILTER_LEVEL = "tinyasr_noise_filter_level"
    private const val KEY_USE_DRIVE_PERSONALITY_RULES = "tinyasr_use_drive_personality_rules"
    private const val KEY_QUICK_MENU_CLOUD_PROOFREAD = "tinyasr_quick_menu_cloud_proofread"
    private const val KEY_QUICK_MENU_LIVE_STREAM_INPUT = "tinyasr_quick_menu_live_stream_input"

    const val DEFAULT_SILENCE_TIMEOUT_SEC = 6
    const val DEFAULT_MAX_RECORD_SEC = 60
    const val DEFAULT_IDLE_UNLOAD_MIN = 3
    const val DEFAULT_BEAM_SIZE = 4
    const val DEFAULT_PERSONALITY_RULE_ENDING = "♡"
    const val DEFAULT_PERSONALITY_RULE_REPLACEMENTS = "だよ→なの, だね→だね♡, かな→かな？, ありがとう→ありがとう♡"
    const val DEFAULT_PERSONALITY_AI_PROMPT = "意味や情報は変えず、自然で可愛らしい柔らかい口調に整えて、自然な位置にハート（♡）を1〜2個添えて。変換後の文章だけを出力すること。"
    const val DEFAULT_GEMINI_STYLE_MODEL = "gemini-2.5-flash-lite"

    enum class ModelKind {
        LANGUAGE,
        VAD,
        PARAGRAPH
    }

    enum class QuickMenuInsertMode(val id: String, val label: String, val desc: String) {
        DIRECT_OR_CLIPBOARD(
            "direct_or_clipboard",
            "直接入力（失敗時はクリップボード）",
            "開いているアプリの入力欄へ直接流し込み、入力欄がない場合はクリップボードへコピーします"
        ),
        CLIPBOARD_ONLY(
            "clipboard_only",
            "常にクリップボードへコピー",
            "認識結果をクリップボードへ保存し、任意の場所へ貼り付けられるようにします"
        );

        companion object {
            fun fromId(id: String?): QuickMenuInsertMode =
                entries.firstOrNull { it.id == id } ?: DIRECT_OR_CLIPBOARD
        }
    }

    enum class PersonalityMode(val id: String, val label: String, val shortTag: String) {
        OFF("off", "オフ（認識文そのまま）", ""),
        RULE("rule", "軽量ルール（オフライン・0秒）", "ルール"),
        AI_REWRITE("ai", "AI リライト（既存チャットAI）", "AI整形"),
        COMPARE("compare", "両方見比べ（毎回選んで採用）", "見比べ");

        companion object {
            fun fromId(id: String?): PersonalityMode =
                entries.firstOrNull { it.id == id } ?: OFF
        }
    }

    enum class NoiseFilterLevel(
        val id: String,
        val label: String,
        val desc: String,
        val minGateRms: Float,
        val floorMultiplier: Float,
        val hangoverChunks: Int,
        val phantomMaxActiveMs: Long,
        val phantomMaxPeakRms: Float
    ) {
        OFF(
            id = "off",
            label = "オフ（生音声のまま）",
            desc = "ノイズ抑制やゲートを使わず、マイク音声をそのまま認識します",
            minGateRms = 0f,
            floorMultiplier = 0f,
            hangoverChunks = 0,
            phantomMaxActiveMs = 0L,
            phantomMaxPeakRms = 0f
        ),
        STANDARD(
            id = "standard",
            label = "標準（おすすめ）",
            desc = "OSノイズ抑制・100Hzハイパス・適応型ゲートで衣擦れ誤認識「はい」を防ぎます",
            minGateRms = 0.016f,
            floorMultiplier = 2.6f,
            hangoverChunks = 18,
            phantomMaxActiveMs = 450L,
            phantomMaxPeakRms = 0.042f
        ),
        STRONG(
            id = "strong",
            label = "強め（雑音が多い場所向け）",
            desc = "強めのノイズゲートで衣擦れや周囲の生活音をしっかり遮断します",
            minGateRms = 0.026f,
            floorMultiplier = 3.4f,
            hangoverChunks = 14,
            phantomMaxActiveMs = 650L,
            phantomMaxPeakRms = 0.060f
        );

        companion object {
            fun fromId(id: String?): NoiseFilterLevel =
                entries.firstOrNull { it.id == id } ?: STANDARD
        }
    }

    enum class AiRewriteProvider(val id: String, val label: String) {
        OPENROUTER_FIRST("openrouter_first", "OpenRouter 優先（失敗時 Gemini）"),
        GEMINI_FIRST("gemini_first", "Gemini API 優先（失敗時 OpenRouter）"),
        OPENROUTER_ONLY("openrouter_only", "OpenRouter のみ"),
        GEMINI_ONLY("gemini_only", "Gemini API のみ");

        companion object {
            fun fromId(id: String?): AiRewriteProvider =
                entries.firstOrNull { it.id == id } ?: OPENROUTER_FIRST
        }
    }

    data class ModelSpec(
        val id: String,
        val displayName: String,
        val description: String,
        val langCode: String?,
        val remoteGzFilename: String,
        val localFilename: String,
        val approxDownloadMb: Float,
        val kind: ModelKind
    ) {
        val downloadUrl: String get() = HF_BASE_URL + remoteGzFilename
    }

    data class Settings(
        val activeModelId: String = MODEL_JA.id,
        val beamSize: Int = DEFAULT_BEAM_SIZE,
        val lowCpu: Boolean = false,
        val autoStopOnEou: Boolean = true,
        val silenceTimeoutSec: Int = DEFAULT_SILENCE_TIMEOUT_SEC,
        val maxRecordSec: Int = DEFAULT_MAX_RECORD_SEC,
        val idleUnloadMinutes: Int = DEFAULT_IDLE_UNLOAD_MIN,
        val chatAutoSend: Boolean = false,
        val customVocabulary: String = "",
        val quickMenuInsertMode: QuickMenuInsertMode = QuickMenuInsertMode.DIRECT_OR_CLIPBOARD,
        val personalityMode: PersonalityMode = PersonalityMode.OFF,
        val personalityApplyToQuickMenu: Boolean = false,
        val personalityRuleEnding: String = DEFAULT_PERSONALITY_RULE_ENDING,
        val personalityRuleReplacements: String = DEFAULT_PERSONALITY_RULE_REPLACEMENTS,
        val personalityAiPrompt: String = DEFAULT_PERSONALITY_AI_PROMPT,
        val personalityAiProvider: AiRewriteProvider = AiRewriteProvider.OPENROUTER_FIRST,
        val geminiApiKey: String = "",
        val geminiStyleModel: String = DEFAULT_GEMINI_STYLE_MODEL,
        val noiseFilterLevel: NoiseFilterLevel = NoiseFilterLevel.STANDARD,
        val useDrivePersonalityRules: Boolean = true,
        val quickMenuCloudProofread: Boolean = false,
        val quickMenuLiveStreamInput: Boolean = true
    )

    val MODEL_VAD = ModelSpec(
        id = "silero_vad",
        displayName = "Silero VAD（音声区間検出・必須）",
        description = "発話の開始・終了を検出する軽量 VAD モデル（言語モデル導入時に自動取得）",
        langCode = null,
        remoteGzFilename = "silero_vad.onnx.gz",
        localFilename = "silero_vad.onnx",
        approxDownloadMb = 1.2f,
        kind = ModelKind.VAD
    )

    val MODEL_JA = ModelSpec(
        id = "ja",
        displayName = "日本語（漢字・かな）",
        description = "Telegram TinyASR 公式日本語モデル（会話・チャット向け高精度・超軽量）",
        langCode = "ja",
        remoteGzFilename = "ja.tzf.gz",
        localFilename = "ja.tzf",
        approxDownloadMb = 37.0f,
        kind = ModelKind.LANGUAGE
    )

    val MODEL_EN = ModelSpec(
        id = "en-ru-uk",
        displayName = "英語（EN / RU / UK）",
        description = "Telegram TinyASR 公式英語マルチリンガルモデル",
        langCode = "en",
        remoteGzFilename = "en-ru-uk.tzf.gz",
        localFilename = "en-ru-uk.tzf",
        approxDownloadMb = 31.9f,
        kind = ModelKind.LANGUAGE
    )

    val MODEL_PARAGRAPH = ModelSpec(
        id = "tinypar",
        displayName = "段落・改行整形（任意）",
        description = "長文の発話終了時に自然な段落区切りを付ける超軽量モデル",
        langCode = null,
        remoteGzFilename = "tinypar.tpar.gz",
        localFilename = "tinypar.tpar",
        approxDownloadMb = 0.7f,
        kind = ModelKind.PARAGRAPH
    )

    val LANGUAGE_MODELS: List<ModelSpec> = listOf(MODEL_JA, MODEL_EN)
    val USER_MANAGEABLE_MODELS: List<ModelSpec> = listOf(MODEL_JA, MODEL_EN, MODEL_PARAGRAPH)
    val ALL_MODELS: List<ModelSpec> = listOf(MODEL_JA, MODEL_EN, MODEL_PARAGRAPH, MODEL_VAD)

    private val activeCallRef = AtomicReference<Call?>(null)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun cancelActiveDownloadCall() {
        runCatching { activeCallRef.getAndSet(null)?.cancel() }
    }

    fun modelsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, MODELS_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun modelFile(context: Context, spec: ModelSpec): File =
        File(modelsDir(context), spec.localFilename)

    fun isInstalled(context: Context, spec: ModelSpec): Boolean {
        val f = modelFile(context, spec)
        return f.isFile && f.length() > 1024L
    }

    fun installedSizeBytes(context: Context, spec: ModelSpec): Long {
        val f = modelFile(context, spec)
        return if (f.isFile) f.length() else 0L
    }

    fun totalInstalledSizeBytes(context: Context): Long {
        return ALL_MODELS.sumOf { installedSizeBytes(context, it) }
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb >= 10.0) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            String.format(Locale.US, "%.2f MB", mb)
        }
    }

    fun loadSettings(context: Context): Settings {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawModelId = prefs.getString(KEY_ACTIVE_MODEL_ID, MODEL_JA.id).orEmpty()
        val activeId = LANGUAGE_MODELS.firstOrNull { it.id == rawModelId }?.id ?: MODEL_JA.id
        return Settings(
            activeModelId = activeId,
            beamSize = prefs.getInt(KEY_BEAM_SIZE, DEFAULT_BEAM_SIZE).coerceIn(1, 8),
            lowCpu = prefs.getBoolean(KEY_LOW_CPU, false),
            autoStopOnEou = prefs.getBoolean(KEY_AUTO_STOP_EOU, true),
            silenceTimeoutSec = prefs.getInt(KEY_SILENCE_TIMEOUT_SEC, DEFAULT_SILENCE_TIMEOUT_SEC).coerceIn(3, 20),
            maxRecordSec = prefs.getInt(KEY_MAX_RECORD_SEC, DEFAULT_MAX_RECORD_SEC).coerceIn(15, 180),
            idleUnloadMinutes = prefs.getInt(KEY_IDLE_UNLOAD_MIN, DEFAULT_IDLE_UNLOAD_MIN).coerceIn(0, 15),
            chatAutoSend = prefs.getBoolean(KEY_CHAT_AUTO_SEND, false),
            customVocabulary = prefs.getString(KEY_CUSTOM_VOCAB, "").orEmpty(),
            quickMenuInsertMode = QuickMenuInsertMode.fromId(
                prefs.getString(KEY_QUICK_MENU_INSERT_MODE, QuickMenuInsertMode.DIRECT_OR_CLIPBOARD.id)
            ),
            personalityMode = PersonalityMode.fromId(
                prefs.getString(KEY_PERSONALITY_MODE, PersonalityMode.OFF.id)
            ),
            personalityApplyToQuickMenu = prefs.getBoolean(KEY_PERSONALITY_APPLY_QUICK_MENU, false),
            personalityRuleEnding = prefs.getString(KEY_PERSONALITY_RULE_ENDING, DEFAULT_PERSONALITY_RULE_ENDING).orEmpty(),
            personalityRuleReplacements = prefs.getString(KEY_PERSONALITY_RULE_REPLACEMENTS, DEFAULT_PERSONALITY_RULE_REPLACEMENTS).orEmpty(),
            personalityAiPrompt = prefs.getString(KEY_PERSONALITY_AI_PROMPT, DEFAULT_PERSONALITY_AI_PROMPT).orEmpty(),
            personalityAiProvider = AiRewriteProvider.fromId(
                prefs.getString(KEY_PERSONALITY_AI_PROVIDER, AiRewriteProvider.OPENROUTER_FIRST.id)
            ),
            geminiApiKey = prefs.getString(KEY_GEMINI_API_KEY, "").orEmpty().trim(),
            geminiStyleModel = prefs.getString(KEY_GEMINI_STYLE_MODEL, DEFAULT_GEMINI_STYLE_MODEL)
                .orEmpty().trim().ifBlank { DEFAULT_GEMINI_STYLE_MODEL },
            noiseFilterLevel = NoiseFilterLevel.fromId(
                prefs.getString(KEY_NOISE_FILTER_LEVEL, NoiseFilterLevel.STANDARD.id)
            ),
            useDrivePersonalityRules = prefs.getBoolean(KEY_USE_DRIVE_PERSONALITY_RULES, true),
            quickMenuCloudProofread = prefs.getBoolean(KEY_QUICK_MENU_CLOUD_PROOFREAD, false),
            quickMenuLiveStreamInput = prefs.getBoolean(KEY_QUICK_MENU_LIVE_STREAM_INPUT, true)
        )
    }

    fun saveSettings(context: Context, settings: Settings) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_MODEL_ID, settings.activeModelId)
            .putInt(KEY_BEAM_SIZE, settings.beamSize.coerceIn(1, 8))
            .putBoolean(KEY_LOW_CPU, settings.lowCpu)
            .putBoolean(KEY_AUTO_STOP_EOU, settings.autoStopOnEou)
            .putInt(KEY_SILENCE_TIMEOUT_SEC, settings.silenceTimeoutSec.coerceIn(3, 20))
            .putInt(KEY_MAX_RECORD_SEC, settings.maxRecordSec.coerceIn(15, 180))
            .putInt(KEY_IDLE_UNLOAD_MIN, settings.idleUnloadMinutes.coerceIn(0, 15))
            .putBoolean(KEY_CHAT_AUTO_SEND, settings.chatAutoSend)
            .putString(KEY_CUSTOM_VOCAB, settings.customVocabulary.trim())
            .putString(KEY_QUICK_MENU_INSERT_MODE, settings.quickMenuInsertMode.id)
            .putString(KEY_PERSONALITY_MODE, settings.personalityMode.id)
            .putBoolean(KEY_PERSONALITY_APPLY_QUICK_MENU, settings.personalityApplyToQuickMenu)
            .putString(KEY_PERSONALITY_RULE_ENDING, settings.personalityRuleEnding.trim())
            .putString(KEY_PERSONALITY_RULE_REPLACEMENTS, settings.personalityRuleReplacements.trim())
            .putString(KEY_PERSONALITY_AI_PROMPT, settings.personalityAiPrompt.trim())
            .putString(KEY_PERSONALITY_AI_PROVIDER, settings.personalityAiProvider.id)
            .putString(KEY_GEMINI_API_KEY, settings.geminiApiKey.trim())
            .putString(KEY_GEMINI_STYLE_MODEL, settings.geminiStyleModel.trim().ifBlank { DEFAULT_GEMINI_STYLE_MODEL })
            .putString(KEY_NOISE_FILTER_LEVEL, settings.noiseFilterLevel.id)
            .putBoolean(KEY_USE_DRIVE_PERSONALITY_RULES, settings.useDrivePersonalityRules)
            .putBoolean(KEY_QUICK_MENU_CLOUD_PROOFREAD, settings.quickMenuCloudProofread)
            .putBoolean(KEY_QUICK_MENU_LIVE_STREAM_INPUT, settings.quickMenuLiveStreamInput)
            .apply()
    }

    fun setQuickMenuCloudProofread(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_QUICK_MENU_CLOUD_PROOFREAD, enabled)
            .apply()
    }

    fun setQuickMenuLiveStreamInput(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_QUICK_MENU_LIVE_STREAM_INPUT, enabled)
            .apply()
    }

    fun activeLanguageSpec(context: Context): ModelSpec {
        val settings = loadSettings(context)
        val configured = LANGUAGE_MODELS.firstOrNull { it.id == settings.activeModelId } ?: MODEL_JA
        if (isInstalled(context, configured)) return configured
        return LANGUAGE_MODELS.firstOrNull { isInstalled(context, it) } ?: configured
    }

    fun isReadyForRecognition(context: Context): Boolean {
        val langSpec = activeLanguageSpec(context)
        return isInstalled(context, langSpec) && isInstalled(context, MODEL_VAD)
    }

    fun buildSummaryLabel(context: Context): String {
        val installedLangs = LANGUAGE_MODELS.filter { isInstalled(context, it) }
        val vadReady = isInstalled(context, MODEL_VAD)
        if (installedLangs.isEmpty() || !vadReady) {
            return "未導入（タップして Telegram TinyASR モデルを取得）"
        }
        val active = activeLanguageSpec(context)
        val total = formatSize(totalInstalledSizeBytes(context))
        return "${active.displayName} 導入済 · 合計 $total"
    }

    fun buildShortStatusForChat(context: Context): String {
        if (!TinyAsrNative.isLibraryAvailable()) {
            return "ネイティブ未組込"
        }
        if (!isReadyForRecognition(context)) {
            return "モデル未導入"
        }
        val active = activeLanguageSpec(context)
        val s = loadSettings(context)
        val mode = if (s.beamSize <= 1) "高速" else "高精度"
        val base = "${active.langCode?.uppercase(Locale.US) ?: "JA"} · $mode"
        val pTag = s.personalityMode.shortTag
        return if (pTag.isNotEmpty()) "$base · $pTag" else base
    }

    fun deleteModel(context: Context, spec: ModelSpec): Boolean {
        val app = context.applicationContext
        TinyAsrEngine.unloadNow()
        val f = modelFile(app, spec)
        val deleted = if (f.exists()) f.delete() else true
        // 言語モデルが 1 つも残っていない場合は孤立した VAD ファイルも自動で掃除する
        if (spec.kind == ModelKind.LANGUAGE && LANGUAGE_MODELS.none { isInstalled(app, it) }) {
            runCatching { modelFile(app, MODEL_VAD).delete() }
        }
        return deleted
    }

    fun deleteAllModels(context: Context) {
        TinyAsrEngine.unloadNow()
        for (spec in ALL_MODELS) {
            runCatching { modelFile(context, spec).delete() }
        }
    }

    /**
     * 指定モデルを Hugging Face からダウンロード＆GZIP展開して保存する（ブロッキング IO）。
     * 言語モデルの場合、必須の Silero VAD が未導入であれば先に自動取得する。
     */
    @Throws(IOException::class)
    fun downloadModelBlocking(
        context: Context,
        spec: ModelSpec,
        cancelFlag: AtomicBoolean,
        onProgress: (phase: String, percent: Int) -> Unit
    ) {
        val app = context.applicationContext
        val dir = modelsDir(app)
        if (dir.usableSpace < MIN_REQUIRED_FREE_BYTES) {
            throw IOException("端末の空き容量が不足しています（最低 120 MB 以上の空きが必要です）")
        }

        if (spec.kind == ModelKind.LANGUAGE && !isInstalled(app, MODEL_VAD)) {
            downloadSingleSpecBlocking(app, MODEL_VAD, cancelFlag) { phase, pct ->
                onProgress("必須 VAD を取得中 ($phase)", (pct * 0.15f).toInt().coerceIn(0, 15))
            }
        }
        val baseOffset = if (spec.kind == ModelKind.LANGUAGE) 15 else 0
        val span = 100 - baseOffset
        downloadSingleSpecBlocking(app, spec, cancelFlag) { phase, pct ->
            val mapped = baseOffset + ((pct * span) / 100)
            onProgress(phase, mapped.coerceIn(0, 100))
        }
        if (spec.kind == ModelKind.LANGUAGE) {
            val cur = loadSettings(app)
            saveSettings(app, cur.copy(activeModelId = spec.id))
        }
        TinyAsrEngine.unloadNow()
    }

    @Throws(IOException::class)
    private fun downloadSingleSpecBlocking(
        context: Context,
        spec: ModelSpec,
        cancelFlag: AtomicBoolean,
        onProgress: (phase: String, percent: Int) -> Unit
    ) {
        val dir = modelsDir(context)
        val gzTemp = File(dir, "${spec.localFilename}.gz.tmp")
        val outTemp = File(dir, "${spec.localFilename}.tmp")
        val target = modelFile(context, spec)

        try {
            if (gzTemp.exists()) gzTemp.delete()
            if (outTemp.exists()) outTemp.delete()

            onProgress("接続中…", 0)
            val request = Request.Builder()
                .url(spec.downloadUrl)
                .header("User-Agent", "LunarTerminal-Android")
                .build()

            val call = httpClient.newCall(request)
            activeCallRef.set(call)
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("ダウンロード失敗 (HTTP ${response.code}): ${spec.remoteGzFilename}")
                }
                val body = response.body ?: throw IOException("レスポンスが空でした")
                val totalBytes = body.contentLength()
                var downloaded = 0L
                val buf = ByteArray(32 * 1024)

                BufferedInputStream(body.byteStream()).use { input ->
                    BufferedOutputStream(FileOutputStream(gzTemp)).use { output ->
                        var lastReportedPct = -1
                        while (true) {
                            if (cancelFlag.get()) {
                                throw IOException("ダウンロードがキャンセルされました")
                            }
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val pct = if (totalBytes > 0L) {
                                ((downloaded * 85L) / totalBytes).toInt().coerceIn(0, 85)
                            } else {
                                40
                            }
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                val dlMb = formatSize(downloaded)
                                val totMb = if (totalBytes > 0L) " / ${formatSize(totalBytes)}" else ""
                                onProgress("ダウンロード中 $dlMb$totMb", pct)
                            }
                        }
                        output.flush()
                    }
                }
            }
            activeCallRef.set(null)

            if (cancelFlag.get()) {
                throw IOException("ダウンロードがキャンセルされました")
            }

            onProgress("モデルを展開中…", 90)
            GZIPInputStream(BufferedInputStream(FileInputStream(gzTemp))).use { gis ->
                BufferedOutputStream(FileOutputStream(outTemp)).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelFlag.get()) {
                            throw IOException("展開がキャンセルされました")
                        }
                        val read = gis.read(buf)
                        if (read < 0) break
                        fos.write(buf, 0, read)
                    }
                    fos.flush()
                }
            }

            if (!outTemp.isFile || outTemp.length() < 1024L) {
                throw IOException("展開されたモデルファイルが不正です")
            }

            if (target.exists()) {
                target.delete()
            }
            if (!outTemp.renameTo(target)) {
                outTemp.copyTo(target, overwrite = true)
                outTemp.delete()
            }
            onProgress("完了", 100)
            Log.i(TAG, "Installed TinyASR model ${spec.localFilename} (${target.length()} bytes)")
        } finally {
            activeCallRef.set(null)
            runCatching { if (gzTemp.exists()) gzTemp.delete() }
            runCatching { if (outTemp.exists()) outTemp.delete() }
        }
    }
}
