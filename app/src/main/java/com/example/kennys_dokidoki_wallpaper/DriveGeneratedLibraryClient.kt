package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
            val obj = files.optJSONObject(i) ?: continue
            val rawThumb = obj.optString("thumbnailLink", "").trim()
            if (rawThumb.isNotEmpty()) {
                val fileId = obj.optString("id", "").trim()
                thumb = normalizeThumbUrl(rawThumb, fileId)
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
            if (hasUnmatchedFile &&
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

    private suspend fun loadMetadataIndex(
        context: Context,
        accessToken: String,
        date: String,
        forceRefresh: Boolean = false
    ): CachedMetadataIndex {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = metadataIndexCache[date]
            if (cached != null && (now - cached.fetchedAtMs) < METADATA_INDEX_TTL_MS) {
                return cached
            }
        }
        val loaded = runCatching {
            val metaRootId = resolveMetadataRootId(context, accessToken, forceRefresh) ?: return@runCatching emptyMap()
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
            val dateMetaFolderId = folderRes.optJSONArray("files")
                ?.optJSONObject(0)?.optString("id")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return@runCatching emptyMap()

            val safeDateMeta = dateMetaFolderId.replace("'", "\\'")
            val indexQuery = URLEncoder.encode(
                "'$safeDateMeta' in parents and trashed = false and name = '_index.json'",
                "UTF-8"
            )
            val indexRes = getDriveJson(
                accessToken,
                "https://www.googleapis.com/drive/v3/files?q=$indexQuery&fields=files(id)&pageSize=1"
            )
            val indexFileId = indexRes.optJSONArray("files")
                ?.optJSONObject(0)?.optString("id")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return@runCatching emptyMap()

            val rawJson = getDriveJson(
                accessToken,
                "https://www.googleapis.com/drive/v3/files/$indexFileId?alt=media"
            )
            val map = HashMap<String, JSONObject>(rawJson.length() * 2)
            val keys = rawJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val entry = rawJson.optJSONObject(key) ?: continue
                map[key] = entry
                map[key.lowercase()] = entry
            }
            map
        }.getOrDefault(emptyMap())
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
        } while (cursor != null && all.size < 1000)
        all
    }


    /**
     * Modal クラウドGPU等で生成したPNG画像とメタデータ（タグ・カード・プロンプト・シード等）を
     * Google Drive の `AI Generated Images/YYYY-MM-DD/` と `.metadata/YYYY-MM-DD/_index.json` へ直接保存する。
     * これにより PC版と同じ「完成イラスト（日付別）」一覧へ表示され、ユーザーが保存する画像を選べるようになる。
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
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val cleanDate = dateStr.trim().ifEmpty { GenerationPipExpandPolicy.todayDate() }
            val prefix = ImageTimestampPolicy.formatPrefix(System.currentTimeMillis())
            val fileName = "${prefix}_MODAL_${sequenceIndex}.png"

            withDriveToken(context) { accessToken ->
                val rootId = resolveRootFolderId(context, accessToken)
                val dateFolderId = dateFolderIdCache[cleanDate]
                    ?: GoogleDriveClient.ensureSubfolderDirect(accessToken, rootId, cleanDate).also {
                        dateFolderIdCache[cleanDate] = it
                    }

                val uploadedId = GoogleDriveClient.uploadFileDirect(
                    accessToken = accessToken,
                    folderId = dateFolderId,
                    fileName = fileName,
                    mimeType = "image/png",
                    bytes = pngBytes
                ).trim()
                if (uploadedId.isEmpty()) {
                    throw IOException("Google Drive への生成画像アップロードに失敗しました: $fileName")
                }

                // .metadata/YYYY-MM-DD/_index.json へメタデータを追記（競合防止のため Mutex で直列化）
                runCatching {
                    metadataUploadMutex.withLock {
                        val metaRootId = metadataRootIdCache
                            ?: GoogleDriveClient.ensureSubfolderDirect(accessToken, rootId, ".metadata").also {
                                metadataRootIdCache = it
                                metadataRootChecked = true
                            }
                        val dateMetaFolderId = GoogleDriveClient.ensureSubfolderDirect(
                            accessToken,
                            metaRootId,
                            cleanDate
                        )
                        val safeDateMeta = dateMetaFolderId.replace("'", "\'")
                        val indexQuery = URLEncoder.encode(
                            "'$safeDateMeta' in parents and trashed = false and name = '_index.json'",
                            "UTF-8"
                        )
                        val indexRes = getDriveJson(
                            accessToken,
                            "https://www.googleapis.com/drive/v3/files?q=$indexQuery&fields=files(id)&pageSize=1"
                        )
                        val existingIndexId = indexRes.optJSONArray("files")
                            ?.optJSONObject(0)?.optString("id")?.trim()
                            ?.takeIf { it.isNotEmpty() }

                        val indexObj = if (existingIndexId != null) {
                            runCatching {
                                getDriveJson(
                                    accessToken,
                                    "https://www.googleapis.com/drive/v3/files/$existingIndexId?alt=media"
                                )
                            }.getOrElse { JSONObject() }
                        } else {
                            JSONObject()
                        }

                        val entry = JSONObject().apply {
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
                        indexObj.put(fileName, entry)
                        val indexBytes = indexObj.toString().toByteArray(Charsets.UTF_8)
                        if (existingIndexId != null) {
                            GoogleDriveClient.overwriteFileDirect(
                                accessToken = accessToken,
                                fileId = existingIndexId,
                                fileName = "_index.json",
                                mimeType = "application/json",
                                bytes = indexBytes
                            )
                        } else {
                            GoogleDriveClient.uploadFileDirect(
                                accessToken = accessToken,
                                folderId = dateMetaFolderId,
                                fileName = "_index.json",
                                mimeType = "application/json",
                                bytes = indexBytes
                            )
                        }
                        metadataIndexCache.remove(cleanDate)
                    }
                }
                uploadedId
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            android.util.Log.e("DriveGeneratedLibrary", "Failed to upload Modal PNG to Drive date folder", err)
        }.getOrNull()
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
