package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 画像生成バックエンドの種別。
 * - PC_FORGE: 従来の自宅PC（LunarHub / Stable Diffusion Forge）
 * - MODAL_SERVERLESS: Modal サーバーレス GPU（L40S + Modal Volume）
 */
/** Modal サーバーレス GPU の選択ティア（単価・VRAM・安全並列上限）。 */
enum class ModalGpuTier(
    val apiValue: String,
    val displayLabel: String,
    val shortBadge: String,
    val vramGb: Int,
    val maxSafeParallel: Int,
    val usdPerSec: Double,
    val hourlyHint: String
) {
    T4("T4", "T4 (16GB・最安)", "T4", 16, 1, 0.000150, "約$0.54/h"),
    L4("L4", "L4 (24GB・節約)", "L4", 24, 2, 0.000206, "約$0.74/h"),
    A10G("A10G", "A10G (24GB・定番)", "A10G", 24, 2, 0.000275, "約$0.99/h"),
    L40S("L40S", "L40S (48GB・標準)", "L40S", 48, 4, 0.000553, "約$1.99/h"),
    A100_40GB("A100-40GB", "A100 40GB", "A100-40", 40, 4, 0.000608, "約$2.19/h"),
    A100_80GB("A100-80GB", "A100 80GB", "A100-80", 80, 8, 0.000747, "約$2.69/h"),
    RTX_PRO_6000("RTX-PRO-6000", "RTX PRO 6000 (96GB)", "PRO6000", 96, 8, 0.000942, "約$3.39/h"),
    H100("H100", "H100 SXM5 (80GB)", "H100", 80, 8, 0.001192, "約$4.29/h"),
    H200("H200", "H200 SXM (141GB)", "H200", 141, 16, 0.001386, "約$4.99/h"),
    B200("B200", "B200 (192GB・爆速)", "B200", 192, 16, 0.002081, "約$7.49/h"),
    B300("B300", "B300 Ultra (288GB)", "B300", 288, 16, 0.002497, "約$8.99/h");

    companion object {
        fun fromApi(raw: String?): ModalGpuTier {
            val cleaned = raw?.trim()?.uppercase()?.replace(" ", "-") ?: return L40S
            return when (cleaned) {
                "A10" -> A10G
                "A100", "A100-40" -> A100_40GB
                "A100-80" -> A100_80GB
                "RTXPRO6000", "PRO6000" -> RTX_PRO_6000
                "H100!" -> H100
                "B200+" -> B200
                else -> entries.firstOrNull { it.apiValue.equals(cleaned, ignoreCase = true) } ?: L40S
            }
        }
    }
}

enum class ImageGenBackend(val prefValue: String, val displayLabel: String) {
    PC_FORGE("pc_forge", "PC Forge"),
    MODAL_SERVERLESS("modal_serverless", "Modal GPU"),
    COLAB_BRIDGE("colab_bridge", "Colab GPU");

    companion object {
        fun fromPref(raw: String?): ImageGenBackend {
            return entries.firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) }
                ?: PC_FORGE
        }
    }
}

/** 並列バッチ内のランダム抽選ルール。 */
enum class ModalBatchRandomMode(val prefValue: String, val displayLabel: String) {
    EACH_RANDOM("each_random", "各枚ランダム"),
    SAME_DRAW("same_draw", "同じ抽選でシード違い");

    companion object {
        fun fromPref(raw: String?): ModalBatchRandomMode {
            return entries.firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) }
                ?: EACH_RANDOM
        }
    }
}

/** クラウド生成ボタンの動作モード。 */
enum class ModalGenTriggerMode(val prefValue: String, val displayLabel: String) {
    GACHA_TAP("gacha_tap", "連打キュー"),
    STANDARD_BATCH("standard_batch", "通常バッチ");

    companion object {
        fun fromPref(raw: String?): ModalGenTriggerMode {
            return entries.firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) }
                ?: GACHA_TAP
        }
    }
}

/** クラウドGPUの生成効率テレメトリ（端末内集計）。 */
data class ModalEfficiencyStats(
    val totalImages: Int = 0,
    val totalBatches: Int = 0,
    val warmBatches: Int = 0,
    val totalGpuSec: Double = 0.0,
    val totalInferenceSec: Double = 0.0,
    val lastElapsedSec: Double = 0.0,
    val lastInferenceSec: Double = 0.0,
    val lastModelLoadSec: Double = 0.0,
    val lastBatchSize: Int = 0,
    val lastWasColdStart: Boolean = false,
    val lastFinishedAtMs: Long = 0L,
    val warmTtlSec: Int = 120,
    val totalEstimatedCostUsd: Double = 0.0,
    val lastGpuTier: String = "L40S",
    val hasExplicitCostTracking: Boolean = false
) {
    val estimatedCostUsd: Double
        get() = if (hasExplicitCostTracking || totalEstimatedCostUsd > 0.0) {
            totalEstimatedCostUsd
        } else {
            totalGpuSec * L40S_USD_PER_SEC
        }

    val avgSecPerImage: Double
        get() = if (totalImages > 0) totalGpuSec / totalImages.toDouble() else 0.0

    val warmHitRatePct: Int
        get() = if (totalBatches > 0) ((warmBatches.toDouble() / totalBatches.toDouble()) * 100.0).toInt().coerceIn(0, 100) else 0

    val monthlyFreeCreditPct: Double
        get() = ((estimatedCostUsd / MONTHLY_FREE_CREDIT_USD) * 100.0).coerceIn(0.0, 100.0)

    fun toJson(): JSONObject = JSONObject().apply {
        put("totalImages", totalImages)
        put("totalBatches", totalBatches)
        put("warmBatches", warmBatches)
        put("totalGpuSec", totalGpuSec)
        put("totalInferenceSec", totalInferenceSec)
        put("lastElapsedSec", lastElapsedSec)
        put("lastInferenceSec", lastInferenceSec)
        put("lastModelLoadSec", lastModelLoadSec)
        put("lastBatchSize", lastBatchSize)
        put("lastWasColdStart", lastWasColdStart)
        put("lastFinishedAtMs", lastFinishedAtMs)
        put("warmTtlSec", warmTtlSec)
        put("totalEstimatedCostUsd", totalEstimatedCostUsd)
        put("lastGpuTier", lastGpuTier)
        put("hasExplicitCostTracking", hasExplicitCostTracking)
        put("estimatedCostUsd", estimatedCostUsd)
        put("avgSecPerImage", avgSecPerImage)
        put("warmHitRatePct", warmHitRatePct)
        put("monthlyFreeCreditPct", monthlyFreeCreditPct)
    }

    companion object {
        const val L40S_USD_PER_SEC = 0.000542
        const val MONTHLY_FREE_CREDIT_USD = 30.0

        fun fromJson(obj: JSONObject): ModalEfficiencyStats = ModalEfficiencyStats(
            totalImages = obj.optInt("totalImages", 0).coerceAtLeast(0),
            totalBatches = obj.optInt("totalBatches", 0).coerceAtLeast(0),
            warmBatches = obj.optInt("warmBatches", 0).coerceAtLeast(0),
            totalGpuSec = obj.optDouble("totalGpuSec", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            totalInferenceSec = obj.optDouble("totalInferenceSec", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            lastElapsedSec = obj.optDouble("lastElapsedSec", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            lastInferenceSec = obj.optDouble("lastInferenceSec", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            lastModelLoadSec = obj.optDouble("lastModelLoadSec", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            lastBatchSize = obj.optInt("lastBatchSize", 0).coerceAtLeast(0),
            lastWasColdStart = obj.optBoolean("lastWasColdStart", false),
            lastFinishedAtMs = obj.optLong("lastFinishedAtMs", 0L),
            warmTtlSec = obj.optInt("warmTtlSec", 120).coerceIn(15, 600),
            totalEstimatedCostUsd = obj.optDouble("totalEstimatedCostUsd", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            lastGpuTier = obj.optString("lastGpuTier", "L40S").ifBlank { "L40S" },
            hasExplicitCostTracking = obj.optBoolean("hasExplicitCostTracking", false)
        )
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

/** Modal / Colab クラウド画像生成の設定スナップショット。 */
data class ModalImageGenSettings(
    val backend: ImageGenBackend = ImageGenBackend.PC_FORGE,
    val baseUrl: String = "",
    val apiToken: String = "",
    val selectedCheckpoint: String = "",
    val selectedLoras: List<ModalLoraSpec> = emptyList(),
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val autoSaveToGallery: Boolean = true,
    val parallelBatchSize: Int = 4,
    val batchRandomMode: ModalBatchRandomMode = ModalBatchRandomMode.EACH_RANDOM,
    val triggerMode: ModalGenTriggerMode = ModalGenTriggerMode.GACHA_TAP,
    val localBaselineSecPerImage: Float = 18.0f,
    val idleShutdownSeconds: Int = 60,
    val gpuTier: ModalGpuTier = ModalGpuTier.L40S,
    val colabSharedFolderId: String = "",
    val colabEndpointUrl: String = "",
    val colabApiToken: String = "",
    val colabGpuLabel: String = "A100-40GB",
    val colabPreferredGpu: String = "A100",
    val colabIdleTimeoutSec: Int = ColabBridgePolicy.DEFAULT_IDLE_TIMEOUT_SEC,
    val colabEndpointStatus: String = "stopped",
    val colabCcuBalance: Double = -1.0,
    val colabEndpointUpdatedAtMs: Long = 0L
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank()

    val isColabBackend: Boolean
        get() = backend == ImageGenBackend.COLAB_BRIDGE

    val isCloudGpuBackend: Boolean
        get() = backend == ImageGenBackend.MODAL_SERVERLESS || backend == ImageGenBackend.COLAB_BRIDGE

    val activeEndpointUrl: String
        get() = if (isColabBackend) colabEndpointUrl else baseUrl

    val activeApiToken: String
        get() = if (isColabBackend) colabApiToken else apiToken

    val isActiveEndpointConfigured: Boolean
        get() = if (isColabBackend) {
            colabEndpointUrl.isNotBlank() || colabSharedFolderId.isNotBlank()
        } else {
            baseUrl.isNotBlank()
        }

    val activeBackendDisplayName: String
        get() = if (isColabBackend) "Colab (${colabGpuLabel.ifBlank { colabPreferredGpu }})" else "Modal (${gpuTier.apiValue})"

    val activeBackendShortName: String
        get() = if (isColabBackend) "Colab" else "Modal"

    val activeGpuLabel: String
        get() = if (isColabBackend) colabGpuLabel.ifBlank { colabPreferredGpu } else gpuTier.apiValue

    val activeIdleTimeoutSec: Int
        get() = if (isColabBackend) colabIdleTimeoutSec else idleShutdownSeconds

    val activeLoras: List<ModalLoraSpec>
        get() = selectedLoras.filter { it.enabled && it.name.isNotBlank() }

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 240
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
        batchCount: Int = 1,
        idleTimeoutSeconds: Int = 60,
        gpuTier: ModalGpuTier = ModalGpuTier.L40S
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
            put("batch_count", batchCount.coerceIn(1, 16))
            put("idle_timeout_sec", idleTimeoutSeconds.coerceIn(0, ColabBridgePolicy.MAX_IDLE_TIMEOUT_SEC))
            put("gpu", gpuTier.apiValue)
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

    /** 複数プロンプト（各枚ランダム／同じ抽選）を 1 回の GPU 並列推論で実行するリクエスト JSON を組み立てる。 */
    fun buildBatchGenerateRequestJson(
        prompts: List<String>,
        negativePrompts: List<String>,
        seeds: List<Long?>,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        sampler: String,
        checkpoint: String,
        loras: List<ModalLoraSpec>,
        idleTimeoutSeconds: Int = 60,
        gpuTier: ModalGpuTier = ModalGpuTier.L40S
    ): JSONObject {
        val activeLoras = loras.filter { it.enabled && it.name.isNotBlank() }.map { it.normalized() }
        val safePrompts = prompts.ifEmpty { listOf("") }.take(16).map {
            mergePromptWithLoraTriggers(it, activeLoras)
        }
        val safeNegs = safePrompts.indices.map { i ->
            negativePrompts.getOrElse(i) { negativePrompts.firstOrNull().orEmpty() }.trim()
        }
        val safeSeeds = safePrompts.indices.map { i ->
            seeds.getOrNull(i)?.takeIf { it >= 0L }
        }

        return JSONObject().apply {
            put("prompt", safePrompts.first())
            put("negative_prompt", safeNegs.first())
            put("prompts", JSONArray(safePrompts))
            put("negative_prompts", JSONArray(safeNegs))
            put("seeds", JSONArray().apply {
                safeSeeds.forEach { s -> if (s != null) put(s) else put(JSONObject.NULL) }
            })
            put("width", width.coerceIn(256, 2048))
            put("height", height.coerceIn(256, 2048))
            put("steps", steps.coerceIn(1, 100))
            put("cfg_scale", cfgScale.coerceIn(1.0f, 30.0f).toDouble())
            put("sampler", sampler.trim().ifEmpty { "Euler a" })
            put("batch_count", safePrompts.size)
            put("idle_timeout_sec", idleTimeoutSeconds.coerceIn(0, ColabBridgePolicy.MAX_IDLE_TIMEOUT_SEC))
            put("gpu", gpuTier.apiValue)
            safeSeeds.firstOrNull()?.let { put("seed", it) }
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
    private const val KEY_PARALLEL_BATCH_SIZE = "modal_gen_parallel_batch_size"
    private const val KEY_BATCH_RANDOM_MODE = "modal_gen_batch_random_mode"
    private const val KEY_TRIGGER_MODE = "modal_gen_trigger_mode"
    private const val KEY_LOCAL_BASELINE_SEC = "modal_gen_local_baseline_sec"
    private const val KEY_EFFICIENCY_STATS = "modal_gen_efficiency_stats_json"
    private const val KEY_IDLE_SHUTDOWN_SEC = "modal_gen_idle_shutdown_sec"
    private const val KEY_GPU_TIER = "modal_gen_gpu_tier"
    private const val KEY_COLAB_SHARED_FOLDER_ID = "colab_bridge_shared_folder_id"
    private const val KEY_COLAB_ENDPOINT_URL = "colab_bridge_endpoint_url"
    private const val KEY_COLAB_API_TOKEN = "colab_bridge_api_token"
    private const val KEY_COLAB_GPU_LABEL = "colab_bridge_gpu_label"
    private const val KEY_COLAB_PREFERRED_GPU = "colab_bridge_preferred_gpu"
    private const val KEY_COLAB_IDLE_TIMEOUT_SEC = "colab_bridge_idle_timeout_sec"
    private const val KEY_COLAB_ENDPOINT_STATUS = "colab_bridge_endpoint_status"
    private const val KEY_COLAB_CCU_BALANCE = "colab_bridge_ccu_balance"
    private const val KEY_COLAB_ENDPOINT_UPDATED_MS = "colab_bridge_endpoint_updated_ms"
    private const val KEY_COLAB_ENDPOINT_JSON_CACHE = "colab_bridge_endpoint_json_cache"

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
            autoSaveToGallery = p.getBoolean(KEY_AUTO_SAVE, true),
            parallelBatchSize = p.getInt(KEY_PARALLEL_BATCH_SIZE, 4).coerceIn(1, 16),
            batchRandomMode = ModalBatchRandomMode.fromPref(p.getString(KEY_BATCH_RANDOM_MODE, null)),
            triggerMode = ModalGenTriggerMode.fromPref(p.getString(KEY_TRIGGER_MODE, null)),
            localBaselineSecPerImage = p.getFloat(KEY_LOCAL_BASELINE_SEC, 18.0f).coerceIn(2.0f, 120.0f),
            idleShutdownSeconds = p.getInt(KEY_IDLE_SHUTDOWN_SEC, 60).coerceIn(0, 180),
            gpuTier = ModalGpuTier.fromApi(p.getString(KEY_GPU_TIER, null)),
            colabSharedFolderId = ColabBridgePolicy.extractDriveFolderId(p.getString(KEY_COLAB_SHARED_FOLDER_ID, "")),
            colabEndpointUrl = ModalImageGenProtocol.normalizeBaseUrl(p.getString(KEY_COLAB_ENDPOINT_URL, "") ?: ""),
            colabApiToken = (p.getString(KEY_COLAB_API_TOKEN, "") ?: "").trim(),
            colabGpuLabel = (p.getString(KEY_COLAB_GPU_LABEL, "A100-40GB") ?: "A100-40GB").trim().ifEmpty { "A100-40GB" },
            colabPreferredGpu = ColabBridgePolicy.normalizePreferredGpu(p.getString(KEY_COLAB_PREFERRED_GPU, "A100")),
            colabIdleTimeoutSec = ColabBridgePolicy.clampIdleTimeoutSec(
                p.getInt(KEY_COLAB_IDLE_TIMEOUT_SEC, ColabBridgePolicy.DEFAULT_IDLE_TIMEOUT_SEC)
            ),
            colabEndpointStatus = (p.getString(KEY_COLAB_ENDPOINT_STATUS, "stopped") ?: "stopped").trim(),
            colabCcuBalance = p.getFloat(KEY_COLAB_CCU_BALANCE, -1.0f).toDouble(),
            colabEndpointUpdatedAtMs = p.getLong(KEY_COLAB_ENDPOINT_UPDATED_MS, 0L)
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
            .putInt(KEY_PARALLEL_BATCH_SIZE, settings.parallelBatchSize.coerceIn(1, 16))
            .putString(KEY_BATCH_RANDOM_MODE, settings.batchRandomMode.prefValue)
            .putString(KEY_TRIGGER_MODE, settings.triggerMode.prefValue)
            .putFloat(KEY_LOCAL_BASELINE_SEC, settings.localBaselineSecPerImage.coerceIn(2.0f, 120.0f))
            .putInt(KEY_IDLE_SHUTDOWN_SEC, settings.idleShutdownSeconds.coerceIn(0, 180))
            .putString(KEY_GPU_TIER, settings.gpuTier.apiValue)
            .putString(KEY_COLAB_SHARED_FOLDER_ID, ColabBridgePolicy.extractDriveFolderId(settings.colabSharedFolderId))
            .putString(KEY_COLAB_ENDPOINT_URL, ModalImageGenProtocol.normalizeBaseUrl(settings.colabEndpointUrl))
            .putString(KEY_COLAB_API_TOKEN, settings.colabApiToken.trim())
            .putString(KEY_COLAB_GPU_LABEL, settings.colabGpuLabel.trim().ifEmpty { "A100-40GB" })
            .putString(KEY_COLAB_PREFERRED_GPU, ColabBridgePolicy.normalizePreferredGpu(settings.colabPreferredGpu))
            .putInt(KEY_COLAB_IDLE_TIMEOUT_SEC, ColabBridgePolicy.clampIdleTimeoutSec(settings.colabIdleTimeoutSec))
            .putString(KEY_COLAB_ENDPOINT_STATUS, settings.colabEndpointStatus.trim().ifEmpty { "stopped" })
            .putFloat(KEY_COLAB_CCU_BALANCE, settings.colabCcuBalance.toFloat())
            .putLong(KEY_COLAB_ENDPOINT_UPDATED_MS, settings.colabEndpointUpdatedAtMs)
            .apply()
    }

    fun saveColabConfig(
        context: Context,
        sharedFolderIdOrUrl: String,
        preferredGpu: String,
        idleTimeoutSec: Int
    ) {
        val cleanFolder = ColabBridgePolicy.extractDriveFolderId(sharedFolderIdOrUrl)
        val cleanGpu = ColabBridgePolicy.normalizePreferredGpu(preferredGpu)
        val clampedIdle = ColabBridgePolicy.clampIdleTimeoutSec(idleTimeoutSec)
        prefs(context).edit()
            .putString(KEY_COLAB_SHARED_FOLDER_ID, cleanFolder)
            .putString(KEY_COLAB_PREFERRED_GPU, cleanGpu)
            .putInt(KEY_COLAB_IDLE_TIMEOUT_SEC, clampedIdle)
            .apply()
    }

    fun applyColabEndpoint(context: Context, info: ColabEndpointInfo) {
        val editor = prefs(context).edit()
            .putString(KEY_COLAB_ENDPOINT_STATUS, info.status)
            .putString(KEY_COLAB_GPU_LABEL, info.gpu.ifBlank { "A100-40GB" })
            .putLong(KEY_COLAB_ENDPOINT_UPDATED_MS, maxOf(info.updatedAtMs, info.fetchedAtMs))
            .putString(KEY_COLAB_ENDPOINT_JSON_CACHE, info.toJson().toString())
        if (info.isReadyStatus) {
            editor.putString(KEY_COLAB_ENDPOINT_URL, ModalImageGenProtocol.normalizeBaseUrl(info.url))
            editor.putString(KEY_COLAB_API_TOKEN, info.token.trim())
        } else if (
            info.status.equals("stopped", ignoreCase = true) ||
            info.status.equals("offline", ignoreCase = true) ||
            info.status.equals("error", ignoreCase = true)
        ) {
            editor.putString(KEY_COLAB_ENDPOINT_URL, "")
            editor.putString(KEY_COLAB_API_TOKEN, "")
        }
        if (info.ccuBalance >= 0.0) {
            editor.putFloat(KEY_COLAB_CCU_BALANCE, info.ccuBalance.toFloat())
        }
        if (info.isReadyStatus && getBackend(context) == ImageGenBackend.COLAB_BRIDGE) {
            val curParallel = prefs(context).getInt(KEY_PARALLEL_BATCH_SIZE, 4)
            val safeParallel = ColabBridgePolicy.clampParallelBatchSize(curParallel, info.maxParallel)
            if (safeParallel != curParallel) {
                editor.putInt(KEY_PARALLEL_BATCH_SIZE, safeParallel)
            }
        }
        editor.apply()
    }

    /** Colab モード選択時に、現在の並列バッチ数が Colab GPU の安全上限を超えないよう調整する。 */
    fun clampParallelForColabIfNeeded(context: Context): Int {
        val cur = load(context)
        if (!cur.isColabBackend) return cur.parallelBatchSize
        val cached = loadCachedColabEndpoint(context)
        val maxP = cached?.maxParallel ?: ColabBridgePolicy.maxParallelForGpuLabel(cur.activeGpuLabel)
        val clamped = ColabBridgePolicy.clampParallelBatchSize(cur.parallelBatchSize, maxP)
        if (clamped != cur.parallelBatchSize) {
            prefs(context).edit().putInt(KEY_PARALLEL_BATCH_SIZE, clamped).apply()
        }
        return clamped
    }

    fun loadCachedColabEndpoint(context: Context): ColabEndpointInfo? {
        val raw = prefs(context).getString(KEY_COLAB_ENDPOINT_JSON_CACHE, null) ?: return null
        return ColabBridgePolicy.parseEndpointJson(raw, prefs(context).getLong(KEY_COLAB_ENDPOINT_UPDATED_MS, 0L))
    }

    fun markColabStoppedLocally(context: Context) {
        val cached = loadCachedColabEndpoint(context)
        val stopped = (cached ?: ColabEndpointInfo()).copy(
            status = "stopped",
            url = "",
            token = "",
            updatedAtMs = System.currentTimeMillis()
        )
        applyColabEndpoint(context, stopped)
    }

    fun loadStats(context: Context): ModalEfficiencyStats {
        val raw = prefs(context).getString(KEY_EFFICIENCY_STATS, null) ?: return ModalEfficiencyStats()
        return runCatching {
            ModalEfficiencyStats.fromJson(JSONObject(raw))
        }.getOrDefault(ModalEfficiencyStats())
    }

    fun recordGenerationTelemetry(
        context: Context,
        imagesCount: Int,
        elapsedSec: Double,
        inferenceSec: Double,
        modelLoadSec: Double,
        wasColdStart: Boolean,
        warmTtlSec: Int,
        gpuTier: ModalGpuTier = ModalGpuTier.L40S,
        chargeUsd: Boolean = true,
        gpuDisplayLabelOverride: String? = null
    ): ModalEfficiencyStats {
        val cur = loadStats(context)
        val safeElapsed = elapsedSec.coerceAtLeast(0.0)
        val safeInf = inferenceSec.coerceAtLeast(0.0)
        val prevCost = cur.estimatedCostUsd
        val addedCost = if (chargeUsd) safeElapsed * gpuTier.usdPerSec else 0.0
        val updated = cur.copy(
            totalImages = cur.totalImages + imagesCount.coerceAtLeast(0),
            totalBatches = cur.totalBatches + 1,
            warmBatches = cur.warmBatches + if (!wasColdStart) 1 else 0,
            totalGpuSec = cur.totalGpuSec + safeElapsed,
            totalInferenceSec = cur.totalInferenceSec + safeInf,
            lastElapsedSec = safeElapsed,
            lastInferenceSec = safeInf,
            lastModelLoadSec = modelLoadSec.coerceAtLeast(0.0),
            lastBatchSize = imagesCount.coerceAtLeast(0),
            lastWasColdStart = wasColdStart,
            lastFinishedAtMs = System.currentTimeMillis(),
            warmTtlSec = warmTtlSec.coerceIn(15, ColabBridgePolicy.MAX_IDLE_TIMEOUT_SEC),
            totalEstimatedCostUsd = prevCost + addedCost,
            lastGpuTier = gpuDisplayLabelOverride?.takeIf { it.isNotBlank() } ?: gpuTier.apiValue,
            hasExplicitCostTracking = true
        )
        prefs(context).edit()
            .putString(KEY_EFFICIENCY_STATS, updated.toJson().toString())
            .apply()
        return updated
    }

    fun resetStats(context: Context) {
        prefs(context).edit().remove(KEY_EFFICIENCY_STATS).apply()
    }

    fun markGpuSleptNow(context: Context) {
        val cur = loadStats(context)
        val updated = cur.copy(lastFinishedAtMs = 0L)
        prefs(context).edit()
            .putString(KEY_EFFICIENCY_STATS, updated.toJson().toString())
            .apply()
    }

    fun getBackend(context: Context): ImageGenBackend =
        ImageGenBackend.fromPref(prefs(context).getString(KEY_BACKEND, null))

    fun setBackend(context: Context, backend: ImageGenBackend) {
        prefs(context).edit().putString(KEY_BACKEND, backend.prefValue).apply()
    }

    fun isModalActive(context: Context): Boolean =
        getBackend(context) == ImageGenBackend.MODAL_SERVERLESS

    fun isColabActive(context: Context): Boolean =
        getBackend(context) == ImageGenBackend.COLAB_BRIDGE

    fun isCloudGpuActive(context: Context): Boolean {
        val b = getBackend(context)
        return b == ImageGenBackend.MODAL_SERVERLESS || b == ImageGenBackend.COLAB_BRIDGE
    }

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
        if (s.backend == ImageGenBackend.COLAB_BRIDGE) {
            val statusPart = when (s.colabEndpointStatus.lowercase()) {
                "ready" -> "稼働中 (${s.colabGpuLabel})"
                "starting", "loading" -> "起動中…"
                else -> "停止中"
            }
            val cuPart = if (s.colabCcuBalance >= 0.0) {
                " · 残${String.format(java.util.Locale.US, "%.0f", s.colabCcuBalance)}CU"
            } else ""
            return if (s.colabSharedFolderId.isNotBlank() || s.colabEndpointUrl.isNotBlank()) {
                "Colab · $statusPart$cuPart"
            } else {
                "Colab 未設定（共有フォルダ ID を登録）"
            }
        }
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
