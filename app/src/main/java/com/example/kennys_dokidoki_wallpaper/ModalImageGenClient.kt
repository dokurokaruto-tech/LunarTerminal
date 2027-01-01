package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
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
    val usedCompel: Boolean = false,
    val httpRoundTripSec: Double? = null,
    val timingsJson: String? = null
)

/**
 * Modal サーバー側で GPU 未確保（runners=0 & backlog=0 & キャンセル完了）が明示保証された失敗。
 * この例外の場合のみ、呼び出し元のバーストキューが二重課金リスクゼロで次のバッチへ安全に進める。
 */
class ModalGpuAcquireSkippedException(
    val gpu: String,
    val detail: String,
    message: String
) : IOException(message)

/**
 * Modal サーバーレス GPU ワーカー（GET /health, GET /models, POST /generate）と通信し、
 * 生成された PNG を LunarTerminal の管理ギャラリー（Visual Storage + DataManager + クラウド同期）へ保存するクライアント。
 */
object ModalImageGenClient {

    private const val TAG = "ModalImageGenClient"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private const val DEFAULT_ACQUIRE_TIMEOUT_SEC = 25
    private const val DEFAULT_SERVER_EXEC_TIMEOUT_SEC = 210

    // クライアント側シングル・フライト排他ロック（多重送信・二重課金防止）
    private val isGenerateInFlight = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    @Volatile
    private var activeGenerateCall: okhttp3.Call? = null

    /** 実行中の Modal /generate HTTP リクエストおよび自動リトライループを即座にキャンセルする。 */
    fun cancelActiveGeneration() {
        cancelRequested.set(true)
        val call = activeGenerateCall
        activeGenerateCall = null
        runCatching { call?.cancel() }
    }

    private fun buildClient(timeoutSec: Int): OkHttpClient {
        val readSec = timeoutSec.coerceIn(
            ModalImageGenSettings.MIN_TIMEOUT_SECONDS,
            ModalImageGenSettings.MAX_TIMEOUT_SECONDS
        ).toLong()
        return OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .callTimeout(readSec + 60L, TimeUnit.SECONDS)
            .build()
    }

    private fun Request.Builder.applyAuth(token: String): Request.Builder {
        if (token.isNotBlank()) {
            header("Authorization", "Bearer $token")
        }
        return this
    }

    private suspend fun resolveEffectiveSettings(context: Context): ModalImageGenSettings {
        var settings = ModalImageGenStore.load(context)
        if (settings.isColabBackend &&
            settings.colabSharedFolderId.isNotBlank() &&
            (settings.colabEndpointUrl.isBlank() || !settings.colabEndpointStatus.equals("ready", ignoreCase = true))
        ) {
            ColabBridgeClient.fetchEndpointFromDrive(context)
            settings = ModalImageGenStore.load(context)
        }
        return settings
    }

    /**
     * Colab トンネル失効・再起動に伴うエラー時に Drive から `colab_endpoint.json` を 1 回再取得し、
     * URL またはトークンが更新されていれば新しい設定を返す（変化なければ null）。
     */
    private suspend fun tryRefreshColabEndpointIfChanged(
        context: Context,
        prevUrl: String,
        prevToken: String
    ): ModalImageGenSettings? {
        val cur = ModalImageGenStore.load(context)
        if (!cur.isColabBackend || cur.colabSharedFolderId.isBlank()) return null
        val fetchRes = ColabBridgeClient.fetchEndpointFromDrive(context)
        if (fetchRes.isFailure) return null
        val updated = ModalImageGenStore.load(context)
        val newUrl = updated.activeEndpointUrl
        val newToken = updated.activeApiToken
        if (newUrl.isBlank()) return null
        return if (newUrl != prevUrl || newToken != prevToken) {
            Log.i(TAG, "Colab endpoint refreshed from Drive: $prevUrl -> $newUrl")
            updated
        } else {
            null
        }
    }

    /** GET {baseUrl}/health で接続・GPU・モデル数を診断する。 */
    suspend fun probe(context: Context): ModalProbeResult = withContext(Dispatchers.IO) {
        var settings = resolveEffectiveSettings(context)
        if (settings.activeEndpointUrl.isBlank()) {
            return@withContext ModalProbeResult(
                ok = false,
                statusCode = 0,
                message = if (settings.isColabBackend) {
                    "Colab GPU が起動していないか、colab_endpoint.json が未取得です。"
                } else {
                    "Modal エンドポイント URL が未設定です。"
                }
            )
        }

        for (attempt in 0..1) {
            val endpointUrl = settings.activeEndpointUrl
            val apiToken = settings.activeApiToken
            val url = "$endpointUrl/health?gpu=${settings.gpuTier.apiValue}"
            val started = System.currentTimeMillis()
            try {
                val client = buildClient(timeoutSec = 30)
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .applyAuth(apiToken)
                    .build()
                client.newCall(request).execute().use { response ->
                    val latency = System.currentTimeMillis() - started
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        if (attempt == 0 && settings.isColabBackend &&
                            ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(response.code)
                        ) {
                            val refreshed = tryRefreshColabEndpointIfChanged(context, endpointUrl, apiToken)
                            if (refreshed != null) {
                                settings = refreshed
                                continue
                            }
                        }
                        return@withContext ModalProbeResult(
                            ok = false,
                            statusCode = response.code,
                            message = "HTTP ${response.code}: ${body.take(160).ifBlank { response.message }}",
                            latencyMs = latency
                        )
                    }
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    val gpu = json?.optString("gpu", settings.activeGpuLabel)?.takeIf { it.isNotBlank() }
                        ?: settings.activeGpuLabel
                    val ckptCount = json?.optInt("checkpoint_count", 0) ?: 0
                    val loraCount = json?.optInt("lora_count", 0) ?: 0
                    return@withContext ModalProbeResult(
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
                if (attempt == 0 && settings.isColabBackend &&
                    ColabBridgePolicy.shouldRefreshEndpointOnThrowable(e)
                ) {
                    val refreshed = tryRefreshColabEndpointIfChanged(context, endpointUrl, apiToken)
                    if (refreshed != null) {
                        settings = refreshed
                        continue
                    }
                }
                val latency = System.currentTimeMillis() - started
                Log.w(TAG, "${settings.activeBackendShortName} probe failed: $url", e)
                return@withContext ModalProbeResult(
                    ok = false,
                    statusCode = 0,
                    message = e.message ?: e.javaClass.simpleName,
                    latencyMs = latency
                )
            }
        }
        ModalProbeResult(ok = false, statusCode = 0, message = "接続確認に失敗しました。")
    }

    /** GET {baseUrl}/models で Modal Volume / Colab モデル・LoRA 一覧を取得しキャッシュする。 */
    suspend fun fetchCatalog(context: Context): Result<ModalCatalog> = withContext(Dispatchers.IO) {
        var settings = resolveEffectiveSettings(context)
        if (settings.activeEndpointUrl.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (settings.isColabBackend) "Colab エンドポイントが未起動です。" else "Modal エンドポイント URL が未設定です。"
                )
            )
        }
        runCatching {
            val client = buildClient(timeoutSec = 60)
            var lastExc: Exception? = null
            for (attempt in 0..1) {
                val endpointUrl = settings.activeEndpointUrl
                val apiToken = settings.activeApiToken
                val url = "$endpointUrl/models"
                try {
                    val request = Request.Builder()
                        .url(url)
                        .get()
                        .applyAuth(apiToken)
                        .build()
                    client.newCall(request).execute().use { response ->
                        val body = response.body?.string().orEmpty()
                        if (!response.isSuccessful) {
                            if (attempt == 0 && settings.isColabBackend &&
                                ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(response.code)
                            ) {
                                val refreshed = tryRefreshColabEndpointIfChanged(context, endpointUrl, apiToken)
                                if (refreshed != null) {
                                    settings = refreshed
                                    continue
                                }
                            }
                            throw IOException("HTTP ${response.code}: ${body.take(4000).ifBlank { response.message }}")
                        }
                        val json = JSONObject(body)
                        val catalog = ModalImageGenProtocol.parseCatalogJson(json)
                        ModalImageGenStore.saveCachedCatalog(context, catalog)
                        return@runCatching catalog
                    }
                } catch (e: Exception) {
                    if (attempt == 0 && settings.isColabBackend &&
                        ColabBridgePolicy.shouldRefreshEndpointOnThrowable(e)
                    ) {
                        val refreshed = tryRefreshColabEndpointIfChanged(context, endpointUrl, apiToken)
                        if (refreshed != null) {
                            settings = refreshed
                            continue
                        }
                    }
                    lastExc = e
                    break
                }
            }
            throw (lastExc ?: IOException("カタログ取得に失敗しました。"))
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
        var settings = resolveEffectiveSettings(context)
        if (settings.activeEndpointUrl.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (settings.isColabBackend) "Colab GPU が起動していません。先に Colab 起動を実行してください。" else "Modal エンドポイント URL が未設定です。"
                )
            )
        }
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
            idleTimeoutSeconds = settings.activeIdleTimeoutSec,
            gpuTier = settings.gpuTier
        )
        val startedNs = System.nanoTime()
        runCatching {
            val client = buildClient(timeoutSec = settings.timeoutSeconds)
            var lastExc: Exception? = null
            for (attempt in 0..1) {
                val endpointUrl = settings.activeEndpointUrl
                val apiToken = settings.activeApiToken
                val url = "$endpointUrl/generate"
                val request = Request.Builder()
                    .url(url)
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .applyAuth(apiToken)
                    .build()
                val call = client.newCall(request)
                activeGenerateCall = call
                try {
                    call.execute().use { response ->
                        val body = response.body?.string().orEmpty()
                        if (!response.isSuccessful) {
                            if (attempt == 0 && settings.isColabBackend &&
                                ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(response.code)
                            ) {
                                val refreshed = tryRefreshColabEndpointIfChanged(context, endpointUrl, apiToken)
                                if (refreshed != null) {
                                    settings = refreshed
                                    continue
                                }
                            }
                            throw IOException("HTTP ${response.code}: ${body.take(240).ifBlank { response.message }}")
                        }
                        val json = JSONObject(body)
                        val encodedImages = ModalImageGenProtocol.parseGenerateResponseJson(json)
                        if (encodedImages.isEmpty()) {
                            throw IOException("${settings.activeBackendShortName} レスポンスに画像データが含まれていません。")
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
                        val gpu = json.optString("gpu", settings.activeGpuLabel).ifBlank { settings.activeGpuLabel }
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
                        val wallSec = kotlin.math.round(((System.nanoTime() - startedNs) / 1_000_000_000.0) * 1000.0) / 1000.0
                        val timingsStr = json.optJSONObject("timings")?.toString()
                        return@runCatching ModalGenerateResponse(
                            images = decoded,
                            gpu = gpu,
                            elapsedSec = elapsed,
                            inferenceSec = infSec,
                            modelLoadSec = loadSec,
                            wasColdStart = json.optBoolean("was_cold_start", false),
                            batchSize = json.optInt("batch_size", decoded.size),
                            warmTtlSec = json.optInt("warm_ttl_sec", settings.activeIdleTimeoutSec).coerceIn(15, ColabBridgePolicy.MAX_IDLE_TIMEOUT_SEC),
                            loraGroups = json.optInt("lora_groups", 1).coerceAtLeast(1),
                            appliedLoras = appliedList,
                            missingLoras = missingList,
                            usedCompel = json.optBoolean("used_compel", false),
                            httpRoundTripSec = wallSec,
                            timingsJson = timingsStr
                        )
                    }
                } catch (e: Exception) {
                    if (attempt == 0 && settings.isColabBackend &&
                        ColabBridgePolicy.shouldRefreshEndpointOnThrowable(e)
                    ) {
                        val refreshed = tryRefreshColabEndpointIfChanged(context, endpointUrl, apiToken)
                        if (refreshed != null) {
                            settings = refreshed
                            continue
                        }
                    }
                    lastExc = e
                    break
                } finally {
                    if (activeGenerateCall === call) {
                        activeGenerateCall = null
                    }
                }
            }
            throw (lastExc ?: IOException("${settings.activeBackendShortName} 生成に失敗しました。"))
        }
    }

    /**
     * POST {baseUrl}/generate で複数プロンプトを 1 回の GPU 推論で生成する（1バッチ＝1試行）。
     * Colab バックエンドでトンネル失効（401/502/503/530 または接続前ネットワークエラー）が起きた場合のみ、
     * Drive から `colab_endpoint.json` を自動再取得し URL/トークンが更新されていれば 1 回自動リトライする。
     */
    suspend fun generateBatch(
        context: Context,
        prompts: List<String>,
        negativePrompts: List<String>,
        seeds: List<Long?>,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        sampler: String,
        idleTimeoutSecondsOverride: Int? = null
    ): Result<ModalGenerateResponse> = withContext(Dispatchers.IO) {
        var settings = resolveEffectiveSettings(context)
        if (settings.activeEndpointUrl.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (settings.isColabBackend) "Colab GPU が起動していません（colab_endpoint.json を確認してください）。" else "Modal エンドポイント URL が未設定です。"
                )
            )
        }
        if (!isGenerateInFlight.compareAndSet(false, true)) {
            return@withContext Result.failure(
                IOException("二重課金防止ガード: 別のクラウド生成リクエストが実行中のため新規送信をブロックしました。")
            )
        }
        cancelRequested.set(false)
        val effectiveIdleSec = if (settings.isColabBackend) {
            settings.colabIdleTimeoutSec
        } else {
            idleTimeoutSecondsOverride ?: settings.idleShutdownSeconds
        }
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
            idleTimeoutSeconds = effectiveIdleSec,
            gpuTier = settings.gpuTier
        ).apply {
            put("request_id", UUID.randomUUID().toString())
            put("acquire_timeout_sec", DEFAULT_ACQUIRE_TIMEOUT_SEC)
            put("server_timeout_sec", DEFAULT_SERVER_EXEC_TIMEOUT_SEC)
            put("expires_in_sec", 45)
        }
        val effectiveTimeoutSec = maxOf(settings.timeoutSeconds, if (prompts.size >= 8) 260 else 240)
        val httpClient = buildClient(timeoutSec = effectiveTimeoutSec)
        val startedNs = System.nanoTime()

        try {
            runCatching {
                var lastExc: Exception? = null
                for (attempt in 0..1) {
                    if (cancelRequested.get()) {
                        throw CancellationException("ユーザー操作によりキャンセルされました。")
                    }
                    val endpointUrl = settings.activeEndpointUrl
                    val apiToken = settings.activeApiToken
                    val backendShort = settings.activeBackendShortName
                    val gpuLabel = settings.activeGpuLabel
                    val url = "$endpointUrl/generate"
                    val req = Request.Builder()
                        .url(url)
                        .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                        .applyAuth(apiToken)
                        .build()
                    val call = httpClient.newCall(req)
                    activeGenerateCall = call
                    try {
                        call.execute().use { res ->
                            val elapsedNowSec = kotlin.math.round(((System.nanoTime() - startedNs) / 1_000_000_000.0) * 10.0) / 10.0
                            if (!res.isSuccessful) {
                                val raw = res.body?.string().orEmpty()
                                val errJson = runCatching { JSONObject(raw) }.getOrNull()

                                // Colab トンネル失効時は Drive から最新エンドポイントを再取得して 1 回自動リトライ
                                if (attempt == 0 && settings.isColabBackend &&
                                    ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(res.code)
                                ) {
                                    val refreshed = tryRefreshColabEndpointIfChanged(context, endpointUrl, apiToken)
                                    if (refreshed != null) {
                                        settings = refreshed
                                        continue
                                    }
                                }

                                // 5重チェック: Modal サーバー側で「未確保・キャンセル完了・runners==0・backlog==0」が明示保証された場合のみスキップ例外にする
                                val isVerifiedSafeAcquireSkip = !settings.isColabBackend &&
                                    (res.code == 503 || res.code == 429) &&
                                    errJson != null &&
                                    errJson.optBoolean("retryable", false) &&
                                    !errJson.optBoolean("gpu_acquired", true) &&
                                    errJson.optBoolean("cancelled", false) &&
                                    errJson.optInt("runners", -1) == 0 &&
                                    errJson.optInt("backlog", -1) == 0
                                if (isVerifiedSafeAcquireSkip) {
                                    val detail = errJson?.optString("detail", "").orEmpty()
                                        .ifBlank { "$backendShort $gpuLabel のGPU確保に失敗したためキャンセルしました。" }
                                    throw ModalGpuAcquireSkippedException(
                                        gpu = gpuLabel,
                                        detail = detail,
                                        message = "$detail (HTTP ${res.code}, elapsed=${elapsedNowSec}s)"
                                    )
                                }
                                val reason = errJson?.optString("reason", "").orEmpty()
                                if (res.code == 409 && reason == "backlog_not_empty") {
                                    val backlog = errJson?.optInt("backlog", -1) ?: -1
                                    val countLabel = if (backlog > 0) "${backlog}件" else "複数"
                                    throw IOException(
                                        "$backendShort $gpuLabel に過去の待機ジョブが${countLabel}残っているため一時ブロック中です [elapsed=${elapsedNowSec}s]"
                                    )
                                }
                                throw IOException("$backendShort 生成失敗 (HTTP ${res.code}, GPU=$gpuLabel, batch=${prompts.size}, elapsed=${elapsedNowSec}s, timeout=${effectiveTimeoutSec}s): ${raw.take(4000).ifBlank { res.message }}")
                            }
                            val body = res.body ?: throw IllegalStateException("$backendShort 応答ボディが空です (GPU=$gpuLabel, elapsed=${elapsedNowSec}s)。")
                            val parsedRes = JsonReader(body.charStream().buffered()).use { reader ->
                                parseGenerateResponseStream(reader, startedNs)
                            }
                            if (parsedRes.images.isEmpty()) {
                                throw IllegalStateException("$backendShort 応答に画像データが含まれていません (GPU=$gpuLabel, elapsed=${elapsedNowSec}s)。")
                            }
                            return@runCatching parsedRes
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ModalGpuAcquireSkippedException) {
                        throw e
                    } catch (e: Exception) {
                        if (attempt == 0 && settings.isColabBackend &&
                            ColabBridgePolicy.shouldRefreshEndpointOnThrowable(e)
                        ) {
                            val refreshed = tryRefreshColabEndpointIfChanged(context, endpointUrl, apiToken)
                            if (refreshed != null) {
                                settings = refreshed
                                continue
                            }
                        }
                        val elapsedNowSec = kotlin.math.round(((System.nanoTime() - startedNs) / 1_000_000_000.0) * 10.0) / 10.0
                        if (e.message?.contains("elapsed=") == true) {
                            lastExc = e
                            break
                        }
                        val hint = when {
                            e is java.net.SocketTimeoutException -> "クライアント応答待ちタイムアウト（コールドスタートまたは高ステップ並列生成で ${effectiveTimeoutSec}s 超過）"
                            e is java.net.UnknownHostException -> "DNS名前解決失敗（通信状態またはトンネル更新を確認）"
                            e is java.net.ConnectException -> "サーバー接続失敗"
                            else -> e.javaClass.simpleName
                        }
                        lastExc = IOException(
                            "${e.javaClass.simpleName}: ${e.message ?: "(no message)"} | $hint | Backend=$backendShort, GPU=$gpuLabel, batch=${prompts.size}, elapsed=${elapsedNowSec}s, clientTimeout=${effectiveTimeoutSec}s",
                            e
                        )
                        break
                    } finally {
                        if (activeGenerateCall === call) {
                            activeGenerateCall = null
                        }
                    }
                }
                throw (lastExc ?: IOException("${settings.activeBackendShortName} 生成に失敗しました。"))
            }
        } finally {
            isGenerateInFlight.set(false)
        }
    }

    /**
     * Modal から受け取った PNG バイト列を LunarTerminal の管理フォルダ (visual/images) に保存し、
     * プロンプト・カード状態・タグを紐づけて DataManager とクラウド差分同期へ登録する。
     */
    /** POST {baseUrl}/sleep (Colab 時は /shutdown + 親PC停止指示) で GPU コンテナ/ランタイムを即座に終了する。 */
    suspend fun sleepGpuNow(
        context: Context,
        targetGpu: String = "ALL",
        force: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        val settings = ModalImageGenStore.load(context)
        if (settings.isColabBackend) {
            return@withContext ColabBridgeClient.shutdownColabSession(context, force = force)
        }
        if (!settings.isConfigured) {
            return@withContext Result.failure(IllegalStateException("Modal エンドポイント URL が未設定です。"))
        }
        val url = "${settings.baseUrl}/sleep"
        val sleepBody = JSONObject()
            .put("gpu", targetGpu.ifBlank { "ALL" })
            .put("force", force)
            .toString()
        runCatching {
            val httpClient = buildClient(timeoutSec = 30)
            val req = Request.Builder()
                .url(url)
                .post(sleepBody.toRequestBody(JSON_MEDIA_TYPE))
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

    /**
     * Modal 生成ごとのフェーズ別所要時間・推定コストを Google ドライブ（user_data/modal_perf_log.json）へ追記する。
     * 直近 40 チャンク分をローリング保持し、ボトルネック分析や GPU 選定（L40S / L4 等）に活用する。
     */
    suspend fun appendPerfLogToDrive(
        context: Context,
        entry: JSONObject
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfigRaw(app)
            if (webAppUrl.isBlank() || token.isBlank()) return@runCatching false

            val maxEntries = 40
            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                val diaryFolderId = session.folderIds[VaultMediaCategory.DIARY].orEmpty()
                if (diaryFolderId.isBlank()) return@withValidSession false

                val existingEntries = mutableListOf<JSONObject>()
                val existingFile = runCatching {
                    GoogleDriveClient.findUserDataJsonDirect(
                        accessToken = session.accessToken,
                        diaryMediaFolderId = diaryFolderId,
                        fileName = "modal_perf_log.json"
                    )
                }.getOrNull()

                if (existingFile != null && existingFile.fileId.isNotBlank()) {
                    runCatching {
                        val httpClient = buildClient(timeoutSec = 30)
                        val req = Request.Builder()
                            .url("https://www.googleapis.com/drive/v3/files/${existingFile.fileId}?alt=media")
                            .get()
                            .header("Authorization", "Bearer ${session.accessToken}")
                            .build()
                        httpClient.newCall(req).execute().use { res ->
                            if (res.isSuccessful) {
                                val rawText = res.body?.string().orEmpty()
                                if (rawText.isNotBlank()) {
                                    val prevRoot = JSONObject(rawText)
                                    val prevArr = prevRoot.optJSONArray("entries")
                                    if (prevArr != null) {
                                        for (i in 0 until prevArr.length()) {
                                            prevArr.optJSONObject(i)?.let { existingEntries.add(it) }
                                        }
                                    }
                                }
                            }
                        }
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to read existing modal_perf_log.json: ${err.message}")
                    }
                }

                existingEntries.add(entry)
                val trimmed = if (existingEntries.size > maxEntries) {
                    existingEntries.takeLast(maxEntries)
                } else {
                    existingEntries
                }

                val entriesArr = JSONArray()
                trimmed.forEach { entriesArr.put(it) }
                val root = JSONObject().apply {
                    put("version", 1)
                    put("updatedAtMs", System.currentTimeMillis())
                    put(
                        "updatedAtIso",
                        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
                            .format(java.util.Date())
                    )
                    put("entryCount", entriesArr.length())
                    put("entries", entriesArr)
                }

                val uploaded = GoogleDriveClient.upsertUserDataJsonDirect(
                    accessToken = session.accessToken,
                    diaryMediaFolderId = diaryFolderId,
                    fileName = "modal_perf_log.json",
                    jsonText = root.toString(2)
                )
                uploaded != null
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to append modal perf log to Drive: ${err.message}")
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
            val ext = ColabBridgePolicy.detectImageFileExtension(pngBytes)
            val safeFile = File(visualRoot, "${prefix}_MODAL_${sequenceIndex}.$ext")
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

    private fun stripDataUriPrefixLocal(raw: String): String {
        val trimmed = raw.trim()
        val commaIdx = trimmed.indexOf(',')
        return if (trimmed.startsWith("data:", ignoreCase = true) && commaIdx in 1..128) {
            trimmed.substring(commaIdx + 1).trim()
        } else {
            trimmed
        }
    }

    private fun readJsonObjectToOrgJson(reader: JsonReader): JSONObject {
        val obj = JSONObject()
        reader.beginObject()
        while (reader.hasNext()) {
            val k = reader.nextName()
            when (reader.peek()) {
                JsonToken.NULL -> { reader.nextNull(); obj.put(k, JSONObject.NULL) }
                JsonToken.BOOLEAN -> obj.put(k, reader.nextBoolean())
                JsonToken.NUMBER -> {
                    val numStr = reader.nextString()
                    val asLong = numStr.toLongOrNull()
                    if (asLong != null) obj.put(k, asLong) else obj.put(k, numStr.toDoubleOrNull() ?: numStr)
                }
                JsonToken.STRING -> obj.put(k, reader.nextString())
                JsonToken.BEGIN_OBJECT -> obj.put(k, readJsonObjectToOrgJson(reader))
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return obj
    }

    private fun parseGenerateResponseStream(reader: JsonReader, startedNs: Long): ModalGenerateResponse {
        val decoded = mutableListOf<ModalGeneratedImageBytes>()
        var gpu = "L40S"
        var elapsed: Double? = null
        var infSec: Double? = null
        var loadSec: Double? = null
        var wasColdStart = false
        var batchSize: Int? = null
        var warmTtlSec = 60
        var loraGroups = 1
        var usedCompel = false
        var topSeed: Long? = null
        val appliedList = mutableListOf<String>()
        val missingList = mutableListOf<String>()
        var timingsStr: String? = null

        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            when (name) {
                "gpu" -> if (reader.peek() == JsonToken.STRING) gpu = reader.nextString().ifBlank { "L40S" } else reader.skipValue()
                "elapsed_sec" -> if (reader.peek() == JsonToken.NUMBER) elapsed = reader.nextDouble() else reader.skipValue()
                "inference_sec" -> if (reader.peek() == JsonToken.NUMBER) infSec = reader.nextDouble() else reader.skipValue()
                "model_load_sec" -> if (reader.peek() == JsonToken.NUMBER) loadSec = reader.nextDouble() else reader.skipValue()
                "was_cold_start" -> if (reader.peek() == JsonToken.BOOLEAN) wasColdStart = reader.nextBoolean() else reader.skipValue()
                "batch_size" -> if (reader.peek() == JsonToken.NUMBER) batchSize = reader.nextInt() else reader.skipValue()
                "warm_ttl_sec" -> if (reader.peek() == JsonToken.NUMBER) warmTtlSec = reader.nextInt().coerceIn(15, 600) else reader.skipValue()
                "lora_groups" -> if (reader.peek() == JsonToken.NUMBER) loraGroups = reader.nextInt().coerceAtLeast(1) else reader.skipValue()
                "used_compel" -> if (reader.peek() == JsonToken.BOOLEAN) usedCompel = reader.nextBoolean() else reader.skipValue()
                "seed" -> if (reader.peek() == JsonToken.NUMBER) topSeed = reader.nextLong() else reader.skipValue()
                "timings" -> if (reader.peek() == JsonToken.BEGIN_OBJECT) timingsStr = readJsonObjectToOrgJson(reader).toString() else reader.skipValue()
                "applied_loras" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            when (reader.peek()) {
                                JsonToken.BEGIN_OBJECT -> {
                                    var lName = ""
                                    var lWeight = 0.8
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "name" -> if (reader.peek() == JsonToken.STRING) lName = reader.nextString().trim() else reader.skipValue()
                                            "weight" -> if (reader.peek() == JsonToken.NUMBER) lWeight = reader.nextDouble() else reader.skipValue()
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                    if (lName.isNotEmpty()) {
                                        val shortName = lName.removeSuffix(".safetensors").removeSuffix(".ckpt")
                                        appliedList.add("$shortName (${String.format(java.util.Locale.US, "%.2f", lWeight)})")
                                    }
                                }
                                JsonToken.STRING -> {
                                    val rawName = reader.nextString().trim()
                                    if (rawName.isNotEmpty()) appliedList.add(rawName)
                                }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                "missing_loras" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (reader.peek() == JsonToken.STRING) {
                                val rawName = reader.nextString().trim()
                                if (rawName.isNotEmpty()) missingList.add(rawName)
                            } else {
                                reader.skipValue()
                            }
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                "images" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            when (reader.peek()) {
                                JsonToken.STRING -> {
                                    val cleaned = stripDataUriPrefixLocal(reader.nextString())
                                    val bytes = runCatching { Base64.decode(cleaned, Base64.DEFAULT) }.getOrNull()
                                    if (bytes != null && bytes.isNotEmpty()) {
                                        decoded.add(ModalGeneratedImageBytes(pngBytes = bytes, seed = topSeed, filename = null))
                                    }
                                }
                                JsonToken.BEGIN_OBJECT -> {
                                    var imgBytes: ByteArray? = null
                                    var imgSeed: Long? = null
                                    var imgFilename: String? = null
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "base64", "image_base64" -> {
                                                if (reader.peek() == JsonToken.STRING) {
                                                    val cleaned = stripDataUriPrefixLocal(reader.nextString())
                                                    val bytes = runCatching { Base64.decode(cleaned, Base64.DEFAULT) }.getOrNull()
                                                    if (bytes != null && bytes.isNotEmpty()) imgBytes = bytes
                                                } else {
                                                    reader.skipValue()
                                                }
                                            }
                                            "seed" -> if (reader.peek() == JsonToken.NUMBER) imgSeed = reader.nextLong() else reader.skipValue()
                                            "filename" -> if (reader.peek() == JsonToken.STRING) imgFilename = reader.nextString().ifBlank { null } else reader.skipValue()
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                    imgBytes?.let { b ->
                                        decoded.add(ModalGeneratedImageBytes(pngBytes = b, seed = imgSeed ?: topSeed, filename = imgFilename))
                                    }
                                }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                "image_base64", "base64" -> {
                    if (reader.peek() == JsonToken.STRING && decoded.isEmpty()) {
                        val cleaned = stripDataUriPrefixLocal(reader.nextString())
                        val bytes = runCatching { Base64.decode(cleaned, Base64.DEFAULT) }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            decoded.add(ModalGeneratedImageBytes(pngBytes = bytes, seed = topSeed, filename = null))
                        }
                    } else {
                        reader.skipValue()
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        val wallSec = kotlin.math.round(((System.nanoTime() - startedNs) / 1_000_000_000.0) * 1000.0) / 1000.0
        return ModalGenerateResponse(
            images = decoded,
            gpu = gpu,
            elapsedSec = elapsed ?: wallSec,
            inferenceSec = infSec,
            modelLoadSec = loadSec,
            wasColdStart = wasColdStart,
            batchSize = batchSize ?: decoded.size,
            warmTtlSec = warmTtlSec,
            loraGroups = loraGroups,
            appliedLoras = appliedList,
            missingLoras = missingList,
            usedCompel = usedCompel,
            httpRoundTripSec = wallSec,
            timingsJson = timingsStr
        )
    }
}
