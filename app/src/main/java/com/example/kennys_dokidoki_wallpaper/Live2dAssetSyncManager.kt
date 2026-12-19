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
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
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

data class Live2dThumbnailSaveResult(
    val modelId: String,
    val folder: String,
    val saved: Boolean,
    val uploaded: Boolean,
    val keptExistingRemote: Boolean,
    val relativePath: String,
    val mtimeMs: Long,
    val message: String
)

data class Live2dOutTimingSyncResult(
    val modelId: String,
    val outEndSec: Double?,
    val updatedAt: Long,
    val uploaded: Boolean,
    val timings: JSONObject,
    val message: String
)

internal object Live2dAssetSyncManager {

    private const val DIR_UI_ASSETS = "ui_assets"
    private const val DIR_LIVE2D_STAGE = "live2d_stage"
    private const val DIR_CATALOG = "catalog"
    private const val DIR_THUMBS = "thumbs"
    private const val FILE_CATALOG = "live2d_catalog.json"
    private const val FILE_OUT_TIMINGS = "live2d_out_timings.json"
    private const val DIR_ASSETS = "assets"
    private const val DIR_LIVE2D = "live2d"
    private const val MIN_THUMB_BYTES = 512
    private const val MAX_THUMB_BYTES = 2 * 1024 * 1024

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

    fun getCatalogThumbsDir(context: Context): File =
        File(File(resolveLocalRoot(context), DIR_CATALOG), DIR_THUMBS)

    fun getOutTimingsFile(context: Context): File =
        File(File(resolveLocalRoot(context), DIR_CATALOG), FILE_OUT_TIMINGS)

    private fun sanitizeOutEndSec(raw: Any?): Double? {
        if (raw == null || raw === JSONObject.NULL) return null
        val d = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (!d.isFinite() || d <= 0.0) return null
        val clamped = d.coerceIn(0.15, 10.0)
        return kotlin.math.round(clamped * 100.0) / 100.0
    }

    private fun parseOutTimingsMapFromFile(file: File): JSONObject {
        if (!file.isFile || file.length() <= 0L) return JSONObject()
        val parsed = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return JSONObject()
        val rawMap = parsed.optJSONObject("timings") ?: parsed
        val out = JSONObject()
        val keys = rawMap.keys()
        while (keys.hasNext()) {
            val id = keys.next().trim()
            if (id.isEmpty()) continue
            val entry = rawMap.optJSONObject(id) ?: continue
            val updatedAt = entry.optLong("updatedAt", 0L).coerceAtLeast(0L)
            val sec = sanitizeOutEndSec(entry.opt("outEndSec"))
            if (updatedAt <= 0L && sec == null) continue
            out.put(id, JSONObject().apply {
                put("outEndSec", sec ?: JSONObject.NULL)
                put("updatedAt", updatedAt)
            })
        }
        return out
    }

    fun loadLocalOutTimings(context: Context): JSONObject =
        parseOutTimingsMapFromFile(getOutTimingsFile(context))

    private fun mergeOutTimingsMaps(localMap: JSONObject, remoteMap: JSONObject): JSONObject {
        val merged = JSONObject()
        val allKeys = LinkedHashSet<String>()
        localMap.keys().forEachRemaining { k -> if (k.isNotBlank()) allKeys.add(k) }
        remoteMap.keys().forEachRemaining { k -> if (k.isNotBlank()) allKeys.add(k) }
        for (key in allKeys.sorted()) {
            val lObj = localMap.optJSONObject(key)
            val rObj = remoteMap.optJSONObject(key)
            val winner = when {
                lObj == null -> rObj
                rObj == null -> lObj
                else -> {
                    val lTs = lObj.optLong("updatedAt", 0L)
                    val rTs = rObj.optLong("updatedAt", 0L)
                    when {
                        lTs > rTs -> lObj
                        rTs > lTs -> rObj
                        sanitizeOutEndSec(lObj.opt("outEndSec")) != null -> lObj
                        else -> rObj
                    }
                }
            }
            if (winner != null) {
                val sec = sanitizeOutEndSec(winner.opt("outEndSec"))
                val ts = winner.optLong("updatedAt", 0L).coerceAtLeast(0L)
                merged.put(key, JSONObject().apply {
                    put("outEndSec", sec ?: JSONObject.NULL)
                    put("updatedAt", ts)
                })
            }
        }
        return merged
    }

    private fun outTimingsMapsEqual(a: JSONObject, b: JSONObject): Boolean {
        if (a.length() != b.length()) return false
        val keys = a.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val ao = a.optJSONObject(k) ?: return false
            val bo = b.optJSONObject(k) ?: return false
            if (ao.optLong("updatedAt", -1L) != bo.optLong("updatedAt", -1L)) return false
            val asVal = sanitizeOutEndSec(ao.opt("outEndSec"))
            val bsVal = sanitizeOutEndSec(bo.opt("outEndSec"))
            if (asVal != bsVal) return false
        }
        return true
    }

    private fun buildOutTimingsDocumentBytes(timingsMap: JSONObject): ByteArray {
        val doc = JSONObject().apply {
            put("schemaVersion", 1)
            put("timings", timingsMap)
        }
        return doc.toString(2).toByteArray(Charsets.UTF_8)
    }

    private fun safeThumbToken(raw: String): String {
        return raw.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .take(96)
    }

    private fun extractModelStem(folder: String, modelId: String): String {
        val cleanId = modelId.trim()
        val afterSlash = if (cleanId.contains('/')) cleanId.substringAfterLast('/') else cleanId
        val stem = safeThumbToken(afterSlash)
        return if (stem.isNotEmpty() && stem != "_incomplete") stem else safeThumbToken(folder).ifEmpty { "model" }
    }

    private fun catalogThumbFileName(folder: String, modelId: String): String {
        val f = safeThumbToken(folder).ifEmpty { "model" }
        val s = extractModelStem(folder, modelId)
        return "${f}__${s}.webp"
    }

    private fun folderThumbFileName(folder: String, modelId: String): String {
        val s = extractModelStem(folder, modelId)
        return "thumb_${s}.webp"
    }

    private fun isValidImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_THUMB_BYTES || bytes.size > MAX_THUMB_BYTES) return false
        // WebP: RIFF....WEBP
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return true
        // PNG: 89 50 4E 47
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return true
        // JPEG: FF D8 FF
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) return true
        return false
    }

    private fun writeBytesAtomically(destFile: File, bytes: ByteArray) {
        destFile.parentFile?.mkdirs()
        val part = File(destFile.parentFile, "${destFile.name}.part")
        FileOutputStream(part).use { out ->
            out.write(bytes)
            out.flush()
        }
        if (destFile.exists()) destFile.delete()
        if (!part.renameTo(destFile)) {
            part.copyTo(destFile, overwrite = true)
            part.delete()
        }
    }

    fun scanLocalThumbnails(context: Context): JSONObject {
        val map = JSONObject()
        fun putIfNewer(key: String, relPath: String, mtime: Long) {
            if (key.isBlank()) return
            val prev = map.optJSONObject(key)
            val prevMtime = prev?.optLong("mtime", 0L) ?: 0L
            if (prev == null || mtime >= prevMtime) {
                map.put(key, JSONObject().apply {
                    put("path", relPath)
                    put("mtime", mtime)
                })
            }
        }

        // 1. catalog/thumbs/<folder>__<stem>.webp
        val thumbsDir = getCatalogThumbsDir(context)
        if (thumbsDir.isDirectory) {
            thumbsDir.listFiles { f ->
                f.isFile && f.length() >= MIN_THUMB_BYTES &&
                    (f.name.endsWith(".webp", true) || f.name.endsWith(".png", true) || f.name.endsWith(".jpg", true))
            }.orEmpty().forEach { f ->
                val base = f.name.substringBeforeLast('.')
                val rel = "$DIR_CATALOG/$DIR_THUMBS/${f.name}"
                val mtime = f.lastModified()
                if (base.contains("__")) {
                    val folder = base.substringBefore("__")
                    val stem = base.substringAfter("__")
                    putIfNewer("$folder/$stem".lowercase(Locale.ROOT), rel, mtime)
                    putIfNewer(folder.lowercase(Locale.ROOT), rel, mtime)
                } else {
                    putIfNewer(base.lowercase(Locale.ROOT), rel, mtime)
                }
            }
        }

        // 2. assets/live2d/<folder>/thumb_<stem>.webp
        val modelsRoot = getModelsRootDir(context)
        if (modelsRoot.isDirectory) {
            modelsRoot.listFiles { d -> d.isDirectory }.orEmpty().forEach { dir ->
                val folderLower = dir.name.lowercase(Locale.ROOT)
                dir.listFiles { f ->
                    f.isFile && f.length() >= MIN_THUMB_BYTES &&
                        f.name.startsWith("thumb_", true) &&
                        (f.name.endsWith(".webp", true) || f.name.endsWith(".png", true) || f.name.endsWith(".jpg", true))
                }.orEmpty().forEach { f ->
                    val stem = f.name.substring(6).substringBeforeLast('.')
                    val rel = "$DIR_ASSETS/$DIR_LIVE2D/${dir.name}/${f.name}"
                    val mtime = f.lastModified()
                    putIfNewer("${folderLower}/${stem.lowercase(Locale.ROOT)}", rel, mtime)
                    putIfNewer(folderLower, rel, mtime)
                }
            }
        }
        return map
    }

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
            put("thumbnails", scanLocalThumbnails(context))
            put("outTimings", loadLocalOutTimings(context))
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

            // catalog/live2d_out_timings.json をキャラ単位の更新時刻マージで安全に同期する
            runCatching {
                val outMeta = files.firstOrNull { it.name.equals(FILE_OUT_TIMINGS, ignoreCase = true) }
                val localMap = loadLocalOutTimings(app)
                val remoteMap = if (outMeta != null) {
                    val tmpFile = File(getOutTimingsFile(app).parentFile, "${FILE_OUT_TIMINGS}.remote.tmp")
                    tmpFile.parentFile?.mkdirs()
                    downloadFileWithRetry(
                        accessToken = session.accessToken,
                        meta = outMeta,
                        destFile = tmpFile
                    )
                    val parsedRemote = parseOutTimingsMapFromFile(tmpFile)
                    runCatching { tmpFile.delete() }
                    parsedRemote
                } else {
                    JSONObject()
                }
                val mergedMap = mergeOutTimingsMaps(localMap, remoteMap)
                if (mergedMap.length() > 0) {
                    val mergedBytes = buildOutTimingsDocumentBytes(mergedMap)
                    writeBytesAtomically(getOutTimingsFile(app), mergedBytes)
                    if (!outTimingsMapsEqual(mergedMap, remoteMap)) {
                        if (outMeta != null) {
                            GoogleDriveClient.overwriteFileDirect(
                                accessToken = session.accessToken,
                                fileId = outMeta.id,
                                fileName = FILE_OUT_TIMINGS,
                                mimeType = "application/json",
                                bytes = mergedBytes
                            )
                        } else {
                            GoogleDriveClient.uploadFileDirect(
                                accessToken = session.accessToken,
                                folderId = catalogFolderId,
                                fileName = FILE_OUT_TIMINGS,
                                mimeType = "application/json",
                                bytes = mergedBytes
                            )
                        }
                    }
                }
            }

            // catalog/thumbs サブフォルダが存在すればサムネイルも軽量差分同期する（未作成時はスキップ）
            runCatching {
                val catalogSubFolders = GoogleDriveClient.listSubfoldersDirect(session.accessToken, catalogFolderId)
                val thumbsFolderId = catalogSubFolders.firstOrNull {
                    it.second.equals(DIR_THUMBS, ignoreCase = true)
                }?.first
                if (thumbsFolderId != null) {
                    onStatus?.invoke("キャラクターサムネイルを同期中...")
                    syncRemoteFolderParallel(
                        accessToken = session.accessToken,
                        remoteFolderId = thumbsFolderId,
                        localDir = getCatalogThumbsDir(app),
                        labelPrefix = "thumbs",
                        downloadSemaphore = Semaphore(MAX_CONCURRENT_FILE_DOWNLOADS),
                        metaSemaphore = Semaphore(MAX_CONCURRENT_META_REQUESTS),
                        onProgress = null
                    )
                }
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
            val summaryMsg = when {
                stats.skipped > 0 && stats.downloaded > 0 ->
                    "$safeFolder を更新しました（更新/新規 ${stats.downloaded}件 / 変更なし ${stats.skipped}件）"
                stats.skipped > 0 && stats.downloaded == 0 ->
                    "$safeFolder はすでに最新です（全${stats.skipped}ファイル変更なし）"
                else ->
                    "$safeFolder を準備しました（新規${stats.downloaded} / 既存${stats.skipped}）"
            }
            Live2dFolderSyncResult(
                folder = safeFolder,
                downloadedFiles = stats.downloaded,
                skippedFiles = stats.skipped,
                message = summaryMsg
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

    /**
     * WebView で撮影した Live2D サムネイル画像を検証してローカル保存し、
     * Google Drive の `catalog/thumbs/` およびキャラフォルダ (`assets/live2d/<folder>/`) へ同期する。
     *
     * - 空データ・破損データ・null は即拒否し、既存ファイルを絶対に上書きしない。
     * - `isManual == false`（自動撮影）の場合、ローカルまたは Drive に既に有効なサムネイルがあれば
     *   上書きせず、Drive 側の既存サムネイルをローカルへ取り込んで保護する。
     */
    suspend fun saveAndSyncThumbnail(
        context: Context,
        modelId: String,
        folderName: String,
        dataUrl: String,
        isManual: Boolean
    ): Live2dThumbnailSaveResult = withContext(Dispatchers.IO) {
        val safeFolder = sanitizeSegment(folderName)
        if (safeFolder.isEmpty() || modelId.isBlank()) {
            return@withContext Live2dThumbnailSaveResult(
                modelId = modelId,
                folder = safeFolder,
                saved = false,
                uploaded = false,
                keptExistingRemote = false,
                relativePath = "",
                mtimeMs = 0L,
                message = "サムネイル保存対象が不正です"
            )
        }

        val cleanBase64 = dataUrl.substringAfter("base64,", "").trim()
        if (cleanBase64.isEmpty()) {
            return@withContext Live2dThumbnailSaveResult(
                modelId = modelId,
                folder = safeFolder,
                saved = false,
                uploaded = false,
                keptExistingRemote = false,
                relativePath = "",
                mtimeMs = 0L,
                message = "画像データが空のため保存を中止しました"
            )
        }
        val bytes = runCatching { Base64.decode(cleanBase64, Base64.DEFAULT) }.getOrNull()
        if (bytes == null || !isValidImageBytes(bytes)) {
            return@withContext Live2dThumbnailSaveResult(
                modelId = modelId,
                folder = safeFolder,
                saved = false,
                uploaded = false,
                keptExistingRemote = false,
                relativePath = "",
                mtimeMs = 0L,
                message = "有効な画像形式ではないため既存データを保護しました"
            )
        }

        val app = context.applicationContext
        val catalogName = catalogThumbFileName(safeFolder, modelId)
        val folderNameThumb = folderThumbFileName(safeFolder, modelId)
        val localCatalogThumb = File(getCatalogThumbsDir(app), catalogName)
        val localModelDir = File(getModelsRootDir(app), safeFolder)
        val localFolderThumb = File(localModelDir, folderNameThumb)
        val relCatalogPath = "$DIR_CATALOG/$DIR_THUMBS/$catalogName"

        // 自動撮影時、すでにローカルに有効なサムネイルがあるなら上書きしない
        if (!isManual) {
            if (localCatalogThumb.isFile && localCatalogThumb.length() >= MIN_THUMB_BYTES) {
                return@withContext Live2dThumbnailSaveResult(
                    modelId = modelId,
                    folder = safeFolder,
                    saved = true,
                    uploaded = false,
                    keptExistingRemote = true,
                    relativePath = relCatalogPath,
                    mtimeMs = localCatalogThumb.lastModified(),
                    message = "既存サムネイルを保持しました"
                )
            }
            if (localFolderThumb.isFile && localFolderThumb.length() >= MIN_THUMB_BYTES) {
                runCatching { localFolderThumb.copyTo(localCatalogThumb, overwrite = true) }
                return@withContext Live2dThumbnailSaveResult(
                    modelId = modelId,
                    folder = safeFolder,
                    saved = true,
                    uploaded = false,
                    keptExistingRemote = true,
                    relativePath = relCatalogPath,
                    mtimeMs = localFolderThumb.lastModified(),
                    message = "既存サムネイルを保持しました"
                )
            }
        }

        // Google Drive 連携が有効な場合は Drive 上の既存確認と同期を行う
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
        val canSyncDrive = webAppUrl.isNotBlank() && token.isNotBlank() && !rootFolderId.isNullOrBlank()

        if (canSyncDrive) {
            val remoteOutcome = runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val stageFolderId = resolveRemoteStageFolderId(session.accessToken, rootFolderId!!)
                    val catalogFolderId = GoogleDriveClient.ensureSubfolderDirect(
                        accessToken = session.accessToken,
                        parentFolderId = stageFolderId,
                        defaultName = DIR_CATALOG
                    )
                    val thumbsFolderId = GoogleDriveClient.ensureSubfolderDirect(
                        accessToken = session.accessToken,
                        parentFolderId = catalogFolderId,
                        defaultName = DIR_THUMBS
                    )
                    val remoteThumbs = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, thumbsFolderId)
                    val existingCatalogMeta = remoteThumbs.firstOrNull {
                        it.name.equals(catalogName, ignoreCase = true) && it.sizeBytes >= MIN_THUMB_BYTES
                    }

                    val remoteModelFolderId = runCatching {
                        resolveRemoteModelFolderId(session.accessToken, rootFolderId, safeFolder)
                    }.getOrNull()
                    val existingFolderMeta = if (remoteModelFolderId != null) {
                        runCatching {
                            GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, remoteModelFolderId)
                                .firstOrNull {
                                    it.name.equals(folderNameThumb, ignoreCase = true) && it.sizeBytes >= MIN_THUMB_BYTES
                                }
                        }.getOrNull()
                    } else null

                    // 自動撮影時、Drive に既に有効なサムネイルがあるなら絶対に上書きせず、Drive から取り込む
                    if (!isManual && (existingCatalogMeta != null || existingFolderMeta != null)) {
                        val metaToPull = existingCatalogMeta ?: existingFolderMeta!!
                        downloadFileWithRetry(
                            accessToken = session.accessToken,
                            meta = metaToPull,
                            destFile = localCatalogThumb
                        )
                        if (localModelDir.isDirectory) {
                            runCatching { localCatalogThumb.copyTo(localFolderThumb, overwrite = true) }
                        }
                        return@withValidSession Pair(true, true) // (keptExistingRemote, synced)
                    }

                    // ローカルへ保存してから Drive へアップロード
                    writeBytesAtomically(localCatalogThumb, bytes)
                    if (localModelDir.isDirectory) {
                        runCatching { writeBytesAtomically(localFolderThumb, bytes) }
                    }

                    val mime = if (bytes[0] == 0x89.toByte()) "image/png" else "image/webp"
                    if (existingCatalogMeta != null) {
                        GoogleDriveClient.overwriteFileDirect(
                            accessToken = session.accessToken,
                            fileId = existingCatalogMeta.id,
                            fileName = catalogName,
                            mimeType = mime,
                            bytes = bytes
                        )
                    } else {
                        GoogleDriveClient.uploadFileDirect(
                            accessToken = session.accessToken,
                            folderId = thumbsFolderId,
                            fileName = catalogName,
                            mimeType = mime,
                            bytes = bytes
                        )
                    }

                    // キャラクターフォルダ内にも一体保存して他端末DL時に自動反映させる
                    if (remoteModelFolderId != null) {
                        runCatching {
                            if (existingFolderMeta != null) {
                                GoogleDriveClient.overwriteFileDirect(
                                    accessToken = session.accessToken,
                                    fileId = existingFolderMeta.id,
                                    fileName = folderNameThumb,
                                    mimeType = mime,
                                    bytes = bytes
                                )
                            } else {
                                GoogleDriveClient.uploadFileDirect(
                                    accessToken = session.accessToken,
                                    folderId = remoteModelFolderId,
                                    fileName = folderNameThumb,
                                    mimeType = mime,
                                    bytes = bytes
                                )
                            }
                        }
                    }
                    Pair(false, true) // (keptExistingRemote=false, uploaded=true)
                }
            }.getOrNull()

            if (remoteOutcome != null) {
                val (keptExisting, uploaded) = remoteOutcome
                return@withContext Live2dThumbnailSaveResult(
                    modelId = modelId,
                    folder = safeFolder,
                    saved = true,
                    uploaded = uploaded && !keptExisting,
                    keptExistingRemote = keptExisting,
                    relativePath = relCatalogPath,
                    mtimeMs = localCatalogThumb.lastModified(),
                    message = if (keptExisting) "Drive の既存サムネイルを同期しました" else "サムネイルを保存して Drive へ同期しました"
                )
            }
        }

        // オフライン／Drive 未接続時はローカルに確実に保存
        writeBytesAtomically(localCatalogThumb, bytes)
        if (localModelDir.isDirectory) {
            runCatching { writeBytesAtomically(localFolderThumb, bytes) }
        }
        Live2dThumbnailSaveResult(
            modelId = modelId,
            folder = safeFolder,
            saved = true,
            uploaded = false,
            keptExistingRemote = false,
            relativePath = relCatalogPath,
            mtimeMs = localCatalogThumb.lastModified(),
            message = "サムネイルを端末に保存しました（Drive未接続）"
        )
    }

    /**
     * キャラ個別の Out アニメーション終了タイミングをローカル保存し、
     * Drive 上の live2d_out_timings.json とキャラ単位の updatedAt マージで安全に同期する。
     * 未同期端末が持つ空データ（キーなし）で他キャラの設定を消すことは絶対に起きない。
     */
    suspend fun saveAndSyncOutTiming(
        context: Context,
        modelId: String,
        outEndSec: Double?,
        updatedAtMs: Long = System.currentTimeMillis()
    ): Live2dOutTimingSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cleanId = modelId.trim()
        if (cleanId.isEmpty()) {
            throw IOException("モデルIDが空です")
        }
        val safeSec = sanitizeOutEndSec(outEndSec)
        val ts = updatedAtMs.coerceAtLeast(System.currentTimeMillis())

        // 1. ローカルへ即反映（オフラインでも設定が消えない）
        val localEdit = JSONObject().apply {
            put(cleanId, JSONObject().apply {
                put("outEndSec", safeSec ?: JSONObject.NULL)
                put("updatedAt", ts)
            })
        }
        val localBefore = loadLocalOutTimings(app)
        var currentMerged = mergeOutTimingsMaps(localEdit, localBefore)
        writeBytesAtomically(getOutTimingsFile(app), buildOutTimingsDocumentBytes(currentMerged))

        // 2. Drive が接続済みなら「最新取得 → キャラ単位マージ → 上書き保存」
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
        var uploaded = false
        if (webAppUrl.isNotBlank() && token.isNotBlank() && !rootFolderId.isNullOrBlank()) {
            val syncedMap = runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val stageFolderId = resolveRemoteStageFolderId(session.accessToken, rootFolderId)
                    val subFolders = GoogleDriveClient.listSubfoldersDirect(session.accessToken, stageFolderId)
                    val catalogFolderId = subFolders.firstOrNull {
                        it.second.equals(DIR_CATALOG, ignoreCase = true)
                    }?.first ?: return@withValidSession null

                    val files = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, catalogFolderId)
                    val outMeta = files.firstOrNull { it.name.equals(FILE_OUT_TIMINGS, ignoreCase = true) }
                    val remoteMap = if (outMeta != null) {
                        val tmpFile = File(getOutTimingsFile(app).parentFile, "${FILE_OUT_TIMINGS}.merge.tmp")
                        tmpFile.parentFile?.mkdirs()
                        downloadFileWithRetry(
                            accessToken = session.accessToken,
                            meta = outMeta,
                            destFile = tmpFile
                        )
                        val parsedRemote = parseOutTimingsMapFromFile(tmpFile)
                        runCatching { tmpFile.delete() }
                        parsedRemote
                    } else {
                        JSONObject()
                    }

                    val merged = mergeOutTimingsMaps(currentMerged, remoteMap)
                    val bytes = buildOutTimingsDocumentBytes(merged)
                    writeBytesAtomically(getOutTimingsFile(app), bytes)
                    if (outMeta != null) {
                        GoogleDriveClient.overwriteFileDirect(
                            accessToken = session.accessToken,
                            fileId = outMeta.id,
                            fileName = FILE_OUT_TIMINGS,
                            mimeType = "application/json",
                            bytes = bytes
                        )
                    } else {
                        GoogleDriveClient.uploadFileDirect(
                            accessToken = session.accessToken,
                            folderId = catalogFolderId,
                            fileName = FILE_OUT_TIMINGS,
                            mimeType = "application/json",
                            bytes = bytes
                        )
                    }
                    merged
                }
            }.getOrNull()
            if (syncedMap != null) {
                currentMerged = syncedMap
                uploaded = true
            }
        }

        val label = if (safeSec != null) String.format(Locale.US, "%.2f秒", safeSec) else "標準（最後まで再生）"
        Live2dOutTimingSyncResult(
            modelId = cleanId,
            outEndSec = safeSec,
            updatedAt = ts,
            uploaded = uploaded,
            timings = currentMerged,
            message = if (uploaded) "Out終了タイミング(${label})を保存し Drive とマージ同期しました" else "Out終了タイミング(${label})を端末に保存しました"
        )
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
