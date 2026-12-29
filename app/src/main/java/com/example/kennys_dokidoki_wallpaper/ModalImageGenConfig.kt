package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 画像生成バックエンドの種別。
 * - PC_FORGE: 従来の自宅PC（LunarHub / Stable Diffusion Forge）
 * - MODAL_SERVERLESS: Modal サーバーレス GPU（L40S + Modal Volume）
 */
enum class ImageGenBackend(val prefValue: String, val displayLabel: String) {
    PC_FORGE("pc_forge", "PC Forge"),
    MODAL_SERVERLESS("modal_serverless", "Modal GPU (L40S)");

    companion object {
        fun fromPref(raw: String?): ImageGenBackend {
            return entries.firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) }
                ?: PC_FORGE
        }
    }
}

/** Modal Volume 上の LoRA 指定（重みとトリガーワード付き）。 */
data class ModalLoraSpec(
    val name: String,
    val weight: Float = DEFAULT_WEIGHT,
    val enabled: Boolean = true,
    val triggerWords: String = ""
) {
    fun normalized(): ModalLoraSpec = copy(
        name = name.trim(),
        weight = weight.coerceIn(MIN_WEIGHT, MAX_WEIGHT),
        triggerWords = triggerWords.trim()
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name.trim())
        put("weight", weight.coerceIn(MIN_WEIGHT, MAX_WEIGHT).toDouble())
        put("enabled", enabled)
        if (triggerWords.isNotBlank()) {
            put("trigger_words", triggerWords.trim())
        }
    }

    companion object {
        const val MIN_WEIGHT = 0.05f
        const val MAX_WEIGHT = 2.0f
        const val DEFAULT_WEIGHT = 0.8f

        fun fromJson(obj: JSONObject): ModalLoraSpec? {
            val name = obj.optString("name", "").trim()
            if (name.isEmpty()) return null
            val weight = obj.optDouble("weight", DEFAULT_WEIGHT.toDouble()).toFloat()
            val enabled = obj.optBoolean("enabled", true)
            val triggerWords = obj.optString("trigger_words", "").trim()
            return ModalLoraSpec(
                name = name,
                weight = weight.coerceIn(MIN_WEIGHT, MAX_WEIGHT),
                enabled = enabled,
                triggerWords = triggerWords
            )
        }
    }
}

/** Modal Volume (/models/checkpoints, /models/loras) から取得したカタログ情報。 */
data class ModalCatalog(
    val checkpoints: List<String> = emptyList(),
    val loras: List<String> = emptyList(),
    val gpu: String = "L40S",
    val fetchedAtMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("checkpoints", JSONArray().apply { checkpoints.forEach { put(it) } })
        put("loras", JSONArray().apply { loras.forEach { put(it) } })
        put("gpu", gpu)
        put("fetched_at_ms", fetchedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): ModalCatalog {
            val checkpoints = extractStringList(obj.optJSONArray("checkpoints"))
            val loras = extractStringList(obj.optJSONArray("loras"))
            val gpu = obj.optString("gpu", "L40S").trim().ifEmpty { "L40S" }
            val fetchedAtMs = obj.optLong("fetched_at_ms", 0L)
            return ModalCatalog(
                checkpoints = checkpoints,
                loras = loras,
                gpu = gpu,
                fetchedAtMs = fetchedAtMs
            )
        }

        private fun extractStringList(array: JSONArray?): List<String> {
            if (array == null) return emptyList()
            val result = mutableListOf<String>()
            for (i in 0 until array.length()) {
                val item = array.opt(i)
                val name = when (item) {
                    is String -> item.trim()
                    is JSONObject -> item.optString("name", item.optString("filename", "")).trim()
                    else -> ""
                }
                if (name.isNotEmpty() && name !in result) {
                    result.add(name)
                }
            }
            return result
        }
    }
}

/** Modal サーバーレス画像生成の設定スナップショット。 */
data class ModalImageGenSettings(
    val backend: ImageGenBackend = ImageGenBackend.PC_FORGE,
    val baseUrl: String = "",
    val apiToken: String = "",
    val selectedCheckpoint: String = "",
    val selectedLoras: List<ModalLoraSpec> = emptyList(),
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val autoSaveToGallery: Boolean = true
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank()

    val activeLoras: List<ModalLoraSpec>
        get() = selectedLoras.filter { it.enabled && it.name.isNotBlank() }

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 180
        const val MIN_TIMEOUT_SECONDS = 30
        const val MAX_TIMEOUT_SECONDS = 600
    }
}

/** Modal /generate レスポンスから抽出した 1 枚分のペイロード。 */
data class ModalGeneratedImagePayload(
    val base64Png: String,
    val seed: Long? = null,
    val filename: String? = null
)

/**
 * Modal サーバーレス生成の純粋ロジック（URL 正規化・ペイロード組み立て・レスポンス解析）。
 * Android 依存を持たないため JVM 単体テストで直接検証可能。
 */
object ModalImageGenProtocol {

    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    /**
     * 有効な LoRA のトリガーワードを重複しない形でプロンプト末尾へ補完する。
     */
    fun mergePromptWithLoraTriggers(basePrompt: String, loras: List<ModalLoraSpec>): String {
        val cleanBase = basePrompt.trim()
        val existingTokens = cleanBase
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toMutableSet()

        val additions = mutableListOf<String>()
        loras.filter { it.enabled && it.triggerWords.isNotBlank() }.forEach { lora ->
            lora.triggerWords.split(',').forEach { rawToken ->
                val token = rawToken.trim()
                val lowered = token.lowercase()
                if (token.isNotEmpty() && lowered !in existingTokens) {
                    existingTokens.add(lowered)
                    additions.add(token)
                }
            }
        }
        if (additions.isEmpty()) return cleanBase
        return if (cleanBase.isEmpty()) {
            additions.joinToString(", ")
        } else {
            "$cleanBase, ${additions.joinToString(", ")}"
        }
    }

    fun buildGenerateRequestJson(
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        sampler: String,
        seed: Long?,
        checkpoint: String,
        loras: List<ModalLoraSpec>,
        batchCount: Int = 1
    ): JSONObject {
        val activeLoras = loras.filter { it.enabled && it.name.isNotBlank() }.map { it.normalized() }
        val finalPrompt = mergePromptWithLoraTriggers(prompt, activeLoras)

        return JSONObject().apply {
            put("prompt", finalPrompt)
            put("negative_prompt", negativePrompt.trim())
            put("width", width.coerceIn(256, 2048))
            put("height", height.coerceIn(256, 2048))
            put("steps", steps.coerceIn(1, 100))
            put("cfg_scale", cfgScale.coerceIn(1.0f, 30.0f).toDouble())
            put("sampler", sampler.trim().ifEmpty { "Euler a" })
            put("batch_count", batchCount.coerceIn(1, 8))
            if (seed != null && seed >= 0L) {
                put("seed", seed)
            }
            if (checkpoint.isNotBlank()) {
                put("checkpoint", checkpoint.trim())
            }
            val loraArray = JSONArray()
            activeLoras.forEach { spec ->
                loraArray.put(JSONObject().apply {
                    put("name", spec.name)
                    put("weight", spec.weight.toDouble())
                })
            }
            put("loras", loraArray)
        }
    }

    fun parseCatalogJson(json: JSONObject, nowMs: Long = System.currentTimeMillis()): ModalCatalog {
        val parsed = ModalCatalog.fromJson(json)
        return if (parsed.fetchedAtMs > 0L) parsed else parsed.copy(fetchedAtMs = nowMs)
    }

    fun parseGenerateResponseJson(json: JSONObject): List<ModalGeneratedImagePayload> {
        val results = mutableListOf<ModalGeneratedImagePayload>()
        val topSeed = if (json.has("seed") && !json.isNull("seed")) json.optLong("seed", -1L).takeIf { it >= 0L } else null

        val imagesArray = json.optJSONArray("images")
        if (imagesArray != null) {
            for (i in 0 until imagesArray.length()) {
                val entry = imagesArray.opt(i)
                when (entry) {
                    is String -> {
                        val cleaned = stripDataUriPrefix(entry)
                        if (cleaned.isNotEmpty()) {
                            results.add(ModalGeneratedImagePayload(base64Png = cleaned, seed = topSeed))
                        }
                    }
                    is JSONObject -> {
                        val rawB64 = entry.optString("base64", entry.optString("image_base64", ""))
                        val cleaned = stripDataUriPrefix(rawB64)
                        if (cleaned.isNotEmpty()) {
                            val itemSeed = if (entry.has("seed") && !entry.isNull("seed")) {
                                entry.optLong("seed", -1L).takeIf { it >= 0L }
                            } else {
                                topSeed
                            }
                            val filename = entry.optString("filename", "").trim().ifEmpty { null }
                            results.add(
                                ModalGeneratedImagePayload(
                                    base64Png = cleaned,
                                    seed = itemSeed,
                                    filename = filename
                                )
                            )
                        }
                    }
                }
            }
        }

        if (results.isEmpty()) {
            val single = stripDataUriPrefix(json.optString("image_base64", json.optString("base64", "")))
            if (single.isNotEmpty()) {
                results.add(ModalGeneratedImagePayload(base64Png = single, seed = topSeed))
            }
        }
        return results
    }

    fun encodeLorasJson(loras: List<ModalLoraSpec>): String {
        val arr = JSONArray()
        loras.filter { it.name.isNotBlank() }.forEach { arr.put(it.normalized().toJson()) }
        return arr.toString()
    }

    fun decodeLorasJson(raw: String?): List<ModalLoraSpec> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<ModalLoraSpec>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                ModalLoraSpec.fromJson(obj)?.let { list.add(it) }
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun stripDataUriPrefix(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val commaIdx = trimmed.indexOf(',')
        return if (trimmed.startsWith("data:", ignoreCase = true) && commaIdx >= 0) {
            trimmed.substring(commaIdx + 1).trim()
        } else {
            trimmed
        }
    }
}

/**
 * SharedPreferences ("settings") による Modal 生成設定とカタログキャッシュの永続化ストア。
 */
object ModalImageGenStore {
    private const val PREFS_NAME = "settings"
    private const val KEY_BACKEND = "modal_gen_backend"
    private const val KEY_BASE_URL = "modal_gen_base_url"
    private const val KEY_API_TOKEN = "modal_gen_api_token"
    private const val KEY_CHECKPOINT = "modal_gen_checkpoint"
    private const val KEY_LORAS_JSON = "modal_gen_loras_json"
    private const val KEY_TIMEOUT_SEC = "modal_gen_timeout_sec"
    private const val KEY_AUTO_SAVE = "modal_gen_auto_save"
    private const val KEY_CATALOG_CACHE = "modal_gen_catalog_cache_json"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): ModalImageGenSettings {
        val p = prefs(context)
        return ModalImageGenSettings(
            backend = ImageGenBackend.fromPref(p.getString(KEY_BACKEND, null)),
            baseUrl = ModalImageGenProtocol.normalizeBaseUrl(p.getString(KEY_BASE_URL, "") ?: ""),
            apiToken = (p.getString(KEY_API_TOKEN, "") ?: "").trim(),
            selectedCheckpoint = (p.getString(KEY_CHECKPOINT, "") ?: "").trim(),
            selectedLoras = ModalImageGenProtocol.decodeLorasJson(p.getString(KEY_LORAS_JSON, null)),
            timeoutSeconds = p.getInt(KEY_TIMEOUT_SEC, ModalImageGenSettings.DEFAULT_TIMEOUT_SECONDS)
                .coerceIn(ModalImageGenSettings.MIN_TIMEOUT_SECONDS, ModalImageGenSettings.MAX_TIMEOUT_SECONDS),
            autoSaveToGallery = p.getBoolean(KEY_AUTO_SAVE, true)
        )
    }

    fun save(context: Context, settings: ModalImageGenSettings) {
        prefs(context).edit()
            .putString(KEY_BACKEND, settings.backend.prefValue)
            .putString(KEY_BASE_URL, ModalImageGenProtocol.normalizeBaseUrl(settings.baseUrl))
            .putString(KEY_API_TOKEN, settings.apiToken.trim())
            .putString(KEY_CHECKPOINT, settings.selectedCheckpoint.trim())
            .putString(KEY_LORAS_JSON, ModalImageGenProtocol.encodeLorasJson(settings.selectedLoras))
            .putInt(
                KEY_TIMEOUT_SEC,
                settings.timeoutSeconds.coerceIn(
                    ModalImageGenSettings.MIN_TIMEOUT_SECONDS,
                    ModalImageGenSettings.MAX_TIMEOUT_SECONDS
                )
            )
            .putBoolean(KEY_AUTO_SAVE, settings.autoSaveToGallery)
            .apply()
    }

    fun getBackend(context: Context): ImageGenBackend =
        ImageGenBackend.fromPref(prefs(context).getString(KEY_BACKEND, null))

    fun setBackend(context: Context, backend: ImageGenBackend) {
        prefs(context).edit().putString(KEY_BACKEND, backend.prefValue).apply()
    }

    fun isModalActive(context: Context): Boolean =
        getBackend(context) == ImageGenBackend.MODAL_SERVERLESS

    fun loadCachedCatalog(context: Context): ModalCatalog {
        val raw = prefs(context).getString(KEY_CATALOG_CACHE, null) ?: return ModalCatalog()
        return runCatching {
            ModalCatalog.fromJson(JSONObject(raw))
        }.getOrDefault(ModalCatalog())
    }

    fun saveCachedCatalog(context: Context, catalog: ModalCatalog) {
        prefs(context).edit()
            .putString(KEY_CATALOG_CACHE, catalog.toJson().toString())
            .apply()
    }

    fun buildSummaryLabel(context: Context): String {
        val s = load(context)
        val mode = if (s.backend == ImageGenBackend.MODAL_SERVERLESS) "有効" else "待機中"
        val modelPart = s.selectedCheckpoint.ifBlank { "モデル未選択" }
        val loraCount = s.activeLoras.size
        val loraPart = if (loraCount > 0) " · LoRA ${loraCount}件" else ""
        return if (s.isConfigured) {
            "$mode · $modelPart$loraPart"
        } else {
            "未設定（エンドポイントURLを登録して利用）"
        }
    }
}
