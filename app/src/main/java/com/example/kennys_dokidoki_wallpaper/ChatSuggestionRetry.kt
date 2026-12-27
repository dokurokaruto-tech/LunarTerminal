package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/**
 * 返信本文はあるのにサジェストだけ欠けたとき、会話履歴を渡して候補だけ作り直す。
 * また、最初のユーザーセリフ（最初のサジェスト）生成などの単発ヘルパー呼び出しも担う。
 *
 * - 専用のリトライモデル（OpenRouter の無料モデル等）を設定している場合はそちらを優先使用する。
 * - 未設定（空）の場合は現在チャットで使用中のメインモデルをそのまま使用する。
 * - サーバー混雑（HTTP 429/502/503/504/529 等）・空レスポンス・一時的な通信エラー時は、
 *   通常チャットと同じ「エラー時の自動再試行回数（ChatGenerationManager.getMaxAutoRetries）」設定に従って自動再試行する。
 */
internal object ChatSuggestionRetry {
    private const val TAG = "ChatSuggestionRetry"

    const val PREF_RETRY_MODEL_ID = "chat_suggest_retry_model_id"
    const val PREF_RETRY_PROVIDER_TAG = "chat_suggest_retry_provider_tag"
    const val PREF_RETRY_MODEL_LABEL = "chat_suggest_retry_model_label"

    val RETRY_SYNC_STRING_KEYS: List<String> = listOf(
        PREF_RETRY_MODEL_ID,
        PREF_RETRY_PROVIDER_TAG,
        PREF_RETRY_MODEL_LABEL
    )

    private const val HTTP_OK = 200
    private const val MAX_RETRY_HISTORY_MESSAGES = 4
    private const val SUGGEST_RETRY_MAX_TOKENS = 2048
    private const val DEFAULT_HELPER_MAX_TOKENS = 2048
    private const val MAX_REASONING_FALLBACK_TOKENS = 4096
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val MAX_RETRY_DELAY_MS = 15_000L
    private val RETRY_BACKOFFS_MS = longArrayOf(2_000L, 4_000L, 7_000L)

    @Volatile
    var lastFailureReason: String? = null
        private set

    private const val RETRY_INSTRUCTION =
        "直前のアシスタント発言に対する「ユーザー本人の次の返信候補（A・B・Cの3案）」だけを作成してください。\n" +
            "厳守事項：\n" +
            "- 返信本文・前置き・解説・コードブロック（```）は一切書かず、<<<SUGGESTIONS>>> 〜 <<</SUGGESTIONS>>> のみ出力すること。\n" +
            "- A: / B: / C: はすべてカギ括弧なし・ユーザー視点の自然な直接セリフのみ（キャラ視点・行動説明・丸括弧の心の声は禁止）。\n" +
            "- システム指示にある文字数指定や3属性ルール（A/B/C）がある場合は必ず従うこと。"

    fun getRetryModelId(prefs: SharedPreferences): String =
        prefs.getString(PREF_RETRY_MODEL_ID, null)?.trim().orEmpty()

    fun getRetryProviderTag(prefs: SharedPreferences): String? =
        prefs.getString(PREF_RETRY_PROVIDER_TAG, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun getRetryModelLabel(prefs: SharedPreferences): String =
        prefs.getString(PREF_RETRY_MODEL_LABEL, null)?.trim().orEmpty()

    fun saveRetryModel(
        prefs: SharedPreferences,
        modelId: String?,
        providerTag: String? = null,
        label: String? = null
    ) {
        val cleanId = modelId?.trim().orEmpty()
        val cleanTag = if (cleanId.isEmpty()) "" else providerTag?.trim().orEmpty()
        val cleanLabel = if (cleanId.isEmpty()) "" else label?.trim().orEmpty()
        prefs.edit()
            .putString(PREF_RETRY_MODEL_ID, cleanId)
            .putString(PREF_RETRY_PROVIDER_TAG, cleanTag)
            .putString(PREF_RETRY_MODEL_LABEL, cleanLabel)
            .apply()
    }

    fun formatRetryModelSummary(prefs: SharedPreferences): String {
        val id = getRetryModelId(prefs)
        if (id.isEmpty()) return "メインモデルと同じ（デフォルト）"
        val label = getRetryModelLabel(prefs).ifBlank { id }
        val tag = getRetryProviderTag(prefs)
        return if (tag != null) "$label [$tag]" else label
    }

    /** 失敗時は null。専用リトライモデルが設定されていればそちらを使用する。 */
    suspend fun generate(
        context: Context,
        systemPrompt: String,
        history: List<ChatNode>,
        rules: String,
        onRetryProgress: ((reason: String, attempt: Int, maxRetries: Int) -> Unit)? = null
    ): String? {
        val cleanedHistory = history.takeLast(MAX_RETRY_HISTORY_MESSAGES).map { node ->
            val cleanedText = if (node.isUser) {
                node.text
            } else {
                ChatReplyLengthPolicy.stripPartTags(ChatSuggestionParser.visibleText(node.text))
            }
            node.copy(text = cleanedText)
        }
        return generateRaw(
            context = context,
            systemPrompt = systemPrompt.trim() + "\n\n" + rules.trim(),
            history = cleanedHistory,
            request = RETRY_INSTRUCTION,
            maxTokens = SUGGEST_RETRY_MAX_TOKENS,
            useRetryModelOverride = true,
            onRetryProgress = onRetryProgress
        )
    }

    /** Runs a one-off text request through the currently selected cloud/local engine (or retry model override). */
    suspend fun generateRaw(
        context: Context,
        systemPrompt: String,
        history: List<ChatNode>,
        request: String,
        maxTokens: Int = DEFAULT_HELPER_MAX_TOKENS,
        useRetryModelOverride: Boolean = false,
        onRetryProgress: ((reason: String, attempt: Int, maxRetries: Int) -> Unit)? = null
    ): String? {
        lastFailureReason = null
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        val hasRetryOverride = useRetryModelOverride && getRetryModelId(prefs).isNotEmpty()
        val messages = history.map { it.copy() } + ChatNode(text = request, isUser = true)
        return try {
            if (!hasRetryOverride && engine == "LOCAL") {
                local(prefs, systemPrompt, messages)
            } else {
                cloud(context, systemPrompt, messages, maxTokens, useRetryModelOverride, onRetryProgress)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "generateRaw failed: ${error.message}", error)
            if (lastFailureReason == null) {
                lastFailureReason = "通信エラー"
            }
            null
        }
    }

    fun parse(raw: String?): ChatSuggestionParser.Result? {
        if (raw.isNullOrBlank()) {
            return null
        }
        val parsed = ChatSuggestionParser.parse(raw)
        return parsed.takeIf { it.hasSuggestions }
    }

    private fun isRetryableHttpCode(code: Int): Boolean =
        code == 408 || code == 429 || code == 500 || code == 502 || code == 503 || code == 504 || code == 529

    private fun formatHttpReason(code: Int): String = when (code) {
        429 -> "レート制限 (HTTP 429)"
        502, 503, 504, 529 -> "サーバー混雑 (HTTP $code)"
        408, 500 -> "サーバー一時エラー (HTTP $code)"
        else -> "HTTP $code"
    }

    private fun isRetryableErrorMessage(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("rate limit") ||
            lower.contains("overloaded") ||
            lower.contains("capacity") ||
            lower.contains("temporarily unavailable") ||
            lower.contains("busy") ||
            lower.contains("timeout")
    }

    private suspend fun cloud(
        context: Context,
        system: String,
        messages: List<ChatNode>,
        maxTokens: Int,
        useRetryModelOverride: Boolean,
        onRetryProgress: ((reason: String, attempt: Int, maxRetries: Int) -> Unit)?
    ): String? = withContext<String?>(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val retryModelId = if (useRetryModelOverride) getRetryModelId(prefs) else ""
        val retryProviderTag = if (useRetryModelOverride) getRetryProviderTag(prefs) else null
        val useOpenRouterOverride = retryModelId.isNotEmpty()
        val provider = if (useOpenRouterOverride) {
            "OPENROUTER"
        } else {
            prefs.getString("chat_cloud_provider", "GROK") ?: "GROK"
        }

        val apiKey: String
        val apiUrl: String
        val model: String
        if (provider == "OPENROUTER") {
            apiKey = OpenRouterManager.getActiveApiKey(context) ?: run {
                lastFailureReason = "APIキー未設定"
                return@withContext null
            }
            apiUrl = "https://openrouter.ai/api/v1/chat/completions"
            model = if (useOpenRouterOverride) {
                retryModelId
            } else {
                prefs.getString("chat_openrouter_model", null) ?: run {
                    lastFailureReason = "モデル未選択"
                    return@withContext null
                }
            }
        } else {
            var key = prefs.getString("xai_api_key", "")?.trim().orEmpty()
            if (key.isEmpty()) {
                lastFailureReason = "APIキー未設定"
                return@withContext null
            }
            if (!key.startsWith("xai-")) key = "xai-$key"
            apiKey = key
            apiUrl = "https://api.x.ai/v1/chat/completions"
            model = "grok-2-1212"
        }

        val maxAutoRetries = ChatGenerationManager.getMaxAutoRetries(context)
        var stripReasoningParam = false
        var reasoningFallbackUsed = false
        var currentMaxTokens = maxTokens.coerceAtLeast(DEFAULT_HELPER_MAX_TOKENS)
        var retryAttempt = 0

        while (retryAttempt <= maxAutoRetries) {
            val body = JSONObject().apply {
                put("model", model)
                put("stream", false)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", system))
                    messages.forEach {
                        put(JSONObject().put("role", if (it.isUser) "user" else "assistant").put("content", it.text))
                    }
                })
                if (provider == "OPENROUTER") {
                    put("max_tokens", currentMaxTokens)
                    if (useOpenRouterOverride) {
                        if (!retryProviderTag.isNullOrBlank()) {
                            put("provider", JSONObject().apply {
                                put("order", JSONArray().put(retryProviderTag))
                                put("allow_fallbacks", true)
                            })
                        }
                    } else {
                        OpenRouterRouting.apply(prefs, model, this)
                    }
                    if (!stripReasoningParam) {
                        ChatReasoningPolicy.applyOpenRouter(
                            prefs,
                            model,
                            this,
                            ChatReasoningPolicy.RequestPurpose.BACKGROUND_HELPER
                        )
                    }
                }
            }
            val sentReasoningParam = body.has("reasoning")

            var retryReason: String? = null
            var retryAfterMs: Long? = null

            val conn = URL(apiUrl).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.requestMethod = "POST"
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
                conn.setRequestProperty("Content-Type", "application/json")
                if (provider == "OPENROUTER") {
                    conn.setRequestProperty("HTTP-Referer", "https://github.com/example/android-toolkits")
                    conn.setRequestProperty("X-Title", "Android Toolkits")
                }
                conn.doOutput = true
                OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }

                val code = conn.responseCode
                if (code != HTTP_OK) {
                    val errText = runCatching {
                        conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    }.getOrDefault("")
                    Log.w(TAG, "cloud retry=$retryAttempt/$maxAutoRetries failed HTTP $code model=$model err=${errText.take(300)}")

                    // 推論必須モデルが reasoning.enabled=false を拒否した場合は自動再試行回数を消費せず外して再送
                    if (provider == "OPENROUTER" &&
                        (code == 400 || code == 422) &&
                        sentReasoningParam &&
                        !stripReasoningParam &&
                        !reasoningFallbackUsed
                    ) {
                        stripReasoningParam = true
                        reasoningFallbackUsed = true
                        currentMaxTokens = currentMaxTokens.coerceAtLeast(MAX_REASONING_FALLBACK_TOKENS)
                        continue
                    }

                    val reason = formatHttpReason(code)
                    val retryHeaderSec = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                    if (retryHeaderSec != null && retryHeaderSec in 1L..15L) {
                        retryAfterMs = (retryHeaderSec * 1000L).coerceIn(500L, MAX_RETRY_DELAY_MS)
                    }
                    if (isRetryableHttpCode(code) && retryAttempt < maxAutoRetries) {
                        retryReason = reason
                    } else {
                        val retryNote = if (retryAttempt > 0) "（自動再試行${retryAttempt}回後）" else ""
                        lastFailureReason = "$reason$retryNote"
                        return@withContext null
                    }
                } else {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val root = JSONObject(text)
                    val choice = root.optJSONArray("choices")?.optJSONObject(0)
                    if (choice == null && root.has("error")) {
                        val errObj = root.optJSONObject("error")
                        val errCode = errObj?.optInt("code", 0) ?: 0
                        val errMsg = errObj?.optString("message", "").orEmpty()
                        Log.w(TAG, "cloud retry=$retryAttempt/$maxAutoRetries body error code=$errCode model=$model msg=${errMsg.take(200)}")
                        val reason = when {
                            errCode != 0 -> formatHttpReason(errCode)
                            errMsg.isNotBlank() -> "サーバー混雑"
                            else -> "空レスポンス"
                        }
                        if ((isRetryableHttpCode(errCode) || isRetryableErrorMessage(errMsg)) && retryAttempt < maxAutoRetries) {
                            retryReason = reason
                        } else {
                            val retryNote = if (retryAttempt > 0) "（自動再試行${retryAttempt}回後）" else ""
                            lastFailureReason = "$reason$retryNote"
                            return@withContext null
                        }
                    } else {
                        val finishReason = choice?.optString("finish_reason", "").orEmpty()
                        val msgObj = choice?.optJSONObject("message")
                        val rawContent = if (msgObj == null || msgObj.isNull("content")) {
                            ""
                        } else {
                            msgObj.optString("content", "")
                        }
                        val cleaned = ChatReasoningPolicy.stripThinkBlocks(rawContent).trim()
                        if (cleaned.isNotEmpty()) {
                            if (provider == "OPENROUTER") {
                                OpenRouterManager.countFreeUsage(context, apiKey, model)
                            }
                            lastFailureReason = null
                            return@withContext cleaned
                        }

                        Log.w(
                            TAG,
                            "cloud retry=$retryAttempt/$maxAutoRetries empty content model=$model finish_reason=$finishReason max_tokens=$currentMaxTokens"
                        )
                        val reason = if (finishReason == "length") "思考上限で本文が空" else "空レスポンス"
                        if (retryAttempt < maxAutoRetries) {
                            currentMaxTokens = MAX_REASONING_FALLBACK_TOKENS
                            if (sentReasoningParam && !stripReasoningParam) {
                                stripReasoningParam = true
                            }
                            retryReason = reason
                        } else {
                            val retryNote = if (retryAttempt > 0) "（自動再試行${retryAttempt}回後）" else ""
                            lastFailureReason = "$reason$retryNote"
                            return@withContext null
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "cloud retry=$retryAttempt/$maxAutoRetries exception model=$model: ${error.message}")
                val reason = "通信エラー (${error.javaClass.simpleName})"
                if (retryAttempt < maxAutoRetries) {
                    retryReason = reason
                } else {
                    val retryNote = if (retryAttempt > 0) "（自動再試行${retryAttempt}回後）" else ""
                    lastFailureReason = "$reason$retryNote"
                    return@withContext null
                }
            } finally {
                conn.disconnect()
            }

            if (retryReason != null && retryAttempt < maxAutoRetries) {
                val waitMs = retryAfterMs ?: RETRY_BACKOFFS_MS[retryAttempt.coerceAtMost(RETRY_BACKOFFS_MS.lastIndex)]
                val nextAttempt = retryAttempt + 1
                lastFailureReason = retryReason
                onRetryProgress?.invoke(retryReason, nextAttempt, maxAutoRetries)
                retryAttempt = nextAttempt
                delay(waitMs)
            } else {
                return@withContext null
            }
        }
        null
    }

    private suspend fun local(
        prefs: SharedPreferences,
        system: String,
        messages: List<ChatNode>
    ): String? {
        if (!LlmInferenceEngine.isModelLoaded()) {
            lastFailureReason = "ローカルモデル未読込"
            return null
        }
        val basePrompt = LlmInferenceEngine.buildChatPrompt(system, messages)
        val prompt = ChatReasoningPolicy.applyLocalPrompt(
            basePrompt,
            LlmInferenceEngine.loadedModelName,
            ChatReasoningPolicy.Mode.fromPrefs(prefs)
        )
        return suspendCancellableCoroutine { cont ->
            val sb = StringBuilder()
            CoroutineScope(Dispatchers.IO).launch {
                LlmInferenceEngine.generate(
                    prompt = prompt,
                    onToken = { sb.append(it) },
                    onComplete = {
                        if (cont.isActive) {
                            cont.resume(ChatReasoningPolicy.stripThinkBlocks(sb.toString()))
                        }
                    },
                    onError = {
                        lastFailureReason = "ローカル推論エラー"
                        if (cont.isActive) {
                            cont.resume(null)
                        }
                    }
                )
            }
        }
    }
}
