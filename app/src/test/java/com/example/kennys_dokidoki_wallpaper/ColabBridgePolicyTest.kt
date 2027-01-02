package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ColabBridgePolicyTest {

    @Test
    fun extractDriveFolderId_supportsUrlsAndRawIds() {
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz",
            ColabBridgePolicy.extractDriveFolderId(
                "https://drive.google.com/drive/folders/1AbCdEfGhIjKlMnOpQrStUvWxYz?usp=sharing"
            )
        )
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz",
            ColabBridgePolicy.extractDriveFolderId(
                "https://drive.google.com/open?id=1AbCdEfGhIjKlMnOpQrStUvWxYz"
            )
        )
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz",
            ColabBridgePolicy.extractDriveFolderId("  1AbCdEfGhIjKlMnOpQrStUvWxYz  ")
        )
        assertEquals("", ColabBridgePolicy.extractDriveFolderId("invalid short"))
    }

    @Test
    fun parseEndpointJson_andLiveCheck_handleReadyStoppedAndStale() {
        val nowMs = 1_800_000_000_000L
        val readyJson = """
            {
              "version": 1,
              "status": "ready",
              "url": "https://sample-tunnel.trycloudflare.com/",
              "token": "sec_tok_123",
              "gpu": "A100-40GB",
              "vramGb": 40.0,
              "maxParallel": 4,
              "startedAtMs": ${nowMs - 60_000L},
              "updatedAtMs": ${nowMs - 5_000L},
              "idleTimeoutSec": 240,
              "checkpoint": "waiNSFWIllustrious_v140.safetensors",
              "checkpointCount": 1,
              "loraCount": 103,
              "ccuBalance": 188.5
            }
        """.trimIndent()

        val info = ColabBridgePolicy.parseEndpointJson(readyJson, fetchedAtMs = nowMs)
        assertNotNull(info)
        requireNotNull(info)
        assertEquals("ready", info.status)
        assertEquals("https://sample-tunnel.trycloudflare.com", info.url)
        assertEquals("sec_tok_123", info.token)
        assertEquals("A100-40GB", info.gpu)
        assertEquals(4, info.maxParallel)
        assertEquals(103, info.loraCount)
        assertEquals(188.5, info.ccuBalance, 0.01)
        assertTrue(ColabBridgePolicy.isEndpointLive(info, nowMs = nowMs))

        // Stale session (> 12h) is treated as not live
        assertFalse(
            ColabBridgePolicy.isEndpointLive(
                info,
                nowMs = nowMs + ColabBridgePolicy.ENDPOINT_MAX_STALE_MS + 60_000L
            )
        )

        // Stopped status is never live
        assertFalse(ColabBridgePolicy.isEndpointLive(info.copy(status = "stopped"), nowMs = nowMs))
    }

    @Test
    fun buildControlCommandJson_normalizesGpuAndClampsIdleTimeout() {
        val cmd = ColabBridgePolicy.buildControlCommandJson(
            action = "START",
            preferredGpu = "a100-40gb",
            idleTimeoutSec = 10,
            requestedAtMs = 123456L,
            requestId = "req-1"
        )
        assertEquals("start", cmd.getString("action"))
        assertEquals("A100", cmd.getString("gpu"))
        assertEquals(ColabBridgePolicy.MIN_IDLE_TIMEOUT_SEC, cmd.getInt("idleTimeoutSec"))
        assertEquals(123456L, cmd.getLong("requestedAtMs"))
        assertEquals("req-1", cmd.getString("requestId"))
    }

    @Test
    fun settings_switchesActiveEndpointBetweenModalAndColab() {
        val modalSettings = ModalImageGenSettings(
            backend = ImageGenBackend.MODAL_SERVERLESS,
            baseUrl = "https://modal.example.run",
            apiToken = "modal_tok",
            colabEndpointUrl = "https://colab.trycloudflare.com",
            colabApiToken = "colab_tok"
        )
        assertEquals("https://modal.example.run", modalSettings.activeEndpointUrl)
        assertEquals("modal_tok", modalSettings.activeApiToken)
        assertTrue(modalSettings.isCloudGpuBackend)
        assertFalse(modalSettings.isColabBackend)

        val colabSettings = modalSettings.copy(backend = ImageGenBackend.COLAB_BRIDGE)
        assertEquals("https://colab.trycloudflare.com", colabSettings.activeEndpointUrl)
        assertEquals("colab_tok", colabSettings.activeApiToken)
        assertEquals(ColabBridgePolicy.DEFAULT_IDLE_TIMEOUT_SEC, colabSettings.activeIdleTimeoutSec)
        assertTrue(colabSettings.isCloudGpuBackend)
        assertTrue(colabSettings.isColabBackend)
        assertEquals(ImageGenBackend.COLAB_BRIDGE, ImageGenBackend.fromPref("colab_bridge"))
    }

    @Test
    fun autoRefreshPolicy_matchesTunnelErrorsAndExcludesInferenceTimeouts() {
        assertTrue(ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(401))
        assertTrue(ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(502))
        assertTrue(ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(503))
        assertTrue(ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(530))
        assertFalse(ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(500))
        assertFalse(ColabBridgePolicy.shouldRefreshEndpointOnHttpStatus(409))

        assertTrue(ColabBridgePolicy.shouldRefreshEndpointOnThrowable(java.net.UnknownHostException("tunnel dead")))
        assertTrue(ColabBridgePolicy.shouldRefreshEndpointOnThrowable(java.net.ConnectException("refused")))
        assertFalse(ColabBridgePolicy.shouldRefreshEndpointOnThrowable(java.net.SocketTimeoutException("read timed out")))
    }

    @Test
    fun clampParallelAndEfficiencyStats_protectColabVramAndModalUsdMeter() {
        assertEquals(4, ColabBridgePolicy.maxParallelForGpuLabel("A100-40GB"))
        assertEquals(8, ColabBridgePolicy.maxParallelForGpuLabel("A100-80GB"))
        assertEquals(2, ColabBridgePolicy.maxParallelForGpuLabel("L4"))
        assertEquals(2, ColabBridgePolicy.clampParallelBatchSize(8, 2))
        assertEquals(4, ColabBridgePolicy.clampParallelBatchSize(4, 4))

        // Explicit zero USD cost (e.g. Colab-only usage) must NOT fall back to L40S USD rate
        val colabOnlyStats = ModalEfficiencyStats(
            totalImages = 32,
            totalBatches = 8,
            totalGpuSec = 240.0,
            totalEstimatedCostUsd = 0.0,
            lastGpuTier = "A100-40GB",
            hasExplicitCostTracking = true
        )
        assertEquals(0.0, colabOnlyStats.estimatedCostUsd, 0.00001)
        assertEquals(0.0, colabOnlyStats.monthlyFreeCreditPct, 0.00001)
        val roundTripped = ModalEfficiencyStats.fromJson(colabOnlyStats.toJson())
        assertTrue(roundTripped.hasExplicitCostTracking)
        assertEquals(0.0, roundTripped.estimatedCostUsd, 0.00001)
    }

    @Test
    fun detectImageFileExtension_identifiesWebpAndPngMagicBytes() {
        val webpBytes = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            0x24, 0x00, 0x00, 0x00,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte()
        )
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertEquals("webp", ColabBridgePolicy.detectImageFileExtension(webpBytes))
        assertEquals("png", ColabBridgePolicy.detectImageFileExtension(pngBytes))
        assertEquals("png", ColabBridgePolicy.detectImageFileExtension(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun parseEndpointJson_andControlCommand_supportPhaseErrorCodeOfflineAndFallbackGpus() {
        val nowMs = 1_800_000_000_000L
        val errJson = """
            {
              "version": 1,
              "status": "error",
              "phase": "error",
              "phaseElapsedSec": 57,
              "url": "",
              "gpu": "A100",
              "requestedGpu": "A100",
              "errorCode": "GPU_UNAVAILABLE",
              "hostVersion": "f9a1b2c",
              "hostMessage": "Colab A100 の在庫不足により割り当てできませんでした",
              "updatedAtMs": $nowMs
            }
        """.trimIndent()
        val parsedErr = ColabBridgePolicy.parseEndpointJson(errJson, fetchedAtMs = nowMs)
        assertNotNull(parsedErr)
        requireNotNull(parsedErr)
        assertEquals("error", parsedErr.phase)
        assertEquals(57, parsedErr.phaseElapsedSec)
        assertEquals("A100", parsedErr.requestedGpu)
        assertEquals("GPU_UNAVAILABLE", parsedErr.errorCode)
        assertEquals("f9a1b2c", parsedErr.hostVersion)
        assertFalse(ColabBridgePolicy.isEndpointLive(parsedErr, nowMs = nowMs))

        val offlineInfo = parsedErr.copy(status = "offline", phase = "offline", url = "")
        assertFalse(ColabBridgePolicy.isEndpointLive(offlineInfo, nowMs = nowMs))

        val cmdWithFallback = ColabBridgePolicy.buildControlCommandJson(
            action = "start",
            preferredGpu = "A100",
            idleTimeoutSec = 60,
            requestedAtMs = 999L,
            requestId = "req-fb",
            fallbackGpus = listOf("l4", "T4", "L4"),
            forceResetSessions = true
        )
        assertEquals(60, cmdWithFallback.getInt("idleTimeoutSec"))
        assertTrue(cmdWithFallback.getBoolean("forceResetSessions"))
        val fbArr = cmdWithFallback.getJSONArray("fallbackGpus")
        assertEquals(2, fbArr.length())
        assertEquals("L4", fbArr.getString(0))
        assertEquals("T4", fbArr.getString(1))

        val cmdDisabledFallback = ColabBridgePolicy.buildControlCommandJson(
            action = "start",
            preferredGpu = "A100",
            fallbackGpus = emptyList()
        )
        assertEquals(0, cmdDisabledFallback.getJSONArray("fallbackGpus").length())
    }
}
