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
import java.io.File

/**
 * AIキャラチャット向けの軽量リアルタイム同期＆Driveライブストリーム中継マネージャー。
 *
 * - バックグラウンド常駐ポーリングは一切行わず、イベント駆動（画面起動・手動更新・送信/編集時のデバウンスPush）で動作する。
 * - 巨大な user_data_latest.json とは独立した3ファイル軽量レーンを使用:
 *   1) user data/chat/chat_sessions_latest.json : 会話ツリー・分岐・サジェスト・画像紐付け
 *   2) user data/chat/chat_config_latest.json   : ユーザーペルソナ・システム指示書・返信サジェスト設定
 *   3) user data/tags/tags_latest.json          : キャラ/衣装/場所/ストーリー等のタグ指示書
 * - さらに AI 生成中のみ user data/chat/chat_live_stream.json へ約1.5秒間隔で中継し、
 *   別端末で同じイラスト/セッションを開いている（または更新ボタン押下時）にリアルタイム受信できる。
 */
object ChatRealtimeCloudSync {

    private const val TAG = "ChatRealtimeCloudSync"

    private const val PREFS_NAME = "chat_realtime_sync_prefs"
    private const val KEY_CHAT_FOLDER_ID = "chat_folder_id"
    private const val KEY_TAGS_FOLDER_ID = "tags_folder_id"
    private const val KEY_LIVE_STREAM_FILE_ID = "live_stream_file_id"

    private const val KEY_MOD_SESSIONS = "mod_ms_chat_sessions"
    private const val KEY_MOD_CONFIG = "mod_ms_chat_config"
    private const val KEY_MOD_TAGS = "mod_ms_tags"

    private const val KEY_DIRTY_SESSIONS = "dirty_chat_sessions"
    private const val KEY_DIRTY_CONFIG = "dirty_chat_config"
    private const val KEY_DIRTY_CONFIG_KEYS = "dirty_chat_config_keys"
    private const val KEY_DIRTY_TAGS = "dirty_tags"
    private const val DIRTY_KEY_ALL = "*"

    private const val FILE_CHAT_SESSIONS = "chat_sessions_latest.json"
    private const val FILE_CHAT_CONFIG = "chat_config_latest.json"
    private const val FILE_TAGS_LATEST = "tags_latest.json"
    private const val FILE_LIVE_STREAM = "chat_live_stream.json"

    private const val PREFS_PERSONA = "user_persona_prefs"
    private const val PREFS_SETTINGS = "settings"

    private const val PUSH_DEBOUNCE_MS = 3_000L
    private const val AUTO_PULL_COOLDOWN_MS = 8_000L
    private const val LIVE_STREAM_THROTTLE_MS = 1_500L
    const val LIVE_STREAM_STALE_MS = 15_000L
    const val LIVE_WATCH_POLL_MS = 1_500L

    private val PERSONA_STRING_KEYS = listOf(
        "personas_list",
        "active_persona_id",
        "persona_categories",
        "persona_pool"
    )

    private val CHAT_SETTINGS_STRING_KEYS = listOf(
        "ai_system_prompt",
        "chat_suggest_instruction",
        "chat_suggest_custom_instructions",
        "chat_suggest_profiles",
        "chat_suggest_active_profile_id",
        "chat_first_user_line_target_lengths",
        ModelFavorites.SYNC_KEY,
        PachinkoSGamePolicy.CONFIG_SYNC_KEY,
        ChatUiPresetManager.PREF_ACTIVE_PRESET_ID,
        ChatUiPresetManager.PREF_OVERRIDES_JSON
    ) + ChatRichTextFormatter.PACHINKO_SYNC_STRING_KEYS + ChatSuggestionRetry.RETRY_SYNC_STRING_KEYS

    private val CHAT_SETTINGS_BOOLEAN_KEYS = listOf(
        "chat_suggest_reply"
    ) + ChatRichTextFormatter.PACHINKO_SYNC_BOOLEAN_KEYS

    private val CHAT_SETTINGS_INT_KEYS = listOf(
        ChatReplyLengthPolicy.PREF_KEY
    )

    private const val ALBUM_INDEX_PREFIX = "last_index_for_album_"

    val WATCHED_SETTINGS_KEYS: Set<String> =
        (CHAT_SETTINGS_STRING_KEYS + CHAT_SETTINGS_BOOLEAN_KEYS + CHAT_SETTINGS_INT_KEYS).toSet()

    fun isWatchedSettingsKey(key: String?): Boolean {
        if (key.isNullOrBlank()) return false
        return key in WATCHED_SETTINGS_KEYS || key.startsWith(ALBUM_INDEX_PREFIX)
    }

    val WATCHED_PERSONA_KEYS: Set<String> = PERSONA_STRING_KEYS.toSet()

    data class LiveStreamState(
        val status: String, // "streaming", "done", "error"
        val sessionId: String,
        val imageFileName: String,
        val nodeId: String,
        val parentId: String,
        val modelName: String,
        val reasoningText: String,
        val text: String,
        val updatedAtMs: Long,
        val senderDeviceId: String
    ) {
        fun isFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
            status == "streaming" && updatedAtMs > 0L && (nowMs - updatedAtMs) in -60_000L..LIVE_STREAM_STALE_MS
    }

    data class SyncPullResult(
        val sessionsUpdated: Boolean = false,
        val configUpdated: Boolean = false,
        val tagsUpdated: Boolean = false,
        val pushedCount: Int = 0,
        val liveStream: LiveStreamState? = null,
        val skippedByCooldown: Boolean = false,
        val errorMessage: String? = null
    ) {
        val anyUpdated: Boolean get() = sessionsUpdated || configUpdated || tagsUpdated
    }

    data class RemoteChatSessionsSummary(
        val sessionCount: Int,
        val sessionIds: Set<String>,
        val modifiedTimeMs: Long,
        val rawJson: String
    )

    /** リモート反映中はローカル変更検知による逆流Pushを抑止する */
    @Volatile
    var isApplyingRemote: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val livePublishMutex = Mutex()

    @Volatile
    private var pushDebounceJob: Job? = null

    @Volatile
    private var livePublishJob: Job? = null

    @Volatile
    private var lastAutoPullAtMs: Long = 0L

    @Volatile
    private var lastLivePublishAtMs: Long = 0L

    @Volatile
    private var globalSettingsObserverInstalled: Boolean = false

    // SharedPreferences は WeakReference でリスナーを保持するため、object の強参照フィールドに保持する
    private var globalSettingsListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun installGlobalSettingsObserver(context: Context) {
        if (globalSettingsObserverInstalled) return
        val app = context.applicationContext
        synchronized(this) {
            if (globalSettingsObserverInstalled) return
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (!isApplyingRemote && isWatchedSettingsKey(key)) {
                    schedulePushConfig(app, changedKey = key)
                }
            }
            globalSettingsListener = listener
            app.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(listener)
            globalSettingsObserverInstalled = true
        }
    }

    // -------------------------------------------------------------------------
    // Public Dirty / Push Scheduling API
    // -------------------------------------------------------------------------

    fun schedulePushSessions(context: Context, immediate: Boolean = false) {
        if (isApplyingRemote) return
        val app = context.applicationContext
        markDirtyFlag(app, KEY_DIRTY_SESSIONS, true)
        scheduleDebouncedPush(app, immediate)
    }

    fun schedulePushConfig(context: Context, immediate: Boolean = false, changedKey: String? = null) {
        if (isApplyingRemote) return
        val app = context.applicationContext
        recordDirtyConfigKey(app, changedKey ?: DIRTY_KEY_ALL)
        markDirtyFlag(app, KEY_DIRTY_CONFIG, true)
        scheduleDebouncedPush(app, immediate)
    }

    fun schedulePushTags(context: Context, immediate: Boolean = false) {
        if (isApplyingRemote) return
        val app = context.applicationContext
        markDirtyFlag(app, KEY_DIRTY_TAGS, true)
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
    // Pull on Open / Manual Refresh
    // -------------------------------------------------------------------------

    suspend fun syncNow(
        context: Context,
        force: Boolean = false
    ): SyncPullResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (!force && (now - lastAutoPullAtMs) < AUTO_PULL_COOLDOWN_MS) {
            return@withContext SyncPullResult(skippedByCooldown = true)
        }

        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            return@withContext SyncPullResult(errorMessage = "Drive同期が未設定です")
        }
        val rootFolder = DriveRootResolver.getRootFolder(app)
            ?: return@withContext SyncPullResult(errorMessage = "Driveルートフォルダが未設定です")

        syncMutex.withLock {
            runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val accessToken = session.accessToken
                    val (chatFolderId, tagsFolderId) = resolveFolders(
                        app, accessToken, rootFolder.first, rootFolder.second
                    ) ?: return@withValidSession SyncPullResult(errorMessage = "user dataフォルダが見つかりません")

                    // 1. まず未送信のローカル変更があれば先にPushして上書き事故を防ぐ
                    val pushedCount = pushDirtyWithFolders(app, accessToken, chatFolderId, tagsFolderId)

                    // 2. chat/ と tags/ のメタデータを並列で軽量チェック
                    val (chatFiles, tagsFiles) = coroutineScope {
                        val chatDeferred = async {
                            GoogleDriveClient.listFolderFileMetaDirect(accessToken, chatFolderId)
                        }
                        val tagsDeferred = async {
                            GoogleDriveClient.listFolderFileMetaDirect(accessToken, tagsFolderId)
                        }
                        chatDeferred.await() to tagsDeferred.await()
                    }

                    val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val sessionsMeta = chatFiles
                        .filter { it.name.equals(FILE_CHAT_SESSIONS, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs }
                    val configMeta = chatFiles
                        .filter { it.name.equals(FILE_CHAT_CONFIG, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs }
                    val liveMeta = chatFiles
                        .filter { it.name.equals(FILE_LIVE_STREAM, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs }
                    val tagsMeta = tagsFiles
                        .filter { it.name.equals(FILE_TAGS_LATEST, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs }

                    if (liveMeta != null) {
                        prefs.edit().putString(KEY_LIVE_STREAM_FILE_ID, liveMeta.id).apply()
                    }

                    val localSessionsMod = prefs.getLong(KEY_MOD_SESSIONS, 0L)
                    val localConfigMod = prefs.getLong(KEY_MOD_CONFIG, 0L)
                    val localTagsMod = prefs.getLong(KEY_MOD_TAGS, 0L)

                    val needSessions = sessionsMeta != null && shouldPull(sessionsMeta.modifiedTimeMs, localSessionsMod, force)
                    val needConfig = configMeta != null && shouldPull(configMeta.modifiedTimeMs, localConfigMod, force)
                    val needTags = tagsMeta != null && shouldPull(tagsMeta.modifiedTimeMs, localTagsMod, force)
                    val needLive = liveMeta != null && (System.currentTimeMillis() - liveMeta.modifiedTimeMs) <= 60_000L

                    // 3. 更新があるファイルだけを並列ダウンロード
                    val (sessionsText, configText, tagsText, liveText) = coroutineScope {
                        val sDef = if (needSessions) async {
                            runCatching { GoogleDriveClient.downloadFileTextDirect(accessToken, sessionsMeta!!.id) }.getOrNull()
                        } else null
                        val cDef = if (needConfig) async {
                            runCatching { GoogleDriveClient.downloadFileTextDirect(accessToken, configMeta!!.id) }.getOrNull()
                        } else null
                        val tDef = if (needTags) async {
                            runCatching { GoogleDriveClient.downloadFileTextDirect(accessToken, tagsMeta!!.id) }.getOrNull()
                        } else null
                        val lDef = if (needLive) async {
                            runCatching { GoogleDriveClient.downloadFileTextDirect(accessToken, liveMeta!!.id) }.getOrNull()
                        } else null
                        Quadruple(sDef?.await(), cDef?.await(), tDef?.await(), lDef?.await())
                    }

                    var sessionsUpdated = false
                    var configUpdated = false
                    var tagsUpdated = false

                    if (!sessionsText.isNullOrBlank() && sessionsMeta != null) {
                        sessionsUpdated = applyChatSessionsJson(app, sessionsText)
                        if (sessionsUpdated) {
                            prefs.edit().putLong(KEY_MOD_SESSIONS, sessionsMeta.modifiedTimeMs).apply()
                        }
                    }

                    if (!configText.isNullOrBlank() && configMeta != null) {
                        configUpdated = applyChatConfigJson(app, configText)
                        if (configUpdated) {
                            prefs.edit().putLong(KEY_MOD_CONFIG, configMeta.modifiedTimeMs).apply()
                        }
                    }

                    if (!tagsText.isNullOrBlank() && tagsMeta != null) {
                        tagsUpdated = applyTagsLatestJson(app, tagsText)
                        if (tagsUpdated) {
                            prefs.edit().putLong(KEY_MOD_TAGS, tagsMeta.modifiedTimeMs).apply()
                        }
                    }

                    val liveState = liveText?.let { parseLiveStreamState(it) }
                    lastAutoPullAtMs = System.currentTimeMillis()

                    SyncPullResult(
                        sessionsUpdated = sessionsUpdated,
                        configUpdated = configUpdated,
                        tagsUpdated = tagsUpdated,
                        pushedCount = pushedCount,
                        liveStream = liveState
                    )
                }
            }.getOrElse { e ->
                Log.w(TAG, "syncNow failed: ${e.message}", e)
                SyncPullResult(errorMessage = e.message ?: "同期エラー")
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
    // Live Stream Relay (Sender & Receiver)
    // -------------------------------------------------------------------------

    fun canonicalImageFileName(imageUri: String?): String {
        if (imageUri.isNullOrBlank()) return ""
        return runCatching {
            DeviceProfileStore.canonicalCropKey(Uri.parse(imageUri))
        }.getOrDefault("")
    }

    fun matchesLiveStreamTarget(
        context: Context,
        state: LiveStreamState?,
        currentSessionId: String?,
        currentImageUri: String?
    ): Boolean {
        if (state == null) return false
        val myDeviceId = DeviceProfileStore.getDeviceId(context)
        if (state.senderDeviceId.isNotBlank() && state.senderDeviceId == myDeviceId) return false
        if (!state.isFresh()) return false
        if (!currentSessionId.isNullOrBlank() && state.sessionId == currentSessionId) return true
        val myFileName = canonicalImageFileName(currentImageUri)
        if (myFileName.isNotBlank() && state.imageFileName.equals(myFileName, ignoreCase = true)) {
            return true
        }
        return false
    }

    fun publishLiveStreamChunk(
        context: Context,
        sessionId: String,
        imageUri: String?,
        aiNode: ChatNode,
        status: String = "streaming",
        force: Boolean = false
    ) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (!force) {
            if ((now - lastLivePublishAtMs) < LIVE_STREAM_THROTTLE_MS) return
            if (livePublishJob?.isActive == true) return
        } else {
            livePublishJob?.cancel()
        }
        lastLivePublishAtMs = now

        val payloadObj = JSONObject().apply {
            put("version", 1)
            put("status", status)
            put("sessionId", sessionId)
            put("imageFileName", canonicalImageFileName(imageUri))
            put("nodeId", aiNode.id)
            put("parentId", aiNode.parentId ?: "")
            put("modelName", aiNode.modelName ?: "")
            put("reasoningText", aiNode.reasoningText ?: "")
            put("text", aiNode.text)
            put("updatedAtMs", now)
            put("senderDeviceId", DeviceProfileStore.getDeviceId(app))
        }
        val bytes = payloadObj.toString().toByteArray(Charsets.UTF_8)

        livePublishJob = scope.launch {
            livePublishMutex.withLock {
                runCatching {
                    val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
                    if (webAppUrl.isBlank() || token.isBlank()) return@runCatching
                    val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@runCatching
                    DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                        val (chatFolderId, _) = resolveFolders(
                            app, session.accessToken, rootFolder.first, rootFolder.second
                        ) ?: return@withValidSession
                        TerminalBridgeEngine.uploadOrOverwrite(
                            accessToken = session.accessToken,
                            folderId = chatFolderId,
                            fileName = FILE_LIVE_STREAM,
                            mimeType = "application/json",
                            bytes = bytes
                        )
                    }
                }.onFailure { e ->
                    Log.d(TAG, "Live stream publish skipped: ${e.message}")
                }
            }
        }
    }

    fun finishLiveStream(
        context: Context,
        sessionId: String,
        imageUri: String?,
        aiNode: ChatNode,
        status: String = "done"
    ) {
        publishLiveStreamChunk(
            context = context,
            sessionId = sessionId,
            imageUri = imageUri,
            aiNode = aiNode,
            status = status,
            force = true
        )
    }

    suspend fun fetchLiveStreamState(context: Context): LiveStreamState? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext null
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext null

        runCatching {
            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                val accessToken = session.accessToken
                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                var fileId = prefs.getString(KEY_LIVE_STREAM_FILE_ID, null)?.takeIf { it.isNotBlank() }

                if (fileId != null) {
                    val directText = runCatching {
                        GoogleDriveClient.downloadFileTextDirect(accessToken, fileId!!)
                    }.getOrNull()
                    if (!directText.isNullOrBlank()) {
                        return@withValidSession parseLiveStreamState(directText)
                    }
                    // ファイルIDが無効化されていたら再検索
                    fileId = null
                    prefs.edit().remove(KEY_LIVE_STREAM_FILE_ID).apply()
                }

                val (chatFolderId, _) = resolveFolders(
                    app, accessToken, rootFolder.first, rootFolder.second
                ) ?: return@withValidSession null

                val meta = GoogleDriveClient.listFolderFileMetaDirect(accessToken, chatFolderId)
                    .filter { it.name.equals(FILE_LIVE_STREAM, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }
                    ?: return@withValidSession null

                prefs.edit().putString(KEY_LIVE_STREAM_FILE_ID, meta.id).apply()
                val text = GoogleDriveClient.downloadFileTextDirect(accessToken, meta.id)
                if (text.isBlank()) null else parseLiveStreamState(text)
            }
        }.getOrNull()
    }

    private fun parseLiveStreamState(rawJson: String): LiveStreamState? {
        return runCatching {
            val obj = JSONObject(rawJson)
            LiveStreamState(
                status = obj.optString("status", ""),
                sessionId = obj.optString("sessionId", ""),
                imageFileName = obj.optString("imageFileName", ""),
                nodeId = obj.optString("nodeId", ""),
                parentId = obj.optString("parentId", ""),
                modelName = obj.optString("modelName", ""),
                reasoningText = obj.optString("reasoningText", ""),
                text = obj.optString("text", ""),
                updatedAtMs = obj.optLong("updatedAtMs", 0L),
                senderDeviceId = obj.optString("senderDeviceId", "")
            )
        }.getOrNull()
    }

    // -------------------------------------------------------------------------
    // Internal Push Helpers
    // -------------------------------------------------------------------------

    private suspend fun pushDirtyLocked(app: Context): Int {
        if (!hasAnyDirty(app)) return 0
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return 0
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return 0

        return DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val (chatFolderId, tagsFolderId) = resolveFolders(
                app, session.accessToken, rootFolder.first, rootFolder.second
            ) ?: return@withValidSession 0
            pushDirtyWithFolders(app, session.accessToken, chatFolderId, tagsFolderId)
        }
    }

    private suspend fun pushDirtyWithFolders(
        app: Context,
        accessToken: String,
        chatFolderId: String,
        tagsFolderId: String
    ): Int {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dirtySessions = prefs.getBoolean(KEY_DIRTY_SESSIONS, false)
        val dirtyConfig = prefs.getBoolean(KEY_DIRTY_CONFIG, false)
        val dirtyTags = prefs.getBoolean(KEY_DIRTY_TAGS, false)
        if (!dirtySessions && !dirtyConfig && !dirtyTags) return 0

        var pushed = 0

        if (dirtySessions) {
            // 安全ガード: クラウド側に自分の最終同期より新しい更新があれば、上書き前に非破壊マージする
            val localKnownMod = prefs.getLong(KEY_MOD_SESSIONS, 0L)
            val remoteMeta = runCatching {
                GoogleDriveClient.listFolderFileMetaDirect(accessToken, chatFolderId)
                    .filter { it.name.equals(FILE_CHAT_SESSIONS, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }
            }.getOrNull()
            if (remoteMeta != null && remoteMeta.modifiedTimeMs > localKnownMod + 2_000L) {
                val remoteText = runCatching {
                    GoogleDriveClient.downloadFileTextDirect(accessToken, remoteMeta.id)
                }.getOrNull()
                if (!remoteText.isNullOrBlank()) {
                    applyChatSessionsJson(app, remoteText, replaceAll = false)
                }
            }
            val sessionsBytes = exportChatSessionsJson(app).toByteArray(Charsets.UTF_8)
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = chatFolderId,
                fileName = FILE_CHAT_SESSIONS,
                mimeType = "application/json",
                bytes = sessionsBytes
            )
            val modMs = fetchFileModTimeMs(accessToken, chatFolderId, FILE_CHAT_SESSIONS)
            prefs.edit()
                .putBoolean(KEY_DIRTY_SESSIONS, false)
                .putLong(KEY_MOD_SESSIONS, modMs)
                .apply()
            pushed++
        }

        if (dirtyConfig) {
            // 安全ガード: クラウド側に自分の最終同期より新しい設定（または未知キー）があれば、
            // Push 前にダウンロードして変更キーだけを非破壊マージする
            val localKnownMod = prefs.getLong(KEY_MOD_CONFIG, 0L)
            val dirtyKeys = loadDirtyConfigKeys(app)
            val remoteMeta = runCatching {
                GoogleDriveClient.listFolderFileMetaDirect(accessToken, chatFolderId)
                    .filter { it.name.equals(FILE_CHAT_CONFIG, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }
            }.getOrNull()
            val remoteText = if (remoteMeta != null && (localKnownMod <= 0L || remoteMeta.modifiedTimeMs > localKnownMod + 2_000L)) {
                runCatching {
                    GoogleDriveClient.downloadFileTextDirect(accessToken, remoteMeta.id)
                }.getOrNull()
            } else {
                null
            }
            val localJson = exportChatConfigJson(app)
            val finalJson = if (!remoteText.isNullOrBlank()) {
                val merged = mergeChatConfigJson(localJson, remoteText, dirtyKeys)
                // マージ結果（リモート側の他キー更新）をローカルにも反映しておく
                applyChatConfigJson(app, merged)
                merged
            } else {
                localJson
            }
            val configBytes = finalJson.toByteArray(Charsets.UTF_8)
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = chatFolderId,
                fileName = FILE_CHAT_CONFIG,
                mimeType = "application/json",
                bytes = configBytes
            )
            val modMs = fetchFileModTimeMs(accessToken, chatFolderId, FILE_CHAT_CONFIG)
            prefs.edit()
                .putBoolean(KEY_DIRTY_CONFIG, false)
                .remove(KEY_DIRTY_CONFIG_KEYS)
                .putLong(KEY_MOD_CONFIG, modMs)
                .apply()
            pushed++
        }

        if (dirtyTags) {
            // 安全ガード: クラウド側に新しいタグ・指示書があれば、上書き前に非破壊マージして消失を防ぐ
            val localKnownMod = prefs.getLong(KEY_MOD_TAGS, 0L)
            val remoteMeta = runCatching {
                GoogleDriveClient.listFolderFileMetaDirect(accessToken, tagsFolderId)
                    .filter { it.name.equals(FILE_TAGS_LATEST, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs }
            }.getOrNull()
            if (remoteMeta != null && remoteMeta.modifiedTimeMs > localKnownMod + 2_000L) {
                val remoteText = runCatching {
                    GoogleDriveClient.downloadFileTextDirect(accessToken, remoteMeta.id)
                }.getOrNull()
                if (!remoteText.isNullOrBlank()) {
                    applyTagsLatestJson(app, remoteText, replaceAll = false)
                }
            }
            val tagsBytes = exportTagsLatestJson(app).toByteArray(Charsets.UTF_8)
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = accessToken,
                folderId = tagsFolderId,
                fileName = FILE_TAGS_LATEST,
                mimeType = "application/json",
                bytes = tagsBytes
            )
            val modMs = fetchFileModTimeMs(accessToken, tagsFolderId, FILE_TAGS_LATEST)
            prefs.edit()
                .putBoolean(KEY_DIRTY_TAGS, false)
                .putLong(KEY_MOD_TAGS, modMs)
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
    ): Pair<String, String>? {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedChat = prefs.getString(KEY_CHAT_FOLDER_ID, null)?.takeIf { it.isNotBlank() }
        val cachedTags = prefs.getString(KEY_TAGS_FOLDER_ID, null)?.takeIf { it.isNotBlank() }
        if (cachedChat != null && cachedTags != null) {
            return cachedChat to cachedTags
        }

        val layout = DriveRootResolver.resolveLayoutCached(app, accessToken, rootFolderId, rootFolderName)
        val userDataFolderId = layout.userDataFolderId?.takeIf { it.isNotBlank() } ?: return null

        val chatId = cachedChat ?: GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = userDataFolderId,
            defaultName = "chat",
            aliasNames = listOf("chat", "Chat")
        )
        val tagsId = cachedTags ?: GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = userDataFolderId,
            defaultName = "tags",
            aliasNames = listOf("tags", "Tags")
        )

        prefs.edit()
            .putString(KEY_CHAT_FOLDER_ID, chatId)
            .putString(KEY_TAGS_FOLDER_ID, tagsId)
            .apply()
        return chatId to tagsId
    }

    // -------------------------------------------------------------------------
    // Export / Import Serializers
    // -------------------------------------------------------------------------

    private fun exportChatSessionsJson(app: Context): String {
        val dir = File(app.filesDir, "chat_sessions")
        val rootObj = JSONObject()
        if (dir.exists() && dir.isDirectory) {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".json", ignoreCase = true)) {
                    val content = AtomicFiles.readUtf8(file)
                    if (!content.isNullOrBlank()) {
                        rootObj.put(file.name, content)
                    }
                }
            }
        }
        return rootObj.toString()
    }

    private fun mergeChatIndexJson(localRaw: String?, remoteRaw: String): String {
        val mergedById = LinkedHashMap<String, JSONObject>()
        fun ingest(raw: String?) {
            if (raw.isNullOrBlank()) return
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isNotEmpty()) {
                    mergedById[id] = obj
                }
            }
        }
        ingest(localRaw)
        ingest(remoteRaw)
        val out = JSONArray()
        mergedById.values.forEach { out.put(it) }
        return out.toString()
    }

    private fun mergeChatLinksJson(localRaw: String?, remoteRaw: String): String {
        val localObj = runCatching { if (!localRaw.isNullOrBlank()) JSONObject(localRaw) else JSONObject() }
            .getOrDefault(JSONObject())
        val remoteObj = runCatching { JSONObject(remoteRaw) }.getOrNull() ?: return localObj.toString()

        // 端末間でURIパスが異なっても同一ファイル名の最新紐付けで上書きできるようファイル名索引を作る
        val remoteByFileName = HashMap<String, String>()
        val rKeys1 = remoteObj.keys()
        while (rKeys1.hasNext()) {
            val k = rKeys1.next()
            val v = if (remoteObj.isNull(k)) "" else remoteObj.optString(k, "").trim()
            if (v.isNotEmpty()) {
                val fn = canonicalImageFileName(k).lowercase()
                if (fn.isNotEmpty()) {
                    remoteByFileName[fn] = v
                }
            }
        }

        fun isLegacyTreeArtifactKey(key: String, rawObj: JSONObject): Boolean {
            if (key == "nodes" || key == "currentNodeId") return true
            val rawVal = rawObj.opt(key)
            return rawVal != null && rawVal !== JSONObject.NULL && rawVal !is String
        }

        val out = JSONObject()
        val lKeys = localObj.keys()
        while (lKeys.hasNext()) {
            val k = lKeys.next()
            if (isLegacyTreeArtifactKey(k, localObj)) continue
            val localVal = if (localObj.isNull(k)) "" else localObj.optString(k, "").trim()
            val fn = canonicalImageFileName(k).lowercase()
            val remoteOverride = if (fn.isNotEmpty()) remoteByFileName[fn] else null
            out.put(k, remoteOverride ?: localVal)
        }

        val rKeys2 = remoteObj.keys()
        while (rKeys2.hasNext()) {
            val k = rKeys2.next()
            if (isLegacyTreeArtifactKey(k, remoteObj)) continue
            val v = if (remoteObj.isNull(k)) "" else remoteObj.optString(k, "").trim()
            if (v.isNotEmpty() || !out.has(k)) {
                out.put(k, v)
            }
        }
        return out.toString()
    }

    private fun mergeChatTreeJson(localRaw: String?, remoteRaw: String): String {
        if (localRaw.isNullOrBlank()) return remoteRaw
        val localObj = runCatching { JSONObject(localRaw) }.getOrNull() ?: return remoteRaw
        val remoteObj = runCatching { JSONObject(remoteRaw) }.getOrNull() ?: return localRaw
        val localNodes = localObj.optJSONObject("nodes") ?: JSONObject()
        val remoteNodes = remoteObj.optJSONObject("nodes") ?: JSONObject()
        val localCount = localNodes.length()
        val remoteCount = remoteNodes.length()
        val mergedNodes = JSONObject()
        val lk = localNodes.keys()
        while (lk.hasNext()) {
            val id = lk.next()
            mergedNodes.put(id, localNodes.get(id))
        }
        val rk = remoteNodes.keys()
        while (rk.hasNext()) {
            val id = rk.next()
            if (!mergedNodes.has(id) || remoteCount >= localCount) {
                mergedNodes.put(id, remoteNodes.get(id))
            }
        }
        val currentNodeId = if (localCount > remoteCount) {
            localObj.optString("currentNodeId", remoteObj.optString("currentNodeId", ""))
        } else {
            remoteObj.optString("currentNodeId", localObj.optString("currentNodeId", ""))
        }
        return JSONObject().apply {
            put("nodes", mergedNodes)
            put("currentNodeId", currentNodeId)
        }.toString()
    }

    private fun applyChatSessionsJson(app: Context, rawJson: String, replaceAll: Boolean = false): Boolean {
        val rootObj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        val dir = File(app.filesDir, "chat_sessions")
        if (!dir.exists()) dir.mkdirs()

        isApplyingRemote = true
        return try {
            val remoteFileNames = HashSet<String>()
            var written = 0
            val keys = rootObj.keys()
            while (keys.hasNext()) {
                val fileName = keys.next()
                if (!fileName.endsWith(".json", ignoreCase = true) || fileName.contains('/') || fileName.contains("..")) {
                    continue
                }
                remoteFileNames.add(fileName)
                val content = rootObj.optString(fileName, "")
                if (content.isBlank()) continue
                val targetFile = File(dir, fileName)
                val finalContent = if (replaceAll || !targetFile.exists()) {
                    content
                } else {
                    val localRaw = runCatching { targetFile.readText(Charsets.UTF_8) }.getOrNull()
                    when {
                        fileName.equals("sessions_index.json", ignoreCase = true) ||
                            fileName.equals("chat_index.json", ignoreCase = true) ->
                            mergeChatIndexJson(localRaw, content)
                        fileName.equals("image_links.json", ignoreCase = true) ||
                            fileName.equals("chat_links.json", ignoreCase = true) ->
                            mergeChatLinksJson(localRaw, content)
                        else ->
                            mergeChatTreeJson(localRaw, content)
                    }
                }
                AtomicFiles.writeUtf8(targetFile, finalContent)
                written++
            }
            if (replaceAll) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".json", ignoreCase = true) && f.name !in remoteFileNames) {
                        runCatching { f.delete() }
                    }
                }
            }
            if (written > 0 || replaceAll) {
                ChatSessionManager.invalidateLinksCache()
                syncChatLinksToDataManager(app, dir)
            }
            written > 0
        } finally {
            isApplyingRemote = false
        }
    }

    private fun exportChatConfigJson(app: Context): String {
        val personaPrefs = app.getSharedPreferences(PREFS_PERSONA, Context.MODE_PRIVATE)
        val settingsPrefs = app.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)

        val personaObj = JSONObject()
        for (key in PERSONA_STRING_KEYS) {
            if (personaPrefs.contains(key)) {
                val value = personaPrefs.getString(key, null)
                if (value != null) personaObj.put(key, value) else personaObj.put(key, JSONObject.NULL)
            }
        }

        val chatSettingsObj = JSONObject()
        for (key in CHAT_SETTINGS_STRING_KEYS) {
            if (settingsPrefs.contains(key)) {
                val value = settingsPrefs.getString(key, null)
                if (value != null) chatSettingsObj.put(key, value) else chatSettingsObj.put(key, JSONObject.NULL)
            }
        }
        for (key in CHAT_SETTINGS_BOOLEAN_KEYS) {
            if (settingsPrefs.contains(key)) {
                chatSettingsObj.put(key, settingsPrefs.getBoolean(key, true))
            }
        }
        for (key in CHAT_SETTINGS_INT_KEYS) {
            if (settingsPrefs.contains(key)) {
                chatSettingsObj.put(key, settingsPrefs.getInt(key, 0))
            }
        }

        val setCurrentImagesObj = exportSetCurrentImagesJson(app, settingsPrefs)

        return JSONObject().apply {
            put("version", 1)
            put("updatedAtMs", System.currentTimeMillis())
            put("deviceId", DeviceProfileStore.getDeviceId(app))
            put("user_persona_prefs", personaObj)
            put("chat_settings", chatSettingsObj)
            put("set_current_images", setCurrentImagesObj)
        }.toString()
    }

    private fun exportSetCurrentImagesJson(
        app: Context,
        settingsPrefs: android.content.SharedPreferences
    ): JSONObject {
        val out = JSONObject()
        runCatching {
            if (!DataManager.isLoaded) {
                DataManager.loadData(app)
            }
            val imagesSnapshot = synchronized(DataManager) { DataManager.allImages.toList() }
            val setsSnapshot = synchronized(DataManager) { DataManager.imageSetList.toList() }
            for (set in setsSnapshot) {
                val prefKey = "$ALBUM_INDEX_PREFIX${set.name}"
                if (!settingsPrefs.contains(prefKey)) continue
                val filtered = set.filterImages(imagesSnapshot).filter { it.isActive }
                if (filtered.isEmpty()) continue
                val idx = settingsPrefs.getInt(prefKey, -1)
                if (idx !in filtered.indices) continue
                val fileName = canonicalImageFileName(filtered[idx].uri.toString())
                if (fileName.isNotEmpty()) {
                    out.put(set.name, fileName)
                }
            }
        }
        return out
    }

    private fun syncChatLinksToDataManager(app: Context, chatDir: File) {
        runCatching {
            val primaryLinksFile = File(chatDir, "image_links.json")
            val linksFile = if (primaryLinksFile.exists()) primaryLinksFile else File(chatDir, "chat_links.json")
            val raw = AtomicFiles.readUtf8(linksFile) ?: return
            val linksObj = JSONObject(raw)
            val byFileName = HashMap<String, String>()
            val keys = linksObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val chatId = if (linksObj.isNull(k)) "" else linksObj.optString(k, "").trim()
                if (chatId.isEmpty()) continue
                val fn = canonicalImageFileName(k).lowercase()
                if (fn.isNotEmpty()) {
                    byFileName[fn] = chatId
                }
            }
            if (byFileName.isEmpty()) return
            if (!DataManager.isLoaded) {
                DataManager.loadData(app)
            }
            var updated = false
            synchronized(DataManager) {
                for (entry in DataManager.allImages) {
                    val fn = canonicalImageFileName(entry.uri.toString()).lowercase()
                    val remoteChatId = byFileName[fn] ?: continue
                    if (entry.linkedChatId != remoteChatId) {
                        entry.linkedChatId = remoteChatId
                        updated = true
                    }
                }
            }
            if (updated) {
                DataManager.saveDataAsync(app, createBackup = false)
            }
        }
    }

    private fun applyChatConfigJson(app: Context, rawJson: String): Boolean {
        val rootObj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        isApplyingRemote = true
        return try {
            var changed = false

            val personaObj = rootObj.optJSONObject("user_persona_prefs")
            if (personaObj != null) {
                val editor = app.getSharedPreferences(PREFS_PERSONA, Context.MODE_PRIVATE).edit()
                for (key in PERSONA_STRING_KEYS) {
                    if (personaObj.has(key)) {
                        if (personaObj.isNull(key)) {
                            editor.remove(key)
                        } else {
                            editor.putString(key, personaObj.optString(key, ""))
                        }
                        changed = true
                    }
                }
                editor.commit()
                UserPersonaManager.loadPersonas(app)
            }

            val chatSettingsObj = rootObj.optJSONObject("chat_settings")
            if (chatSettingsObj != null) {
                val editor = app.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE).edit()
                for (key in CHAT_SETTINGS_STRING_KEYS) {
                    if (chatSettingsObj.has(key)) {
                        if (chatSettingsObj.isNull(key)) {
                            editor.remove(key)
                        } else {
                            editor.putString(key, chatSettingsObj.optString(key, ""))
                        }
                        changed = true
                    }
                }
                for (key in CHAT_SETTINGS_BOOLEAN_KEYS) {
                    if (chatSettingsObj.has(key)) {
                        editor.putBoolean(key, chatSettingsObj.optBoolean(key, true))
                        changed = true
                    }
                }
                for (key in CHAT_SETTINGS_INT_KEYS) {
                    if (chatSettingsObj.has(key)) {
                        editor.putInt(key, chatSettingsObj.optInt(key, 0))
                        changed = true
                    }
                }
                editor.commit()
                ChatRichTextFormatter.loadPachinkoColors(app)
                if (chatSettingsObj.has(ModelFavorites.SYNC_KEY)) {
                    ModelFavorites.syncLegacyKeyFromSynced(
                        app.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
                    )
                }
            }

            val setImagesObj = rootObj.optJSONObject("set_current_images")
            if (setImagesObj != null && setImagesObj.length() > 0) {
                val setImagesChanged = applySetCurrentImagesJson(app, setImagesObj)
                if (setImagesChanged) {
                    changed = true
                    runCatching {
                        val broadcast = android.content.Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED")
                        broadcast.setPackage(app.packageName)
                        app.sendBroadcast(broadcast)
                    }
                }
            }

            changed
        } finally {
            isApplyingRemote = false
        }
    }

    private fun applySetCurrentImagesJson(app: Context, setImagesObj: JSONObject): Boolean {
        return runCatching {
            if (!DataManager.isLoaded) {
                DataManager.loadData(app)
            }
            val imagesSnapshot = synchronized(DataManager) { DataManager.allImages.toList() }
            val setsSnapshot = synchronized(DataManager) { DataManager.imageSetList.toList() }
            val settingsPrefs = app.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            val editor = settingsPrefs.edit()
            var anyChanged = false
            val keys = setImagesObj.keys()
            while (keys.hasNext()) {
                val setName = keys.next()
                val targetFileName = setImagesObj.optString(setName, "").trim()
                if (targetFileName.isEmpty()) continue
                val set = setsSnapshot.find { it.name == setName } ?: continue
                val filtered = set.filterImages(imagesSnapshot).filter { it.isActive }
                if (filtered.isEmpty()) continue
                val matchedIdx = filtered.indexOfFirst {
                    canonicalImageFileName(it.uri.toString()).equals(targetFileName, ignoreCase = true)
                }
                if (matchedIdx < 0) continue
                val prefKey = "$ALBUM_INDEX_PREFIX$setName"
                if (settingsPrefs.getInt(prefKey, -1) != matchedIdx) {
                    editor.putInt(prefKey, matchedIdx)
                    anyChanged = true
                }
            }
            if (anyChanged) {
                editor.commit()
            }
            anyChanged
        }.getOrDefault(false)
    }

    private fun exportTagsLatestJson(app: Context): String {
        TagManager.loadTags(app)
        return JSONObject().apply {
            val catsArr = JSONArray()
            synchronized(TagManager) {
                for (cat in TagManager.categories) {
                    catsArr.put(
                        JSONObject().apply {
                            put("name", cat.name)
                            put("tags", JSONArray(cat.tags))
                            if (!cat.parentCategoryName.isNullOrBlank()) {
                                put("parentCategoryName", cat.parentCategoryName)
                            }
                        }
                    )
                }
                put("categories", catsArr)

                val promptsObj = JSONObject()
                for ((tag, variants) in TagManager.tagPromptVariants) {
                    val vArr = JSONArray()
                    for (v in variants) {
                        vArr.put(
                            JSONObject().apply {
                                put("name", v.name)
                                put("text", v.text)
                            }
                        )
                    }
                    promptsObj.put(tag, vArr)
                }
                put("prompts", promptsObj)

                val remoteObj = JSONObject()
                for ((tag, rid) in TagManager.tagRemoteCardIds) {
                    remoteObj.put(tag, rid)
                }
                put("remote_ids", remoteObj)

                val impliedObj = JSONObject()
                for ((tag, set) in TagManager.impliedTagsMap) {
                    impliedObj.put(tag, JSONArray(set.toList()))
                }
                put("implied_tags", impliedObj)
            }
            put("timestamp", System.currentTimeMillis())
        }.toString()
    }

    private fun applyTagsLatestJson(app: Context, rawJson: String, replaceAll: Boolean = false): Boolean {
        val tagObj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        TagManager.loadTags(app)

        isApplyingRemote = true
        return try {
            synchronized(TagManager) {
                val catsArr = tagObj.optJSONArray("categories")
                if (catsArr != null) {
                    val newCats = ArrayList<TagCategory>(catsArr.length())
                    for (i in 0 until catsArr.length()) {
                        val cObj = catsArr.optJSONObject(i) ?: continue
                        val name = cObj.optString("name", "").trim()
                        if (name.isEmpty()) continue
                        val tagsArr = cObj.optJSONArray("tags")
                        val tagList = mutableListOf<String>()
                        if (tagsArr != null) {
                            for (j in 0 until tagsArr.length()) {
                                val t = tagsArr.optString(j, "").trim()
                                if (t.isNotEmpty() && t !in tagList) {
                                    tagList.add(t)
                                }
                            }
                        }
                        val cat = TagCategory(name, tagList)
                        val parentName = cObj.optString("parentCategoryName", "").trim()
                        if (parentName.isNotEmpty()) {
                            cat.parentCategoryName = parentName
                        }
                        newCats.add(cat)
                    }
                    if (newCats.isNotEmpty()) {
                        if (replaceAll) {
                            TagManager.categories.clear()
                            TagManager.categories.addAll(newCats)
                        } else {
                            // 非破壊マージ: 端末ローカルのみのカテゴリ・タグも消さずに残す
                            val byName = LinkedHashMap<String, TagCategory>()
                            for (c in newCats) {
                                byName[c.name] = c
                            }
                            for (localCat in TagManager.categories) {
                                val existing = byName[localCat.name]
                                if (existing != null) {
                                    for (t in localCat.tags) {
                                        if (t !in existing.tags) {
                                            existing.tags.add(t)
                                        }
                                    }
                                } else {
                                    byName[localCat.name] = TagCategory(
                                        localCat.name,
                                        localCat.tags.toMutableList()
                                    ).apply { parentCategoryName = localCat.parentCategoryName }
                                }
                            }
                            TagManager.categories.clear()
                            TagManager.categories.addAll(byName.values)
                        }
                    }
                }

                val promptsObj = tagObj.optJSONObject("prompts")
                if (promptsObj != null) {
                    if (replaceAll) {
                        TagManager.tagPromptVariants.clear()
                    }
                    val keys = promptsObj.keys()
                    while (keys.hasNext()) {
                        val tag = keys.next()
                        val rawVal = promptsObj.opt(tag) ?: continue
                        val incomingList = mutableListOf<TagPromptVariant>()
                        when (rawVal) {
                            is JSONArray -> {
                                for (i in 0 until rawVal.length()) {
                                    val vObj = rawVal.optJSONObject(i) ?: continue
                                    val vName = vObj.optString("name", "").trim().ifEmpty { "オリジナル" }
                                    val vText = vObj.optString("text", "")
                                    incomingList.add(TagPromptVariant(vName, vText))
                                }
                            }
                            is String -> {
                                incomingList.add(TagPromptVariant("オリジナル", rawVal))
                            }
                        }
                        if (incomingList.isEmpty()) continue
                        if (replaceAll) {
                            TagManager.tagPromptVariants[tag] = incomingList
                        } else {
                            // 非破壊マージ: 指示書名（ネオン作成・オリジナル等）単位で和集合マージ
                            val existingList = TagManager.tagPromptVariants[tag]?.toMutableList() ?: mutableListOf()
                            for (inc in incomingList) {
                                val idx = existingList.indexOfFirst { it.name == inc.name }
                                if (idx >= 0) {
                                    if (inc.text.isNotBlank()) {
                                        existingList[idx] = inc
                                    }
                                } else {
                                    existingList.add(inc)
                                }
                            }
                            TagManager.tagPromptVariants[tag] = existingList
                        }
                    }
                }

                val remoteIdsObj = tagObj.optJSONObject("remote_ids")
                if (remoteIdsObj != null) {
                    TagManager.tagRemoteCardIds.clear()
                    val keys = remoteIdsObj.keys()
                    while (keys.hasNext()) {
                        val tag = keys.next()
                        val rid = remoteIdsObj.optString(tag, "").trim()
                        if (rid.isNotEmpty()) {
                            TagManager.tagRemoteCardIds[tag] = rid
                        }
                    }
                }

                val impliedObj = tagObj.optJSONObject("implied_tags")
                if (impliedObj != null) {
                    TagManager.impliedTagsMap.clear()
                    val keys = impliedObj.keys()
                    while (keys.hasNext()) {
                        val tag = keys.next()
                        val arr = impliedObj.optJSONArray(tag) ?: continue
                        val set = LinkedHashSet<String>()
                        for (i in 0 until arr.length()) {
                            val t = arr.optString(i, "").trim()
                            if (t.isNotEmpty()) set.add(t)
                        }
                        if (set.isNotEmpty()) {
                            TagManager.impliedTagsMap[tag] = set
                        }
                    }
                }

                TagManager.saveTags(app, recordLocalEdit = false)
            }
            true
        } finally {
            isApplyingRemote = false
        }
    }

    // -------------------------------------------------------------------------
    // Small Helpers
    // -------------------------------------------------------------------------

    private fun recordDirtyConfigKey(app: Context, key: String) {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = prefs.getStringSet(KEY_DIRTY_CONFIG_KEYS, emptySet()).orEmpty().toMutableSet()
        next.add(key)
        prefs.edit().putStringSet(KEY_DIRTY_CONFIG_KEYS, next).apply()
    }

    private fun loadDirtyConfigKeys(app: Context): Set<String> {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_DIRTY_CONFIG_KEYS, emptySet()).orEmpty().toSet()
    }

    /**
     * ローカル設定JSONとクラウド側の新しい設定JSONをキー単位で非破壊マージする。
     * - dirtyKeys に個別キーが入っている場合は、その変更キーだけをローカル値で上書きし、
     *   触っていないキー（別端末の編集）や旧バージョンが知らない未知キーはクラウド側の値を保持する。
     * - dirtyKeys が空または "*" を含む場合は、ローカルにある既知キーを反映しつつ未知のクラウドキーを保持する。
     */
    internal fun mergeChatConfigJson(
        localJson: String,
        remoteJson: String?,
        dirtyKeys: Set<String>
    ): String {
        if (remoteJson.isNullOrBlank()) return localJson
        val localObj = runCatching { JSONObject(localJson) }.getOrNull() ?: return remoteJson
        val remoteObj = runCatching { JSONObject(remoteJson) }.getOrNull() ?: return localJson

        val isWildcard = dirtyKeys.isEmpty() || DIRTY_KEY_ALL in dirtyKeys
        val merged = JSONObject(remoteObj.toString())
        merged.put("version", localObj.optInt("version", remoteObj.optInt("version", 1)))
        merged.put("updatedAtMs", maxOf(localObj.optLong("updatedAtMs", 0L), remoteObj.optLong("updatedAtMs", 0L)))
        if (localObj.has("deviceId")) {
            merged.put("deviceId", localObj.optString("deviceId", ""))
        }

        // 1. user_persona_prefs: ペルソナ系が変更対象（ワイルドカード含む）の場合のみローカルをマージ
        val localPersona = localObj.optJSONObject("user_persona_prefs")
        val remotePersona = remoteObj.optJSONObject("user_persona_prefs")
        val personaDirty = isWildcard || dirtyKeys.any { it in WATCHED_PERSONA_KEYS }
        if (localPersona != null && personaDirty) {
            val outPersona = if (remotePersona != null) JSONObject(remotePersona.toString()) else JSONObject()
            val pk = localPersona.keys()
            while (pk.hasNext()) {
                val k = pk.next()
                if (isWildcard || k in dirtyKeys) {
                    outPersona.put(k, localPersona.get(k))
                }
            }
            merged.put("user_persona_prefs", outPersona)
        }

        // 2. chat_settings: 未知キーを保持しつつ、変更されたキーだけをローカル値で更新
        val localSettings = localObj.optJSONObject("chat_settings")
        val remoteSettings = remoteObj.optJSONObject("chat_settings")
        if (localSettings != null) {
            val outSettings = if (remoteSettings != null) JSONObject(remoteSettings.toString()) else JSONObject()
            val sk = localSettings.keys()
            while (sk.hasNext()) {
                val k = sk.next()
                if (isWildcard || k in dirtyKeys) {
                    outSettings.put(k, localSettings.get(k))
                }
            }
            merged.put("chat_settings", outSettings)
        }

        // 3. set_current_images: 変更されたアルバムのみローカル値で更新
        val localImages = localObj.optJSONObject("set_current_images")
        val remoteImages = remoteObj.optJSONObject("set_current_images")
        if (localImages != null) {
            val outImages = if (remoteImages != null) JSONObject(remoteImages.toString()) else JSONObject()
            val ik = localImages.keys()
            while (ik.hasNext()) {
                val setName = ik.next()
                if (isWildcard || "$ALBUM_INDEX_PREFIX$setName" in dirtyKeys) {
                    outImages.put(setName, localImages.get(setName))
                }
            }
            merged.put("set_current_images", outImages)
        }

        return merged.toString()
    }

    private fun markDirtyFlag(app: Context, key: String, dirty: Boolean) {
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(key, dirty)
            .apply()
    }

    private fun hasAnyDirty(app: Context): Boolean {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_DIRTY_SESSIONS, false) ||
            prefs.getBoolean(KEY_DIRTY_CONFIG, false) ||
            prefs.getBoolean(KEY_DIRTY_TAGS, false)
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    fun listLocalChatSessionIds(context: Context): Set<String> {
        val app = context.applicationContext
        val dir = File(app.filesDir, "chat_sessions")
        if (!dir.exists() || !dir.isDirectory) return emptySet()
        val ids = LinkedHashSet<String>()
        val indexFile = File(dir, "chat_index.json")
        if (indexFile.exists()) {
            val arr = runCatching { JSONArray(indexFile.readText(Charsets.UTF_8)) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val id = arr.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                    if (id.isNotEmpty()) ids.add(id)
                }
            }
        }
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".json", ignoreCase = true) &&
                !f.name.equals("chat_index.json", ignoreCase = true) &&
                !f.name.equals("chat_links.json", ignoreCase = true)
            ) {
                val id = f.name.removeSuffix(".json").removePrefix("chat_")
                if (id.isNotBlank()) ids.add(id)
            }
        }
        return ids
    }

    private fun extractSessionIdsFromBundleJson(rawJson: String): Set<String> {
        val rootObj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptySet()
        val ids = LinkedHashSet<String>()
        val idxStr = rootObj.optString("chat_index.json", "")
        if (idxStr.isNotBlank()) {
            val arr = runCatching { JSONArray(idxStr) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val id = arr.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                    if (id.isNotEmpty()) ids.add(id)
                }
            }
        }
        val keys = rootObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.endsWith(".json", ignoreCase = true) &&
                !k.equals("chat_index.json", ignoreCase = true) &&
                !k.equals("chat_links.json", ignoreCase = true)
            ) {
                val id = k.removeSuffix(".json").removePrefix("chat_")
                if (id.isNotBlank()) ids.add(id)
            }
        }
        return ids
    }

    suspend fun fetchRemoteChatSessionsSummary(context: Context): RemoteChatSessionsSummary? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext null
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext null
        runCatching {
            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                val (chatFolderId, _) = resolveFolders(
                    app, session.accessToken, rootFolder.first, rootFolder.second
                ) ?: return@withValidSession null
                val meta = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, chatFolderId)
                    .filter { it.name.equals(FILE_CHAT_SESSIONS, ignoreCase = true) }
                    .maxByOrNull { it.modifiedTimeMs } ?: return@withValidSession null
                val text = GoogleDriveClient.downloadFileTextDirect(session.accessToken, meta.id)
                if (text.isBlank()) return@withValidSession null
                val ids = extractSessionIdsFromBundleJson(text)
                RemoteChatSessionsSummary(
                    sessionCount = ids.size,
                    sessionIds = ids,
                    modifiedTimeMs = meta.modifiedTimeMs,
                    rawJson = text
                )
            }
        }.getOrNull()
    }

    suspend fun pullTagsFromCloud(context: Context, merge: Boolean): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext false
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext false
        syncMutex.withLock {
            runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val (_, tagsFolderId) = resolveFolders(
                        app, session.accessToken, rootFolder.first, rootFolder.second
                    ) ?: return@withValidSession false
                    val meta = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, tagsFolderId)
                        .filter { it.name.equals(FILE_TAGS_LATEST, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs } ?: return@withValidSession false
                    val text = GoogleDriveClient.downloadFileTextDirect(session.accessToken, meta.id)
                    if (text.isBlank()) return@withValidSession false
                    val ok = applyTagsLatestJson(app, text, replaceAll = !merge)
                    if (ok) {
                        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        prefs.edit()
                            .putBoolean(KEY_DIRTY_TAGS, false)
                            .putLong(KEY_MOD_TAGS, meta.modifiedTimeMs)
                            .apply()
                    }
                    ok
                }
            }.getOrDefault(false)
        }
    }

    suspend fun pushTagsToCloud(context: Context, mergeFirst: Boolean): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext false
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext false
        syncMutex.withLock {
            runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val (_, tagsFolderId) = resolveFolders(
                        app, session.accessToken, rootFolder.first, rootFolder.second
                    ) ?: return@withValidSession false
                    if (mergeFirst) {
                        val meta = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, tagsFolderId)
                            .filter { it.name.equals(FILE_TAGS_LATEST, ignoreCase = true) }
                            .maxByOrNull { it.modifiedTimeMs }
                        if (meta != null) {
                            val remoteText = runCatching {
                                GoogleDriveClient.downloadFileTextDirect(session.accessToken, meta.id)
                            }.getOrNull()
                            if (!remoteText.isNullOrBlank()) {
                                applyTagsLatestJson(app, remoteText, replaceAll = false)
                            }
                        }
                    }
                    val tagsBytes = exportTagsLatestJson(app).toByteArray(Charsets.UTF_8)
                    TerminalBridgeEngine.uploadOrOverwrite(
                        accessToken = session.accessToken,
                        folderId = tagsFolderId,
                        fileName = FILE_TAGS_LATEST,
                        mimeType = "application/json",
                        bytes = tagsBytes
                    )
                    val modMs = fetchFileModTimeMs(session.accessToken, tagsFolderId, FILE_TAGS_LATEST)
                    app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_DIRTY_TAGS, false)
                        .putLong(KEY_MOD_TAGS, modMs)
                        .apply()
                    true
                }
            }.getOrDefault(false)
        }
    }

    suspend fun pullChatSessionsFromCloud(context: Context, merge: Boolean): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext false
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext false
        syncMutex.withLock {
            runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val (chatFolderId, _) = resolveFolders(
                        app, session.accessToken, rootFolder.first, rootFolder.second
                    ) ?: return@withValidSession false
                    val meta = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, chatFolderId)
                        .filter { it.name.equals(FILE_CHAT_SESSIONS, ignoreCase = true) }
                        .maxByOrNull { it.modifiedTimeMs } ?: return@withValidSession false
                    val text = GoogleDriveClient.downloadFileTextDirect(session.accessToken, meta.id)
                    if (text.isBlank()) return@withValidSession false
                    val ok = applyChatSessionsJson(app, text, replaceAll = !merge)
                    if (ok) {
                        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                            .putBoolean(KEY_DIRTY_SESSIONS, false)
                            .putLong(KEY_MOD_SESSIONS, meta.modifiedTimeMs)
                            .apply()
                    }
                    ok
                }
            }.getOrDefault(false)
        }
    }

    suspend fun pushChatSessionsToCloud(context: Context, mergeFirst: Boolean): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) return@withContext false
        val rootFolder = DriveRootResolver.getRootFolder(app) ?: return@withContext false
        syncMutex.withLock {
            runCatching {
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    val (chatFolderId, _) = resolveFolders(
                        app, session.accessToken, rootFolder.first, rootFolder.second
                    ) ?: return@withValidSession false
                    if (mergeFirst) {
                        val meta = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, chatFolderId)
                            .filter { it.name.equals(FILE_CHAT_SESSIONS, ignoreCase = true) }
                            .maxByOrNull { it.modifiedTimeMs }
                        if (meta != null) {
                            val remoteText = runCatching {
                                GoogleDriveClient.downloadFileTextDirect(session.accessToken, meta.id)
                            }.getOrNull()
                            if (!remoteText.isNullOrBlank()) {
                                applyChatSessionsJson(app, remoteText, replaceAll = false)
                            }
                        }
                    }
                    val sessionsBytes = exportChatSessionsJson(app).toByteArray(Charsets.UTF_8)
                    TerminalBridgeEngine.uploadOrOverwrite(
                        accessToken = session.accessToken,
                        folderId = chatFolderId,
                        fileName = FILE_CHAT_SESSIONS,
                        mimeType = "application/json",
                        bytes = sessionsBytes
                    )
                    val modMs = fetchFileModTimeMs(session.accessToken, chatFolderId, FILE_CHAT_SESSIONS)
                    app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_DIRTY_SESSIONS, false)
                        .putLong(KEY_MOD_SESSIONS, modMs)
                        .apply()
                    true
                }
            }.getOrDefault(false)
        }
    }
}
