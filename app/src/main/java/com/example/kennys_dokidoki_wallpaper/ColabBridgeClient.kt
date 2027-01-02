package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 親子共有 Google Drive フォルダ上の `colab_endpoint.json` / `colab_control.json` を介して
 * Colab GPU ワーカーおよび親PC常駐ソフト (`Colab Bridge`) と連携するクライアント。
 */
object ColabBridgeClient {

    private const val TAG = "ColabBridgeClient"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private fun buildShortHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    /**
     * 共有フォルダ ID から `colab_endpoint.json` を取得し、ローカル設定ストアへ自動反映する。
     */
    suspend fun fetchEndpointFromDrive(
        context: Context,
        folderIdOverride: String? = null
    ): Result<ColabEndpointInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            val settings = ModalImageGenStore.load(app)
            val folderId = ColabBridgePolicy.extractDriveFolderId(
                folderIdOverride ?: settings.colabSharedFolderId
            )
            if (folderId.isBlank()) {
                throw IOException("Colab 共有フォルダ ID が未設定です。設定から共有フォルダ ID または URL を登録してください。")
            }
            val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfigRaw(app)
            if (webAppUrl.isBlank() || token.isBlank()) {
                throw IOException("Google Drive 同期設定（GAS URL / トークン）が未設定のため colab_endpoint.json を取得できません。")
            }

            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                val fileInfo = GoogleDriveClient.findFileInFolderByNameDirect(
                    accessToken = session.accessToken,
                    folderId = folderId,
                    fileName = ColabBridgePolicy.ENDPOINT_FILE_NAME
                ) ?: throw IOException("共有フォルダ内に ${ColabBridgePolicy.ENDPOINT_FILE_NAME} がまだ存在しません（Colab 起動後に自動作成されます）。")

                val rawText = GoogleDriveClient.downloadFileTextDirect(
                    accessToken = session.accessToken,
                    fileId = fileInfo.fileId
                )
                val parsed = ColabBridgePolicy.parseEndpointJson(rawText, System.currentTimeMillis())
                    ?: throw IOException("${ColabBridgePolicy.ENDPOINT_FILE_NAME} の JSON 解析に失敗しました。")

                ModalImageGenStore.applyColabEndpoint(app, parsed)
                parsed
            }
        }.onFailure { err ->
            Log.w(TAG, "fetchEndpointFromDrive failed: ${err.message}")
        }
    }

    /**
     * 親PC常駐ソフト (`Colab Bridge`) へ `colab_control.json` 経由で起動/停止コマンドを送信する。
     */
    suspend fun sendControlCommand(
        context: Context,
        action: String,
        preferredGpu: String? = null,
        idleTimeoutSec: Int? = null,
        fallbackGpus: List<String>? = null,
        forceResetSessions: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            val settings = ModalImageGenStore.load(app)
            val folderId = ColabBridgePolicy.extractDriveFolderId(settings.colabSharedFolderId)
            if (folderId.isBlank()) {
                throw IOException("Colab 共有フォルダ ID が未設定です。")
            }
            val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfigRaw(app)
            if (webAppUrl.isBlank() || token.isBlank()) {
                throw IOException("Google Drive 同期設定が未設定のため制御コマンドを送信できません。")
            }

            val reqId = UUID.randomUUID().toString()
            val gpu = ColabBridgePolicy.normalizePreferredGpu(preferredGpu ?: settings.colabPreferredGpu)
            val idleSec = ColabBridgePolicy.clampIdleTimeoutSec(idleTimeoutSec ?: settings.colabIdleTimeoutSec)
            val payload = ColabBridgePolicy.buildControlCommandJson(
                action = action,
                preferredGpu = gpu,
                idleTimeoutSec = idleSec,
                requestedAtMs = System.currentTimeMillis(),
                requestId = reqId,
                fallbackGpus = fallbackGpus,
                forceResetSessions = forceResetSessions
            )

            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                GoogleDriveClient.upsertJsonInFolderDirect(
                    accessToken = session.accessToken,
                    folderId = folderId,
                    fileName = ColabBridgePolicy.CONTROL_FILE_NAME,
                    jsonText = payload.toString(2)
                ) ?: throw IOException("${ColabBridgePolicy.CONTROL_FILE_NAME} の書き込みに失敗しました。")
            }
            reqId
        }.onFailure { err ->
            Log.w(TAG, "sendControlCommand($action) failed: ${err.message}")
        }
    }

    /**
     * Colab ワーカーへ直接 `POST /shutdown` を送り、さらに共有フォルダの `colab_control.json` にも
     * `action: "stop"` を書き込むことで、スマホ側・親PC側の二重ガードで確実に GPU 切断 (`runtime.unassign()`) を行う。
     */
    suspend fun shutdownColabSession(
        context: Context,
        force: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            val settings = ModalImageGenStore.load(app)
            val messages = mutableListOf<String>()
            var directStopped = false

            if (settings.colabEndpointUrl.isNotBlank()) {
                runCatching {
                    val client = buildShortHttpClient()
                    val body = JSONObject().put("force", force).toString()
                    val reqBuilder = Request.Builder()
                        .url("${settings.colabEndpointUrl}/shutdown")
                        .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    if (settings.colabApiToken.isNotBlank()) {
                        reqBuilder.header("Authorization", "Bearer ${settings.colabApiToken}")
                    }
                    client.newCall(reqBuilder.build()).execute().use { res ->
                        val raw = res.body?.string().orEmpty()
                        val json = runCatching { JSONObject(raw) }.getOrNull()
                        if (res.isSuccessful) {
                            val stopped = json?.optBoolean("stopped", true) ?: true
                            val msg = json?.optString("message", "").orEmpty()
                            if (stopped) {
                                directStopped = true
                                messages.add(msg.ifBlank { "Colab GPU を切断しました（CU消費停止）" })
                            } else {
                                throw IOException(msg.ifBlank { "Colab GPU は生成中のため停止できませんでした。" })
                            }
                        } else {
                            Log.w(TAG, "Direct /shutdown HTTP ${res.code}: ${raw.take(200)}")
                        }
                    }
                }.onFailure { err ->
                    // If worker reports busy and not forced, propagate error
                    if (!force && err.message?.contains("生成中") == true) {
                        throw err
                    }
                    Log.w(TAG, "Direct /shutdown skipped or failed: ${err.message}")
                }
            }

            // Always send stop command to parent PC host agent as a secondary safety net
            if (settings.colabSharedFolderId.isNotBlank()) {
                val ctrlRes = sendControlCommand(app, action = "stop")
                if (ctrlRes.isSuccess && !directStopped) {
                    messages.add("親PCホストへ Colab 強制停止指示を送信しました。")
                }
            }

            ModalImageGenStore.markColabStoppedLocally(app)
            messages.firstOrNull() ?: "Colab GPU 切断コマンドを送信しました。"
        }
    }
}
