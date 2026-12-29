package com.example.kennys_dokidoki_wallpaper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.Locale
import kotlin.random.Random

/**
 * Prism Gallery（VisualThemeActivity の WebView）から Modal サーバーレス GPU (L40S) の
 * エンジン切替・接続確認・Modal Volume モデル/LoRA取得・4枚並列バッチ・ガチャ連打キュー・効率可視化を制御する JS ブリッジ。
 *
 * WebView からは `window.LunarModal` として公開される。
 */
class ModalVisualBridge(
    private val activity: AppCompatActivity,
    private val scope: CoroutineScope,
    private val onNotifyModal: (String) -> Unit,
    private val onNotifyBuilder: (String) -> Unit,
    private val onLibraryUpdated: () -> Unit
) {
    private data class QueuedCloudBatch(
        val snapshot: GeneratedImageTagBinding.Snapshot,
        val preparedImages: List<GeneratedImageTagBinding.PreparedImage>,
        val seeds: List<Long?>
    )

    private val queueLock = Any()
    private val burstQueue = ArrayDeque<QueuedCloudBatch>()

    @Volatile
    private var lastProbe: ModalProbeResult? = null

    @Volatile
    private var lastProbeAtMs: Long = 0L

    @Volatile
    private var isProbing: Boolean = false

    @Volatile
    private var isLoadingCatalog: Boolean = false

    @Volatile
    private var lastCatalogError: String = ""

    @Volatile
    private var lastElapsedSec: Double? = null

    @Volatile
    private var queuedBatchesCount: Int = 0

    @Volatile
    private var completedInBurst: Int = 0

    @Volatile
    private var totalQueuedInBurst: Int = 0

    @Volatile
    private var lastAppliedLoras: List<String> = emptyList()

    @Volatile
    private var lastMissingLoras: List<String> = emptyList()

    @Volatile
    private var lastLoraGroups: Int = 1

    @Volatile
    private var lastUsedCompel: Boolean = false

    @Volatile
    private var lastErrorText: String = ""

    @Volatile
    private var lastErrorUploadedToDrive: Boolean = false

    @Volatile
    private var lastErrorAtMs: Long = 0L

    private var probeJob: Job? = null
    private var catalogJob: Job? = null
    private var queueWorkerJob: Job? = null

    fun onDestroy() {
        probeJob?.cancel()
        catalogJob?.cancel()
        queueWorkerJob?.cancel()
        synchronized(queueLock) {
            burstQueue.clear()
            queuedBatchesCount = 0
        }
    }

    @JavascriptInterface
    fun getModalStateJson(): String {
        return try {
            val settings = ModalImageGenStore.load(activity)
            val catalog = ModalImageGenStore.loadCachedCatalog(activity)
            val stats = ModalImageGenStore.loadStats(activity)
            val genState = GenerationProgressManager.state.value
            val probe = lastProbe

            JSONObject().apply {
                put("backend", settings.backend.prefValue)
                put("backendLabel", settings.backend.displayLabel)
                put("isModalActive", settings.backend == ImageGenBackend.MODAL_SERVERLESS)
                put("configured", settings.isConfigured)
                put("baseUrl", settings.baseUrl)
                put("hasApiToken", settings.apiToken.isNotBlank())
                put("timeoutSeconds", settings.timeoutSeconds)
                put("autoSaveToGallery", settings.autoSaveToGallery)
                put("parallelBatchSize", settings.parallelBatchSize)
                put("batchRandomMode", settings.batchRandomMode.prefValue)
                put("triggerMode", settings.triggerMode.prefValue)
                put("localBaselineSecPerImage", settings.localBaselineSecPerImage.toDouble())
                put("idleShutdownSeconds", settings.idleShutdownSeconds)
                put("selectedCheckpoint", settings.selectedCheckpoint)
                put("selectedLoras", JSONArray().apply {
                    settings.selectedLoras.forEach { put(it.normalized().toJson()) }
                })
                put("summaryLabel", ModalImageGenStore.buildSummaryLabel(activity))
                put("catalog", JSONObject().apply {
                    put("checkpoints", JSONArray(catalog.checkpoints))
                    put("loras", JSONArray(catalog.loras))
                    put("gpu", catalog.gpu)
                    put("fetchedAtMs", catalog.fetchedAtMs)
                })
                if (probe != null) {
                    put("probe", JSONObject().apply {
                        put("ok", probe.ok)
                        put("statusCode", probe.statusCode)
                        put("gpu", probe.gpu)
                        put("checkpointCount", probe.checkpointCount)
                        put("loraCount", probe.loraCount)
                        put("message", probe.message)
                        put("latencyMs", probe.latencyMs)
                        put("checkedAtMs", lastProbeAtMs)
                    })
                } else {
                    put("probe", JSONObject.NULL)
                }
                put("isProbing", isProbing)
                put("isLoadingCatalog", isLoadingCatalog)
                put("lastCatalogError", lastCatalogError)
                put("isGenerating", genState.isGenerating || (queueWorkerJob?.isActive == true))
                put("currentBatch", genState.currentBatch)
                put("totalBatch", genState.totalBatch)
                put("statusText", genState.statusText)
                put("queuedBatches", queuedBatchesCount)
                put("completedInBurst", completedInBurst)
                put("totalQueuedInBurst", totalQueuedInBurst)
                put("stats", stats.toJson())
                put("lastAppliedLoras", JSONArray(lastAppliedLoras))
                put("lastMissingLoras", JSONArray(lastMissingLoras))
                put("lastLoraGroups", lastLoraGroups)
                put("lastUsedCompel", lastUsedCompel)
                put("lastErrorText", lastErrorText)
                put("lastErrorUploadedToDrive", lastErrorUploadedToDrive)
                put("lastErrorAtMs", lastErrorAtMs)
                lastElapsedSec?.let { put("lastElapsedSec", it) }
            }.toString()
        } catch (e: Exception) {
            Log.e(TAG, "getModalStateJson failed", e)
            JSONObject().put("error", e.message ?: "unknown").toString()
        }
    }

    @JavascriptInterface
    fun setImageGenBackend(backendPref: String): Boolean {
        return try {
            val target = ImageGenBackend.fromPref(backendPref)
            ModalImageGenStore.setBackend(activity, target)
            onNotifyModal("backend_changed")
            onNotifyBuilder("modal_backend")
            true
        } catch (e: Exception) {
            Log.e(TAG, "setImageGenBackend failed", e)
            false
        }
    }

    @JavascriptInterface
    fun setCloudGenMode(
        parallelBatchSize: Int,
        randomModePref: String,
        triggerModePref: String
    ): Boolean {
        return try {
            val cur = ModalImageGenStore.load(activity)
            val updated = cur.copy(
                parallelBatchSize = parallelBatchSize.coerceIn(1, 4),
                batchRandomMode = ModalBatchRandomMode.fromPref(randomModePref),
                triggerMode = ModalGenTriggerMode.fromPref(triggerModePref)
            )
            ModalImageGenStore.save(activity, updated)
            onNotifyModal("cloud_mode_changed")
            true
        } catch (e: Exception) {
            Log.e(TAG, "setCloudGenMode failed", e)
            false
        }
    }

    @JavascriptInterface
    fun setIdleShutdownSeconds(seconds: Int): Boolean {
        return try {
            val cur = ModalImageGenStore.load(activity)
            val clamped = seconds.coerceIn(15, 180)
            ModalImageGenStore.save(activity, cur.copy(idleShutdownSeconds = clamped))
            onNotifyModal("idle_timeout_changed")
            true
        } catch (e: Exception) {
            Log.e(TAG, "setIdleShutdownSeconds failed", e)
            false
        }
    }

    @JavascriptInterface
    fun sleepModalGpuNow(showToast: Boolean) {
        scope.launch {
            val res = ModalImageGenClient.sleepGpuNow(activity)
            onNotifyModal("gpu_slept")
            if (showToast) {
                withContext(Dispatchers.Main) {
                    res.onSuccess { msg ->
                        Toast.makeText(activity, "🧊 $msg", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            activity,
                            "GPU停止エラー: ${err.message ?: err.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    @JavascriptInterface
    fun resetEfficiencyStats(): Boolean {
        return try {
            ModalImageGenStore.resetStats(activity)
            onNotifyModal("stats_reset")
            true
        } catch (e: Exception) {
            Log.e(TAG, "resetEfficiencyStats failed", e)
            false
        }
    }

    private fun recordModalError(action: String, detail: String, extra: Map<String, Any?> = emptyMap()) {
        val settings = ModalImageGenStore.load(activity)
        val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val formatted = buildString {
            appendLine("=== LunarTerminal Modal Error ===")
            appendLine("Time: $ts")
            appendLine("Action: $action")
            appendLine("Endpoint: ${settings.baseUrl}")
            appendLine("Checkpoint: ${settings.selectedCheckpoint.ifBlank { "(auto)" }}")
            appendLine("Batch: ${settings.parallelBatchSize} (${settings.batchRandomMode.prefValue} / ${settings.triggerMode.prefValue})")
            extra.forEach { (k, v) -> if (v != null) appendLine("$k: $v") }
            appendLine("--- Detail ---")
            append(detail.trim())
        }
        lastErrorText = formatted
        lastErrorAtMs = System.currentTimeMillis()
        lastErrorUploadedToDrive = false
        onNotifyModal("error_recorded")

        scope.launch {
            val ok = ModalImageGenClient.uploadErrorLogToDrive(
                context = activity,
                action = action,
                endpointUrl = settings.baseUrl,
                errorDetail = formatted,
                extraInfo = extra
            )
            lastErrorUploadedToDrive = ok
            onNotifyModal("error_uploaded")
        }
    }

    @JavascriptInterface
    fun copyModalLastError(): Boolean {
        val text = lastErrorText
        if (text.isBlank()) return false
        return try {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("LunarTerminal Modal Error", text))
            activity.runOnUiThread {
                Toast.makeText(activity, "📋 エラーログをコピーしました", Toast.LENGTH_SHORT).show()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "copyModalLastError failed", e)
            false
        }
    }

    @JavascriptInterface
    fun clearModalLastError() {
        lastErrorText = ""
        lastErrorUploadedToDrive = false
        lastErrorAtMs = 0L
        onNotifyModal("error_cleared")
    }

    @JavascriptInterface
    fun probeModalBackend(showToast: Boolean) {
        probeJob?.cancel()
        isProbing = true
        onNotifyModal("probe_start")
        probeJob = scope.launch {
            try {
                val res = ModalImageGenClient.probe(activity)
                lastProbe = res
                lastProbeAtMs = System.currentTimeMillis()
                isProbing = false
                onNotifyModal("probe_done")
                if (showToast) {
                    withContext(Dispatchers.Main) {
                        val text = if (res.ok) {
                            "Modal (${res.gpu}) 接続OK · ${res.latencyMs}ms"
                        } else {
                            "Modal 接続エラー: ${res.message}"
                        }
                        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                isProbing = false
                lastProbe = ModalProbeResult(
                    ok = false,
                    statusCode = 0,
                    message = e.message ?: e.javaClass.simpleName
                )
                lastProbeAtMs = System.currentTimeMillis()
                onNotifyModal("probe_error")
            }
        }
    }

    @JavascriptInterface
    fun refreshModalCatalog(showToast: Boolean) {
        catalogJob?.cancel()
        isLoadingCatalog = true
        lastCatalogError = ""
        onNotifyModal("catalog_start")
        catalogJob = scope.launch {
            try {
                val res = ModalImageGenClient.fetchCatalog(activity)
                isLoadingCatalog = false
                res.onSuccess { cat ->
                    lastCatalogError = ""
                    onNotifyModal("catalog_loaded")
                    onNotifyBuilder("modal_catalog")
                    if (showToast) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                activity,
                                "クラウドモデル取得完了: ベース ${cat.checkpoints.size}件 / LoRA ${cat.loras.size}件",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }.onFailure { err ->
                    lastCatalogError = err.message ?: err.javaClass.simpleName
                    onNotifyModal("catalog_error")
                    if (showToast) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                activity,
                                "クラウドモデル取得失敗: $lastCatalogError",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                isLoadingCatalog = false
                lastCatalogError = e.message ?: e.javaClass.simpleName
                onNotifyModal("catalog_error")
            }
        }
    }

    @JavascriptInterface
    fun selectModalCheckpoint(checkpointName: String): Boolean {
        return try {
            val current = ModalImageGenStore.load(activity)
            val updated = current.copy(selectedCheckpoint = checkpointName.trim())
            ModalImageGenStore.save(activity, updated)
            onNotifyModal("checkpoint_changed")
            onNotifyBuilder("modal_checkpoint")
            true
        } catch (e: Exception) {
            Log.e(TAG, "selectModalCheckpoint failed", e)
            false
        }
    }

    @JavascriptInterface
    fun saveModalLorasJson(lorasJson: String): Boolean {
        return try {
            val parsed = ModalImageGenProtocol.decodeLorasJson(lorasJson)
            val current = ModalImageGenStore.load(activity)
            ModalImageGenStore.save(activity, current.copy(selectedLoras = parsed))
            onNotifyModal("loras_changed")
            onNotifyBuilder("modal_loras")
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveModalLorasJson failed", e)
            false
        }
    }

    @JavascriptInterface
    fun saveModalEndpointConfig(
        baseUrl: String,
        apiToken: String,
        keepExistingToken: Boolean,
        timeoutSeconds: Int,
        autoSaveToGallery: Boolean
    ): Boolean {
        return try {
            val current = ModalImageGenStore.load(activity)
            val resolvedToken = if (keepExistingToken && apiToken.isBlank()) {
                current.apiToken
            } else {
                apiToken.trim()
            }
            val updated = current.copy(
                baseUrl = ModalImageGenProtocol.normalizeBaseUrl(baseUrl),
                apiToken = resolvedToken,
                timeoutSeconds = timeoutSeconds.coerceIn(30, 600),
                autoSaveToGallery = autoSaveToGallery
            )
            ModalImageGenStore.save(activity, updated)
            onNotifyModal("config_saved")
            onNotifyBuilder("modal_config")
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveModalEndpointConfig failed", e)
            false
        }
    }

    @JavascriptInterface
    fun openNativeModalSettings() {
        activity.runOnUiThread {
            ModalImageGenSettingsUi.showSettingsDialog(activity, fullScreen = false) {
                onNotifyModal("native_settings_closed")
                onNotifyBuilder("modal_config")
            }
        }
    }

    @JavascriptInterface
    fun clearBurstQueue(): Boolean {
        synchronized(queueLock) {
            val droppedImages = burstQueue.sumOf { it.preparedImages.size }
            burstQueue.clear()
            queuedBatchesCount = 0
            totalQueuedInBurst = (totalQueuedInBurst - droppedImages).coerceAtLeast(completedInBurst)
        }
        onNotifyModal("queue_cleared")
        return true
    }

    @JavascriptInterface
    fun cancelModalGeneration(graceful: Boolean) {
        if (graceful) {
            clearBurstQueue()
            GenerationProgressManager.shouldStopGracefully = true
        } else {
            clearBurstQueue()
            GenerationProgressManager.shouldInterrupt = true
        }
        onNotifyModal("cancel_requested")
    }

    /**
     * 連打ガチャモード用：タップするたびに並列バッチ（1/2/4枚）を即座にキューへ積む。
     * 生成中でも画面遷移せずそのまま連打可能。
     */
    @JavascriptInterface
    fun triggerGachaTap(): String {
        val settings = ModalImageGenStore.load(activity)
        if (!settings.isConfigured) {
            onNotifyModal("config_required")
            return JSONObject().put("ok", false).put("reason", "unconfigured").toString()
        }

        val selected = PromptCardManager.promptCards.mapNotNull { card ->
            val lv = PromptCardManager.selectionLevels[card.id] ?: 0
            if (lv > 0) card to lv else null
        }
        if (selected.isEmpty() && PromptCardManager.randomEnabledCategories.isEmpty()) {
            activity.runOnUiThread {
                Toast.makeText(
                    activity,
                    "プロンプトカードを選ぶか、カテゴリランダムをONにしてください。",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return JSONObject().put("ok", false).put("reason", "no_cards").toString()
        }

        val batchSize = settings.parallelBatchSize.coerceIn(1, 4)
        val snapshot = buildCurrentBuilderSnapshot(batchSize)
        val (preparedList, seedsList) = buildPreparedForParallelBatch(
            snapshot = snapshot,
            count = batchSize,
            randomMode = settings.batchRandomMode
        )
        if (preparedList.isEmpty()) {
            return JSONObject().put("ok", false).put("reason", "empty_prompt").toString()
        }

        var newDepth = 0
        var newTotal = 0
        synchronized(queueLock) {
            if (queueWorkerJob?.isActive != true) {
                completedInBurst = 0
                totalQueuedInBurst = 0
            }
            burstQueue.addLast(QueuedCloudBatch(snapshot, preparedList, seedsList))
            queuedBatchesCount = burstQueue.size
            totalQueuedInBurst += preparedList.size
            newDepth = queuedBatchesCount
            newTotal = totalQueuedInBurst
            if (queueWorkerJob?.isActive != true) {
                GenerationProgressManager.shouldInterrupt = false
                GenerationProgressManager.shouldStopGracefully = false
                GenerationProgressManager.startGeneration(batchMode = true, total = newTotal.coerceAtLeast(1))
                queueWorkerJob = scope.launch { drainBurstQueue() }
            } else {
                GenerationProgressManager.updateBatchProgress(
                    current = (completedInBurst + 1).coerceAtMost(newTotal),
                    total = newTotal,
                    completedCount = completedInBurst
                )
            }
        }
        onNotifyModal("gacha_enqueued")
        onNotifyBuilder("gen_start")
        return JSONObject()
            .put("ok", true)
            .put("addedImages", preparedList.size)
            .put("queuedBatches", newDepth)
            .put("totalQueued", newTotal)
            .toString()
    }

    private fun buildCurrentBuilderSnapshot(batchCount: Int): GeneratedImageTagBinding.Snapshot {
        val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val gen = BuilderGenSettingPolicy.sanitize(
            BuilderGenSettingPolicy.Settings(
                width = prefs.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH),
                height = prefs.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT),
                steps = prefs.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS),
                batch = batchCount,
                sampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                    ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
            )
        )
        val cfgScale = prefs.getFloat("gen_cfg_scale", BuilderGenSettingPolicy.DEFAULT_CFG_SCALE)
        val seedLock = if (prefs.contains("gen_seed_lock")) {
            prefs.getLong("gen_seed_lock", -1L).takeIf { it >= 0L }
        } else {
            null
        }
        val baseNegative = prefs.getString("gen_base_negative", "") ?: ""
        val selected = PromptCardManager.promptCards.mapNotNull { card ->
            val lv = PromptCardManager.selectionLevels[card.id] ?: 0
            if (lv > 0) card to lv else null
        }
        return GeneratedImageTagBinding.snapshotAtStart(
            selected = selected,
            roster = PromptCardManager.promptCards.toList(),
            randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
            randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
            width = gen.width,
            height = gen.height,
            steps = gen.steps,
            sampler = gen.sampler,
            batchCount = batchCount,
            cfgScale = cfgScale,
            seed = seedLock,
            baseNegativePrompt = baseNegative,
            cardColorConfigs = PromptCardManager.cardColorConfigs.toMap()
        )
    }

    private fun buildPreparedForParallelBatch(
        snapshot: GeneratedImageTagBinding.Snapshot,
        count: Int,
        randomMode: ModalBatchRandomMode
    ): Pair<List<GeneratedImageTagBinding.PreparedImage>, List<Long?>> {
        val safeCount = count.coerceIn(1, 4)
        return if (randomMode == ModalBatchRandomMode.SAME_DRAW && safeCount > 1) {
            val single = GeneratedImageTagBinding.buildPreparedImages(
                snapshot.copy(batchCount = 1),
                chance = { Random.nextInt(100) },
                pickIndex = { size -> Random.nextInt(size) }
            ).firstOrNull() ?: return emptyList<GeneratedImageTagBinding.PreparedImage>() to emptyList()
            val baseSeed = single.seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
            val list = List(safeCount) { single }
            val seeds = List(safeCount) { idx -> baseSeed + idx }
            list to seeds
        } else {
            val list = GeneratedImageTagBinding.buildPreparedImages(
                snapshot.copy(batchCount = safeCount),
                chance = { Random.nextInt(100) },
                pickIndex = { size -> Random.nextInt(size) }
            )
            val seeds = list.map { p ->
                p.seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
            }
            list to seeds
        }
    }

    private suspend fun drainBurstQueue() {
        var totalSaved = 0
        var lastError: String? = null
        try {
            while (true) {
                if (GenerationProgressManager.shouldInterrupt) break
                val next = synchronized(queueLock) {
                    val item = if (burstQueue.isNotEmpty()) burstQueue.removeFirst() else null
                    queuedBatchesCount = burstQueue.size
                    item
                } ?: break

                onNotifyModal("queue_batch_start")
                val outcome = executeParallelChunk(
                    snapshot = next.snapshot,
                    chunkPrepared = next.preparedImages,
                    chunkSeeds = next.seeds,
                    completedBefore = completedInBurst,
                    overallTotal = totalQueuedInBurst.coerceAtLeast(completedInBurst + next.preparedImages.size)
                )
                totalSaved += outcome.first
                if (outcome.second != null) lastError = outcome.second
                completedInBurst += next.preparedImages.size
                onNotifyModal("telemetry_updated")

                if (GenerationProgressManager.shouldStopGracefully) {
                    clearBurstQueue()
                    break
                }
            }
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            lastError = err.message ?: err.javaClass.simpleName
            Log.e(TAG, "Burst queue failed", err)
        } finally {
            synchronized(queueLock) {
                burstQueue.clear()
                queuedBatchesCount = 0
            }
            GenerationProgressManager.endGeneration(force = true)
            onNotifyModal("gen_end")
            onNotifyBuilder("gen_done")
        }

        withContext(Dispatchers.Main) {
            if (totalSaved > 0) {
                val suffix = if (lastError != null) "（一部エラーあり）" else ""
                Toast.makeText(
                    activity,
                    "⚡ Modal並列生成完了: ${totalSaved}枚$suffix",
                    Toast.LENGTH_SHORT
                ).show()
            } else if (lastError != null) {
                Toast.makeText(
                    activity,
                    "Modal生成失敗: $lastError",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * 通常バッチモード用（Prism の生成ボタン `startPcGeneration` から委譲される）。
     * 設定された並列サイズ（1〜4枚）でチャンク分割し、L40S 並列バッチで実行する。
     */
    private fun extractLoraSignatureKey(prompt: String): String {
        val matches = INLINE_LORA_REGEX.findAll(prompt).map { m ->
            val name = m.groupValues[1].trim().lowercase(Locale.US)
            val weight = m.groupValues[2].trim().ifEmpty { "0.8" }
            "$name:$weight"
        }.sorted().toList()
        return matches.joinToString("|")
    }

    suspend fun runModalGenerationBatch(
        startSnapshot: GeneratedImageTagBinding.Snapshot,
        preparedImages: List<GeneratedImageTagBinding.PreparedImage>
    ) {
        val modalSettings = ModalImageGenStore.load(activity)
        if (!modalSettings.isConfigured) {
            GenerationProgressManager.endGeneration(force = true)
            onNotifyModal("config_required")
            onNotifyBuilder("gen_end")
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    activity,
                    "Modal エンドポイント URL が未設定です。クラウド設定から登録してください。",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        val chunkSize = modalSettings.parallelBatchSize.coerceIn(1, 4)
        val effectivePrepared = if (modalSettings.batchRandomMode == ModalBatchRandomMode.SAME_DRAW && preparedImages.isNotEmpty()) {
            // Apply SAME_DRAW per parallel chunk so each 4-image chunk draws 1 fresh combination at full parallel speed
            preparedImages.chunked(chunkSize).flatMap { chunk ->
                val lead = chunk.first()
                List(chunk.size) { lead }
            }
        } else if (preparedImages.size > chunkSize) {
            // Group across the full batch by LoRA signature before 4-image chunking
            // so Modal runs true 4-image GPU batches with minimal LoRA switches.
            preparedImages.sortedBy { extractLoraSignatureKey(it.prompt) }
        } else {
            preparedImages
        }

        val total = effectivePrepared.size.coerceAtLeast(1)
        completedInBurst = 0
        totalQueuedInBurst = total
        var savedCount = 0
        var lastError: String? = null
        onNotifyModal("gen_start")

        try {
            var offset = 0
            while (offset < effectivePrepared.size) {
                if (GenerationProgressManager.shouldInterrupt) break
                val end = (offset + chunkSize).coerceAtMost(effectivePrepared.size)
                val chunk = effectivePrepared.subList(offset, end)
                val baseSeed = chunk.first().seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
                val seeds = chunk.mapIndexed { i, p ->
                    if (modalSettings.batchRandomMode == ModalBatchRandomMode.SAME_DRAW) {
                        baseSeed + offset + i
                    } else {
                        p.seed?.takeIf { it >= 0L } ?: Random.nextLong(1L, Int.MAX_VALUE.toLong())
                    }
                }
                val outcome = executeParallelChunk(
                    snapshot = startSnapshot,
                    chunkPrepared = chunk,
                    chunkSeeds = seeds,
                    completedBefore = offset,
                    overallTotal = total
                )
                savedCount += outcome.first
                if (outcome.second != null) lastError = outcome.second
                offset = end
                completedInBurst = offset
                onNotifyModal("telemetry_updated")
                if (GenerationProgressManager.shouldStopGracefully) break
            }
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            lastError = err.message ?: err.javaClass.simpleName
            Log.e(TAG, "Modal batch failed", err)
        } finally {
            GenerationProgressManager.endGeneration(force = true)
            onNotifyModal("gen_end")
            onNotifyBuilder("gen_done")
        }

        withContext(Dispatchers.Main) {
            if (savedCount > 0) {
                val suffix = if (lastError != null) "（一部エラーあり）" else ""
                Toast.makeText(
                    activity,
                    "Modal並列生成完了: $savedCount/${effectivePrepared.size}枚$suffix（完成イラストへ保存しました）",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    activity,
                    "Modal生成に失敗しました: ${lastError ?: "不明なエラー"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private suspend fun executeParallelChunk(
        snapshot: GeneratedImageTagBinding.Snapshot,
        chunkPrepared: List<GeneratedImageTagBinding.PreparedImage>,
        chunkSeeds: List<Long?>,
        completedBefore: Int,
        overallTotal: Int
    ): Pair<Int, String?> {
        val modalSettings = ModalImageGenStore.load(activity)
        val n = chunkPrepared.size.coerceAtLeast(1)
        val humanStart = completedBefore + 1
        val humanEnd = (completedBefore + n).coerceAtMost(overallTotal)
        val ckptShort = modalSettings.selectedCheckpoint
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .removeSuffix(".safetensors")
            .removeSuffix(".ckpt")
            .take(24)
        val modelHint = if (ckptShort.isNotBlank()) " · $ckptShort" else ""
        val parallelLabel = if (n > 1) "${n}枚並列" else "1枚"

        GenerationProgressManager.updateBatchProgress(humanStart, overallTotal, completedCount = completedBefore)
        GenerationProgressManager.updateState(
            isGenerating = true,
            progress = completedBefore.toFloat() / overallTotal.coerceAtLeast(1).toFloat(),
            currentImage = GenerationProgressManager.state.value.currentImage,
            statusText = "⚡ Modal L40S $parallelLabel 生成中 ($humanStart〜$humanEnd/$overallTotal)$modelHint",
            currentImageProgress = 0.25f,
            completedCount = completedBefore
        )
        onNotifyModal("gen_progress")

        val result = ModalImageGenClient.generateBatch(
            context = activity,
            prompts = chunkPrepared.map { it.prompt },
            negativePrompts = chunkPrepared.map { it.negativePrompt },
            seeds = chunkSeeds,
            width = snapshot.width,
            height = snapshot.height,
            steps = snapshot.steps,
            cfgScale = chunkPrepared.first().cfgScale,
            sampler = snapshot.sampler
        )

        var savedInChunk = 0
        var errMsg: String? = null

        result.onSuccess { response ->
            val elapsed = response.elapsedSec ?: 0.0
            val infSec = response.inferenceSec ?: elapsed
            val loadSec = response.modelLoadSec ?: 0.0
            lastElapsedSec = elapsed
            lastErrorText = ""
            lastErrorUploadedToDrive = false
            lastAppliedLoras = response.appliedLoras
            lastMissingLoras = response.missingLoras
            lastLoraGroups = response.loraGroups
            lastUsedCompel = response.usedCompel

            ModalImageGenStore.recordGenerationTelemetry(
                context = activity,
                imagesCount = response.images.size,
                elapsedSec = elapsed,
                inferenceSec = infSec,
                modelLoadSec = loadSec,
                wasColdStart = response.wasColdStart,
                warmTtlSec = response.warmTtlSec
            )

            var lastPreviewBmp: android.graphics.Bitmap? = null
            response.images.forEachIndexed { idx, imgBytes ->
                val prepared = chunkPrepared.getOrElse(idx) { chunkPrepared.first() }
                val seqIdx = completedBefore + idx + 1
                if (idx == response.images.lastIndex) {
                    lastPreviewBmp = withContext(Dispatchers.Default) {
                        runCatching {
                            BitmapFactory.decodeByteArray(imgBytes.pngBytes, 0, imgBytes.pngBytes.size)
                        }.getOrNull()
                    }
                }
                if (modalSettings.autoSaveToGallery) {
                    val uploadedId = DriveGeneratedLibraryClient.uploadGeneratedImage(
                        context = activity,
                        pngBytes = imgBytes.pngBytes,
                        prepared = prepared,
                        width = snapshot.width,
                        height = snapshot.height,
                        steps = snapshot.steps,
                        sampler = snapshot.sampler,
                        seed = imgBytes.seed,
                        sequenceIndex = seqIdx
                    )
                    if (uploadedId != null) {
                        savedInChunk++
                    }
                } else {
                    savedInChunk++
                }
            }

            if (savedInChunk > 0) {
                // Refresh Drive date folders so `完成イラスト` immediately shows today's folder
                runCatching {
                    val fetched = DriveGeneratedLibraryClient.fetchFolders(activity)
                    activity.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                        .putString(
                            GeneratedFolderCachePolicy.KEY,
                            GeneratedFolderCachePolicy.encode(
                                fetched.map { GeneratedFolderCachePolicy.Entry(it.date, it.count, it.thumbnailUrl) }
                            )
                        )
                        .apply()
                }
                withContext(Dispatchers.Main) {
                    onNotifyBuilder("generated_folders")
                }
            }

            val elapsedLabel = String.format(Locale.US, "%.1fs", elapsed)
            val perImgLabel = if (response.images.isNotEmpty()) {
                String.format(Locale.US, "%.2fs/枚", elapsed / response.images.size.toDouble())
            } else ""
            GenerationProgressManager.updateState(
                isGenerating = true,
                progress = humanEnd.toFloat() / overallTotal.coerceAtLeast(1).toFloat(),
                currentImage = lastPreviewBmp ?: GenerationProgressManager.state.value.currentImage,
                statusText = "⚡ Modal (${response.gpu}) $humanEnd/$overallTotal 完了 $elapsedLabel ($perImgLabel)",
                currentImageProgress = 1.0f,
                completedCount = humanEnd
            )
        }.onFailure { err ->
            errMsg = err.message ?: err.javaClass.simpleName
            Log.e(TAG, "Modal parallel chunk failed", err)
            recordModalError(
                action = "generate_batch",
                detail = errMsg ?: "unknown",
                extra = mapOf(
                    "chunkSize" to chunkPrepared.size,
                    "width" to snapshot.width,
                    "height" to snapshot.height,
                    "steps" to snapshot.steps,
                    "sampler" to snapshot.sampler
                )
            )
        }

        return savedInChunk to errMsg
    }

    companion object {
        private const val TAG = "ModalVisualBridge"
        private val INLINE_LORA_REGEX = Regex("""<lora:([^:>]+)(?::([^>]+))?>""", RegexOption.IGNORE_CASE)
    }
}
