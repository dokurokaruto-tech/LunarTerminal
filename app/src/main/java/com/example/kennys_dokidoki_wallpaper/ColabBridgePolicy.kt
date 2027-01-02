package com.example.kennys_dokidoki_wallpaper

import org.json.JSONObject

/**
 * 親子共有 Google Drive フォルダ上の `colab_endpoint.json` を表現するスナップショット。
 */
data class ColabEndpointInfo(
    val status: String = "stopped",
    val url: String = "",
    val token: String = "",
    val gpu: String = "A100-40GB",
    val vramGb: Double = 0.0,
    val maxParallel: Int = 4,
    val estCuPerHour: Double = 5.4,
    val startedAt: String = "",
    val startedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val idleTimeoutSec: Int = 240,
    val checkpoint: String = "",
    val checkpointCount: Int = 0,
    val loraCount: Int = 0,
    val ccuBalance: Double = -1.0,
    val ccuHourlyRate: Double = 0.0,
    val hostStatus: String = "",
    val hostMessage: String = "",
    val hostVersion: String = "",
    val stopReason: String = "",
    val phase: String = "",
    val phaseElapsedSec: Int = 0,
    val requestedGpu: String = "",
    val errorCode: String = "",
    val fetchedAtMs: Long = 0L
) {
    val isReadyStatus: Boolean
        get() = status.equals("ready", ignoreCase = true) && url.isNotBlank()

    fun toJson(): JSONObject = JSONObject().apply {
        put("status", status)
        put("url", url)
        put("token", token)
        put("gpu", gpu)
        put("vramGb", vramGb)
        put("maxParallel", maxParallel)
        put("estCuPerHour", estCuPerHour)
        put("startedAt", startedAt)
        put("startedAtMs", startedAtMs)
        put("updatedAtMs", updatedAtMs)
        put("idleTimeoutSec", idleTimeoutSec)
        put("checkpoint", checkpoint)
        put("checkpointCount", checkpointCount)
        put("loraCount", loraCount)
        put("ccuBalance", ccuBalance)
        put("ccuHourlyRate", ccuHourlyRate)
        put("hostStatus", hostStatus)
        put("hostMessage", hostMessage)
        put("hostVersion", hostVersion)
        put("stopReason", stopReason)
        put("phase", phase)
        put("phaseElapsedSec", phaseElapsedSec)
        put("requestedGpu", requestedGpu)
        put("errorCode", errorCode)
        put("fetchedAtMs", fetchedAtMs)
    }
}

/**
 * Google Colab Bridge の純粋ロジック（URL/フォルダID抽出・JSON解析・鮮度判定）。
 * Android 依存を持たないため JVM 単体テストで直接検証可能。
 */
object ColabBridgePolicy {

    const val ENDPOINT_FILE_NAME = "colab_endpoint.json"
    const val CONTROL_FILE_NAME = "colab_control.json"
    const val DEFAULT_IDLE_TIMEOUT_SEC = 240
    const val MIN_IDLE_TIMEOUT_SEC = 60
    const val MAX_IDLE_TIMEOUT_SEC = 1800
    const val ENDPOINT_MAX_STALE_MS = 12L * 60L * 60L * 1000L // 12 hours max Colab session

    val SUPPORTED_GPU_PREFS = listOf("A100", "L4", "T4")

    private val DRIVE_FOLDER_URL_RE = Regex(
        """(?:folders/|id=)([a-zA-Z0-9_-]{10,})"""
    )
    private val RAW_ID_RE = Regex("""^[a-zA-Z0-9_-]{10,}$""")

    /**
     * Google Drive の共有フォルダ URL または生フォルダ ID から安全にフォルダ ID のみを抽出する。
     */
    fun extractDriveFolderId(rawInput: String?): String {
        val trimmed = rawInput?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val match = DRIVE_FOLDER_URL_RE.find(trimmed)
        if (match != null) {
            return match.groupValues[1].trim()
        }
        return if (RAW_ID_RE.matches(trimmed)) trimmed else ""
    }

    fun normalizePreferredGpu(raw: String?): String {
        val upper = raw?.trim()?.uppercase().orEmpty()
        return when {
            upper.contains("A100") -> "A100"
            upper.contains("L4") -> "L4"
            upper.contains("T4") -> "T4"
            else -> "A100"
        }
    }

    fun clampIdleTimeoutSec(raw: Int): Int =
        raw.coerceIn(MIN_IDLE_TIMEOUT_SEC, MAX_IDLE_TIMEOUT_SEC)

    fun maxParallelForGpuLabel(gpuLabel: String?): Int {
        val u = gpuLabel?.trim()?.uppercase().orEmpty()
        return when {
            u.contains("H100") || u.contains("A100-80") || u.contains("80GB") -> 8
            u.contains("A100") -> 4
            u.contains("L4") -> 2
            u.contains("T4") || u.contains("V100") -> 1
            else -> 4
        }
    }

    fun clampParallelBatchSize(requested: Int, maxParallel: Int): Int {
        val safeMax = maxParallel.coerceIn(1, 16)
        return requested.coerceIn(1, safeMax)
    }

    /**
     * Colab トンネル失効・再起動に伴う HTTP ステータスコード（401 / 502 / 503 / 530）の場合に
     * Drive の `colab_endpoint.json` を自動再取得して 1 回リトライすべきかを判定する。
     */
    fun shouldRefreshEndpointOnHttpStatus(httpCode: Int): Boolean =
        httpCode == 401 || httpCode == 502 || httpCode == 503 || httpCode == 530

    /**
     * トンネル接続確立前のネットワーク障害（DNS失敗・接続拒否等）で自動再取得リトライすべきかを判定する。
     * 推論中タイムアウト（SocketTimeoutException）等は二重実行防止のため対象外とする。
     */
    fun shouldRefreshEndpointOnThrowable(exc: Throwable): Boolean {
        var cur: Throwable? = exc
        while (cur != null) {
            if (cur is java.net.SocketTimeoutException || cur is kotlinx.coroutines.CancellationException) {
                return false
            }
            if (cur is java.net.UnknownHostException ||
                cur is java.net.ConnectException ||
                cur is java.net.NoRouteToHostException ||
                cur is javax.net.ssl.SSLException
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun parseEndpointJson(rawJson: String, fetchedAtMs: Long = System.currentTimeMillis()): ColabEndpointInfo? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = JSONObject(trimmed)
            val status = obj.optString("status", "stopped").trim().lowercase().ifEmpty { "stopped" }
            val rawUrl = obj.optString("url", "").trim()
            val normalizedUrl = if (rawUrl.isNotEmpty()) ModalImageGenProtocol.normalizeBaseUrl(rawUrl) else ""
            val token = obj.optString("token", "").trim()
            val gpu = obj.optString("gpu", "A100-40GB").trim().ifEmpty { "A100-40GB" }
            val vramGb = obj.optDouble("vramGb", 0.0).takeIf { !it.isNaN() } ?: 0.0
            val maxParallel = obj.optInt("maxParallel", if (gpu.contains("L4", true)) 2 else 4).coerceIn(1, 16)
            val estCu = obj.optDouble("estCuPerHour", if (gpu.contains("L4", true)) 1.7 else 5.4)
                .takeIf { !it.isNaN() } ?: 5.4
            val ccuBalance = if (obj.has("ccuBalance") && !obj.isNull("ccuBalance")) {
                obj.optDouble("ccuBalance", -1.0).takeIf { !it.isNaN() } ?: -1.0
            } else {
                -1.0
            }
            val ccuHourlyRate = if (obj.has("ccuHourlyRate") && !obj.isNull("ccuHourlyRate")) {
                obj.optDouble("ccuHourlyRate", 0.0).takeIf { !it.isNaN() } ?: 0.0
            } else {
                0.0
            }
            ColabEndpointInfo(
                status = status,
                url = normalizedUrl,
                token = token,
                gpu = gpu,
                vramGb = vramGb,
                maxParallel = maxParallel,
                estCuPerHour = estCu,
                startedAt = obj.optString("startedAt", "").trim(),
                startedAtMs = obj.optLong("startedAtMs", 0L),
                updatedAtMs = obj.optLong("updatedAtMs", 0L),
                idleTimeoutSec = clampIdleTimeoutSec(obj.optInt("idleTimeoutSec", DEFAULT_IDLE_TIMEOUT_SEC)),
                checkpoint = obj.optString("checkpoint", "").trim(),
                checkpointCount = obj.optInt("checkpointCount", 0).coerceAtLeast(0),
                loraCount = obj.optInt("loraCount", 0).coerceAtLeast(0),
                ccuBalance = ccuBalance,
                ccuHourlyRate = ccuHourlyRate,
                hostStatus = obj.optString("hostStatus", "").trim(),
                hostMessage = obj.optString("hostMessage", "").trim(),
                hostVersion = obj.optString("hostVersion", "").trim(),
                stopReason = obj.optString("stopReason", "").trim(),
                phase = obj.optString("phase", "").trim(),
                phaseElapsedSec = obj.optInt("phaseElapsedSec", 0).coerceAtLeast(0),
                requestedGpu = obj.optString("requestedGpu", "").trim(),
                errorCode = obj.optString("errorCode", "").trim(),
                fetchedAtMs = fetchedAtMs
            )
        }.getOrNull()
    }

    /**
     * 取得したエンドポイントが現在利用可能なライブ状態かどうかを判定する。
     */
    fun isEndpointLive(info: ColabEndpointInfo?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (info == null) return false
        if (!info.isReadyStatus) return false
        val refMs = maxOf(info.updatedAtMs, info.startedAtMs)
        if (refMs > 0L && (nowMs - refMs) > ENDPOINT_MAX_STALE_MS) {
            return false
        }
        return true
    }

    /**
     * 画像バイト列の先頭マジックバイトから適切な拡張子（"webp" または "png"）を判定する。
     */
    fun detectImageFileExtension(bytes: ByteArray): String {
        val isWebp = bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        return if (isWebp) "webp" else "png"
    }

    /**
     * 親PCの常駐ソフト (`Colab Bridge`) 宛ての制御コマンド JSON (`colab_control.json`) を組み立てる。
     */
    fun buildControlCommandJson(
        action: String,
        preferredGpu: String = "A100",
        idleTimeoutSec: Int = DEFAULT_IDLE_TIMEOUT_SEC,
        requestedAtMs: Long = System.currentTimeMillis(),
        requestId: String = "",
        fallbackGpus: List<String>? = null,
        forceResetSessions: Boolean = false
    ): JSONObject {
        val cleanAction = action.trim().lowercase().ifEmpty { "start" }
        return JSONObject().apply {
            put("version", 1)
            put("action", cleanAction)
            put("gpu", normalizePreferredGpu(preferredGpu))
            put("idleTimeoutSec", clampIdleTimeoutSec(idleTimeoutSec))
            put("requestedAtMs", requestedAtMs)
            if (requestId.isNotBlank()) {
                put("requestId", requestId.trim())
            }
            if (fallbackGpus != null) {
                val arr = org.json.JSONArray()
                fallbackGpus.map { it.trim().uppercase() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .forEach { arr.put(it) }
                put("fallbackGpus", arr)
            }
            if (forceResetSessions) {
                put("forceResetSessions", true)
            }
        }
    }
}
