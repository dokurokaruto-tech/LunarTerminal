package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * TinyASR の認識結果に対して「語尾・絵文字・口調」の後処理を行うハイブリッドスタイリスト。
 * - 軽量ルール変換（完全オフライン・0ms）
 * - AI リライト（OpenRouter / Gemini API のみ使用。xAI は一切使用しない）
 * - 両方を並べて比較する見比べモード
 */
internal object TinyAsrPersonalityStylist {
    private const val TAG = "TinyAsrStylist"
    private const val DEFAULT_OPENROUTER_MODEL = "deepseek/deepseek-v4-flash:free"
    private const val AI_TIMEOUT_MS = 12_000

    data class ComparisonResult(
        val raw: String,
        val ruleStyled: String,
        val aiStyled: String?,
        val aiProviderLabel: String,
        val aiElapsedMs: Long,
        val aiError: String?
    )

    /**
     * 完全オフライン・0ms の軽量ルール変換。
     * 「前→後」のカンマ区切りルールを文末・句点前に適用し、必要なら文末絵文字を添える。
     */
    fun applyRuleStyle(
        rawText: String,
        settings: TinyAsrModelManager.Settings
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

        // 2) 複文（句点区切り）の中間の語尾にも適用
        for ((from, to) in sortedPairs) {
            if (from.isNotEmpty()) {
                body = body.replace("$from。", "$to。")
            }
        }

        // 語尾置換後の末尾にすでに記号や絵文字がある場合は元の句点を重ねない
        val endsWithSymbol = body.isNotEmpty() && (
            body.endsWith("♡") || body.endsWith("❤") || body.endsWith("❤️") ||
                body.endsWith("💕") || body.endsWith("✨") || body.endsWith("！") ||
                body.endsWith("!") || body.endsWith("？") || body.endsWith("?") ||
                body.endsWith("。")
            )
        text = if (endsWithSymbol || (replacedAtEnd && trailingPunct == "。")) {
            body
        } else {
            body + trailingPunct
        }

        // 3) 文末絵文字・ハート付与
        val ending = settings.personalityRuleEnding.trim()
        if (ending.isNotEmpty() && ending != "なし") {
            val alreadyHasHeartOrEmoji = text.endsWith(ending) ||
                text.endsWith("♡") || text.endsWith("💕") || text.endsWith("❤️") || text.endsWith("✨")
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
     * OpenRouter または Gemini API を使って自然リライトする（xAI は一切使用しない）。
     */
    suspend fun applyAiRewrite(
        context: Context,
        rawText: String,
        settings: TinyAsrModelManager.Settings
    ): Triple<String?, String, String?> = withContext(Dispatchers.IO) {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return@withContext Triple("", "空テキスト", null)

        val stylePrompt = settings.personalityAiPrompt.trim().ifEmpty {
            TinyAsrModelManager.DEFAULT_PERSONALITY_AI_PROMPT
        }
        val systemPrompt = buildString {
            append("あなたは音声入力テキストの口調リライターです。")
            append("ユーザーの発話内容・意味・固有名詞は一切変えず、以下のスタイル指示に沿って自然な日本語へ軽く整えてください。")
            append("説明や前置き、引用符、Markdown は一切付けず、整形後のテキスト本体だけを1回出力してください。\n")
            append("スタイル指示: ").append(stylePrompt)
        }

        val providersToTry: List<String> = when (settings.personalityAiProvider) {
            TinyAsrModelManager.AiRewriteProvider.OPENROUTER_FIRST -> listOf("OPENROUTER", "GEMINI")
            TinyAsrModelManager.AiRewriteProvider.GEMINI_FIRST -> listOf("GEMINI", "OPENROUTER")
            TinyAsrModelManager.AiRewriteProvider.OPENROUTER_ONLY -> listOf("OPENROUTER")
            TinyAsrModelManager.AiRewriteProvider.GEMINI_ONLY -> listOf("GEMINI")
        }

        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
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
                            userText = trimmed
                        )
                        if (!out.isNullOrBlank()) {
                            runCatching { OpenRouterManager.countFreeUsage(context, apiKey, modelName) }
                            val shortModel = modelName.substringAfterLast("/").substringBefore(":")
                            return@withContext Triple(cleanAiOutput(out), "OpenRouter ($shortModel)", null)
                        }
                    } else {
                        lastError = "OpenRouter API キー未設定"
                    }
                } else if (provider == "GEMINI") {
                    val geminiKey = settings.geminiApiKey.trim()
                    if (geminiKey.isNotEmpty()) {
                        val modelName = settings.geminiStyleModel.trim()
                            .removePrefix("models/")
                            .ifBlank { TinyAsrModelManager.DEFAULT_GEMINI_STYLE_MODEL }
                        val out = callGemini(
                            apiKey = geminiKey,
                            modelName = modelName,
                            systemPrompt = systemPrompt,
                            userText = trimmed
                        )
                        if (!out.isNullOrBlank()) {
                            return@withContext Triple(cleanAiOutput(out), "Gemini ($modelName)", null)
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

        // ローカル LLM がロード済みなら完全オフラインでフォールバック
        if (LlmInferenceEngine.isModelLoaded()) {
            try {
                val fullPrompt = "$systemPrompt\n\n元の発話:\n$trimmed\n\n整形後:"
                val sb = StringBuilder()
                LlmInferenceEngine.generate(
                    prompt = fullPrompt,
                    onToken = { sb.append(it) },
                    onComplete = {},
                    onError = { lastError = "ローカルLLM: $it" }
                )
                val out = cleanAiOutput(sb.toString())
                if (out.isNotBlank()) {
                    return@withContext Triple(out, "ローカル LLM", null)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Local LLM rewrite failed", e)
                lastError = "ローカルLLM: ${e.message ?: "推論エラー"}"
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
        settings: TinyAsrModelManager.Settings
    ): ComparisonResult {
        val cleanRaw = rawText.trim()
        val ruleStyled = applyRuleStyle(cleanRaw, settings)
        val t0 = SystemClock.elapsedRealtime()
        val (aiStyled, providerLabel, aiErr) = applyAiRewrite(context, cleanRaw, settings)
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
     * 実運用向け：設定モードに応じて整形済みテキストを返す（AI 失敗時はルール変換へ安全フォールバック）。
     */
    suspend fun styleForDelivery(
        context: Context,
        rawText: String,
        settings: TinyAsrModelManager.Settings,
        isQuickMenu: Boolean
    ): String {
        val cleanRaw = rawText.trim()
        if (cleanRaw.isEmpty()) return ""
        if (isQuickMenu && !settings.personalityApplyToQuickMenu) return cleanRaw

        return when (settings.personalityMode) {
            TinyAsrModelManager.PersonalityMode.OFF -> cleanRaw
            TinyAsrModelManager.PersonalityMode.RULE -> applyRuleStyle(cleanRaw, settings)
            TinyAsrModelManager.PersonalityMode.AI_REWRITE,
            TinyAsrModelManager.PersonalityMode.COMPARE -> {
                val (aiOut, _, _) = applyAiRewrite(context, cleanRaw, settings)
                if (!aiOut.isNullOrBlank()) aiOut else applyRuleStyle(cleanRaw, settings)
            }
        }
    }

    private fun callOpenRouter(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userText: String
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
                put(JSONObject().apply { put("role", "user"); put("content", userText) })
            }
            val body = JSONObject().apply {
                put("model", modelName)
                put("messages", messages)
                put("max_tokens", 256)
                put("temperature", 0.5)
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
            choices.getJSONObject(0).optJSONObject("message")?.optString("content")
        } finally {
            conn.disconnect()
        }
    }

    private fun callGemini(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        userText: String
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
            val body = JSONObject().apply {
                put(
                    "systemInstruction",
                    JSONObject().apply {
                        put("parts", JSONArray().apply { put(JSONObject().apply { put("text", systemPrompt) }) })
                    }
                )
                put(
                    "contents",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("role", "user")
                                put("parts", JSONArray().apply { put(JSONObject().apply { put("text", userText) }) })
                            }
                        )
                    }
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.5)
                        put("maxOutputTokens", 256)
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
                val t = parts.getJSONObject(i).optString("text", "")
                if (t.isNotEmpty()) sb.append(t)
            }
            sb.toString().takeIf { it.isNotBlank() }
        } finally {
            conn.disconnect()
        }
    }

    private fun cleanAiOutput(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("```")) {
            s = s.substringAfter("\n", s).substringBeforeLast("```").trim()
        }
        if ((s.startsWith("「") && s.endsWith("」")) ||
            (s.startsWith("\"") && s.endsWith("\""))
        ) {
            s = s.substring(1, s.length - 1).trim()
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
