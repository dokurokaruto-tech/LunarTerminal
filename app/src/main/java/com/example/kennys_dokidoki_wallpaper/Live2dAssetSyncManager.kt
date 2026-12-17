package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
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
 * Live2D カタログとキャラクター別アセットを端末ローカルへ同期・管理するマネージャー。
 *
 * - カタログ (`catalog/live2d_catalog.json`) を軽量同期し、全85モデルのメタデータを即利用可能にする
 * - キャラクターフォルダ (`assets/live2d/<folder>/`) は選択時のオンデマンドDLと全キャラ一括DLの両方に対応
 * - 端末保存先は永続ストレージ (`MyDigitalRecord/ui_assets/live2d_stage/`) を優先し、`.nomedia` を配置して
 *   テクスチャ画像が端末ギャラリーへ混入するのを防ぐ
 */
internal object Live2dAssetSyncManager {

    private const val DIR_UI_ASSETS = "ui_assets"
    private const val DIR_LIVE2D_STAGE = "live2d_stage"
    private const val DIR_CATALOG = "catalog"
    private const val FILE_CATALOG = "live2d_catalog.json"
    private const val DIR_ASSETS = "assets"
    private const val DIR_LIVE2D = "live2d"

    @Volatile
    private var cachedRootDir: File? = null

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

    fun buildStatusJson(context: Context): JSONObject {
        val catalogFile = getCatalogFile(context)
        val downloaded = getDownloadedFolders(context).sorted()
        return JSONObject().apply {
            put("hasCatalog", catalogFile.isFile && catalogFile.length() > 0L)
            put("downloadedFolders", JSONArray(downloaded))
            put("downloadedCount", downloaded.size)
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
            val unchanged = localCatalog.isFile &&
                catalogMeta.md5Checksum.isNotBlank() &&
                md5OfFile(localCatalog) == catalogMeta.md5Checksum

            if (!unchanged) {
                onStatus?.invoke("Live2D カタログをダウンロード中...")
                GoogleDriveClient.downloadFileDirect(
                    accessToken = session.accessToken,
                    fileId = catalogMeta.id,
                    destFile = localCatalog,
                    expectedMd5 = catalogMeta.md5Checksum.takeIf { it.isNotBlank() },
                    expectedSizeBytes = catalogMeta.sizeBytes.takeIf { it > 0L }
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

        onProgress?.invoke("$safeFolder の準備中...")
        DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val live2dFolderId = resolveRemoteAssetsLive2dFolderId(session.accessToken, rootFolderId)
            val modelFolders = GoogleDriveClient.listSubfoldersDirect(session.accessToken, live2dFolderId)
            val targetRemoteId = modelFolders.firstOrNull {
                it.second.equals(safeFolder, ignoreCase = true)
            }?.first ?: throw IOException("Drive にキャラクターフォルダ「$safeFolder」が見つかりません。")

            val localFolder = File(getModelsRootDir(app), safeFolder)
            val stats = syncRemoteFolderRecursive(
                accessToken = session.accessToken,
                remoteFolderId = targetRemoteId,
                localDir = localFolder,
                labelPrefix = safeFolder,
                depth = 0,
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

            val total = modelFolders.size
            var synced = 0
            var totalDownloaded = 0
            var totalSkipped = 0

            modelFolders.forEachIndexed { idx, (remoteId, rawName) ->
                coroutineContext.ensureActive()
                val safeFolder = sanitizeSegment(rawName)
                if (safeFolder.isEmpty()) return@forEachIndexed
                onProgress?.invoke(idx, total, safeFolder, "同期中 (${idx + 1}/$total): $safeFolder")
                val localFolder = File(getModelsRootDir(app), safeFolder)
                val stats = syncRemoteFolderRecursive(
                    accessToken = session.accessToken,
                    remoteFolderId = remoteId,
                    localDir = localFolder,
                    labelPrefix = "$safeFolder (${idx + 1}/$total)",
                    depth = 0
                ) { detail ->
                    onProgress?.invoke(idx, total, safeFolder, detail)
                }
                totalDownloaded += stats.downloaded
                totalSkipped += stats.skipped
                synced++
            }
            onProgress?.invoke(total, total, "", "全${synced}フォルダの同期が完了しました")
            Live2dBulkSyncResult(
                totalFolders = total,
                syncedFolders = synced,
                downloadedFiles = totalDownloaded,
                skippedFiles = totalSkipped,
                message = "全${synced}キャラフォルダを同期完了（新規${totalDownloaded}件 / スキップ${totalSkipped}件）"
            )
        }
    }

    private suspend fun resolveRemoteStageFolderId(
        accessToken: String,
        rootFolderId: String
    ): String {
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
            if (stage != null) return stage.first
        }
        // フォールバック: 旧パス `My digital record/live2d assets`
        val legacy = topSubfolders.firstOrNull {
            it.second.equals("live2d assets", ignoreCase = true) ||
                it.second.equals(DIR_LIVE2D_STAGE, ignoreCase = true)
        }
        if (legacy != null) return legacy.first

        throw IOException("Drive に ui_assets/live2d_stage フォルダが見つかりません。PC側 Drive の同期完了を確認してください。")
    }

    private suspend fun resolveRemoteAssetsLive2dFolderId(
        accessToken: String,
        rootFolderId: String
    ): String {
        val stageFolderId = resolveRemoteStageFolderId(accessToken, rootFolderId)
        val stageChildren = GoogleDriveClient.listSubfoldersDirect(accessToken, stageFolderId)
        val assetsFolder = stageChildren.firstOrNull { it.second.equals(DIR_ASSETS, ignoreCase = true) }
            ?: throw IOException("Drive に ui_assets/live2d_stage/assets が見つかりません。")
        val assetsChildren = GoogleDriveClient.listSubfoldersDirect(accessToken, assetsFolder.first)
        val live2dFolder = assetsChildren.firstOrNull { it.second.equals(DIR_LIVE2D, ignoreCase = true) }
            ?: throw IOException("Drive に ui_assets/live2d_stage/assets/live2d が見つかりません。")
        return live2dFolder.first
    }

    private data class SyncStats(var downloaded: Int = 0, var skipped: Int = 0)

    private suspend fun syncRemoteFolderRecursive(
        accessToken: String,
        remoteFolderId: String,
        localDir: File,
        labelPrefix: String,
        depth: Int,
        onProgress: ((String) -> Unit)? = null
    ): SyncStats {
        val stats = SyncStats()
        if (depth > 4) return stats
        if (!localDir.exists()) localDir.mkdirs()

        val childFolders = GoogleDriveClient.listSubfoldersDirect(accessToken, remoteFolderId)
        val childFolderIds = childFolders.map { it.first }.toSet()
        val files = GoogleDriveClient.listFolderFileMetaDirect(accessToken, remoteFolderId)
            .filter { it.id !in childFolderIds }

        files.forEachIndexed { idx, meta ->
            coroutineContext.ensureActive()
            val safeName = sanitizeSegment(meta.name)
            if (safeName.isEmpty()) return@forEachIndexed
            val destFile = File(localDir, safeName)
            val alreadyValid = destFile.isFile && (
                (meta.md5Checksum.isNotBlank() && md5OfFile(destFile) == meta.md5Checksum) ||
                    (meta.md5Checksum.isBlank() && meta.sizeBytes > 0L && destFile.length() == meta.sizeBytes)
                )
            if (alreadyValid) {
                stats.skipped++
                return@forEachIndexed
            }
            onProgress?.invoke("$labelPrefix: $safeName (${idx + 1}/${files.size})")
            GoogleDriveClient.downloadFileDirect(
                accessToken = accessToken,
                fileId = meta.id,
                destFile = destFile,
                expectedMd5 = meta.md5Checksum.takeIf { it.isNotBlank() },
                expectedSizeBytes = meta.sizeBytes.takeIf { it > 0L }
            )
            stats.downloaded++
        }

        childFolders.forEach { (childId, childName) ->
            coroutineContext.ensureActive()
            val safeChild = sanitizeSegment(childName)
            if (safeChild.isEmpty() || safeChild.startsWith(".")) return@forEach
            val childStats = syncRemoteFolderRecursive(
                accessToken = accessToken,
                remoteFolderId = childId,
                localDir = File(localDir, safeChild),
                labelPrefix = "$labelPrefix/$safeChild",
                depth = depth + 1,
                onProgress = onProgress
            )
            stats.downloaded += childStats.downloaded
            stats.skipped += childStats.skipped
        }
        return stats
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
