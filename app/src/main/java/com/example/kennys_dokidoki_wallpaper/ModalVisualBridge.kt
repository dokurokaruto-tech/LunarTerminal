package com.example.kennys_dokidoki_wallpaper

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
import java.util.Locale

/**
 * Prism Gallery（VisualThemeActivity の WebView）から Modal サーバーレス GPU (L40S) の
 * エンジン切替・接続確認・Modal Volume モデル/LoRA取得・設定保存・画像生成を制御するための JS ブリッジ。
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

    private var probeJob: Job? = null
    private var catalogJob: Job? = null

    fun onDestroy() {
        probeJob?.cancel()
        catalogJob?.cancel()
    }

    @JavascriptInterface
    fun getModalStateJson(): String {
        return try {
            val settings = ModalImageGenStore.load(activity)
            val catalog = ModalImageGenStore.loadCachedCatalog(activity)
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
                put("isGenerating", genState.isGenerating)
                put("currentBatch", genState.currentBatch)
                put("totalBatch", genState.totalBatch)
                put("statusText", genState.statusText)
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
    fun cancelModalGeneration(graceful: Boolean) {
        if (graceful) {
            GenerationProgressManager.shouldStopGracefully = true
        } else {
            GenerationProgressManager.shouldInterrupt = true
        }
        onNotifyModal("cancel_requested")
    }

    /**
     * Prism Gallery の生成ボタン（startPcGeneration）から Modal モード時に委譲されるバッチ生成処理。
     */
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

        val total = preparedImages.size.coerceAtLeast(1)
        var savedCount = 0
        var lastError: String? = null
        val ckptShort = modalSettings.selectedCheckpoint
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .removeSuffix(".safetensors")
            .removeSuffix(".ckpt")
            .take(28)

        onNotifyModal("gen_start")

        try {
            for ((idx, prepared) in preparedImages.withIndex()) {
                if (GenerationProgressManager.shouldInterrupt) break
                val humanIdx = idx + 1
                GenerationProgressManager.updateBatchProgress(humanIdx, total, completedCount = idx)
                val modelHint = if (ckptShort.isNotBlank()) " · $ckptShort" else ""
                GenerationProgressManager.updateState(
                    isGenerating = true,
                    progress = idx.toFloat() / total.toFloat(),
                    currentImage = GenerationProgressManager.state.value.currentImage,
                    statusText = "Modal L40S で生成中... ($humanIdx/$total)$modelHint",
                    currentImageProgress = 0.2f,
                    completedCount = idx
                )
                onNotifyModal("gen_progress")

                val result = ModalImageGenClient.generate(
                    context = activity,
                    prompt = prepared.prompt,
                    negativePrompt = prepared.negativePrompt,
                    width = startSnapshot.width,
                    height = startSnapshot.height,
                    steps = startSnapshot.steps,
                    cfgScale = prepared.cfgScale,
                    sampler = startSnapshot.sampler,
                    seed = prepared.seed,
                    batchCount = 1
                )

                result.onSuccess { response ->
                    lastElapsedSec = response.elapsedSec
                    val first = response.images.firstOrNull()
                    if (first != null) {
                        val previewBmp = withContext(Dispatchers.Default) {
                            runCatching {
                                BitmapFactory.decodeByteArray(first.pngBytes, 0, first.pngBytes.size)
                            }.getOrNull()
                        }
                        if (modalSettings.autoSaveToGallery) {
                            val savedUri = ModalImageGenClient.saveGeneratedPngToLibrary(
                                context = activity,
                                pngBytes = first.pngBytes,
                                prepared = prepared,
                                width = startSnapshot.width,
                                height = startSnapshot.height,
                                steps = startSnapshot.steps,
                                sampler = startSnapshot.sampler,
                                seed = first.seed,
                                sequenceIndex = humanIdx
                            )
                            if (savedUri != null) {
                                savedCount++
                                withContext(Dispatchers.Main) {
                                    onLibraryUpdated()
                                }
                            }
                        } else {
                            savedCount++
                        }
                        val elapsedLabel = response.elapsedSec?.let {
                            String.format(Locale.US, "%.1fs", it)
                        } ?: ""
                        GenerationProgressManager.updateState(
                            isGenerating = true,
                            progress = humanIdx.toFloat() / total.toFloat(),
                            currentImage = previewBmp,
                            statusText = "Modal (${response.gpu}) $humanIdx/$total 完了 $elapsedLabel".trim(),
                            currentImageProgress = 1.0f,
                            completedCount = humanIdx
                        )
                        onNotifyModal("gen_image_done")
                    }
                }.onFailure { err ->
                    lastError = err.message ?: err.javaClass.simpleName
                    Log.e(TAG, "Modal image #$humanIdx failed", err)
                }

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
                    "Modal生成完了: $savedCount/${preparedImages.size}枚$suffix（ギャラリーに保存しました）",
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

    companion object {
        private const val TAG = "ModalVisualBridge"
    }
}
