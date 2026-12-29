package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ModalProbeResult(
    val ok: Boolean,
    val statusCode: Int,
    val gpu: String = "L40S",
    val checkpointCount: Int = 0,
    val loraCount: Int = 0,
    val message: String,
    val latencyMs: Long = 0L
)

data class ModalGeneratedImageBytes(
    val pngBytes: ByteArray,
    val seed: Long? = null,
    val filename: String? = null
)

data class ModalGenerateResponse(
    val images: List<ModalGeneratedImageBytes>,
    val gpu: String = "L40S",
    val elapsedSec: Double? = null,
    val inferenceSec: Double? = null,
    val modelLoadSec: Double? = null,
    val wasColdStart: Boolean = false,
    val batchSize: Int = images.size,
    val warmTtlSec: Int = 60,
    val loraGroups: Int = 1,
    val appliedLoras: List<String> = emptyList(),
    val missingLoras: List<String> = emptyList(),
    val usedCompel: Boolean = false
)

/**
 * Modal サーバーレス GPU ワーカー（GET /health, GET /models, POST /generate）と通信し、
 * 生成された PNG を LunarTerminal の管理ギャラリー（Visual Storage + DataManager + クラウド同期）へ保存するクライアント。
 */
object ModalImageGenClient {

    private const val TAG = "ModalImageGenClient"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private fun buildClient(timeoutSec: Int): OkHttpClient {
        val readSec = timeoutSec.coerceIn(
            ModalImageGenSettings.MIN_TIMEOUT_SECONDS,
            ModalImageGenSettings.MAX_TIMEOUT_SECONDS
        ).toLong()
        return OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .callTimeout(readSec + 30L, TimeUnit.SECONDS)
            .build()
    }

    private fun Request.Builder.applyAuth(token: String): Request.Builder {
        if (token.isNotBlank()) {
            header("Authorization", "Bearer $token")
        }
        return this
    }

    /** GET {baseUrl}/health で接続・GPU・モデル数を診断する。 */
    suspend fun probe(context: Context): ModalProbeResult = withContext(Dispatchers.IO) {
        val settings = ModalImageGenStore.load(context)
        if (!settings.isConfigured) {
            return@withContext ModalProbeResult(
                ok = false,
                statusCode = 0,
                message = "Modal エンドポイント URL が未設定です。"
            )
        }
        val url = "${settings.baseUrl}/health"
        val started = System.currentTimeMillis()
        try {
            val client = buildClient(timeoutSec = 30)
            val request = Request.Builder()
                .url(url)
                .get()
                .applyAuth(settings.apiToken)
                .build()
            client.newCall(request).execute().use { response ->
                val latency = System.currentTimeMillis() - started
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext ModalProbeResult(
                        ok = false,
                        statusCode = response.code,
                        message = "HTTP ${response.code}: ${body.take(160).ifBlank { response.message }}",
                        latencyMs = latency
                    )
                }
                val json = runCatching { JSONObject(body) }.getOrNull()
                val gpu = json?.optString("gpu", "L40S")?.takeIf { it.isNotBlank() } ?: "L40S"
                val ckptCount = json?.optInt("checkpoint_count", 0) ?: 0
                val loraCount = json?.optInt("lora_count", 0) ?: 0
                ModalProbeResult(
                    ok = true,
                    statusCode = response.code,
                    gpu = gpu,
                    checkpointCount = ckptCount,
                    loraCount = loraCount,
                    message = "接続OK ($gpu / ${latency}ms)",
                    latencyMs = latency
                )
            }
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - started
            Log.w(TAG, "Modal probe failed: $url", e)
            ModalProbeResult(
                ok = false,
                statusCode = 0,
                message = e.message ?: e.javaClass.simpleName,
                latencyMs = latency
            )
        }
    }

    /** GET {baseUrl}/models で Modal Volume 内の Checkpoint / LoRA 一覧を取得しキャッシュする。 */
    suspend fun fetchCatalog(context: Context): Result<ModalCatalog> = withContext(Dispatchers.IO) {
        val settings = ModalImageGenStore.load(context)
        if (!settings.isConfigured) {
            return@withContext Result.failure(IllegalStateException("Modal エンドポイント URL が未設定です。"))
        }
        val url = "${settings.baseUrl}/models"
        runCatching {
            val client = buildClient(timeoutSec = 60)
            val request = Request.Builder()
                .url(url)
                .get()
                .applyAuth(settings.apiToken)
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}: ${body.take(4000).ifBlank { response.message }}")
                }
                val json = JSONObject(body)
                val catalog = ModalImageGenProtocol.parseCatalogJson(json)
                ModalImageGenStore.saveCachedCatalog(context, catalog)
                catalog
            }
        }
    }

    /** POST {baseUrl}/generate で 1 リクエスト分の画像生成を実行する。 */
    suspend fun generate(
        context: Context,
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        sampler: String,
        seed: Long?,
        batchCount: Int = 1
    ): Result<ModalGenerateResponse> = withContext(Dispatchers.IO) {
        val settings = ModalImageGenStore.load(context)
        if (!settings.isConfigured) {
            return@withContext Result.failure(IllegalStateException("Modal エンドポイント URL が未設定です。"))
        }
        val url = "${settings.baseUrl}/generate"
        val payload = ModalImageGenProtocol.buildGenerateRequestJson(
            prompt = prompt,
            negativePrompt = negativePrompt,
            width = width,
            height = height,
            steps = steps,
            cfgScale = cfgScale,
            sampler = sampler,
            seed = seed,
            checkpoint = settings.selectedCheckpoint,
            loras = settings.activeLoras,
            batchCount = batchCount,
            idleTimeoutSeconds = settings.idleShutdownSeconds
        )
        runCatching {
            val client = buildClient(timeoutSec = settings.timeoutSeconds)
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .applyAuth(settings.apiToken)
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}: ${body.take(240).ifBlank { response.message }}")
                }
                val json = JSONObject(body)
                val encodedImages = ModalImageGenProtocol.parseGenerateResponseJson(json)
                if (encodedImages.isEmpty()) {
                    throw IOException("Modal レスポンスに画像データが含まれていません。")
                }
                val decoded = encodedImages.map { item ->
                    val bytes = Base64.decode(item.base64Png, Base64.DEFAULT)
                    if (bytes.isEmpty()) {
                        throw IOException("Base64 画像のデコード結果が空です。")
                    }
                    ModalGeneratedImageBytes(
                        pngBytes = bytes,
                        seed = item.seed,
                        filename = item.filename
                    )
                }
                val gpu = json.optString("gpu", "L40S").ifBlank { "L40S" }
                val elapsed = if (json.has("elapsed_sec") && !json.isNull("elapsed_sec")) {
                    json.optDouble("elapsed_sec", Double.NaN).takeIf { !it.isNaN() }
                } else {
                    null
                }
                val infSec = if (json.has("inference_sec") && !json.isNull("inference_sec")) {
                    json.optDouble("inference_sec", Double.NaN).takeIf { !it.isNaN() }
                } else null
                val loadSec = if (json.has("model_load_sec") && !json.isNull("model_load_sec")) {
                    json.optDouble("model_load_sec", Double.NaN).takeIf { !it.isNaN() }
                } else null
                val appliedList = mutableListOf<String>()
                val appliedArr = json.optJSONArray("applied_loras")
                if (appliedArr != null) {
                    for (i in 0 until appliedArr.length()) {
                        val obj = appliedArr.optJSONObject(i)
                        if (obj != null) {
                            val name = obj.optString("name", "").trim()
                            val w = obj.optDouble("weight", 0.8)
                            if (name.isNotEmpty()) {
                                val shortName = name.removeSuffix(".safetensors").removeSuffix(".ckpt")
                                appliedList.add("$shortName (${String.format(java.util.Locale.US, "%.2f", w)})")
                            }
                        } else {
                            val rawName = appliedArr.optString(i, "").trim()
                            if (rawName.isNotEmpty()) appliedList.add(rawName)
                        }
                    }
                }
                val missingList = mutableListOf<String>()
                val missingArr = json.optJSONArray("missing_loras")
                if (missingArr != null) {
                    for (i in 0 until missingArr.length()) {
                        val rawName = missingArr.optString(i, "").trim()
                        if (rawName.isNotEmpty()) missingList.add(rawName)
                    }
                }
                ModalGenerateResponse(
                    images = decoded,
                    gpu = gpu,
                    elapsedSec = elapsed,
                    inferenceSec = infSec,
                    modelLoadSec = loadSec,
                    wasColdStart = json.optBoolean("was_cold_start", false),
                    batchSize = json.optInt("batch_size", decoded.size),
                    warmTtlSec = json.optInt("warm_ttl_sec", 60).coerceIn(15, 600),
                    loraGroups = json.optInt("lora_groups", 1).coerceAtLeast(1),
                    appliedLoras = appliedList,
                    missingLoras = missingList,
                    usedCompel = json.optBoolean("used_compel", false)
                )
            }
        }
    }

    /** POST {baseUrl}/generate で複数プロンプト（1〜4枚並列）を 1 回の GPU 推論で生成する。 */
    suspend fun generateBatch(
        context: Context,
        prompts: List<String>,
        negativePrompts: List<String>,
        seeds: List<Long?>,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        sampler: String
    ): Result<ModalGenerateResponse> = withContext(Dispatchers.IO) {
        val settings = ModalImageGenStore.load(context)
        if (!settings.isConfigured) {
            return@withContext Result.failure(IllegalStateException("Modal エンドポイント URL が未設定です。"))
        }
        val url = "${settings.baseUrl}/generate"
        val payload = ModalImageGenProtocol.buildBatchGenerateRequestJson(
            prompts = prompts,
            negativePrompts = negativePrompts,
            seeds = seeds,
            width = width,
            height = height,
            steps = steps,
            cfgScale = cfgScale,
            sampler = sampler,
            checkpoint = settings.selectedCheckpoint,
            loras = settings.selectedLoras,
            idleTimeoutSeconds = settings.idleShutdownSeconds
        )
        val startedNs = System.nanoTime()
        runCatching {
            val httpClient = buildClient(timeoutSec = settings.timeoutSeconds)
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .applyAuth(settings.apiToken)
                .build()
            httpClient.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    throw IOException("Modal 生成失敗 (HTTP ${res.code}): ${raw.take(4000).ifBlank { res.message }}")
                }
                val json = JSONObject(raw)
                val parsed = ModalImageGenProtocol.parseGenerateResponseJson(json)
                if (parsed.isEmpty()) {
                    throw IllegalStateException("Modal 応答に画像データが含まれていません。")
                }
                val decoded = parsed.mapNotNull { item ->
                    val bytes = runCatching { Base64.decode(item.base64Png, Base64.DEFAULT) }.getOrNull()
                    if (bytes == null || bytes.isEmpty()) null else ModalGeneratedImageBytes(
                        pngBytes = bytes,
                        seed = item.seed,
                        filename = item.filename
                    )
                }
                if (decoded.isEmpty()) {
                    throw IllegalStateException("Modal 画像 Base64 のデコードに失敗しました。")
                }
                val wallSec = (System.nanoTime() - startedNs) / 1_000_000_000.0
                val gpu = json.optString("gpu", "L40S").ifBlank { "L40S" }
                val elapsed = if (json.has("elapsed_sec") && !json.isNull("elapsed_sec")) {
                    json.optDouble("elapsed_sec", Double.NaN).takeIf { !it.isNaN() }
                } else wallSec
                val infSec = if (json.has("inference_sec") && !json.isNull("inference_sec")) {
                    json.optDouble("inference_sec", Double.NaN).takeIf { !it.isNaN() }
                } else null
                val loadSec = if (json.has("model_load_sec") && !json.isNull("model_load_sec")) {
                    json.optDouble("model_load_sec", Double.NaN).takeIf { !it.isNaN() }
                } else null
                ModalGenerateResponse(
                    images = decoded,
                    gpu = gpu,
                    elapsedSec = elapsed,
                    inferenceSec = infSec,
                    modelLoadSec = loadSec,
                    wasColdStart = json.optBoolean("was_cold_start", false),
                    batchSize = json.optInt("batch_size", decoded.size),
                    warmTtlSec = json.optInt("warm_ttl_sec", 120).coerceIn(30, 600)
                )
            }
        }
    }

    /**
     * Modal から受け取った PNG バイト列を LunarTerminal の管理フォルダ (visual/images) に保存し、
     * プロンプト・カード状態・タグを紐づけて DataManager とクラウド差分同期へ登録する。
     */
    /** POST {baseUrl}/sleep で起動中の Modal GPU コンテナを即座に終了（課金停止）する。 */
    suspend fun sleepGpuNow(context: Context): Result<String> = withContext(Dispatchers.IO) {
        val settings = ModalImageGenStore.load(context)
        if (!settings.isConfigured) {
            return@withContext Result.failure(IllegalStateException("Modal エンドポイント URL が未設定です。"))
        }
        val url = "${settings.baseUrl}/sleep"
        runCatching {
            val httpClient = buildClient(timeoutSec = 30)
            val req = Request.Builder()
                .url(url)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .applyAuth(settings.apiToken)
                .build()
            httpClient.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    throw IOException("HTTP ${res.code}: ${raw.take(4000).ifBlank { res.message }}")
                }
                val json = runCatching { JSONObject(raw) }.getOrNull()
                val stopped = json?.optBoolean("stopped", true) ?: true
                val msg = json?.optString("message", "").orEmpty().ifBlank {
                    if (stopped) "L40S を即停止しました（課金 ¥0）。" else "生成中のため停止できませんでした。"
                }
                if (stopped) {
                    ModalImageGenStore.markGpuSleptNow(context)
                }
                msg
            }
        }
    }

    /**
     * Modal 関連のエラー詳細を Google ドライブ（user_data/modal_last_error.json）へ自動アップロードする。
     * Gemini がそのまま最新の詳細ログを読めるようにするためのベストエフォート保存。
     */
    suspend fun uploadErrorLogToDrive(
        context: Context,
        action: String,
        endpointUrl: String,
        errorDetail: String,
        extraInfo: Map<String, Any?> = emptyMap()
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfigRaw(app)
            if (webAppUrl.isBlank() || token.isBlank()) return@runCatching false

            val payload = JSONObject().apply {
                put("timestampMs", System.currentTimeMillis())
                put("timestampIso", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US).format(java.util.Date()))
                put("action", action)
                put("endpointUrl", endpointUrl)
                put("error", errorDetail.take(8000))
                val extraObj = JSONObject()
                extraInfo.forEach { (k, v) -> if (v != null) extraObj.put(k, v) }
                put("extra", extraObj)
            }

            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                val diaryFolderId = session.folderIds[VaultMediaCategory.DIARY].orEmpty()
                if (diaryFolderId.isBlank()) return@withValidSession false
                val uploaded = GoogleDriveClient.upsertUserDataJsonDirect(
                    accessToken = session.accessToken,
                    diaryMediaFolderId = diaryFolderId,
                    fileName = "modal_last_error.json",
                    jsonText = payload.toString(2)
                )
                uploaded != null
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to auto-upload modal error log to Drive: ${err.message}")
        }.getOrDefault(false)
    }

    suspend fun saveGeneratedPngToLibrary(
        context: Context,
        pngBytes: ByteArray,
        prepared: GeneratedImageTagBinding.PreparedImage,
        width: Int,
        height: Int,
        steps: Int,
        sampler: String,
        seed: Long?,
        sequenceIndex: Int
    ): Uri? = withContext(Dispatchers.IO) {
        runCatching {
            val visualRoot = PersistentStorageResolver.visualImagesDir(context).apply { mkdirs() }
            val prefix = ImageTimestampPolicy.formatPrefix(System.currentTimeMillis())
            val safeFile = File(visualRoot, "${prefix}_MODAL_${sequenceIndex}.png")
            safeFile.writeBytes(pngBytes)
            val localUri = Uri.fromFile(safeFile)

            withContext(Dispatchers.Main.immediate) {
                GeneratedImageDraftStore.seedGeneratedSource(
                    context = context,
                    uri = localUri,
                    generatedTags = TagManager.minimizeTags(prepared.tags.toSet()),
                    cardStates = prepared.cardStates,
                    width = width,
                    height = height,
                    steps = steps,
                    sampler = sampler,
                    prompt = prepared.prompt,
                    randomPickedIds = prepared.randomPickedIds,
                    randomEnabledCategories = prepared.randomEnabledCategories,
                    seed = seed ?: prepared.seed,
                    negativePrompt = prepared.negativePrompt
                )
                val imported = GeneratedImageDraftStore.migrateOnImport(context, localUri, localUri)
                val existing = DataManager.allImages.find { it.uri == localUri }
                if (existing == null) {
                    DataManager.allImages.add(0, imported)
                }
                DataManager.saveData(context)
                VisualCloudDiffSync.enqueueAutoSyncSavedImage(context.applicationContext, localUri)
            }
            localUri
        }.onFailure { err ->
            Log.e(TAG, "Failed to save Modal generated PNG to library", err)
        }.getOrNull()
    }
}
