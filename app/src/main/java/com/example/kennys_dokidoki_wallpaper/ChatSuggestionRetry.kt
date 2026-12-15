package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
 *
 * - 専用のリトライモデル（OpenRouter の無料モデル等）を設定している場合はそちらを優先使用する。
 * - 未設定（空）の場合は現在チャットで使用中のメインモデルをそのまま使用する。
 */
internal object ChatSuggestionRetry {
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
    private const val SUGGEST_RETRY_MAX_TOKENS = 1024
    private const val DEFAULT_HELPER_MAX_TOKENS = 512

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
        rules: String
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
            useRetryModelOverride = true
        )
    }

    /** Runs a one-off text request through the currently selected cloud/local engine (or retry model override). */
    suspend fun generateRaw(
        context: Context,
        systemPrompt: String,
        history: List<ChatNode>,
        request: String,
        maxTokens: Int = DEFAULT_HELPER_MAX_TOKENS,
        useRetryModelOverride: Boolean = false
    ): String? {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        val hasRetryOverride = useRetryModelOverride && getRetryModelId(prefs).isNotEmpty()
        val messages = history.map { it.copy() } + ChatNode(text = request, isUser = true)
        return runCatching {
            if (!hasRetryOverride && engine == "LOCAL") {
                local(prefs, systemPrompt, messages)
            } else {
                cloud(context, systemPrompt, messages, maxTokens, useRetryModelOverride)
            }
        }.getOrNull()
    }

    fun parse(raw: String?): ChatSuggestionParser.Result? {
        if (raw.isNullOrBlank()) {
            return null
        }
        val parsed = ChatSuggestionParser.parse(raw)
        return parsed.takeIf { it.hasSuggestions }
    }

    private suspend fun cloud(
        context: Context,
        system: String,
        messages: List<ChatNode>,
        maxTokens: Int,
        useRetryModelOverride: Boolean
    ): String? = withContext(Dispatchers.IO) {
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
            apiKey = OpenRouterManager.getActiveApiKey(context) ?: return@withContext null
            apiUrl = "https://openrouter.ai/api/v1/chat/completions"
            model = if (useOpenRouterOverride) {
                retryModelId
            } else {
                prefs.getString("chat_openrouter_model", null) ?: return@withContext null
            }
        } else {
            var key = prefs.getString("xai_api_key", "")?.trim().orEmpty()
            if (key.isEmpty()) return@withContext null
            if (!key.startsWith("xai-")) key = "xai-$key"
            apiKey = key
            apiUrl = "https://api.x.ai/v1/chat/completions"
            model = "grok-2-1212"
        }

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
                put("max_tokens", maxTokens)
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
                ChatReasoningPolicy.applyOpenRouter(
                    prefs,
                    model,
                    this,
                    ChatReasoningPolicy.RequestPurpose.BACKGROUND_HELPER
                )
            }
        }

        val conn = URL(apiUrl).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }
            if (conn.responseCode != HTTP_OK) return@withContext null

            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val content = JSONObject(text).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            if (provider == "OPENROUTER" && content.isNotEmpty()) {
                OpenRouterManager.countFreeUsage(context, apiKey, model)
            }
            ChatReasoningPolicy.stripThinkBlocks(content)
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun local(
        prefs: SharedPreferences,
        system: String,
        messages: List<ChatNode>
    ): String? {
        if (!LlmInferenceEngine.isModelLoaded()) {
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
                        if (cont.isActive) {
                            cont.resume(null)
                        }
                    }
                )
            }
        }
    }
}
