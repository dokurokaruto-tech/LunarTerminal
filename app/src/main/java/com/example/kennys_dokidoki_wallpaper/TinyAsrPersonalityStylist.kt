package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TinyASR の認識結果に対して「語尾・絵文字・口調」の後処理を行うハイブリッドスタイリスト。
 * - Google ドライブ (`My digital record/user data/stt_personality_rules.json`) から
 *   指示書（personaSummary / styleRules / fewShotExamples / temperature / オフライン辞書）を
 *   ほぼリアルタイムで自動同期し、アプリ再ビルドなしで口調ルールを差し替え可能
 * - クラウド LLM（OpenRouter / Gemini API のみ使用。xAI は一切使用しない）では、
 *   相手キャラ名・直近会話コンテキスト・実会話形式 Few-Shot を使って高精度に口調を再現
 * - オフライン時は確実な範囲（語彙・語尾辞書置換＋謝罪ワード時の❤抑止）に絞って安全フォールバック
 */
internal object TinyAsrPersonalityStylist {
    private const val TAG = "TinyAsrStylist"
    private const val PREFS_NAME = "settings"
    private const val DEFAULT_OPENROUTER_MODEL = "deepseek/deepseek-v4-flash:free"
    private const val AI_TIMEOUT_MS = 12_000
    private const val DEFAULT_AI_TEMPERATURE = 0.65
    private const val DEFAULT_AI_MAX_TOKENS = 512

    const val DRIVE_RULES_FILENAME = "stt_personality_rules.json"
    private const val PREF_DRIVE_RULES_JSON = "tinyasr_drive_rules_json"
    private const val PREF_DRIVE_RULES_MODIFIED_MS = "tinyasr_drive_rules_modified_ms"
    private const val PREF_DRIVE_RULES_SYNCED_AT_MS = "tinyasr_drive_rules_synced_at_ms"
    private const val AUTO_SYNC_MIN_INTERVAL_MS = 15_000L

    private val DEFAULT_NO_HEART_KEYWORDS = listOf(
        "ごめん", "すみません", "すいません", "失格", "ダメ", "だめ", "謝", "悲し", "泣", "反省", "申し訳"
    )

    data class RewriteContext(
        val characterName: String? = null,
        val userName: String? = null,
        val recentDialogue: List<Pair<Boolean, String>> = emptyList()
    )

    data class FewShotExample(
        val input: String,
        val output: String
    )

    data class ComparisonResult(
        val raw: String,
        val ruleStyled: String,
        val aiStyled: String?,
        val aiProviderLabel: String,
        val aiElapsedMs: Long,
        val aiError: String?
    )

    data class DriveRuleConfig(
        val ruleEnding: String?,
        val ruleReplacements: String?,
        val noHeartKeywords: List<String>,
        val aiPrompt: String?,
        val personaSummary: String?,
        val styleRules: List<String>,
        val fewShotExamples: List<FewShotExample>,
        val temperature: Double?,
        val maxTokens: Int?,
        val preferredMode: String?,
        val modifiedTimeMs: Long
    )

    data class DriveSyncResult(
        val ok: Boolean,
        val updated: Boolean,
        val message: String
    )

    private val syncMutex = Mutex()

    @Volatile
    private var cachedDriveConfig: DriveRuleConfig? = null

    @Volatile
    private var lastAutoCheckElapsedMs: Long = 0L

    /**
     * Google ドライブ (`My digital record/user data/stt_personality_rules.json`) から
     * 口調・絵文字変換の指示書を同期する。
     */
    suspend fun syncFromDriveIfNeeded(
        context: Context,
        force: Boolean = false
    ): DriveSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && lastAutoCheckElapsedMs > 0L && (nowElapsed - lastAutoCheckElapsedMs) < AUTO_SYNC_MIN_INTERVAL_MS) {
            return@withContext DriveSyncResult(ok = true, updated = false, message = "同期済（直近確認済）")
        }

        syncMutex.withLock {
            val recheckElapsed = SystemClock.elapsedRealtime()
            if (!force && lastAutoCheckElapsedMs > 0L && (recheckElapsed - lastAutoCheckElapsedMs) < AUTO_SYNC_MIN_INTERVAL_MS) {
                return@withLock DriveSyncResult(ok = true, updated = false, message = "同期済（直近確認済）")
            }

            try {
                val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
                if (url.isBlank() || token.isBlank()) {
                    return@withLock DriveSyncResult(ok = false, updated = false, message = "Google ドライブ同期が未設定です")
                }

                val direct = DriveSessionCache.acquire(app, url, token, SessionFetchMode.USE_CACHE)
                    ?: return@withLock DriveSyncResult(ok = false, updated = false, message = "Google ドライブ認証を取得できませんでした")

                val diaryMediaFolderId = resolveDiaryMediaFolderId(app, direct)
                    ?: return@withLock DriveSyncResult(ok = false, updated = false, message = "user data フォルダを特定できませんでした")

                val remote = GoogleDriveClient.findUserDataJsonDirect(
                    accessToken = direct.accessToken,
                    diaryMediaFolderId = diaryMediaFolderId,
                    fileName = DRIVE_RULES_FILENAME
                )
                lastAutoCheckElapsedMs = SystemClock.elapsedRealtime()

                if (remote == null) {
                    return@withLock DriveSyncResult(
                        ok = false,
                        updated = false,
                        message = "ドライブの user data に $DRIVE_RULES_FILENAME が見つかりません"
                    )
                }

                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val savedModMs = prefs.getLong(PREF_DRIVE_RULES_MODIFIED_MS, 0L)
                val savedJson = prefs.getString(PREF_DRIVE_RULES_JSON, "").orEmpty()

                if (!force && savedJson.isNotBlank() && remote.modifiedTimeMs > 0L && remote.modifiedTimeMs == savedModMs) {
                    if (cachedDriveConfig == null) {
                        cachedDriveConfig = parseDriveRuleJson(savedJson, savedModMs)
                    }
                    prefs.edit().putLong(PREF_DRIVE_RULES_SYNCED_AT_MS, System.currentTimeMillis()).apply()
                    return@withLock DriveSyncResult(ok = true, updated = false, message = "ドライブ指示書は最新です")
                }

                val rawJson = GoogleDriveClient.downloadFileTextDirect(direct.accessToken, remote.fileId)
                val parsed = parseDriveRuleJson(rawJson, remote.modifiedTimeMs)
                    ?: return@withLock DriveSyncResult(ok = false, updated = false, message = "指示書 JSON の形式が不正です")

                cachedDriveConfig = parsed
                prefs.edit()
                    .putString(PREF_DRIVE_RULES_JSON, rawJson)
                    .putLong(PREF_DRIVE_RULES_MODIFIED_MS, remote.modifiedTimeMs)
                    .putLong(PREF_DRIVE_RULES_SYNCED_AT_MS, System.currentTimeMillis())
                    .apply()

                val pairCount = parseReplacementPairs(parsed.ruleReplacements.orEmpty()).size
                val shotCount = parsed.fewShotExamples.size
                DriveSyncResult(
                    ok = true,
                    updated = true,
                    message = "同期完了（Few-Shot ${shotCount}件 / 辞書 ${pairCount}件）"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Drive personality rules sync failed", e)
                DriveSyncResult(ok = false, updated = false, message = "同期失敗: ${e.message ?: "通信エラー"}")
            }
        }
    }

    /**
     * 同期済みのドライブ指示書があれば、ローカル設定の上へ重ねて有効な設定を返す（0ms・オフライン安全）。
     */
    fun resolveEffectiveSettings(
        context: Context,
        base: TinyAsrModelManager.Settings
    ): TinyAsrModelManager.Settings {
        if (!base.useDrivePersonalityRules) return base
        val remote = loadCachedDriveConfig(context) ?: return base
        val resolvedMode = remote.preferredMode
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { id -> TinyAsrModelManager.PersonalityMode.entries.firstOrNull { it.id == id } }
            ?: base.personalityMode

        return base.copy(
            personalityMode = resolvedMode,
            personalityRuleEnding = remote.ruleEnding ?: base.personalityRuleEnding,
            personalityRuleReplacements = remote.ruleReplacements ?: base.personalityRuleReplacements,
            personalityAiPrompt = remote.aiPrompt?.takeIf { it.isNotBlank() } ?: base.personalityAiPrompt
        )
    }

    fun buildDriveSyncStatusLabel(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val syncedAt = prefs.getLong(PREF_DRIVE_RULES_SYNCED_AT_MS, 0L)
        val hasJson = !prefs.getString(PREF_DRIVE_RULES_JSON, "").isNullOrBlank()
        if (!hasJson || syncedAt <= 0L) {
            return "未同期（タップで取得）"
        }
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        return "同期済 (${fmt.format(Date(syncedAt))})"
    }

    private suspend fun resolveDiaryMediaFolderId(
        app: Context,
        direct: DriveDirectSession
    ): String? {
        val rootPair = DriveRootResolver.getRootFolder(app)
        if (rootPair != null) {
            val layout = runCatching {
                DriveRootResolver.resolveLayoutCached(
                    context = app,
                    accessToken = direct.accessToken,
                    rootFolderId = rootPair.first,
                    rootFolderName = rootPair.second
                )
            }.getOrNull()
            layout?.diaryMediaFolderId?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return direct.folderIds[VaultMediaCategory.DIARY]?.takeIf { it.isNotBlank() }
    }

    private fun loadCachedDriveConfig(context: Context): DriveRuleConfig? {
        cachedDriveConfig?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(PREF_DRIVE_RULES_JSON, "").orEmpty()
        if (raw.isBlank()) return null
        val modMs = prefs.getLong(PREF_DRIVE_RULES_MODIFIED_MS, 0L)
        return parseDriveRuleJson(raw, modMs)?.also { cachedDriveConfig = it }
    }

    private fun parseDriveRuleJson(rawJson: String, modifiedTimeMs: Long): DriveRuleConfig? {
        return runCatching {
            val obj = JSONObject(rawJson)
            val ruleEnding = if (obj.has("ruleEnding") && !obj.isNull("ruleEnding")) {
                obj.optString("ruleEnding")
            } else {
                null
            }
            val ruleReplacements: String? = when {
                !obj.has("ruleReplacements") || obj.isNull("ruleReplacements") -> null
                obj.optJSONArray("ruleReplacements") != null -> {
                    val arr = obj.getJSONArray("ruleReplacements")
                    val parts = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) {
                        val entry = arr.opt(i)
                        when (entry) {
                            is JSONObject -> {
                                val from = entry.optString("from").trim()
                                val to = entry.optString("to").trim()
                                if (from.isNotEmpty() && to.isNotEmpty()) {
                                    parts.add("$from→$to")
                                }
                            }
                            is String -> {
                                if (entry.isNotBlank()) parts.add(entry.trim())
                            }
                        }
                    }
                    parts.joinToString(", ")
                }
                else -> obj.optString("ruleReplacements")
            }
            val noHeartKeywords = buildList {
                val arr = obj.optJSONArray("noHeartKeywords")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val kw = arr.optString(i).trim()
                        if (kw.isNotEmpty()) add(kw)
                    }
                }
            }
            val aiPrompt = if (obj.has("aiPrompt") && !obj.isNull("aiPrompt")) {
                obj.optString("aiPrompt").trim()
            } else {
                null
            }
            val personaSummary = if (obj.has("personaSummary") && !obj.isNull("personaSummary")) {
                obj.optString("personaSummary").trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val styleRules = buildList {
                val arr = obj.optJSONArray("styleRules")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val rule = arr.optString(i).trim()
                        if (rule.isNotEmpty()) add(rule)
                    }
                }
            }
            val fewShotExamples = buildList {
                val arr = obj.optJSONArray("fewShotExamples")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val inp = item.optString("input").trim()
                        val out = item.optString("output").trim()
                        if (inp.isNotEmpty() && out.isNotEmpty()) {
                            add(FewShotExample(input = inp, output = out))
                        }
                    }
                }
            }
            val temperature = if (obj.has("temperature") && !obj.isNull("temperature")) {
                obj.optDouble("temperature", DEFAULT_AI_TEMPERATURE).coerceIn(0.0, 1.2)
            } else {
                null
            }
            val maxTokens = if (obj.has("maxTokens") && !obj.isNull("maxTokens")) {
                obj.optInt("maxTokens", DEFAULT_AI_MAX_TOKENS).coerceIn(64, 1024)
            } else {
                null
            }
            val preferredMode = if (obj.has("preferredMode") && !obj.isNull("preferredMode")) {
                obj.optString("preferredMode").trim()
            } else {
                null
            }
            DriveRuleConfig(
                ruleEnding = ruleEnding,
                ruleReplacements = ruleReplacements,
                noHeartKeywords = noHeartKeywords,
                aiPrompt = aiPrompt,
                personaSummary = personaSummary,
                styleRules = styleRules,
                fewShotExamples = fewShotExamples,
                temperature = temperature,
                maxTokens = maxTokens,
                preferredMode = preferredMode,
                modifiedTimeMs = modifiedTimeMs
            )
        }.onFailure {
            Log.w(TAG, "Failed to parse $DRIVE_RULES_FILENAME", it)
        }.getOrNull()
    }

    /**
     * 完全オフライン・0ms の確実な軽量ルール変換。
     * - 辞書置換（語彙・語尾）を適用
     * - 謝罪・気弱キーワードが含まれるときはハートを付けず「…」で自然に抑止
     */
    fun applyRuleStyle(
        rawText: String,
        settings: TinyAsrModelManager.Settings,
        noHeartKeywords: List<String> = DEFAULT_NO_HEART_KEYWORDS
    ): String {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return ""

        val pairs = parseReplacementPairs(settings.personalityRuleReplacements)
        var text = trimmed

        // 文末の句点・感嘆符を一時的に分離して語尾ルールを当てやすくする
        val trailingPunct = Regex("[。．.!！?？]+$").find(text)?.value.orEmpty()
        var body = if (trailingPunct.isNotEmpty()) text.dropLast(trailingPunct.length) else text

        // 1) 文末一致を優先（長いパターン順）
        val sortedPairs = pairs.sortedByDescending { it.first.length }
        var replacedAtEnd = false
        for ((from, to) in sortedPairs) {
            if (from.isNotEmpty() && body.endsWith(from)) {
                body = body.dropLast(from.length) + to
                replacedAtEnd = true
                break
            }
        }

        // 2) 文中の明示的な語彙置換・複文の句点前にも適用
        for ((from, to) in sortedPairs) {
            if (from.isNotEmpty()) {
                body = body.replace("$from。", "$to。")
                if (from.length >= 2 && !from.endsWith("よ") && !from.endsWith("ね") && from != "かな") {
                    body = body.replace(from, to)
                }
            }
        }

        val suppressHeart = noHeartKeywords.any { kw -> kw.isNotEmpty() && trimmed.contains(kw) }

        val endsWithSymbol = body.isNotEmpty() && (
            body.endsWith("♡") || body.endsWith("❤") || body.endsWith("❤️") ||
                body.endsWith("💕") || body.endsWith("✨") || body.endsWith("！") ||
                body.endsWith("!") || body.endsWith("？") || body.endsWith("?") ||
                body.endsWith("。") || body.endsWith("…")
            )
        text = if (endsWithSymbol || (replacedAtEnd && trailingPunct == "。")) {
            body
        } else {
            body + trailingPunct
        }

        // 3) 謝罪・気弱な文にはハートを付けず「…」に留める
        if (suppressHeart) {
            if (!text.endsWith("…") && !text.endsWith("?") && !text.endsWith("？")) {
                text = text.trimEnd('。', '．', '.') + "…"
            }
            return text.trim()
        }

        // 4) 文末絵文字・ハート付与
        val ending = settings.personalityRuleEnding.trim()
        if (ending.isNotEmpty() && ending != "なし") {
            val alreadyHasHeartOrEmoji = text.endsWith(ending) ||
                text.endsWith("♡") || text.endsWith("❤") || text.endsWith("💕") ||
                text.endsWith("❤️") || text.endsWith("✨")
            if (!alreadyHasHeartOrEmoji) {
                text = if (text.endsWith("。")) {
                    text.dropLast(1) + ending
                } else {
                    text + ending
                }
            }
        }

        return text.trim()
    }

    /**
     * OpenRouter または Gemini API を使って高精度に口調リライトする（xAI は一切使用しない）。
     * - ドライブ指示書の personaSummary / styleRules / fewShotExamples を構造化して投入
     * - 相手キャラ名・直近会話コンテキストを活用してテンションと表現を最適化
     */
    suspend fun applyAiRewrite(
        context: Context,
        rawText: String,
        settings: TinyAsrModelManager.Settings,
        rewriteContext: RewriteContext? = null
    ): Triple<String?, String, String?> = withContext(Dispatchers.IO) {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return@withContext Triple("", "空テキスト", null)

        val effective = resolveEffectiveSettings(context, settings)
        val driveConfig = if (effective.useDrivePersonalityRules) loadCachedDriveConfig(context) else null
        val partnerName = rewriteContext?.characterName?.trim()?.takeIf { it.isNotEmpty() }

        val systemPrompt = buildStructuredSystemPrompt(
            effective = effective,
            driveConfig = driveConfig,
            rewriteContext = rewriteContext
        )
        val fewShots = buildResolvedFewShots(driveConfig, partnerName)
        val userPayload = buildUserPayload(trimmed, rewriteContext)
        val temperature = driveConfig?.temperature ?: DEFAULT_AI_TEMPERATURE
        val maxTokens = driveConfig?.maxTokens ?: DEFAULT_AI_MAX_TOKENS

        val providersToTry: List<String> = when (effective.personalityAiProvider) {
            TinyAsrModelManager.AiRewriteProvider.OPENROUTER_FIRST -> listOf("OPENROUTER", "GEMINI")
            TinyAsrModelManager.AiRewriteProvider.GEMINI_FIRST -> listOf("GEMINI", "OPENROUTER")
            TinyAsrModelManager.AiRewriteProvider.OPENROUTER_ONLY -> listOf("OPENROUTER")
            TinyAsrModelManager.AiRewriteProvider.GEMINI_ONLY -> listOf("GEMINI")
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var lastError: String? = null

        for (provider in providersToTry) {
            try {
                if (provider == "OPENROUTER") {
                    val apiKey = OpenRouterManager.getActiveApiKey(context)
                    if (!apiKey.isNullOrBlank()) {
                        val modelName = prefs.getString("chat_openrouter_model", DEFAULT_OPENROUTER_MODEL)
                            ?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENROUTER_MODEL
                        val out = callOpenRouter(
                            apiKey = apiKey,
                            modelName = modelName,
                            systemPrompt = systemPrompt,
                            fewShots = fewShots,
                            userPayload = userPayload,
                            temperature = temperature,
                            maxTokens = maxTokens
                        )
                        val cleaned = out?.let { cleanAiOutput(it) }.orEmpty()
                        if (cleaned.isNotBlank()) {
                            runCatching { OpenRouterManager.countFreeUsage(context, apiKey, modelName) }
                            val shortModel = modelName.substringAfterLast("/").substringBefore(":")
                            return@withContext Triple(cleaned, "OpenRouter ($shortModel)", null)
                        } else {
                            lastError = "OpenRouter が空応答を返しました"
                        }
                    } else {
                        lastError = "OpenRouter API キー未設定"
                    }
                } else if (provider == "GEMINI") {
                    val geminiKey = effective.geminiApiKey.trim()
                    if (geminiKey.isNotEmpty()) {
                        val modelName = effective.geminiStyleModel.trim()
                            .removePrefix("models/")
                            .ifBlank { TinyAsrModelManager.DEFAULT_GEMINI_STYLE_MODEL }
                        val out = callGemini(
                            apiKey = geminiKey,
                            modelName = modelName,
                            systemPrompt = systemPrompt,
                            fewShots = fewShots,
                            userPayload = userPayload,
                            temperature = temperature,
                            maxTokens = maxTokens
                        )
                        val cleaned = out?.let { cleanAiOutput(it) }.orEmpty()
                        if (cleaned.isNotBlank()) {
                            return@withContext Triple(cleaned, "Gemini ($modelName)", null)
                        } else {
                            lastError = "Gemini が空応答を返しました"
                        }
                    } else {
                        lastError = "Gemini API キー未設定"
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "AI rewrite failed via $provider", e)
                lastError = "$provider: ${e.message ?: "接続エラー"}"
            }
        }

        Triple(
            null,
            "未接続",
            lastError ?: "OpenRouter または Gemini API キーを設定してください"
        )
    }

    /**
     * クイックメニュー音声入力向け：話し手の口調や意味は変えずに、
     * 音声認識特有の同音異義語誤変換・不自然な漢字・余計な記号だけをクラウド AI で自然校正する。
     * OpenRouter または Gemini API のみ使用（xAI は一切使用しない）。
     */
    suspend fun proofreadAsrText(
        context: Context,
        rawText: String,
        settings: TinyAsrModelManager.Settings
    ): Triple<String?, String, String?> = withContext(Dispatchers.IO) {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return@withContext Triple("", "空テキスト", null)

        val effective = resolveEffectiveSettings(context, settings)
        val systemPrompt = buildString {
            appendLine("あなたは日本語音声認識（ASR）の誤変換校正アシスタントです。")
            appendLine("以下の厳格なルールに従って、入力された音声認識テキストを自然な日本語に校正してください。")
            appendLine("- 話し手の意味、口調、語尾、ニュアンスは絶対に変えない。")
            appendLine("- 同音異義語の誤変換（例：「書きくう」「書き置く」「かき空」→「柿食う」）、不自然な漢字・ひらがな、重複や不要な記号（例：「。 .」）だけを文脈から自然に修正する。")
            appendLine("- 勝手な補足、要約、絵文字やハートマークの追加は一切しない。")
            appendLine("- 説明・前置き・引用符は付けず、校正後の文章だけをそのまま出力する。")
        }.trim()

        val providersToTry: List<String> = when (effective.personalityAiProvider) {
            TinyAsrModelManager.AiRewriteProvider.OPENROUTER_FIRST -> listOf("OPENROUTER", "GEMINI")
            TinyAsrModelManager.AiRewriteProvider.GEMINI_FIRST -> listOf("GEMINI", "OPENROUTER")
            TinyAsrModelManager.AiRewriteProvider.OPENROUTER_ONLY -> listOf("OPENROUTER")
            TinyAsrModelManager.AiRewriteProvider.GEMINI_ONLY -> listOf("GEMINI")
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var lastError: String? = null

        for (provider in providersToTry) {
            try {
                if (provider == "OPENROUTER") {
                    val apiKey = OpenRouterManager.getActiveApiKey(context)
                    if (!apiKey.isNullOrBlank()) {
                        val modelName = prefs.getString("chat_openrouter_model", DEFAULT_OPENROUTER_MODEL)
                            ?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENROUTER_MODEL
                        val out = withTimeoutOrNull(AI_TIMEOUT_MS.toLong()) {
                            callOpenRouter(
                                apiKey = apiKey,
                                modelName = modelName,
                                systemPrompt = systemPrompt,
                                fewShots = emptyList(),
                                userPayload = trimmed,
                                temperature = 0.15,
                                maxTokens = 320
                            )
                        }
                        val cleaned = out?.let { cleanAiOutput(it) }.orEmpty()
                        if (cleaned.isNotBlank()) {
                            runCatching { OpenRouterManager.countFreeUsage(context, apiKey, modelName) }
                            val shortModel = modelName.substringAfterLast("/").substringBefore(":")
                            return@withContext Triple(cleaned, "OpenRouter ($shortModel)", null)
                        } else {
                            lastError = "OpenRouter が空応答を返しました"
                        }
                    } else {
                        lastError = "OpenRouter API キー未設定"
                    }
                } else if (provider == "GEMINI") {
                    val geminiKey = effective.geminiApiKey.trim()
                    if (geminiKey.isNotEmpty()) {
                        val modelName = effective.geminiStyleModel.trim()
                            .removePrefix("models/")
                            .ifBlank { TinyAsrModelManager.DEFAULT_GEMINI_STYLE_MODEL }
                        val out = withTimeoutOrNull(AI_TIMEOUT_MS.toLong()) {
                            callGemini(
                                apiKey = geminiKey,
                                modelName = modelName,
                                systemPrompt = systemPrompt,
                                fewShots = emptyList(),
                                userPayload = trimmed,
                                temperature = 0.15,
                                maxTokens = 320
                            )
                        }
                        val cleaned = out?.let { cleanAiOutput(it) }.orEmpty()
                        if (cleaned.isNotBlank()) {
                            return@withContext Triple(cleaned, "Gemini ($modelName)", null)
                        } else {
                            lastError = "Gemini が空応答を返しました"
                        }
                    } else {
                        lastError = "Gemini API キー未設定"
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "AI proofread failed via $provider", e)
                lastError = "$provider: ${e.message ?: "接続エラー"}"
            }
        }

        Triple(
            null,
            "未接続",
            lastError ?: "OpenRouter または Gemini API キーを設定してください"
        )
    }

    /**
     * 見比べ用：原文 / 軽量ルール版 / AI リライト版 をまとめて生成する。
     */
    suspend fun generateComparison(
        context: Context,
        rawText: String,
        settings: TinyAsrModelManager.Settings,
        rewriteContext: RewriteContext? = null
    ): ComparisonResult {
        if (settings.useDrivePersonalityRules) {
            withTimeoutOrNull(2_500L) {
                syncFromDriveIfNeeded(context, force = false)
            }
        }
        val effective = resolveEffectiveSettings(context, settings)
        val noHeartKws = resolveNoHeartKeywords(context, effective)
        val cleanRaw = rawText.trim()
        val ruleStyled = applyRuleStyle(cleanRaw, effective, noHeartKws)
        val t0 = SystemClock.elapsedRealtime()
        val (aiStyled, providerLabel, aiErr) = applyAiRewrite(context, cleanRaw, effective, rewriteContext)
        val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
        return ComparisonResult(
            raw = cleanRaw,
            ruleStyled = ruleStyled,
            aiStyled = aiStyled,
            aiProviderLabel = providerLabel,
            aiElapsedMs = elapsed,
            aiError = aiErr
        )
    }

    /**
     * 実運用向け：設定モードに応じて整形済みテキストを返す（AI 失敗時は確実なルール変換へ安全フォールバック）。
     */
    suspend fun styleForDelivery(
        context: Context,
        rawText: String,
        settings: TinyAsrModelManager.Settings,
        isQuickMenu: Boolean,
        rewriteContext: RewriteContext? = null
    ): String {
        val cleanRaw = rawText.trim()
        if (cleanRaw.isEmpty()) return ""
        if (isQuickMenu && !settings.personalityApplyToQuickMenu) return cleanRaw

        if (settings.useDrivePersonalityRules) {
            withTimeoutOrNull(2_500L) {
                syncFromDriveIfNeeded(context, force = false)
            }
        }
        val effective = resolveEffectiveSettings(context, settings)
        val noHeartKws = resolveNoHeartKeywords(context, effective)

        return when (effective.personalityMode) {
            TinyAsrModelManager.PersonalityMode.OFF -> cleanRaw
            TinyAsrModelManager.PersonalityMode.RULE -> applyRuleStyle(cleanRaw, effective, noHeartKws)
            TinyAsrModelManager.PersonalityMode.AI_REWRITE,
            TinyAsrModelManager.PersonalityMode.COMPARE -> {
                val (aiOut, _, _) = applyAiRewrite(context, cleanRaw, effective, rewriteContext)
                if (!aiOut.isNullOrBlank()) aiOut else applyRuleStyle(cleanRaw, effective, noHeartKws)
            }
        }
    }

    fun resolveNoHeartKeywords(
        context: Context,
        settings: TinyAsrModelManager.Settings
    ): List<String> {
        if (!settings.useDrivePersonalityRules) return DEFAULT_NO_HEART_KEYWORDS
        val cfg = loadCachedDriveConfig(context)
        return if (cfg != null && cfg.noHeartKeywords.isNotEmpty()) {
            cfg.noHeartKeywords
        } else {
            DEFAULT_NO_HEART_KEYWORDS
        }
    }

    private fun buildStructuredSystemPrompt(
        effective: TinyAsrModelManager.Settings,
        driveConfig: DriveRuleConfig?,
        rewriteContext: RewriteContext?
    ): String {
        val partnerName = rewriteContext?.characterName?.trim()?.takeIf { it.isNotEmpty() }
        val userName = rewriteContext?.userName?.trim()?.takeIf { it.isNotEmpty() }
        val sb = StringBuilder()
        sb.append("あなたは音声認識（Speech-to-Text）で入力されたユーザー発話を、指定キャラクターの口調へ言い換える専用リライターです。\n")
        sb.append("重要: 会話相手に返信したり、新しい出来事を創作したりせず、与えられた【変換する発話】の意味・意図を保ったまま口調だけを整えて、変換後のセリフ本体のみを1回出力してください。\n")

        if (partnerName != null) {
            sb.append("現在の会話相手（呼びかけ先）: ").append(partnerName).append("\n")
        }
        if (userName != null) {
            sb.append("ユーザー名: ").append(userName).append("\n")
        }

        val persona = driveConfig?.personaSummary?.takeIf { it.isNotBlank() }
        if (persona != null) {
            sb.append("\n【キャラクター口調・性格】\n")
            sb.append(replacePartnerPlaceholder(persona, partnerName)).append("\n")
        }

        val rules = driveConfig?.styleRules.orEmpty()
        if (rules.isNotEmpty()) {
            sb.append("\n【変換ルール】\n")
            for (r in rules) {
                sb.append("- ").append(replacePartnerPlaceholder(r, partnerName)).append("\n")
            }
        } else {
            val stylePrompt = effective.personalityAiPrompt.trim().ifEmpty {
                TinyAsrModelManager.DEFAULT_PERSONALITY_AI_PROMPT
            }
            sb.append("\n【スタイル指示】\n")
            sb.append(replacePartnerPlaceholder(stylePrompt, partnerName)).append("\n")
        }

        sb.append("\n説明・前置き・引用符・話者名（「ケニー「」」等）・Markdown は一切付けず、整形後のセリフ本体だけを出力してください。")
        return sb.toString()
    }

    private fun buildResolvedFewShots(
        driveConfig: DriveRuleConfig?,
        partnerName: String?
    ): List<FewShotExample> {
        val raw = driveConfig?.fewShotExamples.orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.take(8).map { ex ->
            FewShotExample(
                input = "【変換する発話】\n${ex.input}",
                output = replacePartnerPlaceholder(ex.output, partnerName)
            )
        }
    }

    private fun buildUserPayload(rawText: String, rewriteContext: RewriteContext?): String {
        val recent = rewriteContext?.recentDialogue.orEmpty().filter { it.second.isNotBlank() }.takeLast(3)
        if (recent.isEmpty()) {
            return "【変換する発話】\n$rawText"
        }
        val partnerLabel = rewriteContext?.characterName?.trim()?.takeIf { it.isNotEmpty() } ?: "相手"
        val sb = StringBuilder()
        sb.append("【直前の会話の流れ（雰囲気・文脈の参考のみ。返信はしないこと）】\n")
        for ((isUser, msg) in recent) {
            val speaker = if (isUser) "自分" else partnerLabel
            sb.append(speaker).append(": ").append(msg.replace("\n", " ").take(140)).append("\n")
        }
        sb.append("\n【変換する発話】\n").append(rawText)
        return sb.toString()
    }

    private fun replacePartnerPlaceholder(text: String, partnerName: String?): String {
        return if (!partnerName.isNullOrBlank()) {
            text.replace("{{partner}}", partnerName)
        } else {
            text.replace("{{partner}}ちゃん！", "")
                .replace("{{partner}}ちゃん", "きみ")
                .replace("{{partner}}っち", "きみ")
                .replace("{{partner}}", "きみ")
        }
    }

    private fun callOpenRouter(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        fewShots: List<FewShotExample>,
        userPayload: String,
        temperature: Double,
        maxTokens: Int
    ): String? {
        val conn = (URL("https://openrouter.ai/api/v1/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("HTTP-Referer", "https://github.com/dokurokaruto-tech/LunarTerminal")
            setRequestProperty("X-Title", "LunarTerminal")
            connectTimeout = AI_TIMEOUT_MS
            readTimeout = AI_TIMEOUT_MS
            doOutput = true
        }
        return try {
            val messages = JSONArray().apply {
                put(JSONObject().apply { put("role", "system"); put("content", systemPrompt) })
                for (ex in fewShots) {
                    put(JSONObject().apply { put("role", "user"); put("content", ex.input) })
                    put(JSONObject().apply { put("role", "assistant"); put("content", ex.output) })
                }
                put(JSONObject().apply { put("role", "user"); put("content", userPayload) })
            }
            val body = JSONObject().apply {
                put("model", modelName)
                put("messages", messages)
                put("max_tokens", maxTokens)
                put("temperature", temperature)
                put("stream", false)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().take(180)
                throw IllegalStateException("HTTP $code $err".trim())
            }
            val resp = conn.inputStream.bufferedReader().use { it.readText() }
            val choices = JSONObject(resp).optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val firstChoice = choices.getJSONObject(0)
            val msg = firstChoice.optJSONObject("message") ?: return null
            if (msg.isNull("content")) {
                val finishReason = if (firstChoice.isNull("finish_reason")) "" else firstChoice.optString("finish_reason", "")
                val refusal = if (msg.isNull("refusal")) "" else msg.optString("refusal", "")
                Log.w(TAG, "OpenRouter returned null content (finish_reason=$finishReason, refusal=$refusal)")
                return null
            }
            msg.optString("content", "").trim().takeIf {
                it.isNotEmpty() && !it.equals("null", ignoreCase = true)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun callGemini(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        fewShots: List<FewShotExample>,
        userPayload: String,
        temperature: Double,
        maxTokens: Int
    ): String? {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$encodedKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            connectTimeout = AI_TIMEOUT_MS
            readTimeout = AI_TIMEOUT_MS
            doOutput = true
        }
        return try {
            val contents = JSONArray().apply {
                for (ex in fewShots) {
                    put(
                        JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().apply { put(JSONObject().apply { put("text", ex.input) }) })
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("role", "model")
                            put("parts", JSONArray().apply { put(JSONObject().apply { put("text", ex.output) }) })
                        }
                    )
                }
                put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply { put(JSONObject().apply { put("text", userPayload) }) })
                    }
                )
            }
            val body = JSONObject().apply {
                put(
                    "systemInstruction",
                    JSONObject().apply {
                        put("parts", JSONArray().apply { put(JSONObject().apply { put("text", systemPrompt) }) })
                    }
                )
                put("contents", contents)
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", temperature)
                        put("maxOutputTokens", maxTokens)
                    }
                )
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().take(180)
                throw IllegalStateException("HTTP $code $err".trim())
            }
            val resp = conn.inputStream.bufferedReader().use { it.readText() }
            val candidates = JSONObject(resp).optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: return null
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (part.optBoolean("thought", false)) continue
                if (part.isNull("text")) continue
                val t = part.optString("text", "")
                if (t.isNotEmpty() && !t.equals("null", ignoreCase = true)) sb.append(t)
            }
            sb.toString().trim().takeIf {
                it.isNotEmpty() && !it.equals("null", ignoreCase = true)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun cleanAiOutput(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("```")) {
            s = s.substringAfter("\n", s).substringBeforeLast("```").trim()
        }
        // 万が一「ケニー「...」」のような話者ラベルが付いた場合は剥がす
        if (s.startsWith("ケニー「") && s.endsWith("」")) {
            s = s.removePrefix("ケニー「").removeSuffix("」").trim()
        }
        if ((s.startsWith("「") && s.endsWith("」")) ||
            (s.startsWith("\"") && s.endsWith("\""))
        ) {
            s = s.substring(1, s.length - 1).trim()
        }
        if (s.equals("null", ignoreCase = true) || s.equals("undefined", ignoreCase = true)) {
            return ""
        }
        return s
    }

    private fun parseReplacementPairs(raw: String): List<Pair<String, String>> {
        if (raw.isBlank()) return emptyList()
        return raw.split(",", "、", "\n")
            .mapNotNull { entry ->
                val item = entry.trim()
                if (item.isEmpty()) return@mapNotNull null
                val sep = when {
                    item.contains("→") -> "→"
                    item.contains("->") -> "->"
                    item.contains("=>") -> "=>"
                    else -> return@mapNotNull null
                }
                val from = item.substringBefore(sep).trim()
                val to = item.substringAfter(sep).trim()
                if (from.isEmpty() || to.isEmpty()) null else (from to to)
            }
    }
}
