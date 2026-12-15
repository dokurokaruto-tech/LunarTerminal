package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Google Drive の生成画像フォルダ（デフォルト: マイドライブ直下の "AI Generated Images"）を
 * PC エージェントを経由せずに直接参照・一覧取得・ゴミ箱移動するクライアント。
 */
object DriveGeneratedLibraryClient {
    const val DEFAULT_DRIVE_FOLDER_NAME = "AI Generated Images"
    private const val PREF_DRIVE_FOLDER_NAME = "drive_generated_images_folder_name"
    private const val PREF_CACHED_ROOT_NAME = "drive_generated_images_cached_name"
    private const val PREF_CACHED_ROOT_ID = "drive_generated_images_cached_id"
    private val DATE_PATTERN = Regex("""^\d{4}-\d{2}-\d{2}$""")

    private val dateFolderIdCache = ConcurrentHashMap<String, String>()

    private fun settings(context: Context) =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun getDriveFolderName(context: Context): String =
        settings(context).getString(PREF_DRIVE_FOLDER_NAME, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_DRIVE_FOLDER_NAME

    fun setDriveFolderName(context: Context, rawName: String) {
        val clean = rawName.trim().ifEmpty { DEFAULT_DRIVE_FOLDER_NAME }
        settings(context).edit()
            .putString(PREF_DRIVE_FOLDER_NAME, clean)
            .remove(PREF_CACHED_ROOT_NAME)
            .remove(PREF_CACHED_ROOT_ID)
            .remove(GeneratedFolderCachePolicy.KEY)
            .apply()
        dateFolderIdCache.clear()
    }

    fun clearCache(context: Context) {
        settings(context).edit()
            .remove(PREF_CACHED_ROOT_NAME)
            .remove(PREF_CACHED_ROOT_ID)
            .apply()
        dateFolderIdCache.clear()
    }

    suspend fun <T> withDriveToken(context: Context, block: suspend (String) -> T): T {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 連携が未設定です。設定 → Google Drive 総合設定 を確認してください。")
        }
        return DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            block(session.accessToken)
        }
    }

    private suspend fun resolveRootFolderId(context: Context, accessToken: String): String {
        val folderName = getDriveFolderName(context)
        val prefs = settings(context)
        val cachedName = prefs.getString(PREF_CACHED_ROOT_NAME, null)
        val cachedId = prefs.getString(PREF_CACHED_ROOT_ID, null)
        if (cachedName == folderName && !cachedId.isNullOrBlank()) {
            return cachedId
        }

        // 1. マイドライブ直下から探す
        val rootFolders = GoogleDriveClient.listSubfoldersDirect(accessToken, "root")
        var matched = rootFolders.firstOrNull { it.second.equals(folderName, ignoreCase = true) }?.first

        // 2. 見つからなければ My digital record 配下も確認
        if (matched.isNullOrBlank()) {
            val digitalRoot = DriveRootResolver.getRootFolder(context)?.first
            if (!digitalRoot.isNullOrBlank()) {
                val subFolders = GoogleDriveClient.listSubfoldersDirect(accessToken, digitalRoot)
                matched = subFolders.firstOrNull { it.second.equals(folderName, ignoreCase = true) }?.first
            }
        }

        val resolved = matched?.takeIf { it.isNotBlank() }
            ?: throw IOException("Google Drive に『$folderName』フォルダが見つかりませんでした。")

        prefs.edit()
            .putString(PREF_CACHED_ROOT_NAME, folderName)
            .putString(PREF_CACHED_ROOT_ID, resolved)
            .apply()
        return resolved
    }

    suspend fun fetchFolders(context: Context): List<AgentGeneratedFolder> = withContext(Dispatchers.IO) {
        withDriveToken(context) { accessToken ->
            val rootId = resolveRootFolderId(context, accessToken)
            val subfolders = GoogleDriveClient.listSubfoldersDirect(accessToken, rootId)
                .filter { DATE_PATTERN.matches(it.second) }
                .sortedByDescending { it.second }

            dateFolderIdCache.clear()
            subfolders.forEach { (id, name) -> dateFolderIdCache[name] = id }

            val gate = Semaphore(6)
            coroutineScope {
                subfolders.map { (folderId, dateName) ->
                    async {
                        gate.withPermit {
                            val summary = fetchDateFolderSummary(accessToken, folderId)
                            AgentGeneratedFolder(
                                date = dateName,
                                count = summary.first,
                                thumbnailUrl = summary.second
                            )
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun fetchDateFolderSummary(accessToken: String, folderId: String): Pair<Int, String?> {
        val safeFolder = folderId.trim().replace("'", "\\'")
        val q = URLEncoder.encode(
            "'$safeFolder' in parents and trashed = false and mimeType contains 'image/'",
            "UTF-8"
        )
        val fields = URLEncoder.encode("files(id,thumbnailLink)", "UTF-8")
        val orderBy = URLEncoder.encode("createdTime desc", "UTF-8")
        val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&orderBy=$orderBy&pageSize=1000"
        val json = getDriveJson(accessToken, url)
        val files = json.optJSONArray("files") ?: return 0 to null
        val count = files.length()
        var thumb: String? = null
        for (i in 0 until count) {
            val rawThumb = files.optJSONObject(i)?.optString("thumbnailLink", "")?.trim().orEmpty()
            if (rawThumb.isNotEmpty()) {
                thumb = normalizeThumbUrl(rawThumb)
                break
            }
        }
        return count to thumb
    }

    suspend fun fetchImagePage(
        context: Context,
        date: String,
        cursor: String? = null
    ): GenerationAgentClient.ImagePage = withContext(Dispatchers.IO) {
        withDriveToken(context) { accessToken ->
            val folderId = resolveDateFolderId(context, accessToken, date)
                ?: return@withDriveToken GenerationAgentClient.ImagePage(emptyList(), null, false)

            val safeFolder = folderId.trim().replace("'", "\\'")
            val q = URLEncoder.encode(
                "'$safeFolder' in parents and trashed = false and mimeType contains 'image/'",
                "UTF-8"
            )
            val fields = URLEncoder.encode(
                "nextPageToken,files(id,name,createdTime,modifiedTime,thumbnailLink)",
                "UTF-8"
            )
            val orderBy = URLEncoder.encode("createdTime desc", "UTF-8")
            val tokenPart = if (!cursor.isNullOrBlank()) {
                "&pageToken=${URLEncoder.encode(cursor, "UTF-8")}"
            } else {
                ""
            }
            val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&orderBy=$orderBy" +
                "&pageSize=${GenerationAgentClient.LIBRARY_PAGE_SIZE}$tokenPart"
            val json = getDriveJson(accessToken, url)
            val files = json.optJSONArray("files")
            val images = buildList {
                if (files != null) {
                    for (i in 0 until files.length()) {
                        val obj = files.optJSONObject(i) ?: continue
                        val id = obj.optString("id").trim()
                        val name = obj.optString("name").trim()
                        if (id.isEmpty() || name.isEmpty()) continue
                        val mediaUrl = "https://www.googleapis.com/drive/v3/files/$id?alt=media"
                        val rawThumb = obj.optString("thumbnailLink", "").trim()
                        val thumbUrl = if (rawThumb.isNotEmpty()) normalizeThumbUrl(rawThumb) else mediaUrl
                        val createdAt = obj.optString("createdTime", "").ifBlank { obj.optString("modifiedTime", "") }
                        add(
                            AgentGeneratedImage(
                                name = name,
                                url = mediaUrl,
                                thumbnailUrl = thumbUrl,
                                createdAt = createdAt
                            )
                        )
                    }
                }
            }
            val next = json.optString("nextPageToken", "").ifBlank { null }
            GenerationAgentClient.ImagePage(images = images, nextCursor = next, indexing = false)
        }
    }

    suspend fun fetchImages(context: Context, date: String): List<AgentGeneratedImage> = withContext(Dispatchers.IO) {
        val all = mutableListOf<AgentGeneratedImage>()
        var cursor: String? = null
        do {
            val page = fetchImagePage(context, date, cursor)
            all.addAll(page.images)
            cursor = page.nextCursor
        } while (cursor != null && all.size < 1000)
        all
    }

    suspend fun deleteImage(context: Context, fileId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            withDriveToken(context) { accessToken ->
                GoogleDriveClient.trashFileDirect(accessToken, fileId)
            }
            true
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            false
        }
    }

    private suspend fun resolveDateFolderId(
        context: Context,
        accessToken: String,
        date: String
    ): String? {
        dateFolderIdCache[date]?.let { return it }
        val rootId = resolveRootFolderId(context, accessToken)
        val subfolders = GoogleDriveClient.listSubfoldersDirect(accessToken, rootId)
        subfolders.forEach { (id, name) ->
            if (DATE_PATTERN.matches(name)) {
                dateFolderIdCache[name] = id
            }
        }
        return dateFolderIdCache[date]
    }

    private fun normalizeThumbUrl(raw: String): String =
        raw.replace(Regex("""=s\d+$"""), "=s480")

    private fun getDriveJson(accessToken: String, url: String): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $accessToken")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Google Drive API HTTP $code: ${body.take(240)}")
            }
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }
}
