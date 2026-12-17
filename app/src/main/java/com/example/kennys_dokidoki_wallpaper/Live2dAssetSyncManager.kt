package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

data class Live2dCatalogSyncResult(
    val modelCount: Int,
    val folderCount: Int,
    val downloadedFolderCount: Int,
    val updated: Boolean,
    val message: String
)

data class Live2dFolderSyncResult(
    val folder: String,
    val downloadedFiles: Int,
    val skippedFiles: Int,
    val message: String
)

data class Live2dBulkSyncResult(
    val totalFolders: Int,
    val syncedFolders: Int,
    val downloadedFiles: Int,
    val skippedFiles: Int,
    val message: String
)

/**
 * Google Drive の `My digital record/ui_assets/live2d_stage/` から
 * Live2D カタログとキャラクター別アセットを端末ローカルへ高速同期・管理するマネージャー。
 *
 * - カタログ (`catalog/live2d_catalog.json`) を軽量同期し、全モデルのメタデータを即利用可能にする
 * - フォルダ ID キャッシュ + 並列ディレクトリ走査 + 上限付き並列ダウンロード (Semaphore) +
 *   指数バックオフリトライにより、Drive レート制限やファイル破損などの副作用を防ぎつつ高速化する
 * - 端末保存先は永続ストレージ (`MyDigitalRecord/ui_assets/live2d_stage/`) を優先し、`.nomedia` を配置して
 *   テクスチャ画像が端末ギャラリーへ混入するのを防ぐ
 */
data class Live2dDeleteResult(
    val folder: String,
    val deleted: Boolean,
    val freedBytes: Long,
    val message: String
)

internal object Live2dAssetSyncManager {

    private const val DIR_UI_ASSETS = "ui_assets"
    private const val DIR_LIVE2D_STAGE = "live2d_stage"
    private const val DIR_CATALOG = "catalog"
    private const val FILE_CATALOG = "live2d_catalog.json"
    private const val DIR_ASSETS = "assets"
    private const val DIR_LIVE2D = "live2d"

    // Google Drive API の安全圏で最大スループットを出す並列度設定
    private const val MAX_CONCURRENT_FILE_DOWNLOADS = 6
    private const val MAX_CONCURRENT_META_REQUESTS = 6
    private const val MAX_CONCURRENT_BULK_FOLDERS = 3
    private const val MAX_DOWNLOAD_RETRIES = 3
    private const val PROGRESS_THROTTLE_MS = 120L

    @Volatile
    private var cachedRootDir: File? = null

    // リモートフォルダ ID キャッシュ（毎回の 4〜5 段階 API 辿りを省略）
    @Volatile
    private var cachedDriveRootKey: String? = null
    @Volatile
    private var cachedStageFolderId: String? = null
    @Volatile
    private var cachedLive2dFolderId: String? = null
    private val cachedModelFolderIds = ConcurrentHashMap<String, String>()

    fun invalidateRemoteFolderCache() {
        cachedDriveRootKey = null
        cachedStageFolderId = null
        cachedLive2dFolderId = null
        cachedModelFolderIds.clear()
    }

    private fun ensureCacheRoot(rootFolderId: String) {
        if (cachedDriveRootKey != rootFolderId) {
            cachedDriveRootKey = rootFolderId
            cachedStageFolderId = null
            cachedLive2dFolderId = null
            cachedModelFolderIds.clear()
        }
    }

    fun resolveLocalRoot(context: Context): File {
        cachedRootDir?.let { if (it.isDirectory && it.canWrite()) return it }
        val app = context.applicationContext
        val preferred = runCatching {
            val base = PersistentStorageResolver.resolveBaseDir(app, StorageDataCategory.VISUAL)
            val dir = File(File(base, DIR_UI_ASSETS), DIR_LIVE2D_STAGE)
            if (!dir.exists()) dir.mkdirs()
            if (dir.isDirectory && dir.canWrite()) {
                ensureNoMedia(dir)
                dir
            } else {
                null
            }
        }.getOrNull()

        val resolved = preferred ?: File(File(app.filesDir, DIR_UI_ASSETS), DIR_LIVE2D_STAGE).apply {
            if (!exists()) mkdirs()
            ensureNoMedia(this)
        }
        cachedRootDir = resolved
        return resolved
    }

    private fun ensureNoMedia(dir: File) {
        val nomedia = File(dir, ".nomedia")
        if (!nomedia.exists()) {
            runCatching { nomedia.createNewFile() }
        }
    }

    fun getCatalogFile(context: Context): File =
        File(File(resolveLocalRoot(context), DIR_CATALOG), FILE_CATALOG)

    fun getModelsRootDir(context: Context): File =
        File(File(resolveLocalRoot(context), DIR_ASSETS), DIR_LIVE2D)

    fun resolveLocalAssetFile(context: Context, relativePath: String): File? {
        val clean = relativePath.trim().trimStart('/').replace("\\", "/")
        if (clean.isEmpty() || clean.contains("..")) return null
        val root = resolveLocalRoot(context)
        val target = File(root, clean)
        val rootCanon = runCatching { root.canonicalPath }.getOrNull() ?: return null
        val targetCanon = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (!targetCanon.startsWith(rootCanon + File.separator) && targetCanon != rootCanon) {
            return null
        }
        return target.takeIf { it.isFile }
    }

    fun getDownloadedFolders(context: Context): Set<String> {
        val modelsRoot = getModelsRootDir(context)
        if (!modelsRoot.isDirectory) return emptySet()
        val result = HashSet<String>()
        modelsRoot.listFiles { f -> f.isDirectory }.orEmpty().forEach { dir ->
            val files = dir.listFiles().orEmpty()
            val hasModel = files.any { it.isFile && it.name.endsWith(".model3.json", ignoreCase = true) && it.length() > 0L }
            val hasMoc = files.any { it.isFile && it.name.endsWith(".moc3", ignoreCase = true) && it.length() > 0L }
            if (hasModel && hasMoc) {
                result.add(dir.name)
            }
        }
        return result
    }

    suspend fun deleteLocalModelFolder(
        context: Context,
        folderName: String
    ): Live2dDeleteResult = withContext(Dispatchers.IO) {
        val safeFolder = sanitizeSegment(folderName)
        if (safeFolder.isEmpty()) {
            return@withContext Live2dDeleteResult(
                folder = folderName,
                deleted = false,
                freedBytes = 0L,
                message = "無効なキャラクターフォルダ名です"
            )
        }
        val modelsRoot = getModelsRootDir(context.applicationContext)
        val target = File(modelsRoot, safeFolder)
        val rootCanon = runCatching { modelsRoot.canonicalPath }.getOrNull()
        val targetCanon = runCatching { target.canonicalPath }.getOrNull()
        if (rootCanon == null || targetCanon == null || !targetCanon.startsWith(rootCanon + File.separator)) {
            return@withContext Live2dDeleteResult(
                folder = safeFolder,
                deleted = false,
                freedBytes = 0L,
                message = "安全な削除対象パスではありません"
            )
        }
        if (!target.exists()) {
            return@withContext Live2dDeleteResult(
                folder = safeFolder,
                deleted = false,
                freedBytes = 0L,
                message = "$safeFolder は端末に保存されていません"
            )
        }
        val freed = target.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        val ok = target.deleteRecursively()
        val mbText = String.format(Locale.US, "%.1fMB", freed / (1024.0 * 1024.0))
        Live2dDeleteResult(
            folder = safeFolder,
            deleted = ok,
            freedBytes = if (ok) freed else 0L,
            message = if (ok) "$safeFolder の端末データを削除しました（$mbText 解放）" else "$safeFolder の削除に失敗しました"
        )
    }

    fun scanLocalModels(context: Context): JSONArray {
        val modelsRoot = getModelsRootDir(context)
        val arr = JSONArray()
        if (!modelsRoot.isDirectory) return arr
        val dirs = modelsRoot.listFiles { f -> f.isDirectory }.orEmpty()
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        for (dir in dirs) {
            val topFiles = dir.listFiles().orEmpty()
            val folderBytes = runCatching {
                dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }.getOrDefault(0L)
            val modelFiles = topFiles
                .filter { it.isFile && it.name.endsWith(".model3.json", ignoreCase = true) && it.length() > 0L }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            val hasMoc = topFiles.any { it.isFile && it.name.endsWith(".moc3", ignoreCase = true) && it.length() > 0L }

            if (modelFiles.isEmpty()) {
                if (folderBytes > 0L || topFiles.isNotEmpty()) {
                    arr.put(JSONObject().apply {
                        put("id", "${dir.name}/_incomplete")
                        put("folder", dir.name)
                        put("entry", "")
                        put("motions", JSONArray())
                        put("triggers", JSONArray())
                        put("sizeBytes", folderBytes)
                        put("incomplete", true)
                    })
                }
                continue
            }

            for (mf in modelFiles) {
                val stem = mf.name.substring(0, mf.name.length - ".model3.json".length)
                val motionsArr = JSONArray()
                runCatching {
                    val rootJson = JSONObject(mf.readText(Charsets.UTF_8))
                    val motionsObj = rootJson.optJSONObject("FileReferences")?.optJSONObject("Motions")
                    if (motionsObj != null) {
                        val keys = motionsObj.keys()
                        while (keys.hasNext()) {
                            val groupName = keys.next()
                            val groupList = motionsObj.optJSONArray(groupName) ?: continue
                            val firstItem = groupList.optJSONObject(0) ?: continue
                            val motionFile = firstItem.optString("File", "")
                            val lowerGroup = groupName.lowercase(Locale.ROOT)
                            val role = when {
                                lowerGroup == "idle" || lowerGroup.contains("idle") -> "menu.idle"
                                lowerGroup == "in" || lowerGroup.contains("enter") -> "menu.enter"
                                lowerGroup == "out" -> "menu.out"
                                lowerGroup == "ok" || lowerGroup.contains("confirm") -> "menu.confirm"
                                else -> "menu.action"
                            }
                            motionsArr.put(JSONObject().apply {
                                put("group", groupName)
                                put("file", motionFile)
                                put("duration", 0.0)
                                put("fadeIn", firstItem.optDouble("FadeInTime", 0.0))
                                put("fadeOut", firstItem.optDouble("FadeOutTime", 0.0))
                                put("loop", role == "menu.idle")
                                put("role", role)
                                if (role != "menu.idle") put("nextGroup", "Idle")
                            })
                        }
                    }
                }
                arr.put(JSONObject().apply {
                    put("id", "${dir.name}/$stem")
                    put("folder", dir.name)
                    put("entry", "$DIR_ASSETS/$DIR_LIVE2D/${dir.name}/${mf.name}")
                    put("motions", motionsArr)
                    put("triggers", JSONArray())
                    put("sizeBytes", folderBytes)
                    put("incomplete", !hasMoc)
                })
            }
        }
        return arr
    }

    fun buildStatusJson(context: Context): JSONObject {
        val catalogFile = getCatalogFile(context)
        val downloaded = getDownloadedFolders(context).sorted()
        val localModels = scanLocalModels(context)
        return JSONObject().apply {
            put("hasCatalog", catalogFile.isFile && catalogFile.length() > 0L)
            put("downloadedFolders", JSONArray(downloaded))
            put("downloadedCount", downloaded.size)
            put("localModels", localModels)
            put("localModelCount", localModels.length())
            put("localRoot", resolveLocalRoot(context).absolutePath)
        }
    }

    suspend fun syncCatalogFromDrive(
        context: Context,
        onStatus: ((String) -> Unit)? = null
    ): Live2dCatalogSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定が未設定です。設定 → クラウド連携から接続してください。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record フォルダが未設定です。設定 → クラウド連携から選択してください。")

        onStatus?.invoke("Drive セッションへ接続中...")
        DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val stageFolderId = resolveRemoteStageFolderId(session.accessToken, rootFolderId)
            onStatus?.invoke("Live2D カタログを確認中...")
            val subFolders = GoogleDriveClient.listSubfoldersDirect(session.accessToken, stageFolderId)
            val catalogFolderId = subFolders.firstOrNull {
                it.second.equals(DIR_CATALOG, ignoreCase = true)
            }?.first ?: throw IOException("Drive の ui_assets/live2d_stage/catalog が見つかりません。")

            val files = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, catalogFolderId)
            val catalogMeta = files.firstOrNull { it.name.equals(FILE_CATALOG, ignoreCase = true) }
                ?: throw IOException("Drive に live2d_catalog.json が見つかりません。")

            val localCatalog = getCatalogFile(app)
            localCatalog.parentFile?.mkdirs()
            val unchanged = isLocalFileUpToDate(localCatalog, catalogMeta)

            if (!unchanged) {
                onStatus?.invoke("Live2D カタログをダウンロード中...")
                downloadFileWithRetry(
                    accessToken = session.accessToken,
                    meta = catalogMeta,
                    destFile = localCatalog
                )
            }

            val parsed = runCatching { JSONObject(localCatalog.readText(Charsets.UTF_8)) }.getOrNull()
            val counts = parsed?.optJSONObject("counts")
            val modelCount = counts?.optInt("models", 0) ?: parsed?.optJSONArray("models")?.length() ?: 0
            val folderCount = counts?.optInt("folders", 0) ?: 0
            val dlCount = getDownloadedFolders(app).size

            Live2dCatalogSyncResult(
                modelCount = modelCount,
                folderCount = folderCount,
                downloadedFolderCount = dlCount,
                updated = !unchanged,
                message = "Live2D カタログ同期完了（全${modelCount}モデル / 端末保存済 ${dlCount}フォルダ）"
            )
        }
    }

    suspend fun downloadModelFolderFromDrive(
        context: Context,
        folderName: String,
        onProgress: ((String) -> Unit)? = null
    ): Live2dFolderSyncResult = withContext(Dispatchers.IO) {
        val safeFolder = sanitizeSegment(folderName)
        if (safeFolder.isEmpty()) {
            throw IOException("無効なキャラクターフォルダ名です")
        }
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定が未設定です。設定 → クラウド連携から接続してください。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record フォルダが未設定です。")

        onProgress?.invoke("$safeFolder のファイル構成を取得中...")
        DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val targetRemoteId = resolveRemoteModelFolderId(session.accessToken, rootFolderId, safeFolder)
            val localFolder = File(getModelsRootDir(app), safeFolder)
            val downloadSemaphore = Semaphore(MAX_CONCURRENT_FILE_DOWNLOADS)
            val metaSemaphore = Semaphore(MAX_CONCURRENT_META_REQUESTS)

            val stats = syncRemoteFolderParallel(
                accessToken = session.accessToken,
                remoteFolderId = targetRemoteId,
                localDir = localFolder,
                labelPrefix = safeFolder,
                downloadSemaphore = downloadSemaphore,
                metaSemaphore = metaSemaphore,
                onProgress = onProgress
            )
            Live2dFolderSyncResult(
                folder = safeFolder,
                downloadedFiles = stats.downloaded,
                skippedFiles = stats.skipped,
                message = "$safeFolder を準備しました（新規${stats.downloaded} / 既存${stats.skipped}）"
            )
        }
    }

    suspend fun downloadAllModelsFromDrive(
        context: Context,
        onProgress: ((doneFolders: Int, totalFolders: Int, currentFolder: String, detail: String) -> Unit)? = null
    ): Live2dBulkSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定が未設定です。設定 → クラウド連携から接続してください。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record フォルダが未設定です。")

        // まずカタログを最新化
        syncCatalogFromDrive(app) { msg ->
            onProgress?.invoke(0, 0, "", msg)
        }

        DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val live2dFolderId = resolveRemoteAssetsLive2dFolderId(session.accessToken, rootFolderId)
            val modelFolders = GoogleDriveClient.listSubfoldersDirect(session.accessToken, live2dFolderId)
                .sortedBy { it.second.lowercase(Locale.US) }

            // フォルダ一覧をキャッシュにも反映
            ensureCacheRoot(rootFolderId)
            modelFolders.forEach { (id, name) ->
                val clean = sanitizeSegment(name).lowercase(Locale.US)
                if (clean.isNotEmpty()) cachedModelFolderIds[clean] = id
            }

            val total = modelFolders.size
            val completedFolders = AtomicInteger(0)
            val totalDownloaded = AtomicInteger(0)
            val totalSkipped = AtomicInteger(0)
            val lastEmitMs = AtomicLong(0L)

            // フォルダ単位で最大3並列、ファイル全体で最大6並列に制限してパイプラインを常時稼働させる
            val folderSemaphore = Semaphore(MAX_CONCURRENT_BULK_FOLDERS)
            val downloadSemaphore = Semaphore(MAX_CONCURRENT_FILE_DOWNLOADS)
            val metaSemaphore = Semaphore(MAX_CONCURRENT_META_REQUESTS)

            coroutineScope {
                val jobs = modelFolders.map { (remoteId, rawName) ->
                    async(Dispatchers.IO) {
                        val safeFolder = sanitizeSegment(rawName)
                        if (safeFolder.isEmpty()) return@async
                        folderSemaphore.withPermit {
                            coroutineContext.ensureActive()
                            val localFolder = File(getModelsRootDir(app), safeFolder)
                            val stats = syncRemoteFolderParallel(
                                accessToken = session.accessToken,
                                remoteFolderId = remoteId,
                                localDir = localFolder,
                                labelPrefix = safeFolder,
                                downloadSemaphore = downloadSemaphore,
                                metaSemaphore = metaSemaphore
                            ) { detail ->
                                val now = System.currentTimeMillis()
                                val prev = lastEmitMs.get()
                                if (now - prev >= PROGRESS_THROTTLE_MS && lastEmitMs.compareAndSet(prev, now)) {
                                    onProgress?.invoke(completedFolders.get(), total, safeFolder, detail)
                                }
                            }
                            totalDownloaded.addAndGet(stats.downloaded)
                            totalSkipped.addAndGet(stats.skipped)
                            val done = completedFolders.incrementAndGet()
                            onProgress?.invoke(
                                done,
                                total,
                                safeFolder,
                                "完了 ($done/$total): $safeFolder（新規${stats.downloaded} / 既存${stats.skipped}）"
                            )
                        }
                    }
                }
                jobs.awaitAll()
            }

            val synced = completedFolders.get()
            val dlCount = totalDownloaded.get()
            val skipCount = totalSkipped.get()
            onProgress?.invoke(total, total, "", "全${synced}フォルダの同期が完了しました")
            Live2dBulkSyncResult(
                totalFolders = total,
                syncedFolders = synced,
                downloadedFiles = dlCount,
                skippedFiles = skipCount,
                message = "全${synced}キャラフォルダを同期完了（新規${dlCount}件 / スキップ${skipCount}件）"
            )
        }
    }

    private suspend fun resolveRemoteStageFolderId(
        accessToken: String,
        rootFolderId: String
    ): String {
        ensureCacheRoot(rootFolderId)
        cachedStageFolderId?.let { return it }

        val topSubfolders = GoogleDriveClient.listSubfoldersDirect(accessToken, rootFolderId)
        val uiAssetsFolder = topSubfolders.firstOrNull {
            it.second.equals(DIR_UI_ASSETS, ignoreCase = true) ||
                it.second.equals("ui assets", ignoreCase = true)
        }
        if (uiAssetsFolder != null) {
            val uiChildren = GoogleDriveClient.listSubfoldersDirect(accessToken, uiAssetsFolder.first)
            val stage = uiChildren.firstOrNull {
                it.second.equals(DIR_LIVE2D_STAGE, ignoreCase = true) ||
                    it.second.equals("live2d_assets", ignoreCase = true) ||
                    it.second.equals("live2d assets", ignoreCase = true)
            }
            if (stage != null) {
                cachedStageFolderId = stage.first
                return stage.first
            }
        }
        // フォールバック: 旧パス `My digital record/live2d assets`
        val legacy = topSubfolders.firstOrNull {
            it.second.equals("live2d assets", ignoreCase = true) ||
                it.second.equals(DIR_LIVE2D_STAGE, ignoreCase = true)
        }
        if (legacy != null) {
            cachedStageFolderId = legacy.first
            return legacy.first
        }

        throw IOException("Drive に ui_assets/live2d_stage フォルダが見つかりません。PC側 Drive の同期完了を確認してください。")
    }

    private suspend fun resolveRemoteAssetsLive2dFolderId(
        accessToken: String,
        rootFolderId: String
    ): String {
        ensureCacheRoot(rootFolderId)
        cachedLive2dFolderId?.let { return it }

        val stageFolderId = resolveRemoteStageFolderId(accessToken, rootFolderId)
        val stageChildren = GoogleDriveClient.listSubfoldersDirect(accessToken, stageFolderId)
        val assetsFolder = stageChildren.firstOrNull { it.second.equals(DIR_ASSETS, ignoreCase = true) }
            ?: throw IOException("Drive に ui_assets/live2d_stage/assets が見つかりません。")
        val assetsChildren = GoogleDriveClient.listSubfoldersDirect(accessToken, assetsFolder.first)
        val live2dFolder = assetsChildren.firstOrNull { it.second.equals(DIR_LIVE2D, ignoreCase = true) }
            ?: throw IOException("Drive に ui_assets/live2d_stage/assets/live2d が見つかりません。")
        cachedLive2dFolderId = live2dFolder.first
        return live2dFolder.first
    }

    private suspend fun resolveRemoteModelFolderId(
        accessToken: String,
        rootFolderId: String,
        safeFolder: String
    ): String {
        ensureCacheRoot(rootFolderId)
        val key = safeFolder.lowercase(Locale.US)
        cachedModelFolderIds[key]?.let { return it }

        val live2dFolderId = resolveRemoteAssetsLive2dFolderId(accessToken, rootFolderId)
        val modelFolders = GoogleDriveClient.listSubfoldersDirect(accessToken, live2dFolderId)
        modelFolders.forEach { (id, name) ->
            val clean = sanitizeSegment(name).lowercase(Locale.US)
            if (clean.isNotEmpty()) cachedModelFolderIds[clean] = id
        }
        return cachedModelFolderIds[key]
            ?: throw IOException("Drive にキャラクターフォルダ「$safeFolder」が見つかりません。")
    }

    private data class SyncStats(val downloaded: Int, val skipped: Int)

    private data class RemoteFileTask(
        val meta: DriveFileMeta,
        val destFile: File,
        val displayName: String
    )

    /**
     * サブフォルダ構造を並列に走査して全ファイル一覧を集め、
     * 既存ファイルの高速スキップ判定のうえ、上限付き並列ダウンロードを実行する。
     */
    private suspend fun syncRemoteFolderParallel(
        accessToken: String,
        remoteFolderId: String,
        localDir: File,
        labelPrefix: String,
        downloadSemaphore: Semaphore,
        metaSemaphore: Semaphore,
        onProgress: ((String) -> Unit)? = null
    ): SyncStats = coroutineScope {
        val tasks = collectRemoteFileTasksRecursive(
            accessToken = accessToken,
            remoteFolderId = remoteFolderId,
            localDir = localDir,
            depth = 0,
            metaSemaphore = metaSemaphore
        )
        if (tasks.isEmpty()) return@coroutineScope SyncStats(0, 0)

        val totalFiles = tasks.size
        val downloaded = AtomicInteger(0)
        val skipped = AtomicInteger(0)
        val finished = AtomicInteger(0)
        val lastEmitMs = AtomicLong(0L)

        fun emitProgress(fileName: String, force: Boolean = false) {
            val cb = onProgress ?: return
            val now = System.currentTimeMillis()
            val prev = lastEmitMs.get()
            if (force || (now - prev >= PROGRESS_THROTTLE_MS && lastEmitMs.compareAndSet(prev, now))) {
                val done = finished.get()
                cb("$labelPrefix: $done/$totalFiles ($fileName)")
            }
        }

        val jobs = tasks.map { task ->
            async(Dispatchers.IO) {
                coroutineContext.ensureActive()
                if (isLocalFileUpToDate(task.destFile, task.meta)) {
                    skipped.incrementAndGet()
                    finished.incrementAndGet()
                    emitProgress(task.displayName)
                    return@async
                }
                downloadSemaphore.withPermit {
                    coroutineContext.ensureActive()
                    emitProgress(task.displayName)
                    downloadFileWithRetry(
                        accessToken = accessToken,
                        meta = task.meta,
                        destFile = task.destFile
                    )
                    downloaded.incrementAndGet()
                    finished.incrementAndGet()
                    emitProgress(task.displayName)
                }
            }
        }
        jobs.awaitAll()
        emitProgress("完了", force = true)
        SyncStats(downloaded = downloaded.get(), skipped = skipped.get())
    }

    private suspend fun collectRemoteFileTasksRecursive(
        accessToken: String,
        remoteFolderId: String,
        localDir: File,
        depth: Int,
        metaSemaphore: Semaphore
    ): List<RemoteFileTask> = coroutineScope {
        if (depth > 4) return@coroutineScope emptyList()
        if (!localDir.exists()) localDir.mkdirs()

        // フォルダ一覧とファイル一覧を同時に取得して往復レイテンシを半減
        val childFoldersDeferred = async(Dispatchers.IO) {
            metaSemaphore.withPermit {
                GoogleDriveClient.listSubfoldersDirect(accessToken, remoteFolderId)
            }
        }
        val filesDeferred = async(Dispatchers.IO) {
            metaSemaphore.withPermit {
                GoogleDriveClient.listFolderFileMetaDirect(accessToken, remoteFolderId)
            }
        }

        val childFolders = childFoldersDeferred.await()
        val childFolderIds = childFolders.map { it.first }.toSet()
        val files = filesDeferred.await().filter { it.id !in childFolderIds }

        val localTasks = ArrayList<RemoteFileTask>(files.size)
        files.forEach { meta ->
            val safeName = sanitizeSegment(meta.name)
            if (safeName.isNotEmpty()) {
                localTasks.add(
                    RemoteFileTask(
                        meta = meta,
                        destFile = File(localDir, safeName),
                        displayName = safeName
                    )
                )
            }
        }

        if (childFolders.isEmpty()) return@coroutineScope localTasks

        val nestedLists = childFolders.mapNotNull { (childId, childName) ->
            val safeChild = sanitizeSegment(childName)
            if (safeChild.isEmpty() || safeChild.startsWith(".")) return@mapNotNull null
            async(Dispatchers.IO) {
                coroutineContext.ensureActive()
                collectRemoteFileTasksRecursive(
                    accessToken = accessToken,
                    remoteFolderId = childId,
                    localDir = File(localDir, safeChild),
                    depth = depth + 1,
                    metaSemaphore = metaSemaphore
                )
            }
        }.awaitAll()

        nestedLists.forEach { localTasks.addAll(it) }
        localTasks
    }

    private fun isLocalFileUpToDate(destFile: File, meta: DriveFileMeta): Boolean {
        if (!destFile.isFile) return false
        // サイズ不一致なら MD5 計算を飛ばして即座にダウンロード対象とする
        if (meta.sizeBytes > 0L && destFile.length() != meta.sizeBytes) return false
        if (meta.md5Checksum.isNotBlank()) {
            return md5OfFile(destFile) == meta.md5Checksum
        }
        return meta.sizeBytes > 0L && destFile.length() == meta.sizeBytes
    }

    private suspend fun downloadFileWithRetry(
        accessToken: String,
        meta: DriveFileMeta,
        destFile: File
    ) {
        var attempt = 0
        var lastError: Throwable? = null
        while (attempt < MAX_DOWNLOAD_RETRIES) {
            coroutineContext.ensureActive()
            try {
                GoogleDriveClient.downloadFileDirect(
                    accessToken = accessToken,
                    fileId = meta.id,
                    destFile = destFile,
                    expectedMd5 = meta.md5Checksum.takeIf { it.isNotBlank() },
                    expectedSizeBytes = meta.sizeBytes.takeIf { it > 0L }
                )
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                lastError = e
                attempt++
                if (attempt >= MAX_DOWNLOAD_RETRIES || !isRetryableDownloadError(e)) {
                    throw e
                }
                // 429 / 一時的な通信エラー時に段階的に待機して安全にリトライ
                val backoffMs = (450L * (1 shl (attempt - 1))) + (attempt * 120L)
                delay(backoffMs)
            }
        }
        throw lastError ?: IOException("ダウンロードに失敗しました: ${meta.name}")
    }

    private fun isRetryableDownloadError(e: Throwable): Boolean {
        val msg = e.message.orEmpty()
        if (msg.contains("401") || msg.contains("403") || msg.contains("404")) {
            // 403 でも userRateLimitExceeded / rateLimitExceeded の場合はリトライ可
            return msg.contains("rateLimit", ignoreCase = true) || msg.contains("429")
        }
        return true
    }

    private fun md5OfFile(file: File): String {
        return runCatching {
            val digest = MessageDigest.getInstance("MD5")
            file.inputStream().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
        }.getOrDefault("")
    }

    private fun sanitizeSegment(name: String): String {
        return name.trim()
            .replace("/", "_")
            .replace("\\", "_")
            .replace("..", "")
    }
}
