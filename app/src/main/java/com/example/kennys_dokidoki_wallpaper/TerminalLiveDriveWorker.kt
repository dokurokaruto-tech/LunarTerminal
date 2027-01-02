package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

/**
 * Drive 自動リアルタイム中継（Live Bridge）のコマンド実行ワーカー。
 *
 * My digital record/terminal/inbox/live_cmd.json を監視し、
 * Gemini からの探索・サムネイル・動画フレーム・テキスト／バイナリ確認・安全退避コマンドを実行して
 * My digital record/terminal/outbox/live_<cmdId>/ と outbox/live_latest.json へ即時返却する。
 */
internal object TerminalLiveDriveWorker {

    private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp", "ts")

    @Volatile private var cachedDeviceId: String? = null
    @Volatile private var cachedInboxId: String? = null
    @Volatile private var cachedOutboxId: String? = null
    @Volatile private var cachedArchiveId: String? = null
    @Volatile private var cachedLastResultId: String? = null
    @Volatile private var cachedSyncContextLogId: String? = null

    private fun ensureCacheForDevice(deviceId: String) {
        if (cachedDeviceId != deviceId) {
            cachedDeviceId = deviceId
            cachedInboxId = null
            cachedOutboxId = null
            cachedArchiveId = null
            cachedLastResultId = null
            cachedSyncContextLogId = null
        }
    }

    data class PollOutcome(
        val processed: Boolean,
        val cmdId: String = "",
        val summary: String = ""
    )

    private suspend fun getInboxId(accessToken: String, terminalId: String): String {
        cachedInboxId?.let { return it }
        val id = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = terminalId,
            defaultName = "inbox",
            aliasNames = listOf("inbox", "Inbox")
        )
        cachedInboxId = id
        return id
    }

    private suspend fun getOutboxId(accessToken: String, terminalId: String): String {
        cachedOutboxId?.let { return it }
        val id = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = terminalId,
            defaultName = "outbox",
            aliasNames = listOf("outbox", "Outbox")
        )
        cachedOutboxId = id
        return id
    }

    private suspend fun archiveProcessedCmdFile(
        accessToken: String,
        inboxId: String,
        cmdFileId: String,
        safeCmdId: String
    ) {
        runCatching {
            val archiveId = cachedArchiveId ?: GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = inboxId,
                defaultName = "archive",
                aliasNames = listOf("archive", "Archive")
            ).also { cachedArchiveId = it }

            val encAdd = URLEncoder.encode(archiveId, "UTF-8")
            val encRemove = URLEncoder.encode(inboxId, "UTF-8")
            val url = URL("https://www.googleapis.com/drive/v3/files/$cmdFileId?addParents=$encAdd&removeParents=$encRemove&fields=id")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("X-HTTP-Method-Override", "PATCH")
                setRequestProperty("Authorization", "Bearer $accessToken")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connectTimeout = 8_000
                readTimeout = 8_000
                doOutput = true
            }
            val body = JSONObject().put("name", "done_${safeCmdId}.json").toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            conn.disconnect()
            if (code !in 200..299) {
                cachedArchiveId = null
            }
        }
    }

    private suspend fun writeLastResultFast(
        accessToken: String,
        outboxId: String,
        bytes: ByteArray
    ) {
        val knownId = cachedLastResultId
        if (!knownId.isNullOrBlank()) {
            val ok = runCatching {
                GoogleDriveClient.overwriteFileDirect(
                    accessToken,
                    knownId,
                    "live_last_result.json",
                    "application/json",
                    bytes
                )
                true
            }.getOrDefault(false)
            if (ok) return
            cachedLastResultId = null
        }
        val fid = TerminalBridgeEngine.uploadOrOverwrite(
            accessToken = accessToken,
            folderId = outboxId,
            fileName = "live_last_result.json",
            mimeType = "application/json",
            bytes = bytes
        )
        cachedLastResultId = fid
    }

    /**
     * ビジュアル同期・音楽同期画面から AIブリッジを起動した際、現在表示中の差分情報を
     * デバイス outbox 内の `sync_screen_context_latest.json` へ一時ログとして送信する。
     */
    suspend fun uploadSyncScreenContextLog(
        context: Context,
        payload: JSONObject
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val deviceId = DeviceProfileStore.getDeviceId(context)
            val deviceName = DeviceProfileStore.getDeviceNickname(context)
            ensureCacheForDevice(deviceId)
            if (!payload.has("deviceId")) payload.put("deviceId", deviceId)
            if (!payload.has("deviceName")) payload.put("deviceName", deviceName)
            payload.put("outboxFileName", "sync_screen_context_latest.json")
            val bytes = payload.toString(2).toByteArray(Charsets.UTF_8)

            TerminalBridgeEngine.withDriveTerminal(context) { accessToken, terminalId ->
                val outboxId = getOutboxId(accessToken, terminalId)
                val knownId = cachedSyncContextLogId
                if (!knownId.isNullOrBlank()) {
                    val ok = runCatching {
                        GoogleDriveClient.overwriteFileDirect(
                            accessToken,
                            knownId,
                            "sync_screen_context_latest.json",
                            "application/json",
                            bytes
                        )
                        true
                    }.getOrDefault(false)
                    if (ok) return@withDriveTerminal knownId
                    cachedSyncContextLogId = null
                }
                val fid = TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = outboxId,
                    fileName = "sync_screen_context_latest.json",
                    mimeType = "application/json",
                    bytes = bytes
                )
                cachedSyncContextLogId = fid
                fid
            }
        }
    }

    /**
     * Gemini と合意して Drive の Live Bridge フォルダへ配置した AI同期プラン (sync_plan_latest.json) を取得する。
     * inbox を優先し、無ければ outbox もフォールバック探索する。
     */
    suspend fun downloadSyncPlan(
        context: Context,
        fileName: String = "sync_plan_latest.json"
    ): Result<JSONObject?> = withContext(Dispatchers.IO) {
        runCatching {
            val deviceId = DeviceProfileStore.getDeviceId(context)
            ensureCacheForDevice(deviceId)
            TerminalBridgeEngine.withDriveTerminal(context) { accessToken, terminalId ->
                val inboxId = getInboxId(accessToken, terminalId)
                val inboxFiles = GoogleDriveClient.listFolderFilesDirect(accessToken, inboxId)
                var planFileId = inboxFiles[fileName]
                if (planFileId.isNullOrBlank()) {
                    val outboxId = getOutboxId(accessToken, terminalId)
                    val outboxFiles = GoogleDriveClient.listFolderFilesDirect(accessToken, outboxId)
                    planFileId = outboxFiles[fileName]
                }
                if (planFileId.isNullOrBlank()) {
                    return@withDriveTerminal null
                }
                val rawJson = GoogleDriveClient.downloadFileTextDirect(accessToken, planFileId)
                if (rawJson.isBlank()) {
                    return@withDriveTerminal null
                }
                JSONObject(rawJson)
            }
        }
    }

    suspend fun pollAndProcessOnce(
        context: Context,
        readOnly: Boolean,
        onLog: (String) -> Unit
    ): PollOutcome = withContext(Dispatchers.IO) {
        if (!TerminalBridgeEngine.hasAllFilesAccess()) {
            return@withContext PollOutcome(false, "", "すべてのファイルアクセス権限が未許可")
        }

        val deviceId = DeviceProfileStore.getDeviceId(context)
        val deviceName = DeviceProfileStore.getDeviceNickname(context)
        ensureCacheForDevice(deviceId)
        TerminalBridgeEngine.withDriveTerminal(context) { accessToken, terminalId ->
            val inboxId = getInboxId(accessToken, terminalId)
            val inboxFiles = GoogleDriveClient.listFolderFilesDirect(accessToken, inboxId)
            val cmdFileId = inboxFiles["live_cmd.json"]
            if (cmdFileId.isNullOrBlank()) {
                return@withDriveTerminal PollOutcome(false, "", "待機中（新着リクエストなし）")
            }

            val rawJson = GoogleDriveClient.downloadFileTextDirect(accessToken, cmdFileId)
            val rootObj = JSONObject(rawJson)
            val cmdId = rootObj.optString("cmdId", "").trim()
            if (cmdId.isBlank()) {
                return@withDriveTerminal PollOutcome(false, "", "live_cmd.json に cmdId がありません")
            }
            val safeCmdId = cmdId.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(48)
            if (cmdId == TerminalBridgePrefs.getLastLiveCmdId(context)) {
                archiveProcessedCmdFile(accessToken, inboxId, cmdFileId, safeCmdId)
                return@withDriveTerminal PollOutcome(false, cmdId, "待機中（処理済み: $cmdId）")
            }

            onLog("受信: $cmdId")

            val commandsArr = rootObj.optJSONArray("commands")
            val commandList = mutableListOf<JSONObject>()
            if (commandsArr != null && commandsArr.length() > 0) {
                for (i in 0 until commandsArr.length()) {
                    commandsArr.optJSONObject(i)?.let { commandList.add(it) }
                }
            } else {
                commandList.add(rootObj)
            }

            val saveHistory = rootObj.optBoolean("saveHistory", false)
            val stopOnError = rootObj.optBoolean("stopOnError", true)
            val autoStateOnError = rootObj.optBoolean("autoStateOnError", true)
            val autoStateOnEnd = rootObj.optBoolean("autoStateOnEnd", false)

            val needsOutboxFolder = saveHistory || commandList.any { cmd ->
                val act = cmd.optString("action", "health").lowercase(Locale.US)
                act == "image" || act == "video_thumb" || act == "gallery" ||
                    (act == "screen_state" && cmd.optBoolean("screenshot", true))
            }

            val outboxId = getOutboxId(accessToken, terminalId)
            val folderName = "live_$safeCmdId"
            val resultFolderId = if (needsOutboxFolder) {
                GoogleDriveClient.ensureSubfolderDirect(
                    accessToken = accessToken,
                    parentFolderId = outboxId,
                    defaultName = folderName,
                    aliasNames = listOf(folderName)
                )
            } else {
                outboxId
            }

            val resultsArr = JSONArray()
            val actionLabels = mutableListOf<String>()
            var abortedRemaining = 0
            var lastAction = ""

            for ((idx, cmd) in commandList.withIndex()) {
                val action = cmd.optString("action", "health").lowercase(Locale.US)
                actionLabels.add(action)
                lastAction = action
                if (action.startsWith("screen_") && LunarScreenAgentService.isEmergencyStopped()) {
                    resultsArr.put(
                        JSONObject()
                            .put("ok", false)
                            .put("action", action)
                            .put("error", "ユーザーにより緊急停止されたため中断しました")
                    )
                    abortedRemaining = commandList.size - 1 - idx
                    break
                }
                val res = try {
                    executeSingleCommand(
                        context = context,
                        cmd = cmd,
                        cmdId = cmdId,
                        index = idx,
                        readOnly = readOnly,
                        accessToken = accessToken,
                        outboxId = outboxId,
                        resultFolderId = resultFolderId,
                        onLog = onLog
                    )
                } catch (e: Exception) {
                    JSONObject()
                        .put("ok", false)
                        .put("action", action)
                        .put("error", e.message ?: "コマンド実行エラー")
                }
                resultsArr.put(res)

                if (stopOnError && !res.optBoolean("ok", false) && idx < commandList.lastIndex) {
                    abortedRemaining = commandList.size - 1 - idx
                    if (autoStateOnError && action.startsWith("screen_") && !LunarScreenAgentService.isEmergencyStopped()) {
                        LunarScreenAgentService.getActiveInstance()?.let { svc ->
                            val autoState = svc.dumpUiState(maxNodes = 80)
                                .put("action", "screen_state")
                                .put("autoCaptured", true)
                            resultsArr.put(autoState)
                        }
                    }
                    break
                }
            }

            if (autoStateOnEnd && abortedRemaining == 0 && lastAction != "screen_state" && !LunarScreenAgentService.isEmergencyStopped()) {
                LunarScreenAgentService.getActiveInstance()?.let { svc ->
                    val autoState = svc.dumpUiState(maxNodes = 80)
                        .put("action", "screen_state")
                        .put("autoCaptured", true)
                    resultsArr.put(autoState)
                }
            }

            val completedAtMs = System.currentTimeMillis()
            val suffix = if (abortedRemaining > 0) " / 失敗により残り${abortedRemaining}件スキップ" else ""
            val summary = "${actionLabels.joinToString("+")} (${actionLabels.size}/${commandList.size}件実行$suffix)"
            val fullResult = JSONObject()
                .put("cmdId", cmdId)
                .put("deviceId", deviceId)
                .put("deviceName", deviceName)
                .put("completedAtMs", completedAtMs)
                .put("readOnly", readOnly)
                .put("fastMode", !needsOutboxFolder)
                .put("summary", summary)
                .put("results", resultsArr)
            if (needsOutboxFolder) {
                fullResult.put("outboxFolderName", folderName)
            }
            if (abortedRemaining > 0) {
                fullResult.put("abortedRemaining", abortedRemaining)
            }

            TerminalBridgePrefs.setLastLiveCmdId(context, cmdId)
            archiveProcessedCmdFile(accessToken, inboxId, cmdFileId, safeCmdId)

            val fullResultBytes = fullResult.toString(2).toByteArray(Charsets.UTF_8)
            writeLastResultFast(accessToken, outboxId, fullResultBytes)

            if (needsOutboxFolder) {
                TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = resultFolderId,
                    fileName = "result.json",
                    mimeType = "application/json",
                    bytes = fullResultBytes
                )
                val pointer = JSONObject()
                    .put("cmdId", cmdId)
                    .put("deviceId", deviceId)
                    .put("deviceName", deviceName)
                    .put("completedAtMs", completedAtMs)
                    .put("readOnly", readOnly)
                    .put("outboxFolderName", folderName)
                    .put("outboxFolderId", resultFolderId)
                    .put("summary", summary)
                    .put("ok", true)
                TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = outboxId,
                    fileName = "live_latest.json",
                    mimeType = "application/json",
                    bytes = pointer.toString(2).toByteArray(Charsets.UTF_8)
                )
            }

            onLog("返送完了: $cmdId ($summary)")
            PollOutcome(true, cmdId, summary)
        }
    }

    private suspend fun executeSingleCommand(
        context: Context,
        cmd: JSONObject,
        cmdId: String,
        index: Int,
        readOnly: Boolean,
        accessToken: String,
        outboxId: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val action = cmd.optString("action", "health").lowercase(Locale.US)
        val root = TerminalBridgeEngine.storageRoot()
        val storageHint = cmd.optString("storage", "").trim()
        return when (action) {
            "health" -> handleHealth(context, root, readOnly)
            "du" -> handleDu(context, cmd.optString("path", ""), storageHint, cmd.optInt("depth", 2).coerceIn(1, 4))
            "list" -> handleList(context, cmd.optString("path", ""), storageHint, cmd.optInt("limit", 120).coerceIn(1, 500))
            "top" -> handleTop(context, storageHint, cmd.optInt("n", 40).coerceIn(1, 150))
            "find" -> handleFind(
                context = context,
                rawPath = cmd.optString("path", ""),
                storageHint = storageHint,
                q = cmd.optString("q", "").trim().lowercase(Locale.US),
                ext = cmd.optString("ext", "").trim().trimStart('.').lowercase(Locale.US),
                minBytes = (cmd.optDouble("minMb", 0.0) * 1024 * 1024).toLong().coerceAtLeast(0L),
                limit = cmd.optInt("limit", 80).coerceIn(1, 300)
            )
            "stat" -> handleStat(context, cmd.optString("path", ""), storageHint)
            "read" -> handleRead(context, cmd.optString("path", ""), storageHint, cmd.optInt("maxBytes", 65536).coerceIn(256, 256 * 1024))
            "hex" -> handleHex(context, cmd.optString("path", ""), storageHint, cmd.optInt("maxBytes", 2048).coerceIn(64, 16 * 1024))
            "image" -> handleImage(
                context = context,
                rawPath = cmd.optString("path", ""),
                storageHint = storageHint,
                maxSide = cmd.optInt("maxSide", 960).coerceIn(200, 1800),
                index = index,
                accessToken = accessToken,
                resultFolderId = resultFolderId,
                onLog = onLog
            )
            "video_thumb" -> handleVideoThumb(
                context = context,
                rawPath = cmd.optString("path", ""),
                storageHint = storageHint,
                maxSide = cmd.optInt("maxSide", 960).coerceIn(200, 1600),
                index = index,
                accessToken = accessToken,
                resultFolderId = resultFolderId,
                onLog = onLog
            )
            "gallery" -> handleGallery(
                context = context,
                rawPath = cmd.optString("path", ""),
                storageHint = storageHint,
                limit = cmd.optInt("limit", 12).coerceIn(1, 24),
                maxSide = cmd.optInt("maxSide", 640).coerceIn(200, 1200),
                accessToken = accessToken,
                resultFolderId = resultFolderId,
                onLog = onLog
            )
            "copy" -> handleCopyOrMove(context, cmd, readOnly, move = false, onLog = onLog)
            "move" -> handleCopyOrMove(context, cmd, readOnly, move = true, onLog = onLog)
            "trash" -> handleTrash(context, cmd, readOnly, onLog)
            "archive_to_drive" -> handleArchiveToDrive(context, cmd, cmdId, readOnly, accessToken, outboxId, onLog)
            "screen_state" -> handleScreenState(cmd, index, accessToken, resultFolderId, onLog)
            "screen_tap" -> handleScreenTap(cmd, onLog)
            "screen_swipe" -> handleScreenSwipe(cmd, onLog)
            "screen_text" -> handleScreenText(cmd, onLog)
            "screen_global" -> handleScreenGlobal(cmd, onLog)
            "screen_wait" -> handleScreenWait(cmd)
            "screen_launch" -> handleScreenLaunch(cmd, onLog)
            "screen_open_url" -> handleScreenOpenUrl(cmd, onLog)
            "screen_wait_and_tap" -> handleScreenWaitAndTap(cmd, onLog)
            "screen_scroll_to_tap" -> handleScreenScrollToTap(cmd, onLog)
            "music_list_inactive" -> handleMusicListInactive(context)
            "music_purge_tracks" -> handleMusicPurgeTracks(context, cmd, readOnly, onLog)
            else -> JSONObject().put("ok", false).put("action", action).put("error", "未対応のアクション: $action")
        }
    }

    private fun handleHealth(context: Context, root: File, readOnly: Boolean): JSONObject {
        var total = 0L
        var free = 0L
        runCatching {
            val stat = StatFs(root.path)
            total = stat.totalBytes
            free = stat.availableBytes
        }
        val used = (total - free).coerceAtLeast(0L)
        val trashItems = TerminalBridgeEngine.listTrashItems(context)

        val volumes = TerminalBridgeEngine.detectRemovableVolumes(context, forceRefresh = true)
        val sdVol = volumes.firstOrNull()
        val sdRoot = sdVol?.root
        var sdTotal = 0L
        var sdFree = 0L
        if (sdRoot != null) {
            runCatching {
                val stat = StatFs(sdRoot.path)
                sdTotal = stat.totalBytes
                sdFree = stat.availableBytes
            }
        }
        val sdUsed = (sdTotal - sdFree).coerceAtLeast(0L)
        val volumesArr = JSONArray()
        for (v in volumes) {
            volumesArr.put(
                JSONObject()
                    .put("path", v.root.absolutePath)
                    .put("uuid", v.uuid)
                    .put("description", v.description)
                    .put("state", v.state)
                    .put("writable", v.isMountedWritable)
            )
        }
        val visualDir = runCatching { PersistentStorageResolver.visualImagesDir(context).absolutePath }.getOrDefault("")
        val storageSummary = runCatching { PersistentStorageResolver.buildShortSummary(context) }.getOrDefault("")

        return JSONObject()
            .put("ok", true)
            .put("action", "health")
            .put("mode", if (readOnly) "READ_ONLY" else "READ_WRITE_TRASH_ONLY")
            .put("supportsSdCard", true)
            .put("supportsFileCopyMove", true)
            .put("supportsLibraryRegister", true)
            .put("totalBytes", total)
            .put("usedBytes", used)
            .put("freeBytes", free)
            .put("freeHuman", TerminalBridgePolicy.formatBytes(free))
            .put("usedPercent", if (total > 0L) ((used * 100L) / total).toInt() else 0)
            .put("sdCardAvailable", sdVol != null)
            .put("sdCardWritable", sdVol?.isMountedWritable ?: false)
            .put("sdCardState", sdVol?.state ?: "")
            .put("sdCardDescription", sdVol?.description ?: "")
            .put("sdCardUuid", sdVol?.uuid ?: "")
            .put("sdCardPath", sdRoot?.absolutePath ?: "")
            .put("sdCardTotalBytes", sdTotal)
            .put("sdCardUsedBytes", sdUsed)
            .put("sdCardFreeBytes", sdFree)
            .put("sdCardFreeHuman", if (sdRoot != null) TerminalBridgePolicy.formatBytes(sdFree) else "")
            .put("removableVolumes", volumesArr)
            .put("visualImagesDir", visualDir)
            .put("storageSummary", storageSummary)
            .put("trashCount", trashItems.size)
            .put("trashBytes", trashItems.sumOf { it.sizeBytes })
            .put("screenAgentConnected", LunarScreenAgentService.isServiceConnected)
            .put("screenAgentArmed", LunarScreenAgentService.isArmed)
            .put("screenAgentEmergencyStopped", LunarScreenAgentService.isEmergencyStopped())
    }

    private fun prefixForStorage(storageLabel: String, rel: String): String =
        if (storageLabel == "sd") "@sd/$rel" else rel

    private fun parseTagsSet(obj: JSONObject, fallback: Set<String> = emptySet()): Set<String> {
        val arr = obj.optJSONArray("tags") ?: return fallback
        val set = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val t = arr.optString(i, "").trim()
            if (t.isNotEmpty()) set.add(t)
        }
        return if (set.isEmpty()) fallback else set
    }

    private fun handleDu(context: Context, rawPath: String, storageHint: String, depth: Int): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageDirOrRoot(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "du").put("error", "フォルダが見つかりません: $rawPath")
        val (root, base, storageLabel) = resolved
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val buckets = HashMap<String, LongArray>()

        fun walk(dir: File, curDepth: Int) {
            val children = dir.listFiles() ?: return
            for (c in children) {
                val rel = c.canonicalPath.removePrefix(rootPath).replace('\\', '/')
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) {
                    walk(c, curDepth + 1)
                } else if (c.isFile) {
                    val segs = rel.split('/')
                    val bucketKey = if (segs.size <= 1) "(root)" else segs.take(minOf(depth, segs.size - 1)).joinToString("/")
                    val arr = buckets.getOrPut(bucketKey) { LongArray(2) }
                    arr[0] += c.length()
                    arr[1] += 1L
                }
            }
        }
        walk(base, 0)

        val sorted = buckets.entries.sortedByDescending { it.value[0] }.take(80)
        val arr = JSONArray()
        for ((k, v) in sorted) {
            arr.put(
                JSONObject()
                    .put("path", if (k == "(root)") k else prefixForStorage(storageLabel, k))
                    .put("bytes", v[0])
                    .put("human", TerminalBridgePolicy.formatBytes(v[0]))
                    .put("files", v[1])
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "du")
            .put("storage", storageLabel)
            .put("path", rawPath)
            .put("depth", depth)
            .put("items", arr)
    }

    private fun handleList(context: Context, rawPath: String, storageHint: String, limit: Int): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageDirOrRoot(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "list").put("error", "フォルダが見つかりません: $rawPath")
        val (root, dir, storageLabel) = resolved
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val children = (dir.listFiles() ?: emptyArray())
            .filter {
                val rel = it.canonicalPath.removePrefix(rootPath).replace('\\', '/')
                TerminalBridgePolicy.normalizeRelativePath(rel) != null
            }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenByDescending { if (it.isFile) it.length() else 0L })

        val arr = JSONArray()
        for (c in children.take(limit)) {
            val rel = c.canonicalPath.removePrefix(rootPath).replace('\\', '/')
            arr.put(
                JSONObject()
                    .put("name", c.name)
                    .put("path", prefixForStorage(storageLabel, rel))
                    .put("isDir", c.isDirectory)
                    .put("bytes", if (c.isFile) c.length() else 0L)
                    .put("human", if (c.isFile) TerminalBridgePolicy.formatBytes(c.length()) else "DIR")
                    .put("modifiedMs", c.lastModified())
                    .put("category", if (c.isFile) TerminalBridgePolicy.classifyCategory(c.name) else "Dir")
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "list")
            .put("storage", storageLabel)
            .put("path", rawPath)
            .put("totalCount", children.size)
            .put("items", arr)
    }

    private fun handleTop(context: Context, storageHint: String, n: Int): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageDirOrRoot(context, "", storageHint)
            ?: return JSONObject().put("ok", false).put("action", "top").put("error", "ストレージが見つかりません: $storageHint")
        val (root, _, storageLabel) = resolved
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val list = ArrayList<Pair<String, File>>()
        fun walk(dir: File, d: Int) {
            if (d > 14 || list.size > 60_000) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                val rel = c.canonicalPath.removePrefix(rootPath).replace('\\', '/')
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) walk(c, d + 1)
                else if (c.isFile) list.add(rel to c)
            }
        }
        walk(root, 0)
        val top = list.sortedByDescending { it.second.length() }.take(n)
        val arr = JSONArray()
        for ((rel, f) in top) {
            arr.put(
                JSONObject()
                    .put("path", prefixForStorage(storageLabel, rel))
                    .put("bytes", f.length())
                    .put("human", TerminalBridgePolicy.formatBytes(f.length()))
                    .put("modifiedMs", f.lastModified())
                    .put("category", TerminalBridgePolicy.classifyCategory(f.name))
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "top")
            .put("storage", storageLabel)
            .put("count", arr.length())
            .put("items", arr)
    }

    private fun handleFind(
        context: Context,
        rawPath: String,
        storageHint: String,
        q: String,
        ext: String,
        minBytes: Long,
        limit: Int
    ): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageDirOrRoot(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "find").put("error", "フォルダが見つかりません: $rawPath")
        val (root, startDir, storageLabel) = resolved
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val matches = ArrayList<Pair<String, File>>()
        fun walk(dir: File, d: Int) {
            if (d > 14 || matches.size >= limit * 4) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                val rel = c.canonicalPath.removePrefix(rootPath).replace('\\', '/')
                if (TerminalBridgePolicy.normalizeRelativePath(rel) == null) continue
                if (c.isDirectory) {
                    walk(c, d + 1)
                } else if (c.isFile) {
                    if (c.length() < minBytes) continue
                    if (ext.isNotEmpty() && c.extension.lowercase(Locale.US) != ext) continue
                    if (q.isNotEmpty() && !rel.lowercase(Locale.US).contains(q)) continue
                    matches.add(rel to c)
                }
            }
        }
        walk(startDir, 0)
        val sorted = matches.sortedByDescending { it.second.length() }.take(limit)
        val arr = JSONArray()
        for ((rel, f) in sorted) {
            arr.put(
                JSONObject()
                    .put("path", prefixForStorage(storageLabel, rel))
                    .put("bytes", f.length())
                    .put("human", TerminalBridgePolicy.formatBytes(f.length()))
                    .put("modifiedMs", f.lastModified())
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "find")
            .put("storage", storageLabel)
            .put("count", arr.length())
            .put("items", arr)
    }

    private fun handleStat(context: Context, rawPath: String, storageHint: String): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageFile(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "stat").put("error", "不正または対象外のパス")
        val file = resolved.file
        if (!file.exists()) {
            return JSONObject().put("ok", false).put("action", "stat").put("error", "存在しません: $rawPath")
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "stat")
            .put("storage", resolved.storageLabel)
            .put("path", resolved.displayPath)
            .put("isDir", file.isDirectory)
            .put("bytes", if (file.isFile) file.length() else 0L)
            .put("human", if (file.isFile) TerminalBridgePolicy.formatBytes(file.length()) else "DIR")
            .put("modifiedMs", file.lastModified())
            .put("headSha256", if (file.isFile) computeHeadHash(file) else "")
    }

    private fun handleRead(context: Context, rawPath: String, storageHint: String, maxBytes: Int): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageFile(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "read").put("error", "不正または対象外のパス")
        val file = resolved.file
        if (!file.exists() || !file.isFile) {
            return JSONObject().put("ok", false).put("action", "read").put("error", "ファイルが見つかりません: $rawPath")
        }
        val toRead = minOf(file.length(), maxBytes.toLong()).toInt()
        val buf = ByteArray(toRead)
        val n = FileInputStream(file).use { it.read(buf) }.coerceAtLeast(0)
        val text = String(buf, 0, n, Charsets.UTF_8)
        return JSONObject()
            .put("ok", true)
            .put("action", "read")
            .put("storage", resolved.storageLabel)
            .put("path", resolved.displayPath)
            .put("totalBytes", file.length())
            .put("returnedBytes", n)
            .put("truncated", file.length() > n)
            .put("text", text)
    }

    private fun handleHex(context: Context, rawPath: String, storageHint: String, maxBytes: Int): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageFile(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "hex").put("error", "不正または対象外のパス")
        val file = resolved.file
        if (!file.exists() || !file.isFile) {
            return JSONObject().put("ok", false).put("action", "hex").put("error", "ファイルが見つかりません: $rawPath")
        }
        val toRead = minOf(file.length(), maxBytes.toLong()).toInt()
        val buf = ByteArray(toRead)
        val n = FileInputStream(file).use { it.read(buf) }.coerceAtLeast(0)
        val sb = StringBuilder()
        var i = 0
        while (i < n) {
            sb.append(String.format(Locale.US, "%08x: ", i))
            val ascii = StringBuilder()
            for (j in 0 until 16) {
                if (i + j < n) {
                    val b = buf[i + j].toInt() and 0xFF
                    sb.append(String.format(Locale.US, "%02x ", b))
                    ascii.append(if (b in 32..126) b.toChar() else '.')
                } else {
                    sb.append("   ")
                }
            }
            sb.append(" |").append(ascii).append("|\n")
            i += 16
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "hex")
            .put("storage", resolved.storageLabel)
            .put("path", resolved.displayPath)
            .put("totalBytes", file.length())
            .put("returnedBytes", n)
            .put("hexDump", sb.toString())
    }

    private suspend fun handleImage(
        context: Context,
        rawPath: String,
        storageHint: String,
        maxSide: Int,
        index: Int,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageFile(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "image").put("error", "不正または対象外のパス")
        val file = resolved.file
        if (!file.exists() || !file.isFile) {
            return JSONObject().put("ok", false).put("action", "image").put("error", "ファイルが見つかりません: $rawPath")
        }
        val jpeg = TerminalBridgeEngine.encodeThumbnailJpeg(file, maxSide)
            ?: return JSONObject().put("ok", false).put("action", "image").put("error", "画像デコードに失敗しました")
        val safeName = file.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40)
        val outName = "${index + 1}_${safeName}.jpg"
        val fid = TerminalBridgeEngine.uploadOrOverwrite(accessToken, resultFolderId, outName, "image/jpeg", jpeg)
        onLog("画像サムネ送信: $outName")
        return JSONObject()
            .put("ok", true)
            .put("action", "image")
            .put("storage", resolved.storageLabel)
            .put("path", resolved.displayPath)
            .put("bytes", file.length())
            .put("human", TerminalBridgePolicy.formatBytes(file.length()))
            .put("thumbnailName", outName)
            .put("driveFileId", fid)
    }

    private suspend fun handleVideoThumb(
        context: Context,
        rawPath: String,
        storageHint: String,
        maxSide: Int,
        index: Int,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageFile(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "video_thumb").put("error", "不正または対象外のパス")
        val file = resolved.file
        if (!file.exists() || !file.isFile) {
            return JSONObject().put("ok", false).put("action", "video_thumb").put("error", "ファイルが見つかりません: $rawPath")
        }
        val jpeg = encodeVideoThumbJpeg(file, maxSide)
            ?: return JSONObject().put("ok", false).put("action", "video_thumb").put("error", "動画フレーム抽出に失敗しました")
        val safeName = file.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40)
        val outName = "${index + 1}_${safeName}_vthumb.jpg"
        val fid = TerminalBridgeEngine.uploadOrOverwrite(accessToken, resultFolderId, outName, "image/jpeg", jpeg)
        onLog("動画サムネ送信: $outName")
        return JSONObject()
            .put("ok", true)
            .put("action", "video_thumb")
            .put("storage", resolved.storageLabel)
            .put("path", resolved.displayPath)
            .put("bytes", file.length())
            .put("human", TerminalBridgePolicy.formatBytes(file.length()))
            .put("thumbnailName", outName)
            .put("driveFileId", fid)
    }

    private suspend fun handleGallery(
        context: Context,
        rawPath: String,
        storageHint: String,
        limit: Int,
        maxSide: Int,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val resolved = TerminalBridgeEngine.resolveStorageDirOrRoot(context, rawPath, storageHint)
            ?: return JSONObject().put("ok", false).put("action", "gallery").put("error", "フォルダが見つかりません: $rawPath")
        val (root, dir, storageLabel) = resolved
        val rootPath = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val mediaFiles = (dir.listFiles() ?: emptyArray())
            .filter {
                it.isFile && (TerminalBridgePolicy.isImageFileName(it.name) || it.extension.lowercase(Locale.US) in VIDEO_EXTS)
            }
            .sortedByDescending { it.length() }
            .take(limit)

        val arr = JSONArray()
        mediaFiles.forEachIndexed { idx, f ->
            val rel = f.canonicalPath.removePrefix(rootPath).replace('\\', '/')
            val isVid = f.extension.lowercase(Locale.US) in VIDEO_EXTS
            val jpeg = if (isVid) encodeVideoThumbJpeg(f, maxSide) else TerminalBridgeEngine.encodeThumbnailJpeg(f, maxSide)
            if (jpeg != null) {
                val safeName = f.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(36)
                val outName = String.format(Locale.US, "g%02d_%s.jpg", idx + 1, safeName)
                val fid = TerminalBridgeEngine.uploadOrOverwrite(accessToken, resultFolderId, outName, "image/jpeg", jpeg)
                arr.put(
                    JSONObject()
                        .put("path", prefixForStorage(storageLabel, rel))
                        .put("name", f.name)
                        .put("type", if (isVid) "video" else "image")
                        .put("bytes", f.length())
                        .put("human", TerminalBridgePolicy.formatBytes(f.length()))
                        .put("thumbnailName", outName)
                        .put("driveFileId", fid)
                )
            }
        }
        onLog("ギャラリー送信: ${arr.length()} 件 ($rawPath)")
        return JSONObject()
            .put("ok", true)
            .put("action", "gallery")
            .put("storage", storageLabel)
            .put("path", rawPath)
            .put("count", arr.length())
            .put("items", arr)
    }

    /**
     * 内部ストレージ ⇄ microSDカード間の安全なファイルコピー／移動（リネーム・ギャラリー自動登録対応）。
     * readOnly=false かつ ack=true が必須。
     */
    private fun handleCopyOrMove(
        context: Context,
        cmd: JSONObject,
        readOnly: Boolean,
        move: Boolean,
        onLog: (String) -> Unit
    ): JSONObject {
        val actionName = if (move) "move" else "copy"
        if (readOnly) {
            return JSONObject().put("ok", false).put("action", actionName).put("error", "読み取り専用モードのため書き込みできません")
        }
        if (!cmd.optBoolean("ack", false)) {
            return JSONObject().put("ok", false).put("action", actionName).put("error", "ack=true が必要です")
        }

        val defaultSrcStorage = cmd.optString("storage", "").trim()
        val defaultDestStorage = cmd.optString("destStorage", "").trim()
        val defaultDestDir = cmd.optString("destDir", "").trim().trimEnd('/')
        val defaultOverwrite = cmd.optBoolean("overwrite", false)
        val registerInLibrary = cmd.optBoolean("registerInLibrary", false)
        val defaultTags = parseTagsSet(cmd)

        val rawItems = mutableListOf<JSONObject>()
        val itemsArr = cmd.optJSONArray("items")
        if (itemsArr != null && itemsArr.length() > 0) {
            for (i in 0 until itemsArr.length()) {
                itemsArr.optJSONObject(i)?.let { rawItems.add(it) }
            }
        } else if (cmd.optString("path", "").isNotBlank() || cmd.optString("src", "").isNotBlank()) {
            rawItems.add(cmd)
        }
        if (rawItems.isEmpty()) {
            return JSONObject().put("ok", false).put("action", actionName).put("error", "対象ファイルが指定されていません")
        }

        if (defaultDestDir.isNotBlank()) {
            TerminalBridgeEngine.resolveStorageDirOrRoot(context, defaultDestDir, defaultDestStorage)?.second?.let {
                TerminalBridgeEngine.cleanupStaleTempFiles(it)
            }
        }

        val outcomes = JSONArray()
        val toRegister = ArrayList<VisualLibraryRegisterItem>()
        var succeeded = 0
        var skipped = 0
        var failed = 0
        var totalBytes = 0L

        for (item in rawItems) {
            val rawSrc = item.optString("path", "").trim().ifBlank { item.optString("src", "").trim() }
            val srcStorage = item.optString("storage", defaultSrcStorage).trim()
            val destStorage = item.optString("destStorage", defaultDestStorage).trim()
            val overwrite = item.optBoolean("overwrite", defaultOverwrite)

            val resolvedSrc = TerminalBridgeEngine.resolveStorageFile(context, rawSrc, srcStorage)
            if (resolvedSrc == null || !resolvedSrc.file.exists() || !resolvedSrc.file.isFile) {
                failed++
                outcomes.put(
                    JSONObject()
                        .put("src", rawSrc)
                        .put("ok", false)
                        .put("error", "元ファイルが見つかりません")
                )
                continue
            }

            val explicitDest = item.optString("destPath", "").trim().ifBlank { item.optString("dest", "").trim() }
            val rawDestName = item.optString("destName", "").trim().ifBlank { resolvedSrc.file.name }
            val safeDestName = TerminalBridgeEngine.sanitizeStorageFileName(rawDestName, resolvedSrc.file.name)
            val rawDest = if (explicitDest.isNotBlank()) {
                explicitDest
            } else if (defaultDestDir.isNotBlank()) {
                "$defaultDestDir/$safeDestName"
            } else {
                ""
            }

            val resolvedDest = if (rawDest.isNotBlank()) {
                TerminalBridgeEngine.resolveStorageFile(context, rawDest, destStorage)
            } else {
                null
            }
            if (resolvedDest == null) {
                failed++
                outcomes.put(
                    JSONObject()
                        .put("src", resolvedSrc.displayPath)
                        .put("dest", rawDest)
                        .put("ok", false)
                        .put("error", "保存先パスが不正、またはSDカードが未検出です")
                )
                continue
            }

            val size = resolvedSrc.file.length()
            val op = if (move) {
                TerminalBridgeEngine.moveFileCrossStorageSafely(context, resolvedSrc.file, resolvedDest.file, overwrite)
            } else {
                TerminalBridgeEngine.copyFileSafely(context, resolvedSrc.file, resolvedDest.file, overwrite)
            }
            if (op.ok) {
                if (op.skipped) {
                    skipped++
                } else {
                    succeeded++
                    totalBytes += size
                }
                if (registerInLibrary && TerminalBridgePolicy.isImageFileName(resolvedDest.file.name)) {
                    toRegister.add(
                        VisualLibraryRegisterItem(
                            localFile = resolvedDest.file,
                            tags = parseTagsSet(item, defaultTags),
                            description = item.optString("note", "").trim().ifBlank { null }
                        )
                    )
                }
            } else {
                failed++
            }
            onLog("${if (move) "移動" else "コピー"}: ${resolvedSrc.displayPath} -> ${resolvedDest.displayPath} (${op.detail})")
            outcomes.put(
                JSONObject()
                    .put("src", resolvedSrc.displayPath)
                    .put("dest", resolvedDest.displayPath)
                    .put("ok", op.ok)
                    .put("skipped", op.skipped)
                    .put("timestampPreserved", op.timestampPreserved)
                    .put("bytes", size)
                    .put("human", TerminalBridgePolicy.formatBytes(size))
                    .put("detail", op.detail)
            )
        }

        val (registeredGallery, _) = if (toRegister.isNotEmpty()) {
            TerminalBridgeEngine.registerVisualImagesBatch(context, toRegister)
        } else {
            0 to 0
        }

        return JSONObject()
            .put("ok", (succeeded + skipped) > 0 && failed == 0)
            .put("partialOk", (succeeded + skipped) > 0)
            .put("action", actionName)
            .put("succeededCount", succeeded)
            .put("skippedCount", skipped)
            .put("failedCount", failed)
            .put("registeredGalleryCount", registeredGallery)
            .put("totalBytes", totalBytes)
            .put("totalHuman", TerminalBridgePolicy.formatBytes(totalBytes))
            .put("results", outcomes)
    }

    private fun handleMusicListInactive(context: Context): JSONObject {
        MusicLibraryStore.ensureLoaded(context)
        val inactive = MusicLibraryStore.snapshot.value.inactiveTracks()
        val arr = JSONArray()
        for (t in inactive) {
            arr.put(JSONObject().apply {
                put("id", t.id)
                put("driveFileId", t.driveFileId ?: JSONObject.NULL)
                put("artDriveFileId", t.artDriveFileId ?: JSONObject.NULL)
                put("title", t.title)
                put("artist", t.artist)
                put("album", t.album)
                put("fileName", File(t.localPath).name)
                put("localPath", t.localPath)
                put("artPath", t.artPath ?: JSONObject.NULL)
                put("tags", JSONArray(t.tags))
                put("inactiveAtMs", t.inactiveAtMs)
            })
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "music_list_inactive")
            .put("inactiveCount", inactive.size)
            .put("tracks", arr)
    }

    private suspend fun handleMusicPurgeTracks(
        context: Context,
        cmd: JSONObject,
        readOnly: Boolean,
        onLog: (String) -> Unit
    ): JSONObject {
        if (readOnly) {
            return JSONObject().put("ok", false).put("action", "music_purge_tracks")
                .put("error", "読み取り専用モードのため完全削除できません")
        }
        if (!cmd.optBoolean("ack", false)) {
            return JSONObject().put("ok", false).put("action", "music_purge_tracks")
                .put("error", "ack=true が必要です")
        }
        MusicLibraryStore.ensureLoaded(context)
        val trackIds = HashSet<String>()
        cmd.optJSONArray("trackIds")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { trackIds.add(it) }
            }
        }
        val driveFileIds = HashSet<String>()
        cmd.optJSONArray("driveFileIds")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { driveFileIds.add(it) }
            }
        }
        if (cmd.optBoolean("purgeAllInactive", false)) {
            MusicLibraryStore.snapshot.value.inactiveTracks().forEach { trackIds.add(it.id) }
        }
        if (trackIds.isEmpty() && driveFileIds.isEmpty()) {
            return JSONObject().put("ok", false).put("action", "music_purge_tracks")
                .put("error", "削除対象の trackIds / driveFileIds が指定されていません")
        }
        val result = MusicLibraryStore.purgeTracksCompletely(
            context = context,
            trackIds = trackIds,
            driveFileIds = driveFileIds
        )
        onLog("LunarTune 完全削除: ${result.removedTracks.size}曲 (audio=${result.deletedAudioFiles}, art=${result.deletedArtFiles}, thumb=${result.deletedThumbFiles})")
        MusicTagCloudSync.uploadInactiveTracksLog(context)
        val removedArr = JSONArray()
        for (t in result.removedTracks) {
            removedArr.put(JSONObject().apply {
                put("id", t.id)
                put("driveFileId", t.driveFileId ?: JSONObject.NULL)
                put("title", t.title)
                put("artist", t.artist)
            })
        }
        return JSONObject()
            .put("ok", true)
            .put("action", "music_purge_tracks")
            .put("removedCount", result.removedTracks.size)
            .put("deletedAudioFiles", result.deletedAudioFiles)
            .put("deletedArtFiles", result.deletedArtFiles)
            .put("deletedThumbFiles", result.deletedThumbFiles)
            .put("removedTracks", removedArr)
    }

    private fun handleTrash(
        context: Context,
        cmd: JSONObject,
        readOnly: Boolean,
        onLog: (String) -> Unit
    ): JSONObject {
        if (readOnly) {
            return JSONObject().put("ok", false).put("action", "trash").put("error", "読み取り専用モードのため退避できません")
        }
        if (!cmd.optBoolean("ack", false)) {
            return JSONObject().put("ok", false).put("action", "trash").put("error", "ack=true が必要です")
        }
        val storageHint = cmd.optString("storage", "").trim()
        val reason = cmd.optString("reason", "Live Bridge 経由で安全退避")
        val paths = mutableListOf<String>()
        val single = cmd.optString("path", "").trim()
        if (single.isNotEmpty()) paths.add(single)
        val arr = cmd.optJSONArray("paths")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val p = arr.optString(i, "").trim()
                if (p.isNotEmpty()) paths.add(p)
            }
        }
        if (paths.isEmpty()) {
            return JSONObject().put("ok", false).put("action", "trash").put("error", "対象パスがありません")
        }
        val outcomes = JSONArray()
        var moved = 0
        var failed = 0
        for (p in paths) {
            val resolved = TerminalBridgeEngine.resolveStorageFile(context, p, storageHint)
            if (resolved == null) {
                failed++
                outcomes.put(JSONObject().put("path", p).put("ok", false).put("detail", "対象外または不正なパスです"))
                continue
            }
            val res = TerminalBridgeEngine.trashSingleFileSync(context, resolved.root, resolved.relativePath, reason)
            if (res.first) moved++ else failed++
            onLog(res.second)
            outcomes.put(JSONObject().put("path", resolved.displayPath).put("ok", res.first).put("detail", res.second))
        }
        return JSONObject()
            .put("ok", moved > 0 && failed == 0)
            .put("partialOk", moved > 0)
            .put("action", "trash")
            .put("movedCount", moved)
            .put("failedCount", failed)
            .put("results", outcomes)
    }

    /**
     * 指定ファイルを Google Drive へ並列ストリーミングアップロードする。
     * - driveFolderPath（例: "user data/images/media"）で My digital record 配下の任意階層へ直接保存
     * - driveName 指定でアップロード時リネーム、skipIfExists=true で既存同名スキップに対応
     * - copyToPath / copyToDir 指定（かつ !readOnly && ack=true）で SDカード／内部ストレージへの同時コピー＆リネームを実行
     * - registerInLibrary=true で SDカード配置済み画像を DataManager（images_and_sets.json）および
     *   DriveBackupSync（drive_vault_manifest.json）へ一括自動登録（アプリ内手動同期不要）
     * - 複数件時は concurrency（既定3並列）で高速処理しつつ outbox/live_progress.json へ進捗を随時報告
     */
    private suspend fun handleArchiveToDrive(
        context: Context,
        cmd: JSONObject,
        cmdId: String,
        readOnly: Boolean,
        accessToken: String,
        outboxId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val driveFolderPath = cmd.optString("driveFolderPath", "").trim().trim('/')
        val archiveRootName = cmd.optString("archiveRoot", "スマホ整理アーカイブ").trim().ifBlank { "スマホ整理アーカイブ" }
        val writeCatalog = cmd.optBoolean("writeCatalog", driveFolderPath.isBlank())
        val skipIfExists = cmd.optBoolean("skipIfExists", false)
        val defaultStorageHint = cmd.optString("storage", "").trim()
        val defaultCopyToDir = cmd.optString("copyToDir", "").trim().trimEnd('/')
        val defaultOverwriteLocal = cmd.optBoolean("overwriteLocal", false)
        val registerInLibrary = cmd.optBoolean("registerInLibrary", false)
        val defaultTags = parseTagsSet(cmd)
        val concurrency = cmd.optInt("concurrency", 3).coerceIn(1, 5)
        val wantTrash = cmd.optBoolean("moveToTrash", false)
        val ack = cmd.optBoolean("ack", false)
        val canWriteLocal = !readOnly && ack
        val canTrash = wantTrash && canWriteLocal

        val rawItems = mutableListOf<JSONObject>()
        val itemsArr = cmd.optJSONArray("items")
        if (itemsArr != null && itemsArr.length() > 0) {
            for (i in 0 until itemsArr.length()) {
                itemsArr.optJSONObject(i)?.let { rawItems.add(it) }
            }
        } else if (cmd.optString("path", "").isNotBlank()) {
            rawItems.add(cmd)
        }
        if (rawItems.isEmpty()) {
            return JSONObject().put("ok", false).put("action", "archive_to_drive").put("error", "転送対象がありません")
        }

        val myDigitalRecordId = DriveRootResolver.getRootFolderId(context.applicationContext)
            ?: return JSONObject().put("ok", false).put("action", "archive_to_drive").put("error", "My digital record ルートフォルダが未設定です")

        // コピー先フォルダの残骸一時ファイルを事前に掃除
        if (defaultCopyToDir.isNotBlank() && canWriteLocal) {
            TerminalBridgeEngine.resolveStorageDirOrRoot(context, defaultCopyToDir)?.second?.let {
                TerminalBridgeEngine.cleanupStaleTempFiles(it)
            }
        }

        val directTargetFolderId: String? = if (driveFolderPath.isNotBlank()) {
            var curParentId = myDigitalRecordId
            val segs = driveFolderPath.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            for (seg in segs) {
                curParentId = GoogleDriveClient.ensureSubfolderDirect(
                    accessToken = accessToken,
                    parentFolderId = curParentId,
                    defaultName = seg,
                    aliasNames = listOf(seg)
                )
            }
            curParentId
        } else {
            null
        }

        val archiveRootId: String = directTargetFolderId ?: GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = myDigitalRecordId,
            defaultName = archiveRootName,
            aliasNames = listOf(archiveRootName)
        )

        val catalogArr = if (writeCatalog) {
            val rootFiles = GoogleDriveClient.listFolderFilesDirect(accessToken, archiveRootId)
            runCatching {
                val existingCatId = rootFiles["archive_catalog.json"]
                if (!existingCatId.isNullOrBlank()) {
                    JSONArray(GoogleDriveClient.downloadFileTextDirect(accessToken, existingCatId))
                } else {
                    JSONArray()
                }
            }.getOrDefault(JSONArray())
        } else {
            JSONArray()
        }

        val folderInitMutex = Mutex()
        val catalogMutex = Mutex()
        val progressMutex = Mutex()
        val categoryFolderCache = ConcurrentHashMap<String, String>()
        val folderFilesCache = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

        // directTargetFolderId の既存ファイル一覧は並列開始前に1回だけ取得
        if (directTargetFolderId != null) {
            val initial = GoogleDriveClient.listFolderFilesDirect(accessToken, directTargetFolderId)
            folderFilesCache[directTargetFolderId] = ConcurrentHashMap(initial)
        }

        val uploadedCount = AtomicInteger(0)
        val skippedDriveCount = AtomicInteger(0)
        val failedCount = AtomicInteger(0)
        val localCopiedCount = AtomicInteger(0)
        val localSkippedCount = AtomicInteger(0)
        val localFailedCount = AtomicInteger(0)
        val trashedCount = AtomicInteger(0)
        val completedCount = AtomicInteger(0)
        val totalUploadedBytes = AtomicLong(0L)
        val lastProgressPushMs = AtomicLong(0L)
        val registerQueue = java.util.Collections.synchronizedList(ArrayList<VisualLibraryRegisterItem>())

        val sem = Semaphore(concurrency)
        val totalItems = rawItems.size

        val orderedResults: List<JSONObject> = coroutineScope {
            rawItems.map { item ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val rawPath = item.optString("path", "").trim()
                        val itemStorage = item.optString("storage", defaultStorageHint).trim()
                        val category = TerminalBridgeEngine.sanitizeStorageFileName(
                            item.optString("category", "05_その他・保留"),
                            "05_その他・保留"
                        )
                        val note = item.optString("note", "").trim()
                        val priority = item.optString("priority", "").trim()

                        val resolvedSrc = TerminalBridgeEngine.resolveStorageFile(context, rawPath, itemStorage)
                        val src = resolvedSrc?.file
                        if (resolvedSrc == null || src == null || !src.exists() || !src.isFile) {
                            failedCount.incrementAndGet()
                            completedCount.incrementAndGet()
                            return@withPermit JSONObject()
                                .put("path", rawPath)
                                .put("ok", false)
                                .put("error", "ファイルが見つかりません")
                        }

                        try {
                            val targetFolderId = directTargetFolderId ?: folderInitMutex.withLock {
                                categoryFolderCache.getOrPut(category) {
                                    GoogleDriveClient.ensureSubfolderDirect(
                                        accessToken = accessToken,
                                        parentFolderId = archiveRootId,
                                        defaultName = category,
                                        aliasNames = listOf(category)
                                    )
                                }
                            }

                            val existingMap = folderFilesCache[targetFolderId] ?: folderInitMutex.withLock {
                                folderFilesCache.getOrPut(targetFolderId) {
                                    ConcurrentHashMap(GoogleDriveClient.listFolderFilesDirect(accessToken, targetFolderId))
                                }
                            }

                            val rawDesired = item.optString("driveName", "").trim().ifBlank { src.name }
                            val desiredName = TerminalBridgeEngine.sanitizeStorageFileName(rawDesired, src.name)
                            val fileBytes = src.length()
                            val existingId = existingMap[desiredName]
                            val uploadName: String
                            val driveFileId: String
                            val driveSkipped: Boolean

                            if (!existingId.isNullOrBlank() && skipIfExists) {
                                uploadName = desiredName
                                driveFileId = existingId
                                driveSkipped = true
                                skippedDriveCount.incrementAndGet()
                                onLog("Drive 既存スキップ: $uploadName")
                            } else {
                                uploadName = if (existingMap.containsKey(desiredName)) {
                                    val dotIdx = desiredName.lastIndexOf('.')
                                    val suffix = System.currentTimeMillis().toString().takeLast(5)
                                    if (dotIdx > 0) {
                                        "${desiredName.substring(0, dotIdx)}_${suffix}${desiredName.substring(dotIdx)}"
                                    } else {
                                        "${desiredName}_${suffix}"
                                    }
                                } else {
                                    desiredName
                                }

                                val mime = guessMimeType(uploadName)
                                val destLabel = if (driveFolderPath.isNotBlank()) driveFolderPath else category
                                onLog("Drive へ転送中: $uploadName (${TerminalBridgePolicy.formatBytes(fileBytes)}) -> $destLabel")

                                driveFileId = GoogleDriveClient.uploadFileDirect(
                                    accessToken = accessToken,
                                    folderId = targetFolderId,
                                    fileName = uploadName,
                                    mimeType = mime,
                                    file = src
                                )
                                if (driveFileId.isBlank()) {
                                    throw IllegalStateException("Drive アップロード ID が空です")
                                }
                                existingMap[uploadName] = driveFileId
                                driveSkipped = false
                                uploadedCount.incrementAndGet()
                                totalUploadedBytes.addAndGet(fileBytes)
                            }

                            val driveUrl = "https://drive.google.com/file/d/$driveFileId/view"

                            // 同時 SDカード／ローカルコピー処理
                            val explicitCopyTo = item.optString("copyToPath", "").trim()
                            val effectiveCopyTo = if (explicitCopyTo.isNotBlank()) {
                                explicitCopyTo
                            } else if (defaultCopyToDir.isNotBlank()) {
                                "$defaultCopyToDir/$desiredName"
                            } else {
                                ""
                            }

                            val localCopyRequested = effectiveCopyTo.isNotBlank()
                            var localCopyOk = !localCopyRequested
                            var localCopySkipped = false
                            var localTimestampPreserved = false
                            var localCopyDisplay = ""
                            var localCopyDetail = ""
                            var localDestFile: File? = null

                            if (localCopyRequested) {
                                if (!canWriteLocal) {
                                    localCopyOk = false
                                    localFailedCount.incrementAndGet()
                                    localCopyDetail = "読み取り専用または ack 未指定のためSD/ローカルコピーをスキップ"
                                } else {
                                    val resolvedDest = TerminalBridgeEngine.resolveStorageFile(context, effectiveCopyTo)
                                    if (resolvedDest == null) {
                                        localCopyOk = false
                                        localFailedCount.incrementAndGet()
                                        localCopyDetail = "コピー先パスが不正、またはSDカードが未検出です: $effectiveCopyTo"
                                    } else {
                                        localCopyDisplay = resolvedDest.displayPath
                                        localDestFile = resolvedDest.file
                                        val overwriteLocal = item.optBoolean("overwriteLocal", defaultOverwriteLocal)
                                        val cp = TerminalBridgeEngine.copyFileSafely(context, src, resolvedDest.file, overwriteLocal)
                                        localCopyOk = cp.ok
                                        localCopySkipped = cp.skipped
                                        localTimestampPreserved = cp.timestampPreserved
                                        localCopyDetail = cp.detail
                                        if (cp.ok) {
                                            if (cp.skipped) localSkippedCount.incrementAndGet() else localCopiedCount.incrementAndGet()
                                        } else {
                                            localFailedCount.incrementAndGet()
                                        }
                                        onLog("SD/ローカルコピー: ${resolvedDest.displayPath} (${cp.detail})")
                                    }
                                }
                            }

                            if (registerInLibrary && localCopyOk && localDestFile != null && TerminalBridgePolicy.isImageFileName(localDestFile.name)) {
                                registerQueue.add(
                                    VisualLibraryRegisterItem(
                                        localFile = localDestFile,
                                        tags = parseTagsSet(item, defaultTags),
                                        description = note.ifBlank { null },
                                        driveFileName = uploadName,
                                        driveFileId = driveFileId
                                    )
                                )
                            }

                            var movedToTrash = false
                            var trashDetail = if (wantTrash && !canTrash) {
                                "読み取り専用または ack 未指定のためスマホ原本は保持"
                            } else if (wantTrash && !localCopyOk) {
                                "SD/ローカルコピー未完了のためスマホ原本を保持"
                            } else {
                                "スマホ原本は保持"
                            }
                            if (canTrash && localCopyOk) {
                                val tr = TerminalBridgeEngine.trashSingleFileSync(
                                    context = context,
                                    root = resolvedSrc.root,
                                    rawRelativePath = resolvedSrc.relativePath,
                                    reason = "Drive(${if (driveFolderPath.isNotBlank()) driveFolderPath else category})へアーカイブ済み: $note".trim()
                                )
                                movedToTrash = tr.first
                                trashDetail = tr.second
                                if (movedToTrash) trashedCount.incrementAndGet()
                            }

                            if (writeCatalog) {
                                val entry = JSONObject()
                                    .put("archivedAtMs", System.currentTimeMillis())
                                    .put("originalPath", resolvedSrc.displayPath)
                                    .put("fileName", uploadName)
                                    .put("bytes", fileBytes)
                                    .put("human", TerminalBridgePolicy.formatBytes(fileBytes))
                                    .put("category", if (driveFolderPath.isNotBlank()) driveFolderPath else category)
                                    .put("note", note)
                                    .put("priority", priority)
                                    .put("driveFileId", driveFileId)
                                    .put("driveUrl", driveUrl)
                                    .put("movedToTrash", movedToTrash)
                                if (localCopyRequested) {
                                    entry.put("localCopyPath", localCopyDisplay.ifBlank { effectiveCopyTo })
                                    entry.put("localCopyOk", localCopyOk)
                                }
                                catalogMutex.withLock { catalogArr.put(entry) }
                            }

                            val doneNow = completedCount.incrementAndGet()
                            if (totalItems >= 3 && (doneNow % 5 == 0 || doneNow == totalItems)) {
                                val nowMs = System.currentTimeMillis()
                                if (doneNow == totalItems || nowMs - lastProgressPushMs.get() >= 10_000L) {
                                    progressMutex.withLock {
                                        lastProgressPushMs.set(System.currentTimeMillis())
                                        runCatching {
                                            val prog = JSONObject()
                                                .put("cmdId", cmdId)
                                                .put("action", "archive_to_drive")
                                                .put("completed", doneNow)
                                                .put("total", totalItems)
                                                .put("uploadedCount", uploadedCount.get())
                                                .put("skippedDriveCount", skippedDriveCount.get())
                                                .put("localCopiedCount", localCopiedCount.get())
                                                .put("failedCount", failedCount.get())
                                                .put("localFailedCount", localFailedCount.get())
                                                .put("updatedAtMs", System.currentTimeMillis())
                                            TerminalBridgeEngine.uploadOrOverwrite(
                                                accessToken = accessToken,
                                                folderId = outboxId,
                                                fileName = "live_progress.json",
                                                mimeType = "application/json",
                                                bytes = prog.toString(2).toByteArray(Charsets.UTF_8)
                                            )
                                        }
                                    }
                                }
                            }

                            val itemRes = JSONObject()
                                .put("path", resolvedSrc.displayPath)
                                .put("ok", localCopyOk)
                                .put("category", if (driveFolderPath.isNotBlank()) driveFolderPath else category)
                                .put("fileName", uploadName)
                                .put("human", TerminalBridgePolicy.formatBytes(fileBytes))
                                .put("driveFileId", driveFileId)
                                .put("driveUrl", driveUrl)
                                .put("driveSkipped", driveSkipped)
                                .put("movedToTrash", movedToTrash)
                                .put("trashDetail", trashDetail)
                            if (localCopyRequested) {
                                itemRes.put("localCopyPath", localCopyDisplay.ifBlank { effectiveCopyTo })
                                itemRes.put("localCopyOk", localCopyOk)
                                itemRes.put("localCopySkipped", localCopySkipped)
                                itemRes.put("localTimestampPreserved", localTimestampPreserved)
                                itemRes.put("localCopyDetail", localCopyDetail)
                            }
                            onLog("転送完了 ($doneNow/$totalItems): $uploadName" + if (localCopyRequested && localCopyOk) " + SD保存済" else "")
                            itemRes
                        } catch (e: Exception) {
                            failedCount.incrementAndGet()
                            completedCount.incrementAndGet()
                            val msg = e.message ?: "転送エラー"
                            onLog("転送失敗: ${src.name} ($msg)")
                            JSONObject()
                                .put("path", resolvedSrc.displayPath)
                                .put("ok", false)
                                .put("error", msg)
                        }
                    }
                }
            }.awaitAll()
        }

        val resultsArr = JSONArray()
        for (r in orderedResults) {
            resultsArr.put(r)
        }

        val (registeredGallery, registeredManifest) = if (registerQueue.isNotEmpty()) {
            TerminalBridgeEngine.registerVisualImagesBatch(context, registerQueue.toList())
        } else {
            0 to 0
        }

        if (writeCatalog) {
            runCatching {
                TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = archiveRootId,
                    fileName = "archive_catalog.json",
                    mimeType = "application/json",
                    bytes = catalogArr.toString(2).toByteArray(Charsets.UTF_8)
                )
            }
        }

        val up = uploadedCount.get()
        val sk = skippedDriveCount.get()
        val fail = failedCount.get()
        val locFail = localFailedCount.get()
        val totBytes = totalUploadedBytes.get()

        if (up > 0 || registeredGallery > 0 || registeredManifest > 0) {
            runCatching { VisualCloudDiffSync.invalidateRemoteImagesIndexCache(context) }
        }
        return JSONObject()
            .put("ok", (up + sk) > 0 && fail == 0 && locFail == 0)
            .put("partialOk", (up + sk) > 0)
            .put("action", "archive_to_drive")
            .put("archiveRoot", if (driveFolderPath.isNotBlank()) driveFolderPath else archiveRootName)
            .put("concurrency", concurrency)
            .put("uploadedCount", up)
            .put("skippedDriveCount", sk)
            .put("failedCount", fail)
            .put("localCopiedCount", localCopiedCount.get())
            .put("localSkippedCount", localSkippedCount.get())
            .put("localFailedCount", locFail)
            .put("trashedCount", trashedCount.get())
            .put("registeredGalleryCount", registeredGallery)
            .put("registeredManifestCount", registeredManifest)
            .put("totalUploadedBytes", totBytes)
            .put("totalUploadedHuman", TerminalBridgePolicy.formatBytes(totBytes))
            .put("results", resultsArr)
    }

    private fun guessMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "pdf" -> "application/pdf"
            "txt", "md", "csv" -> "text/plain"
            "json" -> "application/json"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    private fun encodeVideoThumbJpeg(file: File, maxSide: Int): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val bmp = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
                ?: return null
            val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height).toFloat())
            val finalBmp = if (scale < 1f) {
                val w = (bmp.width * scale).toInt().coerceAtLeast(1)
                val h = (bmp.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, w, h, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            } else {
                bmp
            }
            val out = ByteArrayOutputStream()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 76, out)
            finalBmp.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun computeHeadHash(file: File): String {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(minOf(file.length(), 64 * 1024L).toInt())
                val n = input.read(buf)
                if (n > 0) md.update(buf, 0, n)
            }
            md.digest().take(8).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    private suspend fun handleScreenState(
        cmd: JSONObject,
        index: Int,
        accessToken: String,
        resultFolderId: String,
        onLog: (String) -> Unit
    ): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_state").put("error", "画面操作エージェントのユーザー補助サービスがオフです")
        val maxNodes = cmd.optInt("maxNodes", 80).coerceIn(10, 160)
        val wantScreenshot = cmd.optBoolean("screenshot", true)
        val maxSide = cmd.optInt("maxSide", 960).coerceIn(320, 1600)

        val stateObj = svc.dumpUiState(maxNodes)
        stateObj.put("action", "screen_state")
        if (!stateObj.optBoolean("ok", false)) {
            return stateObj
        }

        if (wantScreenshot) {
            val (jpeg, err) = svc.captureScreenshotJpeg(maxSide)
            if (jpeg != null) {
                val fileName = "screen_${index}.jpg"
                val fileId = TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = resultFolderId,
                    fileName = fileName,
                    mimeType = "image/jpeg",
                    bytes = jpeg
                )
                stateObj.put("screenshotFile", fileName)
                stateObj.put("screenshotFileId", fileId)
                stateObj.put("screenshotBytes", jpeg.size)
                onLog("画面キャプチャ送信: $fileName (${TerminalBridgePolicy.formatBytes(jpeg.size.toLong())})")
            } else {
                stateObj.put("screenshotError", err ?: "スクショ取得失敗")
            }
        }
        return stateObj
    }

    private suspend fun handleScreenTap(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_tap").put("error", "画面操作エージェントが未接続です")
        val durationMs = cmd.optLong("durationMs", 60L)
        val targetText = cmd.optString("text", "").trim().ifBlank { null }
        val targetId = cmd.optString("id", "").trim().ifBlank { null }
        val exact = cmd.optBoolean("exact", false)
        val clickableOnly = cmd.optBoolean("clickableOnly", false)

        val (ok, msg) = if (targetText != null || targetId != null) {
            svc.performTapByTarget(targetText, targetId, durationMs, exact, clickableOnly)
        } else {
            val x = cmd.optDouble("x", -1.0).toFloat()
            val y = cmd.optDouble("y", -1.0).toFloat()
            if (x < 0f || y < 0f) {
                false to "座標 (x, y) または text/id を指定してください"
            } else {
                svc.performTap(x, y, durationMs)
            }
        }
        onLog("screen_tap: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_tap").put("detail", msg)
    }

    private suspend fun handleScreenSwipe(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_swipe").put("error", "画面操作エージェントが未接続です")
        val x1 = cmd.optDouble("x1", -1.0).toFloat()
        val y1 = cmd.optDouble("y1", -1.0).toFloat()
        val x2 = cmd.optDouble("x2", -1.0).toFloat()
        val y2 = cmd.optDouble("y2", -1.0).toFloat()
        val durationMs = cmd.optLong("durationMs", 320L)
        val settleMs = cmd.optLong("settleMs", 350L)
        if (x1 < 0f || y1 < 0f || x2 < 0f || y2 < 0f) {
            return JSONObject().put("ok", false).put("action", "screen_swipe").put("error", "座標 (x1, y1, x2, y2) を指定してください")
        }
        val (ok, msg) = svc.performSwipe(x1, y1, x2, y2, durationMs, settleMs)
        onLog("screen_swipe: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_swipe").put("detail", msg)
    }

    private suspend fun handleScreenText(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_text").put("error", "画面操作エージェントが未接続です")
        val text = cmd.optString("text", "")
        val targetText = cmd.optString("targetText", "").trim().ifBlank { null }
        val targetId = cmd.optString("targetId", "").trim().ifBlank { null }
        val tapX = if (cmd.has("x")) cmd.optDouble("x").toFloat() else null
        val tapY = if (cmd.has("y")) cmd.optDouble("y").toFloat() else null
        val submit = cmd.optBoolean("submit", false)
        val (ok, msg) = svc.performTextInput(text, targetText, targetId, tapX, tapY, submit)
        onLog("screen_text: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_text").put("detail", msg)
    }

    private fun handleScreenGlobal(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_global").put("error", "画面操作エージェントが未接続です")
        val key = cmd.optString("key", "").trim()
        val (ok, msg) = svc.performGlobalKey(key)
        onLog("screen_global: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_global").put("detail", msg)
    }

    private suspend fun handleScreenWait(cmd: JSONObject): JSONObject {
        val ms = cmd.optLong("ms", 800L).coerceIn(100L, 5_000L)
        delay(ms)
        return JSONObject().put("ok", true).put("action", "screen_wait").put("waitedMs", ms)
    }

    private suspend fun handleScreenWaitAndTap(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_wait_and_tap").put("error", "画面操作エージェントが未接続です")
        val targetText = cmd.optString("text", "").trim().ifBlank { null }
        val targetId = cmd.optString("id", "").trim().ifBlank { null }
        val timeoutMs = cmd.optLong("timeoutMs", 4_000L)
        val pollMs = cmd.optLong("pollMs", 250L)
        val durationMs = cmd.optLong("durationMs", 60L)
        val exact = cmd.optBoolean("exact", false)
        val clickableOnly = cmd.optBoolean("clickableOnly", false)
        val (ok, msg) = svc.waitAndTapTarget(targetText, targetId, timeoutMs, pollMs, durationMs, exact, clickableOnly)
        onLog("screen_wait_and_tap: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_wait_and_tap").put("detail", msg)
    }

    private suspend fun handleScreenScrollToTap(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_scroll_to_tap").put("error", "画面操作エージェントが未接続です")
        val targetText = cmd.optString("text", "").trim().ifBlank { null }
        val targetId = cmd.optString("id", "").trim().ifBlank { null }
        val direction = cmd.optString("direction", "down").trim()
        val maxSwipes = cmd.optInt("maxSwipes", 5)
        val swipeDurationMs = cmd.optLong("swipeDurationMs", 320L)
        val settleMs = cmd.optLong("settleMs", 450L)
        val durationMs = cmd.optLong("durationMs", 60L)
        val exact = cmd.optBoolean("exact", false)
        val clickableOnly = cmd.optBoolean("clickableOnly", false)
        val (ok, msg) = svc.scrollAndTapTarget(
            targetText = targetText,
            targetId = targetId,
            direction = direction,
            maxSwipes = maxSwipes,
            swipeDurationMs = swipeDurationMs,
            settleMs = settleMs,
            durationMs = durationMs,
            exact = exact,
            clickableOnly = clickableOnly
        )
        onLog("screen_scroll_to_tap: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_scroll_to_tap").put("detail", msg)
    }

    private fun handleScreenLaunch(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_launch").put("error", "画面操作エージェントが未接続です")
        val target = cmd.optString("package", "").trim().ifBlank { cmd.optString("app", "").trim() }
        val (ok, msg) = svc.launchApp(target)
        onLog("screen_launch: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_launch").put("detail", msg)
    }

    private fun handleScreenOpenUrl(cmd: JSONObject, onLog: (String) -> Unit): JSONObject {
        val svc = LunarScreenAgentService.getActiveInstance()
            ?: return JSONObject().put("ok", false).put("action", "screen_open_url").put("error", "画面操作エージェントが未接続です")
        val url = cmd.optString("url", "").trim()
        val pkg = cmd.optString("package", "").trim().ifBlank { null }
        val (ok, msg) = svc.openUrl(url, pkg)
        onLog("screen_open_url: $msg")
        return JSONObject().put("ok", ok).put("action", "screen_open_url").put("detail", msg)
    }

    /**
     * 画面操作オン中の継続スナップショット送信。
     * outbox/live_screen_latest.json と outbox/live_screen_latest.jpg を上書き更新する。
     */
    suspend fun pushLiveScreenSnapshotOnce(context: Context): Boolean = withContext(Dispatchers.IO) {
        val svc = LunarScreenAgentService.getActiveInstance() ?: return@withContext false
        if (!LunarScreenAgentService.isArmed || LunarScreenAgentService.isEmergencyStopped()) {
            return@withContext false
        }
        val stateObj = svc.dumpUiState(maxNodes = 60)
        if (!stateObj.optBoolean("ok", false)) {
            return@withContext false
        }
        val (jpeg, _) = svc.captureScreenshotJpeg(maxSide = 720)
        stateObj.put("deviceId", DeviceProfileStore.getDeviceId(context))
        stateObj.put("deviceName", DeviceProfileStore.getDeviceNickname(context))
        stateObj.put("capturedAtMs", System.currentTimeMillis())

        TerminalBridgeEngine.withDriveTerminal(context) { accessToken, terminalId ->
            val outboxId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = terminalId,
                defaultName = "outbox",
                aliasNames = listOf("outbox", "Outbox")
            )
            if (jpeg != null) {
                val jpgId = TerminalBridgeEngine.uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = outboxId,
                    fileName = "live_screen_latest.jpg",
                    mimeType = "image/jpeg",
                    bytes = jpeg
                )
                stateObj.put("screenshotFile", "live_screen_latest.jpg")
                stateObj.put("screenshotFileId", jpgId)
                stateObj.put("screenshotBytes", jpeg.size)
            }
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = outboxId,
                fileName = "live_screen_latest.json",
                mimeType = "application/json",
                bytes = stateObj.toString(2).toByteArray(Charsets.UTF_8)
            )
            true
        }
    }
}
