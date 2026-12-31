package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * プロンプトビルダー（プロンプトカード・プリセット・選択中カード・ランダマイザー設定・サムネイル）の
 * Google Drive 自動非破壊同期エンジン。
 *
 * 設計原則（ChatRealtimeCloudSync 準拠）:
 * 1. イベント駆動・ポーリングなし:
 *    - 画面を開いた時 / 再開時 / 手動更新時に Pull（クールダウン付き）
 *    - カード・プリセット・選択状態を変更した時は 2.5 秒デバウンス後に Push
 * 2. 非破壊マージ + 削除トゥームストーン:
 *    - カード / プリセットは ID 単位の更新時刻 (updatedAt) で最新を採用し、片側追加は統合する
 *    - 削除はトゥームストーン (deleted_*_ids) として 90 日保持し、古い端末からの復活を防ぐ
 *    - 選択中カード (selectionLevels) / ランダマイザー設定は selection_updated_at_ms が新しい側を採用
 * 3. カテゴリーの開閉状態 (collapsedCategories) は端末ローカル専用とし、クラウド同期で上書きしない
 * 4. サムネイルは `My digital record/user data/thumbnails/media/` と自動連携してアップロード・復元する
 */
object PromptBuilderCloudSync {
    private const val TAG = "PromptBuilderCloudSync"

    private const val PREFS_NAME = "prompt_builder_cloud_sync_v1"
    private const val KEY_DIRTY_CARDS = "dirty_cards"
    private const val KEY_DIRTY_PRESETS = "dirty_presets"
    private const val KEY_MOD_CARDS = "mod_cards_ms"
    private const val KEY_MOD_PRESETS = "mod_presets_ms"
    private const val KEY_BUILDER_FOLDER_ID = "prompt_builder_folder_id"
    private const val KEY_THUMBS_FOLDER_ID = "thumbs_media_folder_id"

    private const val KEY_CARD_HASHES = "card_hashes_json"
    private const val KEY_CARD_UPDATED_AT = "card_updated_at_json"
    private const val KEY_DELETED_CARD_IDS = "deleted_card_ids_json"
    private const val KEY_CARD_THUMB_NAMES = "card_thumb_names_json"
    private const val KEY_SELECTION_UPDATED_AT = "selection_updated_at_ms"

    private const val KEY_PRESET_HASHES = "preset_hashes_json"
    private const val KEY_PRESET_UPDATED_AT = "preset_updated_at_json"
    private const val KEY_DELETED_PRESET_IDS = "deleted_preset_ids_json"
    private const val KEY_PRESET_THUMB_NAMES = "preset_thumb_names_json"

    private const val FILE_PROMPT_CARDS = "prompt_cards_latest.json"
    private const val FILE_PRESETS = "presets_latest.json"

    private const val PUSH_DEBOUNCE_MS = 2_500L
    private const val AUTO_PULL_COOLDOWN_MS = 10_000L
    private const val TOMBSTONE_RETENTION_MS = 90L * 24L * 60L * 60L * 1000L
    private const val MAX_THUMB_UPLOAD_BYTES = 12 * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    @Volatile
    private var isApplyingRemote = false
    private val suppressAutoPushDepth = java.util.concurrent.atomic.AtomicInteger(0)

    fun <T> runSuppressed(block: () -> T): T {
        suppressAutoPushDepth.incrementAndGet()
        return try {
            block()
        } finally {
            suppressAutoPushDepth.decrementAndGet()
        }
    }

    @Volatile
    private var lastAutoPullAtMs = 0L

    @Volatile
    private var pushDebounceJob: Job? = null

    data class SyncResult(
        val cardsUpdated: Boolean = false,
        val presetsUpdated: Boolean = false,
        val thumbnailsRestored: Int = 0,
        val pushedCount: Int = 0,
        val skippedByCooldown: Boolean = false,
        val errorMessage: String? = null
    ) {
        val hasChanges: Boolean get() = cardsUpdated || presetsUpdated || thumbnailsRestored > 0
    }

    // -------------------------------------------------------------------------
    // Public Hooks called by PromptCardManager / PresetManager / MainActivity
    // -------------------------------------------------------------------------

    fun onLocalCardsLoaded(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_CARD_HASHES, null) == null) {
            val hashes = PromptCardManager.promptCards.associate { it.id to computeCardHash(it) }
            prefs.edit().putString(KEY_CARD_HASHES, mapToStringJson(hashes)).apply()
        }
    }

    fun onLocalPresetsLoaded(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_PRESET_HASHES, null) == null) {
            val hashes = PresetManager.presets.associate { it.id to computePresetHash(it) }
            prefs.edit().putString(KEY_PRESET_HASHES, mapToStringJson(hashes)).apply()
        }
    }

    /**
     * カード一覧・カテゴリ順・編集・削除が保存された直後に呼ぶ。
     * 差分ハッシュから変更・削除 ID を自動検出して updatedAt / トゥームストーンを記録し、Push を予約する。
     */
    fun schedulePushCards(
        context: Context,
        immediate: Boolean = false,
        explicitDeletedIds: Collection<String> = emptyList()
    ) {
        if (isApplyingRemote || suppressAutoPushDepth.get() > 0) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()

        val prevHashes = parseStringMap(prefs.getString(KEY_CARD_HASHES, null))
        val updatedAt = parseLongMap(prefs.getString(KEY_CARD_UPDATED_AT, null))
        val deletedAt = pruneTombstones(parseLongMap(prefs.getString(KEY_DELETED_CARD_IDS, null)), now)

        val currentCards = synchronized(PromptCardManager) { PromptCardManager.promptCards.toList() }
        val newHashes = LinkedHashMap<String, String>(currentCards.size)
        val currentIds = HashSet<String>(currentCards.size)

        for (card in currentCards) {
            currentIds.add(card.id)
            val hash = computeCardHash(card)
            newHashes[card.id] = hash
            val oldHash = prevHashes[card.id]
            if (oldHash == null || oldHash != hash) {
                updatedAt[card.id] = now
                deletedAt.remove(card.id)
            }
        }

        for (oldId in prevHashes.keys) {
            if (oldId !in currentIds) {
                deletedAt[oldId] = now
                updatedAt.remove(oldId)
            }
        }
        for (delId in explicitDeletedIds) {
            if (delId.isNotBlank() && delId !in currentIds) {
                deletedAt[delId] = now
                updatedAt.remove(delId)
            }
        }

        prefs.edit()
            .putString(KEY_CARD_HASHES, mapToStringJson(newHashes))
            .putString(KEY_CARD_UPDATED_AT, mapToLongJson(updatedAt))
            .putString(KEY_DELETED_CARD_IDS, mapToLongJson(deletedAt))
            .putLong(KEY_SELECTION_UPDATED_AT, now)
            .putBoolean(KEY_DIRTY_CARDS, true)
            .apply()

        scheduleDebouncedPush(app, immediate)
    }

    /**
     * 選択中カード (selectionLevels) やランダマイザー設定の変更時に呼ぶ。
     * 連打タップは 2.5 秒デバウンスで 1 回の Push にまとめる。
     */
    fun schedulePushInteractiveState(context: Context, immediate: Boolean = false) {
        if (isApplyingRemote || suppressAutoPushDepth.get() > 0) return
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_SELECTION_UPDATED_AT, now)
            .putBoolean(KEY_DIRTY_CARDS, true)
            .apply()
        scheduleDebouncedPush(app, immediate)
    }

    /**
     * プリセット一覧・カテゴリ順・編集・削除が保存された直後に呼ぶ。
     */
    fun schedulePushPresets(
        context: Context,
        immediate: Boolean = false,
        explicitDeletedIds: Collection<String> = emptyList()
    ) {
        if (isApplyingRemote || suppressAutoPushDepth.get() > 0) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()

        val prevHashes = parseStringMap(prefs.getString(KEY_PRESET_HASHES, null))
        val updatedAt = parseLongMap(prefs.getString(KEY_PRESET_UPDATED_AT, null))
        val deletedAt = pruneTombstones(parseLongMap(prefs.getString(KEY_DELETED_PRESET_IDS, null)), now)

        val currentPresets = synchronized(PresetManager) { PresetManager.presets.toList() }
        val newHashes = LinkedHashMap<String, String>(currentPresets.size)
        val currentIds = HashSet<String>(currentPresets.size)

        for (preset in currentPresets) {
            currentIds.add(preset.id)
            val hash = computePresetHash(preset)
            newHashes[preset.id] = hash
            val oldHash = prevHashes[preset.id]
            if (oldHash == null || oldHash != hash) {
                updatedAt[preset.id] = now
                deletedAt.remove(preset.id)
            }
        }

        for (oldId in prevHashes.keys) {
            if (oldId !in currentIds) {
                deletedAt[oldId] = now
                updatedAt.remove(oldId)
            }
        }
        for (delId in explicitDeletedIds) {
            if (delId.isNotBlank() && delId !in currentIds) {
                deletedAt[delId] = now
                updatedAt.remove(delId)
            }
        }

        prefs.edit()
            .putString(KEY_PRESET_HASHES, mapToStringJson(newHashes))
            .putString(KEY_PRESET_UPDATED_AT, mapToLongJson(updatedAt))
            .putString(KEY_DELETED_PRESET_IDS, mapToLongJson(deletedAt))
            .putBoolean(KEY_DIRTY_PRESETS, true)
            .apply()

        scheduleDebouncedPush(app, immediate)
    }

    fun flushPendingPushesAsync(context: Context) {
        val app = context.applicationContext
        if (!hasAnyDirty(app)) return
        scheduleDebouncedPush(app, immediate = true)
    }

    private fun scheduleDebouncedPush(app: Context, immediate: Boolean) {
        pushDebounceJob?.cancel()
        pushDebounceJob = scope.launch {
            if (!immediate) {
                delay(PUSH_DEBOUNCE_MS)
            }
            runCatching {
                syncMutex.withLock {
                    pushDirtyLocked(app)
                }
            }.onFailure { e ->
                Log.w(TAG, "Debounced push failed (will retry on next sync): ${e.message}")
            }
        }
    }

    // -------------------------------------------------------------------------
    // Pull on Open / Resume / Manual Refresh
    // -------------------------------------------------------------------------

    suspend fun syncNow(
        context: Context,
        force: Boolean = false
    ): SyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (!force && (now - lastAutoPullAtMs) < AUTO_PULL_COOLDOWN_MS) {
            return@withContext SyncResult(skippedByCooldown = true)
        }

        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            return@withContext SyncResult(errorMessage = "Drive同期が未設定です")
        }
        val rootFolder = DriveRootResolver.getRootFolder(app)
            ?: return@withContext SyncResult(errorMessage = "Driveルートフォルダが未設定です")

        syncMutex.withLock {
            runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val accessToken = session.accessToken
                    val folders = resolveFolders(
                        app, accessToken, rootFolder.first, rootFolder.second
                    ) ?: return@withValidSession SyncResult(errorMessage = "prompt_builderフォルダが見つかりません")

                    // 1. まずローカル未送信変更があれば安全マージ付きで Push
                    val pushedCount = pushDirtyWithFolders(app, accessToken, folders.first, folders.second)

                    // 2. prompt_builder フォルダのメタデータを軽量チェック
                    val builderFiles = GoogleDriveClient.listFolderFileMetaDirect(accessToken, folders.first)
                    val cardsMeta = builderFiles
                        .filter { it.name.equals(FILE_PROMPT_CARDS, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs }
                    val presetsMeta = builderFiles
                        .filter { it.name.equals(FILE_PRESETS, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs }

                    val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val localCardsMod = prefs.getLong(KEY_MOD_CARDS, 0L)
                    val localPresetsMod = prefs.getLong(KEY_MOD_PRESETS, 0L)

                    val needCards = cardsMeta != null && shouldPull(cardsMeta.modifiedTimeMs, localCardsMod, force)
                    val needPresets = presetsMeta != null && shouldPull(presetsMeta.modifiedTimeMs, localPresetsMod, force)

                    val (cardsText, presetsText) = coroutineScope {
                        val cDef = if (needCards) async {
                            runCatching { GoogleDriveClient.downloadFileTextDirect(accessToken, cardsMeta!!.id) }.getOrNull()
                        } else null
                        val pDef = if (needPresets) async {
                            runCatching { GoogleDriveClient.downloadFileTextDirect(accessToken, presetsMeta!!.id) }.getOrNull()
                        } else null
                        cDef?.await() to pDef?.await()
                    }

                    var cardsUpdated = false
                    var presetsUpdated = false

                    if (!cardsText.isNullOrBlank() && cardsMeta != null) {
                        cardsUpdated = mergeAndApplyRemoteCards(app, cardsText, preferRemoteOnTie = true)
                        prefs.edit().putLong(KEY_MOD_CARDS, cardsMeta.modifiedTimeMs).apply()
                    }

                    if (!presetsText.isNullOrBlank() && presetsMeta != null) {
                        presetsUpdated = mergeAndApplyRemotePresets(app, presetsText, preferRemoteOnTie = true)
                        prefs.edit().putLong(KEY_MOD_PRESETS, presetsMeta.modifiedTimeMs).apply()
                    }

                    // 3. ダウンロードしたカード/プリセットでローカルサムネイルが欠けているものを自動復元
                    val thumbsRestored = if ((cardsUpdated || presetsUpdated) && !folders.second.isNullOrBlank()) {
                        restoreMissingThumbnailsDirect(app, accessToken, folders.second!!)
                    } else {
                        0
                    }

                    lastAutoPullAtMs = System.currentTimeMillis()
                    SyncResult(
                        cardsUpdated = cardsUpdated,
                        presetsUpdated = presetsUpdated,
                        thumbnailsRestored = thumbsRestored,
                        pushedCount = pushedCount
                    )
                }
            }.getOrElse { e ->
                Log.w(TAG, "syncNow failed: ${e.message}", e)
                SyncResult(errorMessage = e.message ?: "同期エラー")
            }
        }
    }

    private fun shouldPull(remoteModMs: Long, localKnownModMs: Long, force: Boolean): Boolean {
        if (remoteModMs <= 0L) return force
        if (localKnownModMs <= 0L) return true
        if (force) return remoteModMs != localKnownModMs
        return remoteModMs > localKnownModMs
    }

    // -------------------------------------------------------------------------
    // Push Logic (with Pre-Push Non-Destructive Merge + Thumbnail Upload)
    // -------------------------------------------------------------------------

    private suspend fun pushDirtyLocked(app: Context): Int {
        if (!hasAnyDirty(app)) return 0
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return 0
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return 0

        return DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val folders = resolveFolders(
                app, session.accessToken, rootFolder.first, rootFolder.second
            ) ?: return@withValidSession 0
            pushDirtyWithFolders(app, session.accessToken, folders.first, folders.second)
        }
    }

    private suspend fun pushDirtyWithFolders(
        app: Context,
        accessToken: String,
        builderFolderId: String,
        thumbsFolderId: String?
    ): Int {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dirtyCards = prefs.getBoolean(KEY_DIRTY_CARDS, false)
        val dirtyPresets = prefs.getBoolean(KEY_DIRTY_PRESETS, false)
        if (!dirtyCards && !dirtyPresets) return 0

        var pushed = 0
        var remoteThumbsCache: MutableMap<String, String>? = null

        suspend fun getRemoteThumbs(): MutableMap<String, String> {
            remoteThumbsCache?.let { return it }
            val loaded = if (!thumbsFolderId.isNullOrBlank()) {
                runCatching {
                    GoogleDriveClient.listFolderFilesDirect(accessToken, thumbsFolderId).toMutableMap()
                }.getOrElse { mutableMapOf() }
            } else {
                mutableMapOf()
            }
            remoteThumbsCache = loaded
            return loaded
        }

        if (dirtyCards) {
            // 安全ガード: クラウド側に自分の最終同期より新しい更新があれば、上書き前に非破壊マージする
            val localKnownMod = prefs.getLong(KEY_MOD_CARDS, 0L)
            val remoteMeta = runCatching {
                GoogleDriveClient.listFolderFileMetaDirect(accessToken, builderFolderId)
                    .filter { it.name.equals(FILE_PROMPT_CARDS, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }
            }.getOrNull()
            if (remoteMeta != null && (localKnownMod <= 0L || remoteMeta.modifiedTimeMs > localKnownMod + 2_000L)) {
                val remoteText = runCatching {
                    GoogleDriveClient.downloadFileTextDirect(accessToken, remoteMeta.id)
                }.getOrNull()
                if (!remoteText.isNullOrBlank()) {
                    mergeAndApplyRemoteCards(app, remoteText, preferRemoteOnTie = false)
                }
            }

            // 未アップロードのカードサムネイルを Drive thumbnails/media へ自動アップロード
            if (!thumbsFolderId.isNullOrBlank()) {
                uploadMissingCardThumbnails(app, accessToken, thumbsFolderId, getRemoteThumbs())
            }

            val payload = exportPromptCardsJson(app).toByteArray(Charsets.UTF_8)
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = builderFolderId,
                fileName = FILE_PROMPT_CARDS,
                mimeType = "application/json",
                bytes = payload
            )
            val modMs = fetchFileModTimeMs(accessToken, builderFolderId, FILE_PROMPT_CARDS)
            prefs.edit()
                .putBoolean(KEY_DIRTY_CARDS, false)
                .putLong(KEY_MOD_CARDS, modMs)
                .apply()
            pushed++
        }

        if (dirtyPresets) {
            val localKnownMod = prefs.getLong(KEY_MOD_PRESETS, 0L)
            val remoteMeta = runCatching {
                GoogleDriveClient.listFolderFileMetaDirect(accessToken, builderFolderId)
                    .filter { it.name.equals(FILE_PRESETS, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }
            }.getOrNull()
            if (remoteMeta != null && (localKnownMod <= 0L || remoteMeta.modifiedTimeMs > localKnownMod + 2_000L)) {
                val remoteText = runCatching {
                    GoogleDriveClient.downloadFileTextDirect(accessToken, remoteMeta.id)
                }.getOrNull()
                if (!remoteText.isNullOrBlank()) {
                    mergeAndApplyRemotePresets(app, remoteText, preferRemoteOnTie = false)
                }
            }

            if (!thumbsFolderId.isNullOrBlank()) {
                uploadMissingPresetThumbnails(app, accessToken, thumbsFolderId, getRemoteThumbs())
            }

            val payload = exportPresetsJson(app).toByteArray(Charsets.UTF_8)
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = builderFolderId,
                fileName = FILE_PRESETS,
                mimeType = "application/json",
                bytes = payload
            )
            val modMs = fetchFileModTimeMs(accessToken, builderFolderId, FILE_PRESETS)
            prefs.edit()
                .putBoolean(KEY_DIRTY_PRESETS, false)
                .putLong(KEY_MOD_PRESETS, modMs)
                .apply()
            pushed++
        }

        return pushed
    }

    private suspend fun fetchFileModTimeMs(
        accessToken: String,
        folderId: String,
        fileName: String
    ): Long {
        val now = System.currentTimeMillis()
        return runCatching {
            GoogleDriveClient.listFolderFileMetaDirect(accessToken, folderId)
                .filter { it.name.equals(fileName, ignoreCase = true) }
                .maxByOrNull { it.modifiedTimeMs }?.modifiedTimeMs
        }.getOrNull()?.takeIf { it > 0L } ?: now
    }

    private suspend fun resolveFolders(
        app: Context,
        accessToken: String,
        rootFolderId: String,
        rootFolderName: String
    ): Pair<String, String?>? {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedBuilder = prefs.getString(KEY_BUILDER_FOLDER_ID, null)?.takeIf { it.isNotBlank() }
        val cachedThumbs = prefs.getString(KEY_THUMBS_FOLDER_ID, null)?.takeIf { it.isNotBlank() }
        if (cachedBuilder != null && cachedThumbs != null) {
            return cachedBuilder to cachedThumbs
        }

        val layout = DriveRootResolver.resolveLayoutCached(app, accessToken, rootFolderId, rootFolderName)
        val userDataFolderId = layout.userDataFolderId?.takeIf { it.isNotBlank() } ?: return null

        val builderId = cachedBuilder ?: GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = userDataFolderId,
            defaultName = "prompt_builder",
            aliasNames = listOf("prompt_builder", "PromptBuilder")
        )
        val thumbsId = cachedThumbs
            ?: layout.thumbsMediaFolderId?.takeIf { it.isNotBlank() }
            ?: DriveRootResolver.getCachedThumbsMediaFolderId(app)?.takeIf { it.isNotBlank() }

        prefs.edit()
            .putString(KEY_BUILDER_FOLDER_ID, builderId)
            .apply {
                if (!thumbsId.isNullOrBlank()) putString(KEY_THUMBS_FOLDER_ID, thumbsId)
            }
            .apply()
        return builderId to thumbsId
    }

    // -------------------------------------------------------------------------
    // Export Serializers (100% Backward Compatible with existing Drive JSON)
    // -------------------------------------------------------------------------

    private fun exportPromptCardsJson(app: Context): String {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val updatedAt = parseLongMap(prefs.getString(KEY_CARD_UPDATED_AT, null))
        val deletedAt = pruneTombstones(parseLongMap(prefs.getString(KEY_DELETED_CARD_IDS, null)), now)
        val thumbNames = parseStringMap(prefs.getString(KEY_CARD_THUMB_NAMES, null))
        val selectionUpdatedAt = prefs.getLong(KEY_SELECTION_UPDATED_AT, now)

        val root = JSONObject()
        synchronized(PromptCardManager) {
            val cardsArr = JSONArray()
            PromptCardManager.promptCards.forEach { card ->
                val obj = JSONObject().apply {
                    put("id", card.id)
                    put("label", card.label)
                    put("mainPrompt", card.mainPrompt)
                    put("negativePrompt", card.negativePrompt)
                    put("thumbnailUri", card.thumbnailUri?.toString() ?: "")
                    put("category", card.category)
                    put("useIndividualRandomizer", card.useIndividualRandomizer)
                    put("randomizerProbability", card.randomizerProbability)
                    val tagsArr = JSONArray()
                    card.appliedTags.forEach { tagsArr.put(it) }
                    put("appliedTags", tagsArr)
                    updatedAt[card.id]?.takeIf { it > 0L }?.let { put("updatedAt", it) }
                    thumbNames[card.id]?.takeIf { it.isNotBlank() }?.let { put("thumbnailCloudName", it) }
                }
                cardsArr.put(obj)
            }
            root.put("cards", cardsArr)

            val catArr = JSONArray()
            PromptCardManager.categoryOrder.forEach { catArr.put(it) }
            root.put("category_order", catArr)

            val randArr = JSONArray()
            PromptCardManager.randomEnabledCategories.forEach { randArr.put(it) }
            root.put("random_categories", randArr)

            val levelsObj = JSONObject()
            PromptCardManager.selectionLevels.forEach { (id, level) -> levelsObj.put(id, level) }
            root.put("selection_levels", levelsObj)

            // レガシー互換のため書き出すが、Pull 時は端末ローカル開閉状態を維持して無視する
            val collapsedArr = JSONArray()
            PromptCardManager.collapsedCategories.forEach { collapsedArr.put(it) }
            root.put("collapsed_categories", collapsedArr)

            val includedArr = JSONArray()
            PromptCardManager.randomizerIncludedIds.forEach { includedArr.put(it) }
            root.put("randomizer_included_ids", includedArr)

            root.put("card_color_configs", CardColorPolicy.encodeConfigMap(PromptCardManager.cardColorConfigs))
            root.put("card_weight_overrides", CardWeightPolicy.encodeWeightMap(PromptCardManager.cardWeightOverrides))
        }

        root.put("updated_at_ms", now)
        root.put("selection_updated_at_ms", selectionUpdatedAt)
        root.put("card_updated_at", toJsonObjectLong(updatedAt))
        root.put("deleted_card_ids", toJsonObjectLong(deletedAt))
        root.put("thumbnail_cloud_names", toJsonObjectString(thumbNames))
        return root.toString()
    }

    private fun exportPresetsJson(app: Context): String {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val updatedAt = parseLongMap(prefs.getString(KEY_PRESET_UPDATED_AT, null))
        val deletedAt = pruneTombstones(parseLongMap(prefs.getString(KEY_DELETED_PRESET_IDS, null)), now)
        val thumbNames = parseStringMap(prefs.getString(KEY_PRESET_THUMB_NAMES, null))

        val root = JSONObject()
        synchronized(PresetManager) {
            val presetsArr = JSONArray()
            PresetManager.presets.forEach { preset ->
                val obj = JSONObject().apply {
                    put("id", preset.id)
                    put("name", preset.name)
                    put("category", preset.category)
                    val statesObj = JSONObject()
                    preset.activePromptStates.forEach { (id, lv) -> statesObj.put(id, lv) }
                    put("activePromptStates", statesObj)
                    put("width", preset.width)
                    put("height", preset.height)
                    put("steps", preset.steps)
                    put("batchCount", preset.batchCount)
                    put("sampler", preset.sampler)
                    val randomArr = JSONArray()
                    preset.randomEnabledCategories.forEach { randomArr.put(it) }
                    put("randomEnabledCategories", randomArr)
                    put("thumbnailUri", preset.thumbnailUri?.toString() ?: "")
                    put("applyGenSettings", preset.applyGenSettings)
                    if (!preset.baseModelName.isNullOrBlank()) {
                        put("baseModelName", preset.baseModelName)
                    }
                    preset.cfgScale?.let { put("cfgScale", it.toDouble()) }
                    preset.seedLock?.takeIf { it >= 0L }?.let { put("seedLock", it) }
                    preset.baseNegativePrompt?.let { put("baseNegativePrompt", it) }
                    updatedAt[preset.id]?.takeIf { it > 0L }?.let { put("updatedAt", it) }
                    thumbNames[preset.id]?.takeIf { it.isNotBlank() }?.let { put("thumbnailCloudName", it) }
                }
                presetsArr.put(obj)
            }
            root.put("presets", presetsArr)

            val catArr = JSONArray()
            PresetManager.categoryOrder.forEach { catArr.put(it) }
            root.put("category_order", catArr)

            // レガシー互換のため書き出すが、Pull 時は端末ローカル開閉状態を維持して無視する
            val collapsedArr = JSONArray()
            PresetManager.collapsedCategories.forEach { collapsedArr.put(it) }
            root.put("collapsed_categories", collapsedArr)
        }

        root.put("updated_at_ms", now)
        root.put("preset_updated_at", toJsonObjectLong(updatedAt))
        root.put("deleted_preset_ids", toJsonObjectLong(deletedAt))
        root.put("thumbnail_cloud_names", toJsonObjectString(thumbNames))
        return root.toString()
    }

    // -------------------------------------------------------------------------
    // Non-Destructive Merge (Cards & Presets)
    // -------------------------------------------------------------------------

    private fun mergeAndApplyRemoteCards(
        app: Context,
        rawJson: String,
        preferRemoteOnTie: Boolean
    ): Boolean {
        val remoteRoot = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        val remoteCardsArr = remoteRoot.optJSONArray("cards") ?: return false

        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()

        val localUpdatedAt = parseLongMap(prefs.getString(KEY_CARD_UPDATED_AT, null))
        val localDeletedAt = pruneTombstones(parseLongMap(prefs.getString(KEY_DELETED_CARD_IDS, null)), now)
        val localThumbNames = parseStringMap(prefs.getString(KEY_CARD_THUMB_NAMES, null))
        val localSelectionUpdatedAt = prefs.getLong(KEY_SELECTION_UPDATED_AT, 0L)

        val remoteUpdatedAt = parseLongMap(remoteRoot.optJSONObject("card_updated_at"))
        val remoteDeletedAt = pruneTombstones(parseLongMap(remoteRoot.optJSONObject("deleted_card_ids")), now)
        val remoteThumbNames = parseStringMap(remoteRoot.optJSONObject("thumbnail_cloud_names"))
        val remoteSelectionUpdatedAt = remoteRoot.optLong("selection_updated_at_ms", remoteRoot.optLong("updated_at_ms", 0L))

        val remoteCardsById = LinkedHashMap<String, PromptCard>()
        val remoteOrderIds = ArrayList<String>()
        for (i in 0 until remoteCardsArr.length()) {
            val obj = remoteCardsArr.optJSONObject(i) ?: continue
            val card = parsePromptCard(obj) ?: continue
            remoteCardsById[card.id] = card
            remoteOrderIds.add(card.id)
            val cardUpd = obj.optLong("updatedAt", 0L)
            if (cardUpd > (remoteUpdatedAt[card.id] ?: 0L)) {
                remoteUpdatedAt[card.id] = cardUpd
            }
            val thumbName = obj.optString("thumbnailCloudName", "").trim()
            if (thumbName.isNotEmpty()) {
                remoteThumbNames[card.id] = thumbName
            }
        }

        // 1. トゥームストーンを統合
        val mergedDeletedAt = LinkedHashMap<String, Long>(localDeletedAt)
        remoteDeletedAt.forEach { (id, ts) ->
            val prev = mergedDeletedAt[id] ?: 0L
            if (ts > prev) mergedDeletedAt[id] = ts
        }

        // 2. サムネイルクラウド名マップを統合
        val mergedThumbNames = LinkedHashMap<String, String>(localThumbNames)
        remoteThumbNames.forEach { (id, name) ->
            if (name.isNotBlank()) mergedThumbNames[id] = name
        }

        val mergedUpdatedAt = LinkedHashMap<String, Long>()
        var changed = false

        isApplyingRemote = true
        try {
            synchronized(PromptCardManager) {
                val localCardsById = LinkedHashMap<String, PromptCard>()
                PromptCardManager.promptCards.forEach { localCardsById[it.id] = it }

                val allIds = LinkedHashSet<String>()
                if (preferRemoteOnTie) {
                    allIds.addAll(remoteOrderIds)
                    allIds.addAll(localCardsById.keys)
                } else {
                    allIds.addAll(localCardsById.keys)
                    allIds.addAll(remoteOrderIds)
                }

                val mergedCards = ArrayList<PromptCard>(allIds.size)
                for (id in allIds) {
                    val local = localCardsById[id]
                    val remote = remoteCardsById[id]
                    val lUpd = localUpdatedAt[id] ?: 0L
                    val rUpd = remoteUpdatedAt[id] ?: 0L
                    val delTs = mergedDeletedAt[id] ?: 0L
                    val maxUpd = maxOf(lUpd, rUpd)

                    // 削除トゥームストーンが最新更新時刻より新しければ削除を維持
                    if (delTs > 0L && delTs >= maxUpd) {
                        continue
                    }

                    val chosen = when {
                        local != null && remote != null -> {
                            val useRemote = when {
                                rUpd > lUpd -> true
                                lUpd > rUpd -> false
                                else -> preferRemoteOnTie
                            }
                            val winner = if (useRemote) remote else local
                            val fallback = if (useRemote) local else remote
                            // 勝者側のサムネイルURIがこの端末で開けない場合、ローカルで有効なURIがあれば温存する
                            val resolvedThumb = pickBestThumbnailUri(app, winner.thumbnailUri, fallback.thumbnailUri)
                            winner.copy(
                                thumbnailUri = resolvedThumb,
                                appliedTags = winner.appliedTags.toMutableSet()
                            )
                        }
                        remote != null -> remote
                        local != null -> local
                        else -> continue
                    }

                    mergedCards.add(chosen)
                    if (maxUpd > 0L) {
                        mergedUpdatedAt[id] = maxUpd
                    }
                }

                // カテゴリ順をマージ（開閉状態 collapsedCategories は絶対に触らない）
                val remoteCats = parseStringList(remoteRoot.optJSONArray("category_order"))
                val mergedCatOrder = ArrayList<String>()
                val baseCats = if (preferRemoteOnTie) remoteCats else PromptCardManager.categoryOrder
                val extraCats = if (preferRemoteOnTie) PromptCardManager.categoryOrder else remoteCats
                for (cat in baseCats) {
                    if (cat.isNotBlank() && !mergedCatOrder.contains(cat)) mergedCatOrder.add(cat)
                }
                for (cat in extraCats) {
                    if (cat.isNotBlank() && !mergedCatOrder.contains(cat)) mergedCatOrder.add(cat)
                }
                for (card in mergedCards) {
                    if (!mergedCatOrder.contains(card.category)) mergedCatOrder.add(card.category)
                }
                if (mergedCatOrder.isEmpty()) mergedCatOrder.add("未分類")

                // 選択中カード & ランダマイザー設定をマージ
                val survivingIds = mergedCards.mapTo(HashSet()) { it.id }
                val adoptRemoteSelection = when {
                    remoteSelectionUpdatedAt > localSelectionUpdatedAt -> true
                    localSelectionUpdatedAt > remoteSelectionUpdatedAt -> false
                    localSelectionUpdatedAt == 0L -> preferRemoteOnTie
                    else -> false
                }

                val newSelectionLevels = LinkedHashMap<String, Int>()
                val newRandomCategories = LinkedHashSet<String>()
                val newRandomizerIncluded = LinkedHashSet<String>()
                val newCardColorConfigs = LinkedHashMap<String, CardColorPolicy.ColorConfig>()
                val newCardWeightOverrides = LinkedHashMap<String, Double>()
                val finalSelectionUpdatedAt = maxOf(localSelectionUpdatedAt, remoteSelectionUpdatedAt)

                if (adoptRemoteSelection) {
                    val levelsObj = remoteRoot.optJSONObject("selection_levels")
                    if (levelsObj != null) {
                        val keys = levelsObj.keys()
                        while (keys.hasNext()) {
                            val id = keys.next()
                            val lv = levelsObj.optInt(id, 0)
                            if (lv > 0 && id in survivingIds) newSelectionLevels[id] = lv
                        }
                    }
                    parseStringList(remoteRoot.optJSONArray("random_categories")).forEach {
                        if (it.isNotBlank()) newRandomCategories.add(it)
                    }
                    parseStringList(remoteRoot.optJSONArray("randomizer_included_ids")).forEach {
                        if (it in survivingIds) newRandomizerIncluded.add(it)
                    }
                    CardColorPolicy.parseConfigMap(remoteRoot.optJSONObject("card_color_configs")).forEach { (id, cfg) ->
                        if (id in survivingIds) newCardColorConfigs[id] = cfg
                    }
                    CardWeightPolicy.parseWeightMap(remoteRoot.optJSONObject("card_weight_overrides")).forEach { (id, w) ->
                        if (id in survivingIds) newCardWeightOverrides[id] = w
                    }
                } else {
                    PromptCardManager.selectionLevels.forEach { (id, lv) ->
                        if (lv > 0 && id in survivingIds) newSelectionLevels[id] = lv
                    }
                    newRandomCategories.addAll(PromptCardManager.randomEnabledCategories)
                    PromptCardManager.randomizerIncludedIds.forEach {
                        if (it in survivingIds) newRandomizerIncluded.add(it)
                    }
                    PromptCardManager.cardColorConfigs.forEach { (id, cfg) ->
                        if (id in survivingIds && cfg.isActive) newCardColorConfigs[id] = cfg
                    }
                    PromptCardManager.cardWeightOverrides.forEach { (id, w) ->
                        val clean = CardWeightPolicy.sanitize(w)
                        if (id in survivingIds && clean != null) newCardWeightOverrides[id] = clean
                    }
                }

                val beforeSnapshot = buildCardsStateSignature(
                    PromptCardManager.promptCards,
                    PromptCardManager.categoryOrder,
                    PromptCardManager.selectionLevels,
                    PromptCardManager.randomEnabledCategories,
                    PromptCardManager.randomizerIncludedIds,
                    PromptCardManager.cardColorConfigs,
                    PromptCardManager.cardWeightOverrides
                )
                val afterSnapshot = buildCardsStateSignature(
                    mergedCards,
                    mergedCatOrder,
                    newSelectionLevels,
                    newRandomCategories,
                    newRandomizerIncluded,
                    newCardColorConfigs,
                    newCardWeightOverrides
                )
                changed = (beforeSnapshot != afterSnapshot)

                if (changed) {
                    PromptCardManager.promptCards.clear()
                    PromptCardManager.promptCards.addAll(mergedCards)
                    PromptCardManager.categoryOrder.clear()
                    PromptCardManager.categoryOrder.addAll(mergedCatOrder)
                    PromptCardManager.selectionLevels.clear()
                    PromptCardManager.selectionLevels.putAll(newSelectionLevels)
                    PromptCardManager.randomEnabledCategories.clear()
                    PromptCardManager.randomEnabledCategories.addAll(newRandomCategories)
                    PromptCardManager.randomizerIncludedIds.clear()
                    PromptCardManager.randomizerIncludedIds.addAll(newRandomizerIncluded)
                    PromptCardManager.cardColorConfigs.clear()
                    PromptCardManager.cardColorConfigs.putAll(newCardColorConfigs)
                    PromptCardManager.cardWeightOverrides.clear()
                    PromptCardManager.cardWeightOverrides.putAll(newCardWeightOverrides)
                    // collapsedCategories は一切変更しない
                    PromptCardManager.saveCards(app)
                }

                val newHashes = mergedCards.associate { it.id to computeCardHash(it) }
                prefs.edit()
                    .putString(KEY_CARD_HASHES, mapToStringJson(newHashes))
                    .putString(KEY_CARD_UPDATED_AT, mapToLongJson(mergedUpdatedAt))
                    .putString(KEY_DELETED_CARD_IDS, mapToLongJson(mergedDeletedAt))
                    .putString(KEY_CARD_THUMB_NAMES, mapToStringJson(mergedThumbNames))
                    .putLong(KEY_SELECTION_UPDATED_AT, finalSelectionUpdatedAt)
                    .apply()
            }
        } finally {
            isApplyingRemote = false
        }

        return changed
    }

    private fun mergeAndApplyRemotePresets(
        app: Context,
        rawJson: String,
        preferRemoteOnTie: Boolean
    ): Boolean {
        val remoteRoot = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        val remotePresetsArr = remoteRoot.optJSONArray("presets") ?: return false

        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()

        val localUpdatedAt = parseLongMap(prefs.getString(KEY_PRESET_UPDATED_AT, null))
        val localDeletedAt = pruneTombstones(parseLongMap(prefs.getString(KEY_DELETED_PRESET_IDS, null)), now)
        val localThumbNames = parseStringMap(prefs.getString(KEY_PRESET_THUMB_NAMES, null))

        val remoteUpdatedAt = parseLongMap(remoteRoot.optJSONObject("preset_updated_at"))
        val remoteDeletedAt = pruneTombstones(parseLongMap(remoteRoot.optJSONObject("deleted_preset_ids")), now)
        val remoteThumbNames = parseStringMap(remoteRoot.optJSONObject("thumbnail_cloud_names"))

        val remotePresetsById = LinkedHashMap<String, Preset>()
        val remoteOrderIds = ArrayList<String>()
        for (i in 0 until remotePresetsArr.length()) {
            val obj = remotePresetsArr.optJSONObject(i) ?: continue
            val preset = parsePreset(obj) ?: continue
            remotePresetsById[preset.id] = preset
            remoteOrderIds.add(preset.id)
            val pUpd = obj.optLong("updatedAt", 0L)
            if (pUpd > (remoteUpdatedAt[preset.id] ?: 0L)) {
                remoteUpdatedAt[preset.id] = pUpd
            }
            val thumbName = obj.optString("thumbnailCloudName", "").trim()
            if (thumbName.isNotEmpty()) {
                remoteThumbNames[preset.id] = thumbName
            }
        }

        val mergedDeletedAt = LinkedHashMap<String, Long>(localDeletedAt)
        remoteDeletedAt.forEach { (id, ts) ->
            val prev = mergedDeletedAt[id] ?: 0L
            if (ts > prev) mergedDeletedAt[id] = ts
        }

        val mergedThumbNames = LinkedHashMap<String, String>(localThumbNames)
        remoteThumbNames.forEach { (id, name) ->
            if (name.isNotBlank()) mergedThumbNames[id] = name
        }

        val mergedUpdatedAt = LinkedHashMap<String, Long>()
        var changed = false

        isApplyingRemote = true
        try {
            synchronized(PresetManager) {
                val localPresetsById = LinkedHashMap<String, Preset>()
                PresetManager.presets.forEach { localPresetsById[it.id] = it }

                val allIds = LinkedHashSet<String>()
                if (preferRemoteOnTie) {
                    allIds.addAll(remoteOrderIds)
                    allIds.addAll(localPresetsById.keys)
                } else {
                    allIds.addAll(localPresetsById.keys)
                    allIds.addAll(remoteOrderIds)
                }

                val mergedPresets = ArrayList<Preset>(allIds.size)
                for (id in allIds) {
                    val local = localPresetsById[id]
                    val remote = remotePresetsById[id]
                    val lUpd = localUpdatedAt[id] ?: 0L
                    val rUpd = remoteUpdatedAt[id] ?: 0L
                    val delTs = mergedDeletedAt[id] ?: 0L
                    val maxUpd = maxOf(lUpd, rUpd)

                    if (delTs > 0L && delTs >= maxUpd) {
                        continue
                    }

                    val chosen = when {
                        local != null && remote != null -> {
                            val useRemote = when {
                                rUpd > lUpd -> true
                                lUpd > rUpd -> false
                                else -> preferRemoteOnTie
                            }
                            val winner = if (useRemote) remote else local
                            val fallback = if (useRemote) local else remote
                            val resolvedThumb = pickBestThumbnailUri(app, winner.thumbnailUri, fallback.thumbnailUri)
                            winner.copy(thumbnailUri = resolvedThumb)
                        }
                        remote != null -> remote
                        local != null -> local
                        else -> continue
                    }

                    mergedPresets.add(chosen)
                    if (maxUpd > 0L) {
                        mergedUpdatedAt[id] = maxUpd
                    }
                }

                val remoteCats = parseStringList(remoteRoot.optJSONArray("category_order"))
                val mergedCatOrder = ArrayList<String>()
                val baseCats = if (preferRemoteOnTie) remoteCats else PresetManager.categoryOrder
                val extraCats = if (preferRemoteOnTie) PresetManager.categoryOrder else remoteCats
                for (cat in baseCats) {
                    if (cat.isNotBlank() && !mergedCatOrder.contains(cat)) mergedCatOrder.add(cat)
                }
                for (cat in extraCats) {
                    if (cat.isNotBlank() && !mergedCatOrder.contains(cat)) mergedCatOrder.add(cat)
                }
                for (preset in mergedPresets) {
                    if (!mergedCatOrder.contains(preset.category)) mergedCatOrder.add(preset.category)
                }
                if (!mergedCatOrder.contains(PresetSavePolicy.QUICK_CATEGORY)) {
                    mergedCatOrder.add(0, PresetSavePolicy.QUICK_CATEGORY)
                }
                if (mergedCatOrder.isEmpty()) mergedCatOrder.add("未分類")

                val beforeSig = buildPresetsStateSignature(PresetManager.presets, PresetManager.categoryOrder)
                val afterSig = buildPresetsStateSignature(mergedPresets, mergedCatOrder)
                changed = (beforeSig != afterSig)

                if (changed) {
                    PresetManager.presets.clear()
                    PresetManager.presets.addAll(mergedPresets)
                    PresetManager.categoryOrder.clear()
                    PresetManager.categoryOrder.addAll(mergedCatOrder)
                    // collapsedCategories は一切変更しない
                    PresetManager.savePresets(app)
                }

                val newHashes = mergedPresets.associate { it.id to computePresetHash(it) }
                prefs.edit()
                    .putString(KEY_PRESET_HASHES, mapToStringJson(newHashes))
                    .putString(KEY_PRESET_UPDATED_AT, mapToLongJson(mergedUpdatedAt))
                    .putString(KEY_DELETED_PRESET_IDS, mapToLongJson(mergedDeletedAt))
                    .putString(KEY_PRESET_THUMB_NAMES, mapToStringJson(mergedThumbNames))
                    .apply()
            }
        } finally {
            isApplyingRemote = false
        }

        return changed
    }

    // -------------------------------------------------------------------------
    // Thumbnail Sync (Upload new local thumbs / Restore missing thumbs)
    // -------------------------------------------------------------------------

    /**
     * PromptBuilderCloudSync が Drive (thumbnails/media/) へアップロード済みとして記録している
     * カード・プリセットのサムネイル URI 集合を返す。
     * 現在のローカル URI ファイル名と記録済みクラウドファイル名が一致するもののみ返すため、
     * ローカルで別画像へ差し替えた直後の未アップロードサムネイルを誤って同期済み扱いしない。
     */
    internal fun collectKnownCloudSyncedThumbUris(context: Context): Set<String> {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cardThumbNames = parseStringMap(prefs.getString(KEY_CARD_THUMB_NAMES, null))
        val presetThumbNames = parseStringMap(prefs.getString(KEY_PRESET_THUMB_NAMES, null))
        if (cardThumbNames.isEmpty() && presetThumbNames.isEmpty()) return emptySet()

        val result = HashSet<String>()

        fun matchesCloudName(uri: Uri, cloudName: String): Boolean {
            val cloudLower = cloudName.trim().lowercase()
            if (cloudLower.isBlank()) return false
            val origName = extractSafeName(uri)
            val cleanName = ImageTimestampPolicy.toCleanTimestampName(origName, null)
            val origLower = origName.lowercase()
            val cleanLower = cleanName?.lowercase()
            return cloudLower == origLower ||
                (cleanLower != null && cloudLower == cleanLower) ||
                cloudLower.endsWith("_$origLower") ||
                (cleanLower != null && cloudLower.endsWith("_$cleanLower"))
        }

        if (cardThumbNames.isNotEmpty()) {
            val snapshot = synchronized(PromptCardManager) {
                PromptCardManager.promptCards.map { it.id to it.thumbnailUri }
            }
            for ((cardId, uri) in snapshot) {
                val cloudName = cardThumbNames[cardId] ?: continue
                if (uri != null && matchesCloudName(uri, cloudName)) {
                    result.add(uri.toString())
                }
            }
        }
        if (presetThumbNames.isNotEmpty()) {
            val snapshot = synchronized(PresetManager) {
                PresetManager.presets.map { it.id to it.thumbnailUri }
            }
            for ((presetId, uri) in snapshot) {
                val cloudName = presetThumbNames[presetId] ?: continue
                if (uri != null && matchesCloudName(uri, cloudName)) {
                    result.add(uri.toString())
                }
            }
        }
        return result
    }

    private suspend fun uploadMissingCardThumbnails(
        app: Context,
        accessToken: String,
        thumbsFolderId: String,
        remoteThumbs: MutableMap<String, String>
    ) {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val thumbNames = parseStringMap(prefs.getString(KEY_CARD_THUMB_NAMES, null))
        var mapChanged = false
        val manifestEntries = ArrayList<Pair<String, VaultMediaRecord>>()

        val snapshot = synchronized(PromptCardManager) {
            PromptCardManager.promptCards.map { it.id to it.thumbnailUri }
        }
        for ((cardId, uri) in snapshot) {
            if (uri == null) continue
            val existingCloudName = thumbNames[cardId]
            if (!existingCloudName.isNullOrBlank() && remoteThumbs.containsKey(existingCloudName)) {
                val existingFileId = remoteThumbs[existingCloudName].orEmpty()
                if (existingFileId.isNotBlank()) {
                    manifestEntries.add(
                        uri.toString() to VaultMediaRecord(VaultMediaCategory.THUMBNAILS, existingCloudName, existingFileId)
                    )
                }
                continue
            }
            val uploadedName = ensureThumbnailUploaded(app, accessToken, thumbsFolderId, uri, remoteThumbs)
            if (!uploadedName.isNullOrBlank()) {
                if (thumbNames[cardId] != uploadedName) {
                    thumbNames[cardId] = uploadedName
                    mapChanged = true
                }
                val fileId = remoteThumbs[uploadedName].orEmpty()
                if (fileId.isNotBlank()) {
                    manifestEntries.add(
                        uri.toString() to VaultMediaRecord(VaultMediaCategory.THUMBNAILS, uploadedName, fileId)
                    )
                }
            }
        }

        if (mapChanged) {
            prefs.edit().putString(KEY_CARD_THUMB_NAMES, mapToStringJson(thumbNames)).apply()
        }
        if (manifestEntries.isNotEmpty()) {
            DriveBackupSync.recordSyncedMediaBatch(app, manifestEntries)
        }
    }

    private suspend fun uploadMissingPresetThumbnails(
        app: Context,
        accessToken: String,
        thumbsFolderId: String,
        remoteThumbs: MutableMap<String, String>
    ) {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val thumbNames = parseStringMap(prefs.getString(KEY_PRESET_THUMB_NAMES, null))
        var mapChanged = false
        val manifestEntries = ArrayList<Pair<String, VaultMediaRecord>>()

        val snapshot = synchronized(PresetManager) {
            PresetManager.presets.map { it.id to it.thumbnailUri }
        }
        for ((presetId, uri) in snapshot) {
            if (uri == null) continue
            val existingCloudName = thumbNames[presetId]
            if (!existingCloudName.isNullOrBlank() && remoteThumbs.containsKey(existingCloudName)) {
                val existingFileId = remoteThumbs[existingCloudName].orEmpty()
                if (existingFileId.isNotBlank()) {
                    manifestEntries.add(
                        uri.toString() to VaultMediaRecord(VaultMediaCategory.THUMBNAILS, existingCloudName, existingFileId)
                    )
                }
                continue
            }
            val uploadedName = ensureThumbnailUploaded(app, accessToken, thumbsFolderId, uri, remoteThumbs)
            if (!uploadedName.isNullOrBlank()) {
                if (thumbNames[presetId] != uploadedName) {
                    thumbNames[presetId] = uploadedName
                    mapChanged = true
                }
                val fileId = remoteThumbs[uploadedName].orEmpty()
                if (fileId.isNotBlank()) {
                    manifestEntries.add(
                        uri.toString() to VaultMediaRecord(VaultMediaCategory.THUMBNAILS, uploadedName, fileId)
                    )
                }
            }
        }

        if (mapChanged) {
            prefs.edit().putString(KEY_PRESET_THUMB_NAMES, mapToStringJson(thumbNames)).apply()
        }
        if (manifestEntries.isNotEmpty()) {
            DriveBackupSync.recordSyncedMediaBatch(app, manifestEntries)
        }
    }

    private suspend fun ensureThumbnailUploaded(
        app: Context,
        accessToken: String,
        thumbsFolderId: String,
        uri: Uri,
        remoteThumbs: MutableMap<String, String>
    ): String? {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "http" || scheme == "https") return null

        val origName = ImageTimestampPolicy.queryDisplayName(app, uri)
            ?.replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
            ?.takeLast(96)
            ?: extractSafeName(uri)
        val reliableMs = ImageTimestampPolicy.findReliableCreatedAtMs(app, uri)
        val cloudName = ImageTimestampPolicy.toCleanTimestampName(origName, reliableMs) ?: origName

        // 既に Drive 上に同名ファイルがあればアップロード省略
        if (remoteThumbs.containsKey(cloudName)) return cloudName
        if (remoteThumbs.containsKey(origName)) return origName

        val bytes = readUriBytes(app, uri) ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_THUMB_UPLOAD_BYTES) return null

        val legacyHashName = "${sha256Prefix(bytes)}_$origName"
        if (remoteThumbs.containsKey(legacyHashName)) return legacyHashName

        return runCatching {
            val mime = guessMime(cloudName)
            val fileId = GoogleDriveClient.uploadFileDirect(
                accessToken = accessToken,
                folderId = thumbsFolderId,
                fileName = cloudName,
                mimeType = mime,
                bytes = bytes
            )
            remoteThumbs[cloudName] = fileId
            cloudName
        }.onFailure { e ->
            Log.w(TAG, "Failed to upload thumbnail $cloudName: ${e.message}")
        }.getOrNull()
    }

    private suspend fun restoreMissingThumbnailsDirect(
        app: Context,
        accessToken: String,
        thumbsFolderId: String
    ): Int {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cardThumbNames = parseStringMap(prefs.getString(KEY_CARD_THUMB_NAMES, null))
        val presetThumbNames = parseStringMap(prefs.getString(KEY_PRESET_THUMB_NAMES, null))

        val brokenCards = synchronized(PromptCardManager) {
            PromptCardManager.promptCards.filter { card ->
                val hasHint = card.thumbnailUri != null || !cardThumbNames[card.id].isNullOrBlank()
                hasHint && !canOpenUri(app, card.thumbnailUri)
            }
        }
        val brokenPresets = synchronized(PresetManager) {
            PresetManager.presets.filter { preset ->
                val hasHint = preset.thumbnailUri != null || !presetThumbNames[preset.id].isNullOrBlank()
                hasHint && !canOpenUri(app, preset.thumbnailUri)
            }
        }
        if (brokenCards.isEmpty() && brokenPresets.isEmpty()) return 0

        val remoteThumbs = runCatching {
            GoogleDriveClient.listFolderFilesDirect(accessToken, thumbsFolderId)
        }.getOrDefault(emptyMap())
        if (remoteThumbs.isEmpty()) return 0

        val thumbsDir = PersistentStorageResolver.visualThumbsDir(app).apply {
            if (!exists()) mkdirs()
        }

        var restored = 0
        var cardsModified = false
        var presetsModified = false
        val manifestEntries = ArrayList<Pair<String, VaultMediaRecord>>()

        isApplyingRemote = true
        try {
            for (card in brokenCards) {
                val match = matchRemoteThumb(card.thumbnailUri, cardThumbNames[card.id], remoteThumbs) ?: continue
                val destFile = File(thumbsDir, sanitizeFileName(match.first))
                val ok = if (destFile.isFile && destFile.length() > 0L) {
                    true
                } else {
                    runCatching {
                        GoogleDriveClient.downloadFileDirect(accessToken, match.second, destFile)
                        destFile.isFile && destFile.length() > 0L
                    }.getOrDefault(false)
                }
                if (ok) {
                    val localUri = Uri.fromFile(destFile)
                    card.thumbnailUri = localUri
                    if (match.first.isNotBlank() && match.second.isNotBlank()) {
                        manifestEntries.add(
                            localUri.toString() to VaultMediaRecord(VaultMediaCategory.THUMBNAILS, match.first, match.second)
                        )
                    }
                    cardsModified = true
                    restored++
                }
            }

            for (preset in brokenPresets) {
                val match = matchRemoteThumb(preset.thumbnailUri, presetThumbNames[preset.id], remoteThumbs) ?: continue
                val destFile = File(thumbsDir, sanitizeFileName(match.first))
                val ok = if (destFile.isFile && destFile.length() > 0L) {
                    true
                } else {
                    runCatching {
                        GoogleDriveClient.downloadFileDirect(accessToken, match.second, destFile)
                        destFile.isFile && destFile.length() > 0L
                    }.getOrDefault(false)
                }
                if (ok) {
                    val localUri = Uri.fromFile(destFile)
                    preset.thumbnailUri = localUri
                    if (match.first.isNotBlank() && match.second.isNotBlank()) {
                        manifestEntries.add(
                            localUri.toString() to VaultMediaRecord(VaultMediaCategory.THUMBNAILS, match.first, match.second)
                        )
                    }
                    presetsModified = true
                    restored++
                }
            }
            if (manifestEntries.isNotEmpty()) {
                DriveBackupSync.recordSyncedMediaBatch(app, manifestEntries)
            }

            if (cardsModified) {
                synchronized(PromptCardManager) {
                    PromptCardManager.saveCards(app)
                    val hashes = PromptCardManager.promptCards.associate { it.id to computeCardHash(it) }
                    prefs.edit().putString(KEY_CARD_HASHES, mapToStringJson(hashes)).apply()
                }
            }
            if (presetsModified) {
                synchronized(PresetManager) {
                    PresetManager.savePresets(app)
                    val hashes = PresetManager.presets.associate { it.id to computePresetHash(it) }
                    prefs.edit().putString(KEY_PRESET_HASHES, mapToStringJson(hashes)).apply()
                }
            }
        } finally {
            isApplyingRemote = false
        }

        return restored
    }

    private fun matchRemoteThumb(
        uri: Uri?,
        cloudNameHint: String?,
        remoteThumbs: Map<String, String>
    ): Pair<String, String>? {
        if (!cloudNameHint.isNullOrBlank()) {
            remoteThumbs[cloudNameHint]?.let { return cloudNameHint to it }
        }
        if (uri == null) return null
        val origName = extractSafeName(uri)
        remoteThumbs[origName]?.let { return origName to it }
        val cleanName = ImageTimestampPolicy.toCleanTimestampName(origName, null)
        if (!cleanName.isNullOrBlank()) {
            remoteThumbs[cleanName]?.let { return cleanName to it }
        }
        val suffix = "_$origName"
        remoteThumbs.entries.firstOrNull { (k, _) ->
            k.equals(origName, ignoreCase = true) || k.endsWith(suffix, ignoreCase = true)
        }?.let { return it.key to it.value }
        return null
    }

    // -------------------------------------------------------------------------
    // Parsing & Helper Utilities
    // -------------------------------------------------------------------------

    private fun parsePromptCard(obj: JSONObject): PromptCard? {
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) return null
        val card = PromptCard(
            id = id,
            label = obj.optString("label", ""),
            mainPrompt = obj.optString("mainPrompt", ""),
            negativePrompt = obj.optString("negativePrompt", ""),
            thumbnailUri = obj.optString("thumbnailUri", "").let { if (it.isNotEmpty()) Uri.parse(it) else null },
            category = obj.optString("category", "未分類").ifEmpty { "未分類" },
            useIndividualRandomizer = obj.optBoolean("useIndividualRandomizer", false),
            randomizerProbability = obj.optInt("randomizerProbability", 50)
        )
        val tagsArr = obj.optJSONArray("appliedTags")
        if (tagsArr != null) {
            for (j in 0 until tagsArr.length()) {
                val tag = tagsArr.optString(j, "")
                if (tag.isNotEmpty()) card.appliedTags.add(tag)
            }
        }
        return card
    }

    private fun parsePreset(obj: JSONObject): Preset? {
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) return null
        val statesMap = LinkedHashMap<String, Int>()
        val statesJson = obj.optJSONObject("activePromptStates")
        if (statesJson != null) {
            val keys = statesJson.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                statesMap[k] = statesJson.optInt(k, 1)
            }
        }
        val randomCats = LinkedHashSet<String>()
        val randomArr = obj.optJSONArray("randomEnabledCategories")
        if (randomArr != null) {
            for (j in 0 until randomArr.length()) {
                val c = randomArr.optString(j, "")
                if (c.isNotEmpty()) randomCats.add(c)
            }
        }
        val parsedCfg = if (obj.has("cfgScale") && !obj.isNull("cfgScale")) {
            BuilderGenSettingPolicy.sanitizeCfgScale(
                obj.optDouble("cfgScale", BuilderGenSettingPolicy.DEFAULT_CFG_SCALE.toDouble()).toFloat()
            )
        } else null
        val parsedSeed = if (obj.has("seedLock") && !obj.isNull("seedLock")) {
            obj.optLong("seedLock", -1L).takeIf { it >= 0L }
        } else null
        val parsedBaseNeg = if (obj.has("baseNegativePrompt") && !obj.isNull("baseNegativePrompt")) {
            obj.optString("baseNegativePrompt", "")
        } else null

        return Preset(
            id = id,
            name = obj.optString("name", ""),
            category = obj.optString("category", "未分類").ifEmpty { "未分類" },
            activePromptStates = statesMap,
            width = obj.optInt("width", 1024),
            height = obj.optInt("height", 1024),
            steps = obj.optInt("steps", 28),
            batchCount = obj.optInt("batchCount", 1),
            sampler = obj.optString("sampler", "Euler a"),
            randomEnabledCategories = randomCats,
            thumbnailUri = obj.optString("thumbnailUri", "").let { if (it.isNotEmpty()) Uri.parse(it) else null },
            applyGenSettings = obj.optBoolean("applyGenSettings", true),
            baseModelName = obj.optString("baseModelName", "").ifBlank { null },
            cfgScale = parsedCfg,
            seedLock = parsedSeed,
            baseNegativePrompt = parsedBaseNeg
        )
    }

    private fun pickBestThumbnailUri(app: Context, primary: Uri?, fallback: Uri?): Uri? {
        if (primary != null && canOpenUri(app, primary)) return primary
        if (fallback != null && canOpenUri(app, fallback)) return fallback
        return primary ?: fallback
    }

    private fun canOpenUri(app: Context, uri: Uri?): Boolean {
        if (uri == null) return false
        return try {
            when (uri.scheme?.lowercase()) {
                "file" -> {
                    val f = uri.path?.let { File(it) }
                    f != null && f.isFile && f.length() > 0L
                }
                "http", "https" -> true
                else -> app.contentResolver.openInputStream(uri)?.use { true } ?: false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readUriBytes(app: Context, uri: Uri): ByteArray? {
        return try {
            when (uri.scheme?.lowercase()) {
                "file" -> uri.path?.let { File(it) }?.takeIf { it.isFile }?.readBytes()
                else -> app.contentResolver.openInputStream(uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var n: Int
                    while (input.read(buf).also { n = it } >= 0) {
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractSafeName(uri: Uri): String {
        val raw = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() } ?: "thumb_${uri.toString().hashCode()}.jpg"
        return sanitizeFileName(raw)
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|\s]+"""), "_").takeLast(96).ifBlank { "thumb.jpg" }

    private fun guessMime(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> "image/jpeg"
    }

    private fun sha256Prefix(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun computeCardHash(card: PromptCard): String {
        val tags = card.appliedTags.sorted().joinToString(",")
        return listOf(
            card.label,
            card.mainPrompt,
            card.negativePrompt,
            card.thumbnailUri?.toString() ?: "",
            card.category,
            card.useIndividualRandomizer.toString(),
            card.randomizerProbability.toString(),
            tags
        ).joinToString("\u001F").hashCode().toString()
    }

    private fun computePresetHash(preset: Preset): String {
        val states = preset.activePromptStates.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
        val rands = preset.randomEnabledCategories.sorted().joinToString(",")
        return listOf(
            preset.name,
            preset.category,
            states,
            preset.width.toString(),
            preset.height.toString(),
            preset.steps.toString(),
            preset.batchCount.toString(),
            preset.sampler,
            rands,
            preset.thumbnailUri?.toString() ?: "",
            preset.applyGenSettings.toString(),
            preset.baseModelName ?: "",
            preset.cfgScale?.toString() ?: "",
            preset.seedLock?.toString() ?: "",
            preset.baseNegativePrompt ?: ""
        ).joinToString("\u001F").hashCode().toString()
    }

    private fun buildCardsStateSignature(
        cards: List<PromptCard>,
        catOrder: List<String>,
        selectionLevels: Map<String, Int>,
        randomCats: Set<String>,
        includedIds: Set<String>,
        cardColorConfigs: Map<String, CardColorPolicy.ColorConfig> = emptyMap(),
        cardWeightOverrides: Map<String, Double> = emptyMap()
    ): String = buildString {
        append(catOrder.joinToString(","))
        append('|')
        append(selectionLevels.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" })
        append('|')
        append(randomCats.sorted().joinToString(","))
        append('|')
        append(includedIds.sorted().joinToString(","))
        append('|')
        append(CardColorPolicy.fingerprintMap(cardColorConfigs))
        append('|')
        append(CardWeightPolicy.fingerprintMap(cardWeightOverrides))
        append('|')
        cards.forEach { append(it.id).append('=').append(computeCardHash(it)).append(';') }
    }

    private fun buildPresetsStateSignature(
        presets: List<Preset>,
        catOrder: List<String>
    ): String = buildString {
        append(catOrder.joinToString(","))
        append('|')
        presets.forEach { append(it.id).append('=').append(computePresetHash(it)).append(';') }
    }

    private fun hasAnyDirty(app: Context): Boolean {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_DIRTY_CARDS, false) || prefs.getBoolean(KEY_DIRTY_PRESETS, false)
    }

    private fun pruneTombstones(map: MutableMap<String, Long>, nowMs: Long): MutableMap<String, Long> {
        val cutoff = nowMs - TOMBSTONE_RETENTION_MS
        val out = LinkedHashMap<String, Long>()
        map.forEach { (id, ts) -> if (ts >= cutoff) out[id] = ts }
        return out
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(arr.optString(i, ""))
        }
        return out
    }

    private fun parseStringMap(raw: String?): MutableMap<String, String> {
        if (raw.isNullOrBlank()) return LinkedHashMap()
        return parseStringMap(runCatching { JSONObject(raw) }.getOrNull())
    }

    private fun parseStringMap(obj: JSONObject?): MutableMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (obj == null) return out
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.optString(k, "")
        }
        return out
    }

    private fun parseLongMap(raw: String?): MutableMap<String, Long> {
        if (raw.isNullOrBlank()) return LinkedHashMap()
        return parseLongMap(runCatching { JSONObject(raw) }.getOrNull())
    }

    private fun parseLongMap(obj: JSONObject?): MutableMap<String, Long> {
        val out = LinkedHashMap<String, Long>()
        if (obj == null) return out
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.optLong(k, 0L)
        }
        return out
    }

    private fun toJsonObjectString(map: Map<String, String>): JSONObject {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        return obj
    }

    private fun toJsonObjectLong(map: Map<String, Long>): JSONObject {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        return obj
    }

    private fun mapToStringJson(map: Map<String, String>): String = toJsonObjectString(map).toString()

    private fun mapToLongJson(map: Map<String, Long>): String = toJsonObjectLong(map).toString()

    data class RemotePromptCardsSummary(
        val cardCount: Int,
        val cardHashes: Map<String, String>,
        val cardLabels: Map<String, String>,
        val modifiedTimeMs: Long = 0L,
        val updatedAtMs: Long = 0L
    )

    fun computeLocalCardsSummary(context: Context): RemotePromptCardsSummary {
        val app = context.applicationContext
        if (PromptCardManager.promptCards.isEmpty()) {
            PromptCardManager.loadCards(app)
        }
        val hashes = LinkedHashMap<String, String>()
        val labels = LinkedHashMap<String, String>()
        synchronized(PromptCardManager) {
            for (c in PromptCardManager.promptCards) {
                hashes[c.id] = computeCardHash(c)
                labels[c.id] = c.label
            }
        }
        return RemotePromptCardsSummary(
            cardCount = hashes.size,
            cardHashes = hashes,
            cardLabels = labels
        )
    }

    suspend fun fetchRemotePromptCardsSummary(context: Context): RemotePromptCardsSummary? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext null
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext null

        runCatching {
            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                val accessToken = session.accessToken
                val folders = resolveFolders(app, accessToken, rootFolder.first, rootFolder.second)
                    ?: return@withValidSession null
                val builderFiles = GoogleDriveClient.listFolderFileMetaDirect(accessToken, folders.first)
                val cardsMeta = builderFiles
                    .filter { it.name.equals(FILE_PROMPT_CARDS, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }
                    ?: return@withValidSession null
                val rawJson = GoogleDriveClient.downloadFileTextDirect(accessToken, cardsMeta.id)
                if (rawJson.isNullOrBlank()) return@withValidSession null
                val root = JSONObject(rawJson)
                val arr = root.optJSONArray("cards") ?: return@withValidSession null
                val hashes = LinkedHashMap<String, String>()
                val labels = LinkedHashMap<String, String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val card = parsePromptCard(obj) ?: continue
                    hashes[card.id] = computeCardHash(card)
                    labels[card.id] = card.label
                }
                RemotePromptCardsSummary(
                    cardCount = hashes.size,
                    cardHashes = hashes,
                    cardLabels = labels,
                    modifiedTimeMs = cardsMeta.modifiedTimeMs,
                    updatedAtMs = root.optLong("updated_at_ms", cardsMeta.modifiedTimeMs)
                )
            }
        }.getOrNull()
    }

    suspend fun pullCardsFromCloudForVisualSync(
        context: Context,
        merge: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext false
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext false

        syncMutex.withLock {
            runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val accessToken = session.accessToken
                    val folders = resolveFolders(app, accessToken, rootFolder.first, rootFolder.second)
                        ?: return@withValidSession false
                    val builderFiles = GoogleDriveClient.listFolderFileMetaDirect(accessToken, folders.first)
                    val cardsMeta = builderFiles
                        .filter { it.name.equals(FILE_PROMPT_CARDS, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs }
                        ?: return@withValidSession false
                    val rawJson = GoogleDriveClient.downloadFileTextDirect(accessToken, cardsMeta.id)
                    if (rawJson.isNullOrBlank()) return@withValidSession false

                    if (merge) {
                        mergeAndApplyRemoteCards(app, rawJson, preferRemoteOnTie = true)
                    } else {
                        applyRemoteCardsOverwrite(app, rawJson)
                    }
                    val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    prefs.edit()
                        .putLong(KEY_MOD_CARDS, cardsMeta.modifiedTimeMs)
                        .putBoolean(KEY_DIRTY_CARDS, false)
                        .apply()
                    if (!folders.second.isNullOrBlank()) {
                        runCatching { restoreMissingThumbnailsDirect(app, accessToken, folders.second!!) }
                    }
                    lastAutoPullAtMs = System.currentTimeMillis()
                    true
                }
            }.getOrDefault(false)
        }
    }

    suspend fun pushCardsToCloudForVisualSync(
        context: Context,
        mergeFirst: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext false
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext false

        syncMutex.withLock {
            runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val accessToken = session.accessToken
                    val folders = resolveFolders(app, accessToken, rootFolder.first, rootFolder.second)
                        ?: return@withValidSession false
                    val builderFolderId = folders.first
                    val thumbsFolderId = folders.second
                    val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

                    if (mergeFirst) {
                        val remoteMeta = runCatching {
                            GoogleDriveClient.listFolderFileMetaDirect(accessToken, builderFolderId)
                                .filter { it.name.equals(FILE_PROMPT_CARDS, ignoreCase = true) }
                                .maxByOrNull { it.modifiedTimeMs }
                        }.getOrNull()
                        if (remoteMeta != null) {
                            val remoteText = runCatching {
                                GoogleDriveClient.downloadFileTextDirect(accessToken, remoteMeta.id)
                            }.getOrNull()
                            if (!remoteText.isNullOrBlank()) {
                                mergeAndApplyRemoteCards(app, remoteText, preferRemoteOnTie = true)
                            }
                        }
                    }

                    if (!thumbsFolderId.isNullOrBlank()) {
                        val remoteThumbs = runCatching {
                            GoogleDriveClient.listFolderFilesDirect(accessToken, thumbsFolderId).toMutableMap()
                        }.getOrElse { mutableMapOf() }
                        runCatching { uploadMissingCardThumbnails(app, accessToken, thumbsFolderId, remoteThumbs) }
                        if (mergeFirst) {
                            runCatching { restoreMissingThumbnailsDirect(app, accessToken, thumbsFolderId) }
                        }
                    }

                    val payload = exportPromptCardsJson(app).toByteArray(Charsets.UTF_8)
                    TerminalBridgeEngine.uploadOrOverwrite(
                        accessToken = accessToken,
                        folderId = builderFolderId,
                        fileName = FILE_PROMPT_CARDS,
                        mimeType = "application/json",
                        bytes = payload
                    )
                    val modMs = fetchFileModTimeMs(accessToken, builderFolderId, FILE_PROMPT_CARDS)
                    prefs.edit()
                        .putBoolean(KEY_DIRTY_CARDS, false)
                        .putLong(KEY_MOD_CARDS, modMs)
                        .apply()
                    lastAutoPullAtMs = System.currentTimeMillis()
                    true
                }
            }.getOrDefault(false)
        }
    }

    private fun applyRemoteCardsOverwrite(app: Context, rawJson: String): Boolean {
        val remoteRoot = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        val remoteCardsArr = remoteRoot.optJSONArray("cards") ?: return false
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()

        val remoteUpdatedAt = parseLongMap(remoteRoot.optJSONObject("card_updated_at"))
        val remoteDeletedAt = pruneTombstones(parseLongMap(remoteRoot.optJSONObject("deleted_card_ids")), now)
        val remoteThumbNames = parseStringMap(remoteRoot.optJSONObject("thumbnail_cloud_names"))
        val remoteSelectionUpdatedAt = remoteRoot.optLong("selection_updated_at_ms", remoteRoot.optLong("updated_at_ms", 0L))

        val remoteCards = ArrayList<PromptCard>(remoteCardsArr.length())
        for (i in 0 until remoteCardsArr.length()) {
            val obj = remoteCardsArr.optJSONObject(i) ?: continue
            val card = parsePromptCard(obj) ?: continue
            val cardUpd = obj.optLong("updatedAt", 0L)
            if (cardUpd > (remoteUpdatedAt[card.id] ?: 0L)) {
                remoteUpdatedAt[card.id] = cardUpd
            }
            val thumbName = obj.optString("thumbnailCloudName", "").trim()
            if (thumbName.isNotEmpty()) {
                remoteThumbNames[card.id] = thumbName
            }
            remoteCards.add(card)
        }

        val remoteCats = parseStringList(remoteRoot.optJSONArray("category_order")).toMutableList()
        for (c in remoteCards) {
            if (!remoteCats.contains(c.category)) remoteCats.add(c.category)
        }
        if (remoteCats.isEmpty()) remoteCats.add("未分類")

        val survivingIds = remoteCards.mapTo(HashSet()) { it.id }
        val newSelectionLevels = LinkedHashMap<String, Int>()
        val levelsObj = remoteRoot.optJSONObject("selection_levels")
        if (levelsObj != null) {
            val keys = levelsObj.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val lv = levelsObj.optInt(id, 0)
                if (lv > 0 && id in survivingIds) newSelectionLevels[id] = lv
            }
        }
        val newRandomCategories = LinkedHashSet<String>()
        parseStringList(remoteRoot.optJSONArray("random_categories")).forEach {
            if (it.isNotBlank()) newRandomCategories.add(it)
        }
        val newRandomizerIncluded = LinkedHashSet<String>()
        parseStringList(remoteRoot.optJSONArray("randomizer_included_ids")).forEach {
            if (it in survivingIds) newRandomizerIncluded.add(it)
        }
        val newCardColorConfigs = LinkedHashMap<String, CardColorPolicy.ColorConfig>()
        CardColorPolicy.parseConfigMap(remoteRoot.optJSONObject("card_color_configs")).forEach { (id, cfg) ->
            if (id in survivingIds) newCardColorConfigs[id] = cfg
        }
        val newCardWeightOverrides = LinkedHashMap<String, Double>()
        CardWeightPolicy.parseWeightMap(remoteRoot.optJSONObject("card_weight_overrides")).forEach { (id, w) ->
            if (id in survivingIds) newCardWeightOverrides[id] = w
        }

        isApplyingRemote = true
        try {
            synchronized(PromptCardManager) {
                val localById = PromptCardManager.promptCards.associateBy { it.id }
                val finalCards = remoteCards.map { remote ->
                    val local = localById[remote.id]
                    val resolvedThumb = pickBestThumbnailUri(app, remote.thumbnailUri, local?.thumbnailUri)
                    remote.copy(
                        thumbnailUri = resolvedThumb,
                        appliedTags = remote.appliedTags.toMutableSet()
                    )
                }
                PromptCardManager.promptCards.clear()
                PromptCardManager.promptCards.addAll(finalCards)
                PromptCardManager.categoryOrder.clear()
                PromptCardManager.categoryOrder.addAll(remoteCats)
                PromptCardManager.selectionLevels.clear()
                PromptCardManager.selectionLevels.putAll(newSelectionLevels)
                PromptCardManager.randomEnabledCategories.clear()
                PromptCardManager.randomEnabledCategories.addAll(newRandomCategories)
                PromptCardManager.randomizerIncludedIds.clear()
                PromptCardManager.randomizerIncludedIds.addAll(newRandomizerIncluded)
                PromptCardManager.cardColorConfigs.clear()
                PromptCardManager.cardColorConfigs.putAll(newCardColorConfigs)
                PromptCardManager.cardWeightOverrides.clear()
                PromptCardManager.cardWeightOverrides.putAll(newCardWeightOverrides)
                PromptCardManager.saveCards(app)

                val newHashes = finalCards.associate { it.id to computeCardHash(it) }
                prefs.edit()
                    .putString(KEY_CARD_HASHES, mapToStringJson(newHashes))
                    .putString(KEY_CARD_UPDATED_AT, mapToLongJson(remoteUpdatedAt))
                    .putString(KEY_DELETED_CARD_IDS, mapToLongJson(remoteDeletedAt))
                    .putString(KEY_CARD_THUMB_NAMES, mapToStringJson(remoteThumbNames))
                    .putLong(KEY_SELECTION_UPDATED_AT, remoteSelectionUpdatedAt)
                    .apply()
            }
        } finally {
            isApplyingRemote = false
        }
        return true
    }
}
