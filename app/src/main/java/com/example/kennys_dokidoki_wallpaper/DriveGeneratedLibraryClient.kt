package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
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

    private const val METADATA_INDEX_TTL_MS = 30_000L
    private const val METADATA_INDEX_MISS_REFRESH_MIN_INTERVAL_MS = 5_000L

    private data class CachedMetadataIndex(
        val entries: Map<String, JSONObject>,
        val fetchedAtMs: Long
    )

    private val dateFolderIdCache = ConcurrentHashMap<String, String>()
    private val dateMetaFolderIdCache = ConcurrentHashMap<String, String>()
    private val indexFileIdCache = ConcurrentHashMap<String, String>()
    private val metadataIndexCache = ConcurrentHashMap<String, CachedMetadataIndex>()
    private val metadataUploadMutex = Mutex()
    @Volatile
    private var metadataRootIdCache: String? = null
    @Volatile
    private var metadataRootChecked: Boolean = false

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
        dateMetaFolderIdCache.clear()
        indexFileIdCache.clear()
        metadataIndexCache.clear()
        metadataRootIdCache = null
        metadataRootChecked = false
    }

    fun clearCache(context: Context) {
        settings(context).edit()
            .remove(PREF_CACHED_ROOT_NAME)
            .remove(PREF_CACHED_ROOT_ID)
            .apply()
        dateFolderIdCache.clear()
        dateMetaFolderIdCache.clear()
        indexFileIdCache.clear()
        metadataIndexCache.clear()
        metadataRootIdCache = null
        metadataRootChecked = false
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
            val allSubfolders = GoogleDriveClient.listSubfoldersDirect(accessToken, rootId)
            metadataRootIdCache = allSubfolders.firstOrNull { it.second == ".metadata" }?.first
            metadataRootChecked = true

            val subfolders = allSubfolders
                .filter { DATE_PATTERN.matches(it.second) }
                .sortedByDescending { it.second }

            dateFolderIdCache.clear()
            subfolders.forEach { (id, name) -> dateFolderIdCache[name] = id }

            val todayStr = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            val gate = Semaphore(6)
            coroutineScope {
                subfolders.map { (folderId, dateName) ->
                    async {
                        gate.withPermit {
                            val summary = fetchDateFolderSummary(accessToken, folderId)
                            if (summary.first <= 0) {
                                dateFolderIdCache.remove(dateName)
                                metadataIndexCache.remove(dateName)
                                if (dateName != todayStr) {
                                    runCatching { GoogleDriveClient.trashFileDirect(accessToken, folderId) }
                                    runCatching { trashDateMetadataFolder(accessToken, dateName) }
                                }
                                null
                            } else {
                                AgentGeneratedFolder(
                                    date = dateName,
                                    count = summary.first,
                                    thumbnailUrl = summary.second
                                )
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
        }
    }

    private suspend fun trashDateMetadataFolder(accessToken: String, date: String) {
        val metaRootId = metadataRootIdCache?.takeIf { it.isNotBlank() } ?: return
        val safeMetaRoot = metaRootId.trim().replace("'", "\\'")
        val safeDate = date.trim().replace("'", "\\'")
        val folderQuery = URLEncoder.encode(
            "'$safeMetaRoot' in parents and trashed = false and mimeType = 'application/vnd.google-apps.folder' and name = '$safeDate'",
            "UTF-8"
        )
        val folderRes = getDriveJson(
            accessToken,
            "https://www.googleapis.com/drive/v3/files?q=$folderQuery&fields=files(id)&pageSize=5"
        )
        val files = folderRes.optJSONArray("files") ?: return
        for (i in 0 until files.length()) {
            val id = files.optJSONObject(i)?.optString("id")?.trim().orEmpty()
            if (id.isNotEmpty()) {
                runCatching { GoogleDriveClient.trashFileDirect(accessToken, id) }
            }
        }
    }

    private fun fetchDateFolderSummary(accessToken: String, folderId: String): Pair<Int, String?> {
        val safeFolder = folderId.trim().replace("'", "\\'")
        val q = URLEncoder.encode(
            "'$safeFolder' in parents and trashed = false and mimeType contains 'image/'",
            "UTF-8"
        )
        val firstFields = URLEncoder.encode("nextPageToken,files(id,thumbnailLink)", "UTF-8")
        val orderBy = URLEncoder.encode("createdTime desc", "UTF-8")
        val firstUrl = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$firstFields&orderBy=$orderBy&pageSize=1000"
        val firstJson = getDriveJson(accessToken, firstUrl)
        val firstFiles = firstJson.optJSONArray("files") ?: return 0 to null
        var totalCount = firstFiles.length()
        var thumb: String? = null
        for (i in 0 until firstFiles.length()) {
            val obj = firstFiles.optJSONObject(i) ?: continue
            val rawThumb = obj.optString("thumbnailLink", "").trim()
            if (rawThumb.isNotEmpty()) {
                val fileId = obj.optString("id", "").trim()
                thumb = normalizeThumbUrl(rawThumb, fileId)
                break
            }
        }
        var nextToken = firstJson.optString("nextPageToken", "").trim()
        if (nextToken.isNotEmpty()) {
            val countFields = URLEncoder.encode("nextPageToken,files(id)", "UTF-8")
            var extraPages = 0
            while (nextToken.isNotEmpty() && extraPages < 49) {
                val encodedToken = URLEncoder.encode(nextToken, "UTF-8")
                val nextUrl = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$countFields&orderBy=$orderBy&pageSize=1000&pageToken=$encodedToken"
                val nextJson = runCatching { getDriveJson(accessToken, nextUrl) }.getOrNull() ?: break
                val nextFiles = nextJson.optJSONArray("files") ?: break
                totalCount += nextFiles.length()
                nextToken = nextJson.optString("nextPageToken", "").trim()
                extraPages++
            }
        }
        return totalCount to thumb
    }

    suspend fun fetchImagePage(
        context: Context,
        date: String,
        cursor: String? = null,
        pageSize: Int = GenerationAgentClient.LIBRARY_PAGE_SIZE,
        skipMissRefresh: Boolean = false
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
                "&pageSize=${pageSize.coerceIn(10, 500)}$tokenPart"
            val json = getDriveJson(accessToken, url)
            val files = json.optJSONArray("files")

            val fileEntries = buildList {
                if (files != null) {
                    for (i in 0 until files.length()) {
                        val obj = files.optJSONObject(i) ?: continue
                        val id = obj.optString("id").trim()
                        val name = obj.optString("name").trim()
                        if (id.isEmpty() || name.isEmpty()) continue
                        add(obj)
                    }
                }
            }

            var cachedMeta = loadMetadataIndex(context, accessToken, date, forceRefresh = false)
            val hasUnmatchedFile = fileEntries.any { obj ->
                findMetadataForName(cachedMeta.entries, obj.optString("name").trim()) == null
            }
            if (!skipMissRefresh && hasUnmatchedFile &&
                (System.currentTimeMillis() - cachedMeta.fetchedAtMs) >= METADATA_INDEX_MISS_REFRESH_MIN_INTERVAL_MS
            ) {
                cachedMeta = loadMetadataIndex(context, accessToken, date, forceRefresh = true)
            }
            val metadataIndex = cachedMeta.entries

            val images = buildList {
                for (obj in fileEntries) {
                    val id = obj.optString("id").trim()
                    val name = obj.optString("name").trim()
                    val encodedName = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
                    val mediaUrl = "https://www.googleapis.com/drive/v3/files/$id?alt=media#generated/$date/$encodedName"
                    val rawThumb = obj.optString("thumbnailLink", "").trim()
                    val thumbUrl = if (rawThumb.isNotEmpty()) normalizeThumbUrl(rawThumb, id) else mediaUrl
                    val createdAt = obj.optString("createdTime", "").ifBlank { obj.optString("modifiedTime", "") }
                    val meta = findMetadataForName(metadataIndex, name)
                    add(buildAgentImage(name, mediaUrl, thumbUrl, createdAt, meta))
                }
            }
            val next = json.optString("nextPageToken", "").ifBlank { null }
            GenerationAgentClient.ImagePage(images = images, nextCursor = next, indexing = false)
        }
    }

    private val TIMESTAMP_GEN_NAME = Regex(
        """^(20\d{6})_(\d{6}(?:_\d{3})?)_(GEN|THUMB)_(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private fun candidateMetadataNames(name: String): Set<String> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return emptySet()
        val result = linkedSetOf(trimmed)
        ImageTimestampPolicy.toCleanTimestampName(trimmed, null)?.let { result.add(it) }
        TIMESTAMP_GEN_NAME.matchEntire(trimmed)?.let { m ->
            val ymd = m.groupValues[1]
            val hms = m.groupValues[2]
            val tag = m.groupValues[3].uppercase(java.util.Locale.US)
            val rest = m.groupValues[4]
            result.add("${tag}_${ymd}_${hms}_$rest")
        }
        return result
    }

    private fun findMetadataForName(index: Map<String, JSONObject>, name: String): JSONObject? {
        if (index.isEmpty()) return null
        for (candidate in candidateMetadataNames(name)) {
            index[candidate]?.let { return it }
            index[candidate.lowercase()]?.let { return it }
        }
        return null
    }

    private fun buildAgentImage(
        name: String,
        mediaUrl: String,
        thumbUrl: String,
        createdAt: String,
        meta: JSONObject?
    ): AgentGeneratedImage {
        if (meta == null) {
            return AgentGeneratedImage(
                name = name,
                url = mediaUrl,
                thumbnailUrl = thumbUrl,
                createdAt = createdAt
            )
        }
        val tags = buildList {
            val arr = meta.optJSONArray("tags")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty()) add(t)
                }
            }
        }
        val cardStates = buildMap {
            val obj = meta.optJSONObject("card_states")
            if (obj != null) {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optInt(k, 0)
                    if (k.isNotBlank() && v != 0) put(k, v)
                }
            }
        }
        val params = meta.optJSONObject("parameters")
        val randomPicked = buildSet {
            val arr = meta.optJSONArray("random_picked_ids")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        val randomCats = buildSet {
            val arr = meta.optJSONArray("random_categories")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        return AgentGeneratedImage(
            name = name,
            url = mediaUrl,
            thumbnailUrl = thumbUrl,
            createdAt = createdAt,
            tags = tags,
            cardStates = cardStates,
            cardWeightOverrides = CardWeightPolicy.parseWeightMap(meta.optJSONObject("card_weight_overrides")),
            width = params?.optInt("width")?.takeIf { it > 0 },
            height = params?.optInt("height")?.takeIf { it > 0 },
            steps = params?.optInt("steps")?.takeIf { it > 0 },
            sampler = params?.optString("sampler_name")?.takeIf { it.isNotBlank() },
            prompt = params?.optString("prompt")?.takeIf { it.isNotBlank() },
            negativePrompt = params?.optString("negative_prompt")?.takeIf { it.isNotBlank() },
            seed = params?.optLong("seed", -1L)?.takeIf { it >= 0L },
            randomPickedIds = randomPicked,
            randomEnabledCategories = randomCats
        )
    }

    /**
     * ダウンロード直前にタグが空だった画像について、最新の _index.json を参照して
     * タグ・カード状態・プロンプト等のメタデータを補完取得する。
     */
    suspend fun lookupMetadataForFiles(
        context: Context,
        date: String,
        fileNames: Collection<String>,
        forceRefresh: Boolean = true
    ): Map<String, JSONObject> = withContext(Dispatchers.IO) {
        val cleanDate = date.trim()
        if (!DATE_PATTERN.matches(cleanDate) || fileNames.isEmpty()) return@withContext emptyMap()
        runCatching {
            withDriveToken(context) { accessToken ->
                val index = loadMetadataIndex(context, accessToken, cleanDate, forceRefresh = forceRefresh).entries
                if (index.isEmpty()) return@withDriveToken emptyMap()
                val result = LinkedHashMap<String, JSONObject>()
                for (name in fileNames) {
                    val clean = name.trim()
                    if (clean.isEmpty()) continue
                    val meta = findMetadataForName(index, clean)
                    if (meta != null) result[clean] = meta
                }
                result
            }
        }.getOrDefault(emptyMap())
    }

    private suspend fun loadMetadataIndex(
        context: Context,
        accessToken: String,
        date: String,
        forceRefresh: Boolean = false
    ): CachedMetadataIndex {
        val now = System.currentTimeMillis()
        val previous = metadataIndexCache[date]
        if (!forceRefresh && previous != null && (now - previous.fetchedAtMs) < METADATA_INDEX_TTL_MS) {
            return previous
        }
        val result = runCatching {
            var indexFileId = if (!forceRefresh) indexFileIdCache[date] else null
            if (indexFileId.isNullOrBlank()) {
                var dateMetaFolderId = if (!forceRefresh) dateMetaFolderIdCache[date] else null
                if (dateMetaFolderId.isNullOrBlank()) {
                    val metaRootId = resolveMetadataRootId(context, accessToken, forceRefresh)
                        ?: return@runCatching emptyMap<String, JSONObject>()
                    val safeMetaRoot = metaRootId.trim().replace("'", "\\'")
                    val safeDate = date.trim().replace("'", "\\'")
                    val folderQuery = URLEncoder.encode(
                        "'$safeMetaRoot' in parents and trashed = false and mimeType = 'application/vnd.google-apps.folder' and name = '$safeDate'",
                        "UTF-8"
                    )
                    val folderRes = getDriveJson(
                        accessToken,
                        "https://www.googleapis.com/drive/v3/files?q=$folderQuery&fields=files(id)&pageSize=1"
                    )
                    dateMetaFolderId = folderRes.optJSONArray("files")
                        ?.optJSONObject(0)?.optString("id")?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: return@runCatching emptyMap<String, JSONObject>()
                    dateMetaFolderIdCache[date] = dateMetaFolderId
                }

                val safeDateMeta = dateMetaFolderId.replace("'", "\\'")
                val indexQuery = URLEncoder.encode(
                    "'$safeDateMeta' in parents and trashed = false and name = '_index.json'",
                    "UTF-8"
                )
                val indexRes = getDriveJson(
                    accessToken,
                    "https://www.googleapis.com/drive/v3/files?q=$indexQuery&fields=files(id)&pageSize=1"
                )
                indexFileId = indexRes.optJSONArray("files")
                    ?.optJSONObject(0)?.optString("id")?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@runCatching emptyMap<String, JSONObject>()
                indexFileIdCache[date] = indexFileId
            }

            val rawJson = try {
                getDriveJson(
                    accessToken,
                    "https://www.googleapis.com/drive/v3/files/$indexFileId?alt=media"
                )
            } catch (e: Exception) {
                // キャッシュしていた indexFileId が差し替え等で無効化された場合は破棄して再探索する
                indexFileIdCache.remove(date)
                dateMetaFolderIdCache.remove(date)
                throw e
            }
            val map = HashMap<String, JSONObject>(rawJson.length() * 2)
            val keys = rawJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val entry = rawJson.optJSONObject(key) ?: continue
                map[key] = entry
                map[key.lowercase()] = entry
            }
            map
        }
        if (result.isFailure) {
            // 一時的な通信エラー時に既存の有効キャッシュを空マップで汚染しない
            return previous ?: CachedMetadataIndex(emptyMap(), 0L)
        }
        val loaded = result.getOrDefault(emptyMap())
        val refreshed = CachedMetadataIndex(loaded, System.currentTimeMillis())
        metadataIndexCache[date] = refreshed
        return refreshed
    }

    private suspend fun resolveMetadataRootId(
        context: Context,
        accessToken: String,
        forceRefresh: Boolean = false
    ): String? {
        if (metadataRootChecked && !(forceRefresh && metadataRootIdCache == null)) return metadataRootIdCache
        val rootId = resolveRootFolderId(context, accessToken)
        val subfolders = GoogleDriveClient.listSubfoldersDirect(accessToken, rootId)
        metadataRootIdCache = subfolders.firstOrNull { it.second == ".metadata" }?.first
        metadataRootChecked = true
        return metadataRootIdCache
    }

    suspend fun fetchImages(context: Context, date: String): List<AgentGeneratedImage> = withContext(Dispatchers.IO) {
        val all = mutableListOf<AgentGeneratedImage>()
        var cursor: String? = null
        do {
            val page = fetchImagePage(context, date, cursor)
            all.addAll(page.images)
            cursor = page.nextCursor
        } while (cursor != null && all.size < 10000)
        all
    }


    data class BatchUploadItem(
        val imageBytes: ByteArray,
        val prepared: GeneratedImageTagBinding.PreparedImage,
        val width: Int,
        val height: Int,
        val steps: Int,
        val sampler: String,
        val seed: Long?,
        val sequenceIndex: Int,
        val dateStr: String = GenerationPipExpandPolicy.todayDate()
    )

    /**
     * バイト列のマジックヘッダから画像フォーマット（拡張子・MIME）を判定する。
     * Modal から届いた高画質 WebP を無意味に PNG へ再エンコードせずそのまま保存することで、
     * 転送量・Drive容量・SDカード保存容量を約1/10に削減しアップロードを高速化する。
     */
    fun detectImageFormat(rawBytes: ByteArray): Pair<String, String> {
        if (rawBytes.size >= 12 &&
            rawBytes[0] == 'R'.code.toByte() &&
            rawBytes[1] == 'I'.code.toByte() &&
            rawBytes[2] == 'F'.code.toByte() &&
            rawBytes[3] == 'F'.code.toByte() &&
            rawBytes[8] == 'W'.code.toByte() &&
            rawBytes[9] == 'E'.code.toByte() &&
            rawBytes[10] == 'B'.code.toByte() &&
            rawBytes[11] == 'P'.code.toByte()
        ) {
            return "webp" to "image/webp"
        }
        if (rawBytes.size >= 4 &&
            rawBytes[0] == 0x89.toByte() &&
            rawBytes[1] == 0x50.toByte() &&
            rawBytes[2] == 0x4E.toByte() &&
            rawBytes[3] == 0x47.toByte()
        ) {
            return "png" to "image/png"
        }
        if (rawBytes.size >= 3 &&
            rawBytes[0] == 0xFF.toByte() &&
            rawBytes[1] == 0xD8.toByte() &&
            rawBytes[2] == 0xFF.toByte()
        ) {
            return "jpg" to "image/jpeg"
        }
        return "png" to "image/png"
    }

    private fun buildMetadataEntry(
        prepared: GeneratedImageTagBinding.PreparedImage,
        width: Int,
        height: Int,
        steps: Int,
        sampler: String,
        seed: Long?
    ): JSONObject = JSONObject().apply {
        val tagsArr = JSONArray()
        TagManager.minimizeTags(prepared.tags.toSet()).forEach { tagsArr.put(it) }
        put("tags", tagsArr)

        val cardsObj = JSONObject()
        prepared.cardStates.forEach { (cardId, lv) ->
            if (cardId.isNotBlank() && lv != 0) cardsObj.put(cardId, lv)
        }
        put("card_states", cardsObj)

        if (prepared.cardWeightOverrides.isNotEmpty()) {
            put("card_weight_overrides", CardWeightPolicy.encodeWeightMap(prepared.cardWeightOverrides))
        }

        if (prepared.randomPickedIds.isNotEmpty()) {
            val rpArr = JSONArray()
            prepared.randomPickedIds.forEach { rpArr.put(it) }
            put("random_picked_ids", rpArr)
        }
        if (prepared.randomEnabledCategories.isNotEmpty()) {
            val rcArr = JSONArray()
            prepared.randomEnabledCategories.forEach { rcArr.put(it) }
            put("random_categories", rcArr)
        }

        put("parameters", JSONObject().apply {
            put("width", width)
            put("height", height)
            put("steps", steps)
            put("sampler_name", sampler)
            put("prompt", prepared.prompt)
            put("negative_prompt", prepared.negativePrompt)
            (seed ?: prepared.seed)?.takeIf { it >= 0L }?.let { put("seed", it) }
        })
    }

    private suspend fun flushMetadataEntries(
        accessToken: String,
        rootId: String,
        cleanDate: String,
        entriesByFileName: Map<String, JSONObject>
    ) {
        if (entriesByFileName.isEmpty()) return
        metadataUploadMutex.withLock {
            val metaRootId = metadataRootIdCache
                ?: GoogleDriveClient.ensureSubfolderDirect(accessToken, rootId, ".metadata").also {
                    metadataRootIdCache = it
                    metadataRootChecked = true
                }
            val dateMetaFolderId = dateMetaFolderIdCache[cleanDate]
                ?: GoogleDriveClient.ensureSubfolderDirect(accessToken, metaRootId, cleanDate).also {
                    dateMetaFolderIdCache[cleanDate] = it
                }

            var existingIndexId = indexFileIdCache[cleanDate]
            if (existingIndexId.isNullOrBlank()) {
                val safeDateMeta = dateMetaFolderId.replace("'", "\'")
                val indexQuery = URLEncoder.encode(
                    "'$safeDateMeta' in parents and trashed = false and name = '_index.json'",
                    "UTF-8"
                )
                val indexRes = getDriveJson(
                    accessToken,
                    "https://www.googleapis.com/drive/v3/files?q=$indexQuery&fields=files(id)&pageSize=1"
                )
                existingIndexId = indexRes.optJSONArray("files")
                    ?.optJSONObject(0)?.optString("id")?.trim()
                    ?.takeIf { it.isNotEmpty() }
                if (existingIndexId != null) {
                    indexFileIdCache[cleanDate] = existingIndexId
                }
            }

            val indexObj = if (existingIndexId != null) {
                try {
                    getDriveJson(
                        accessToken,
                        "https://www.googleapis.com/drive/v3/files/$existingIndexId?alt=media"
                    )
                } catch (err: Exception) {
                    // 通信エラー時に既存の _index.json を空で上書きしないようキャッシュ破棄のみ行い中断
                    indexFileIdCache.remove(cleanDate)
                    throw err
                }
            } else {
                JSONObject()
            }

            entriesByFileName.forEach { (fileName, entry) ->
                indexObj.put(fileName, entry)
            }
            val indexBytes = indexObj.toString().toByteArray(Charsets.UTF_8)
            val savedId = existingIndexId
            if (savedId != null) {
                GoogleDriveClient.overwriteFileDirect(
                    accessToken = accessToken,
                    fileId = savedId,
                    fileName = "_index.json",
                    mimeType = "application/json",
                    bytes = indexBytes
                )
            } else {
                val createdId = GoogleDriveClient.uploadFileDirect(
                    accessToken = accessToken,
                    folderId = dateMetaFolderId,
                    fileName = "_index.json",
                    mimeType = "application/json",
                    bytes = indexBytes
                ).trim()
                if (createdId.isNotEmpty()) {
                    indexFileIdCache[cleanDate] = createdId
                }
            }
            metadataIndexCache.remove(cleanDate)
        }
    }

    /**
     * バッチ内の複数画像を最大4並列で Google Drive へ高速アップロードし、
     * 最後に `.metadata/YYYY-MM-DD/_index.json` を日付あたり1回だけ一括更新する。
     * 戻り値は入力 `items` と 1対1 で対応する Drive fileId リスト（失敗要素は null）。
     */
    suspend fun uploadGeneratedImageBatch(
        context: Context,
        items: List<BatchUploadItem>,
        maxConcurrency: Int = 4
    ): List<String?> = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext emptyList()
        runCatching {
            withDriveToken(context) { accessToken ->
                val rootId = resolveRootFolderId(context, accessToken)
                val resolvedDateFolders = mutableMapOf<String, String>()
                for (item in items) {
                    val cleanDate = item.dateStr.trim().ifEmpty { GenerationPipExpandPolicy.todayDate() }
                    if (!resolvedDateFolders.containsKey(cleanDate)) {
                        val folderId = dateFolderIdCache[cleanDate]
                            ?: GoogleDriveClient.ensureSubfolderDirect(accessToken, rootId, cleanDate).also {
                                dateFolderIdCache[cleanDate] = it
                            }
                        resolvedDateFolders[cleanDate] = folderId
                    }
                }

                // 並列アップロードでもタイムスタンプと連番の並び順が崩れないよう事前にファイル名を確定
                val baseMs = System.currentTimeMillis()
                val planned = items.mapIndexed { idx, item ->
                    val cleanDate = item.dateStr.trim().ifEmpty { GenerationPipExpandPolicy.todayDate() }
                    val (ext, mimeType) = detectImageFormat(item.imageBytes)
                    val prefix = ImageTimestampPolicy.formatPrefix(baseMs + idx * 10L)
                    val fileName = "${prefix}_MODAL_${item.sequenceIndex}.$ext"
                    Triple(cleanDate, fileName, mimeType)
                }

                val gate = Semaphore(maxConcurrency.coerceIn(1, 6))
                val uploadedIds = coroutineScope {
                    items.mapIndexed { idx, item ->
                        async {
                            gate.withPermit {
                                val (cleanDate, fileName, mimeType) = planned[idx]
                                val dateFolderId = resolvedDateFolders.getValue(cleanDate)
                                var uploadedId: String? = null
                                for (attempt in 1..3) {
                                    uploadedId = runCatching {
                                        GoogleDriveClient.uploadFileDirect(
                                            accessToken = accessToken,
                                            folderId = dateFolderId,
                                            fileName = fileName,
                                            mimeType = mimeType,
                                            bytes = item.imageBytes
                                        ).trim().takeIf { it.isNotEmpty() }
                                    }.getOrNull()
                                    if (uploadedId != null) break
                                    if (attempt < 3) {
                                        delay(1_500L * attempt)
                                    }
                                }
                                uploadedId
                            }
                        }
                    }.awaitAll()
                }

                // 成功した全アイテムのメタデータを日付ごとにまとめて1回だけ _index.json へ追記
                val entriesByDate = linkedMapOf<String, LinkedHashMap<String, JSONObject>>()
                items.forEachIndexed { idx, item ->
                    if (uploadedIds[idx] != null) {
                        val (cleanDate, fileName, _) = planned[idx]
                        val dateMap = entriesByDate.getOrPut(cleanDate) { linkedMapOf() }
                        dateMap[fileName] = buildMetadataEntry(
                            prepared = item.prepared,
                            width = item.width,
                            height = item.height,
                            steps = item.steps,
                            sampler = item.sampler,
                            seed = item.seed
                        )
                    }
                }
                entriesByDate.forEach { (cleanDate, map) ->
                    runCatching {
                        flushMetadataEntries(accessToken, rootId, cleanDate, map)
                    }.onFailure { err ->
                        android.util.Log.w("DriveGeneratedLibrary", "Batch _index.json flush failed for $cleanDate", err)
                    }
                }

                uploadedIds
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            android.util.Log.e("DriveGeneratedLibrary", "Batch upload to Drive failed", err)
        }.getOrElse { List(items.size) { null } }
    }

    /**
     * 指定日付フォルダのみ軽量に枚数・サムネイルを再取得してキャッシュを更新する。
     * キャッシュが空の場合のみ全日付フォルダを取得（fetchFolders）へフォールバックする。
     */
    suspend fun refreshDateFolderSummary(
        context: Context,
        dateStr: String = GenerationPipExpandPolicy.todayDate()
    ): List<AgentGeneratedFolder> = withContext(Dispatchers.IO) {
        val cleanDate = dateStr.trim().ifEmpty { GenerationPipExpandPolicy.todayDate() }
        val prefs = settings(context)
        val cachedEntries = GeneratedFolderCachePolicy.decode(
            prefs.getString(GeneratedFolderCachePolicy.KEY, null)
        )
        if (cachedEntries.isEmpty()) {
            val full = fetchFolders(context)
            prefs.edit()
                .putString(
                    GeneratedFolderCachePolicy.KEY,
                    GeneratedFolderCachePolicy.encode(
                        full.map { GeneratedFolderCachePolicy.Entry(it.date, it.count, it.thumbnailUrl) }
                    )
                )
                .apply()
            return@withContext full
        }

        withDriveToken(context) { accessToken ->
            val rootId = resolveRootFolderId(context, accessToken)
            val dateFolderId = dateFolderIdCache[cleanDate]
                ?: GoogleDriveClient.ensureSubfolderDirect(accessToken, rootId, cleanDate).also {
                    dateFolderIdCache[cleanDate] = it
                }
            val (count, thumbUrl) = fetchDateFolderSummary(accessToken, dateFolderId)
            val merged = cachedEntries
                .filterNot { it.date == cleanDate }
                .map { AgentGeneratedFolder(it.date, it.count, it.thumbnailUrl) }
                .toMutableList()
            merged.add(AgentGeneratedFolder(cleanDate, count, thumbUrl))
            merged.sortByDescending { it.date }
            prefs.edit()
                .putString(
                    GeneratedFolderCachePolicy.KEY,
                    GeneratedFolderCachePolicy.encode(
                        merged.map { GeneratedFolderCachePolicy.Entry(it.date, it.count, it.thumbnailUrl) }
                    )
                )
                .apply()
            merged
        }
    }

    /**
     * Modal クラウドGPU等で生成した画像（WebP/PNG自動判定）とメタデータを
     * Google Drive の `AI Generated Images/YYYY-MM-DD/` と `.metadata/YYYY-MM-DD/_index.json` へ直接保存する。
     */
    suspend fun uploadGeneratedImage(
        context: Context,
        pngBytes: ByteArray,
        prepared: GeneratedImageTagBinding.PreparedImage,
        width: Int,
        height: Int,
        steps: Int,
        sampler: String,
        seed: Long?,
        sequenceIndex: Int,
        dateStr: String = GenerationPipExpandPolicy.todayDate()
    ): String? = uploadGeneratedImageBatch(
        context = context,
        items = listOf(
            BatchUploadItem(
                imageBytes = pngBytes,
                prepared = prepared,
                width = width,
                height = height,
                steps = steps,
                sampler = sampler,
                seed = seed,
                sequenceIndex = sequenceIndex,
                dateStr = dateStr
            )
        ),
        maxConcurrency = 1
    ).firstOrNull()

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

    private fun normalizeThumbUrl(raw: String, fileId: String = ""): String {
        val sized = raw.replace(Regex("""=s\d+$"""), "=s480")
        return if (fileId.isNotBlank() && !sized.contains("#drive-thumb/")) {
            "$sized#drive-thumb/$fileId"
        } else {
            sized
        }
    }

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
