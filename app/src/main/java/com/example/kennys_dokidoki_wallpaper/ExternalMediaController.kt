package com.example.kennys_dokidoki_wallpaper

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.LruCache
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class ExternalMediaSessionInfo(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val artist: String,
    val album: String,
    val artwork: Bitmap?,
    val artworkKey: String,
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val playbackSpeed: Float,
    val lastUpdateElapsedMs: Long,
    val canSkipNext: Boolean,
    val canSkipPrevious: Boolean,
    val canSeek: Boolean
) {
    fun computeLivePositionMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        val base = positionMs.coerceAtLeast(0L)
        if (!isPlaying) {
            return if (durationMs > 0L) base.coerceAtMost(durationMs) else base
        }
        val elapsed = (nowElapsedMs - lastUpdateElapsedMs).coerceAtLeast(0L)
        val speed = if (playbackSpeed > 0.05f) playbackSpeed else 1.0f
        val computed = base + (elapsed * speed).toLong()
        return if (durationMs > 0L) computed.coerceIn(0L, durationMs) else computed.coerceAtLeast(0L)
    }
}

data class ExternalMediaState(
    val enabled: Boolean = true,
    val hasPermission: Boolean = false,
    val activeSession: ExternalMediaSessionInfo? = null,
    val availableSessions: List<ExternalMediaSessionInfo> = emptyList(),
    val preferLocalMode: Boolean = true,
    val tickNonce: Long = 0L
)

/**
 * Android 標準の NotificationListenerService。
 * MediaSessionManager.getActiveSessions(...) で Brave・YouTube・Spotify 等の
 * 再生中メディアセッションを検知・操作するために使用する。
 */
class ExternalMediaListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        ExternalMediaHub.onListenerConnected(applicationContext)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        ExternalMediaHub.onListenerDisconnected(applicationContext)
    }

    private fun isRelevantMediaNotification(sbn: StatusBarNotification?): Boolean {
        if (sbn == null || sbn.packageName == packageName) return false
        val notif = sbn.notification
        val isMedia = notif?.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true ||
            notif?.category == Notification.CATEGORY_TRANSPORT
        return isMedia || ExternalMediaHub.isTrackedPackage(sbn.packageName)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (isRelevantMediaNotification(sbn)) {
            ExternalMediaHub.scheduleRefresh(applicationContext)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (isRelevantMediaNotification(sbn)) {
            ExternalMediaHub.scheduleRefresh(applicationContext)
        }
    }
}

/**
 * 外部アプリ（Brave / YouTube / YouTube Music / Spotify 等）のメディアセッションを監視し、
 * ホーム画面・ロック画面の音楽壁紙プレーヤーからリアルタイム表示＆操作できるようにするハブ。
 */
object ExternalMediaHub {

    private const val PREFS_NAME = "external_media_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val MIC_PRE_PAUSE_WINDOW_MS = 2_500L
    private const val MANUAL_PAUSE_SUPPRESS_MS = 2_000L
    private const val MIC_RESUME_DELAY_MS = 650L
    private const val MIC_RESUME_TTL_MS = 180_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(ExternalMediaState())
    val state: StateFlow<ExternalMediaState> = _state.asStateFlow()

    private val _mediaSwitcherOpen = MutableStateFlow(false)
    val mediaSwitcherOpen: StateFlow<Boolean> = _mediaSwitcherOpen.asStateFlow()

    private var appContext: Context? = null
    private var sessionManager: MediaSessionManager? = null
    private var audioManager: AudioManager? = null
    private var sessionsListenerRegistered: Boolean = false
    private var recordingCallbackRegistered: Boolean = false
    private var isMicRecordingActive: Boolean = false
    private var pendingMicResumePkg: String? = null
    private var pendingMicResumeArmedAtMs: Long = 0L
    private var recentAutoPausedPkg: String? = null
    private var recentAutoPausedAtMs: Long = 0L
    private var lastManualPausePkg: String? = null
    private var lastManualPauseAtMs: Long = 0L
    private var selectedPackage: String? = null
    private var lastKnownPlayingPackages: Set<String> = emptySet()

    private data class CachedControllerMeta(
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val inlineBitmap: Bitmap?,
        val inlineSig: String?,
        val artUri: String?
    )

    private val trackedControllers = LinkedHashMap<String, MediaController>()
    private val controllerCallbacks = HashMap<String, MediaController.Callback>()
    private val preferredTokenByPkg = HashMap<String, MediaSession.Token>()
    private val cachedMetaByToken = HashMap<MediaSession.Token, CachedControllerMeta>()
    private val appLabelCache = HashMap<String, String>()

    @Volatile
    private var trackedPackagesSnapshot: Set<String> = emptySet()

    private val uriBitmapCache = object : LruCache<String, Bitmap>(8) {}
    private val inlineBitmapCache = object : LruCache<String, Bitmap>(8) {}
    private val pendingUriLoads = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var displayVisible: Boolean = true
    private var tickerJob: Job? = null
    private val refreshRunnable = Runnable {
        refreshPosted = false
        appContext?.let { refresh(it) }
    }
    @Volatile
    private var refreshPosted: Boolean = false

    fun isTrackedPackage(pkg: String?): Boolean {
        return pkg != null && trackedPackagesSnapshot.contains(pkg)
    }

    private val activeSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            mainHandler.post {
                val ctx = appContext ?: return@post
                syncControllers(ctx, controllers.orEmpty())
            }
        }

    private fun hasActiveMicRecording(configs: List<AudioRecordingConfiguration>?): Boolean {
        if (configs.isNullOrEmpty()) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            configs.any { !it.isClientSilenced }
        } else {
            true
        }
    }

    private val pendingMicResumeRunnable = Runnable {
        val pkg = pendingMicResumePkg ?: return@Runnable
        val armedAt = pendingMicResumeArmedAtMs
        pendingMicResumePkg = null
        pendingMicResumeArmedAtMs = 0L

        val now = SystemClock.elapsedRealtime()
        if (now - armedAt > MIC_RESUME_TTL_MS) {
            return@Runnable
        }
        val ctx = appContext ?: return@Runnable
        val am = audioManager ?: (ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager).also {
            audioManager = it
        }
        val stillRecording = isMicRecordingActive || runCatching {
            hasActiveMicRecording(am?.activeRecordingConfigurations)
        }.getOrDefault(false)
        if (stillRecording) {
            pendingMicResumePkg = pkg
            pendingMicResumeArmedAtMs = armedAt
            return@Runnable
        }
        val audioMode = am?.mode ?: AudioManager.MODE_NORMAL
        if (audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
        ) {
            return@Runnable
        }
        if (MusicPlayerController.state.value.isPlaying) {
            return@Runnable
        }
        val st = _state.value
        if (!st.enabled || !st.hasPermission || st.preferLocalMode || st.activeSession?.packageName != pkg) {
            return@Runnable
        }
        val controller = trackedControllers[pkg] ?: return@Runnable
        if (isControllerPlaying(controller)) {
            return@Runnable
        }
        if (am?.isMusicActive == true) {
            return@Runnable
        }
        MusicPlayerController.cancelPendingFocusResume(abandonStaleFocus = true)
        runCatching {
            controller.transportControls.play()
        }
        scheduleRefresh(ctx)
    }

    private val audioRecordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            val nowActive = hasActiveMicRecording(configs)
            val wasActive = isMicRecordingActive
            isMicRecordingActive = nowActive
            if (nowActive) {
                mainHandler.removeCallbacks(pendingMicResumeRunnable)
                if (!wasActive) {
                    armMicResumeIfNeeded()
                }
            } else if (wasActive && pendingMicResumePkg != null) {
                mainHandler.removeCallbacks(pendingMicResumeRunnable)
                mainHandler.postDelayed(pendingMicResumeRunnable, MIC_RESUME_DELAY_MS)
            }
        }
    }

    private fun armMicResumeIfNeeded() {
        val st = _state.value
        if (!st.enabled || !st.hasPermission || st.preferLocalMode) return
        if (MusicPlayerController.state.value.isPlaying) return
        val active = st.activeSession ?: return
        val pkg = active.packageName
        val now = SystemClock.elapsedRealtime()
        val manualPausedRecently = lastManualPausePkg == pkg &&
            (now - lastManualPauseAtMs) <= MANUAL_PAUSE_SUPPRESS_MS
        if (manualPausedRecently) return

        val controllerPlaying = trackedControllers[pkg]?.let { isControllerPlaying(it) } == true
        val pausedJustBeforeMic = recentAutoPausedPkg == pkg &&
            (now - recentAutoPausedAtMs) <= MIC_PRE_PAUSE_WINDOW_MS
        if (active.isPlaying || controllerPlaying || pausedJustBeforeMic) {
            pendingMicResumePkg = pkg
            pendingMicResumeArmedAtMs = now
        }
    }

    private fun clearPendingMicResume() {
        pendingMicResumePkg = null
        pendingMicResumeArmedAtMs = 0L
        mainHandler.removeCallbacks(pendingMicResumeRunnable)
    }

    private fun ensureRecordingCallbackRegistered(app: Context) {
        if (recordingCallbackRegistered) return
        val am = audioManager ?: (app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager).also {
            audioManager = it
        } ?: return
        runCatching {
            am.registerAudioRecordingCallback(audioRecordingCallback, mainHandler)
            recordingCallbackRegistered = true
            isMicRecordingActive = hasActiveMicRecording(am.activeRecordingConfigurations)
        }
    }

    private fun unregisterRecordingCallback() {
        clearPendingMicResume()
        isMicRecordingActive = false
        if (recordingCallbackRegistered) {
            runCatching {
                audioManager?.unregisterAudioRecordingCallback(audioRecordingCallback)
            }
            recordingCallbackRegistered = false
        }
    }

    fun isNotificationAccessEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        if (flat.isBlank()) {
            return false
        }
        val expected = ComponentName(context, ExternalMediaListenerService::class.java)
        val full = expected.flattenToString()
        val short = expected.flattenToShortString()
        return flat.split(':').any { token ->
            val trimmed = token.trim()
            trimmed.equals(full, ignoreCase = true) ||
                trimmed.equals(short, ignoreCase = true) ||
                ComponentName.unflattenFromString(trimmed) == expected
        }
    }

    fun openNotificationAccessSettings(context: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }

    fun isEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (!enabled) {
            selectedPackage = null
            closeMediaSwitcher()
        }
        _state.value = _state.value.copy(
            enabled = enabled,
            activeSession = if (enabled) _state.value.activeSession else null,
            preferLocalMode = if (enabled) _state.value.preferLocalMode else true
        )
        if (enabled) {
            ensureStarted(app)
            refresh(app)
        } else {
            unregisterRecordingCallback()
            stopTicker()
        }
    }

    /**
     * 壁紙の可視状態に連動して 1 秒シークバーティッカーの稼働を制御する（画面消灯・他アプリ全画面中の省電力対策）。
     */
    fun setDisplayVisible(visible: Boolean) {
        displayVisible = visible
        if (!visible) {
            stopTicker()
        } else {
            val st = _state.value
            if (st.enabled && st.activeSession?.isPlaying == true) {
                startTicker()
            }
        }
    }

    fun ensureStarted(context: Context) {
        val app = context.applicationContext
        appContext = app
        val enabled = isEnabled(app)
        val hasPerm = isNotificationAccessEnabled(app)
        if (_state.value.enabled != enabled || _state.value.hasPermission != hasPerm) {
            _state.value = _state.value.copy(enabled = enabled, hasPermission = hasPerm)
        }
        if (!hasPerm) {
            unregisterSessionListener()
            clearTrackedControllers()
            return
        }
        if (sessionManager == null) {
            sessionManager = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        }
        val mgr = sessionManager ?: return
        val component = ComponentName(app, ExternalMediaListenerService::class.java)
        if (!sessionsListenerRegistered) {
            runCatching {
                mgr.addOnActiveSessionsChangedListener(activeSessionsChangedListener, component, mainHandler)
                sessionsListenerRegistered = true
            }
        }
        if (enabled) {
            ensureRecordingCallbackRegistered(app)
        } else {
            unregisterRecordingCallback()
        }
        refresh(app)
    }

    fun onListenerConnected(context: Context) {
        mainHandler.post {
            ensureStarted(context)
        }
    }

    fun onListenerDisconnected(context: Context) {
        mainHandler.post {
            val hasPerm = isNotificationAccessEnabled(context)
            _state.value = _state.value.copy(hasPermission = hasPerm)
            if (!hasPerm) {
                unregisterSessionListener()
                clearTrackedControllers()
            }
        }
    }

    fun scheduleRefresh(context: Context) {
        val app = context.applicationContext
        appContext = app
        val delayMs = if (displayVisible) 350L else 1200L
        mainHandler.removeCallbacks(refreshRunnable)
        refreshPosted = true
        mainHandler.postDelayed(refreshRunnable, delayMs)
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        appContext = app
        val enabled = isEnabled(app)
        val hasPerm = isNotificationAccessEnabled(app)
        if (!hasPerm) {
            unregisterSessionListener()
            clearTrackedControllers()
            selectedPackage = null
            closeMediaSwitcher()
            _state.value = ExternalMediaState(
                enabled = enabled,
                hasPermission = false,
                activeSession = null,
                availableSessions = emptyList(),
                preferLocalMode = true
            )
            stopTicker()
            return
        }
        if (sessionManager == null) {
            sessionManager = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        }
        val mgr = sessionManager ?: return
        val component = ComponentName(app, ExternalMediaListenerService::class.java)
        if (!sessionsListenerRegistered) {
            runCatching {
                mgr.addOnActiveSessionsChangedListener(activeSessionsChangedListener, component, mainHandler)
                sessionsListenerRegistered = true
            }
        }
        if (enabled) {
            ensureRecordingCallbackRegistered(app)
        } else {
            unregisterRecordingCallback()
        }
        val controllers = runCatching {
            mgr.getActiveSessions(component)
        }.getOrNull() ?: return
        syncControllers(app, controllers)
    }

    /**
     * 現在のホーム画面／ロック画面壁紙で外部メディアを表示・操作すべきかどうかを返す。
     * LunarTune 自身が再生中のときは常に LunarTune を優先する。
     */
    fun shouldDisplayExternal(localState: MusicPlaybackState): Boolean {
        val st = _state.value
        if (!st.enabled || !st.hasPermission) return false
        if (st.activeSession == null) return false
        if (localState.isPlaying) return false
        if (st.preferLocalMode) return false
        return true
    }

    fun activeDisplaySession(localState: MusicPlaybackState): ExternalMediaSessionInfo? {
        return if (shouldDisplayExternal(localState)) _state.value.activeSession else null
    }

    /** Brave / YouTube などの外部アプリが現在メディアを再生中かどうかを返す */
    fun isAnyExternalPlaying(): Boolean {
        return _state.value.availableSessions.any { it.isPlaying }
    }

    fun togglePlayPause(): Boolean {
        val controller = resolveActiveController() ?: return false
        val activePkg = _state.value.activeSession?.packageName
        val st = controller.playbackState?.state ?: PlaybackState.STATE_NONE
        return runCatching {
            if (isPlayingPlaybackState(st)) {
                lastManualPausePkg = activePkg
                lastManualPauseAtMs = SystemClock.elapsedRealtime()
                recentAutoPausedPkg = null
                recentAutoPausedAtMs = 0L
                clearPendingMicResume()
                controller.transportControls.pause()
            } else {
                lastManualPausePkg = null
                lastManualPauseAtMs = 0L
                clearPendingMicResume()
                controller.transportControls.play()
            }
            true
        }.getOrDefault(false)
    }

    fun skipNext(): Boolean {
        val controller = resolveActiveController() ?: return false
        return runCatching {
            controller.transportControls.skipToNext()
            true
        }.getOrDefault(false)
    }

    fun skipPrevious(): Boolean {
        val controller = resolveActiveController() ?: return false
        return runCatching {
            controller.transportControls.skipToPrevious()
            true
        }.getOrDefault(false)
    }

    fun seekTo(positionMs: Long): Boolean {
        val controller = resolveActiveController() ?: return false
        return runCatching {
            controller.transportControls.seekTo(positionMs.coerceAtLeast(0L))
            appContext?.let { scheduleRefresh(it) }
            true
        }.getOrDefault(false)
    }

    /**
     * 左ボタン（ソース切替）タップ時:
     * 複数の外部アプリがあれば順に切り替え、最後に LunarTune（ローカル）へ戻る。
     */
    fun cycleSource(localState: MusicPlaybackState): String {
        clearPendingMicResume()
        val st = _state.value
        val sessions = st.availableSessions
        if (sessions.isEmpty()) {
            selectedPackage = null
            _state.value = st.copy(activeSession = null, preferLocalMode = true)
            stopTicker()
            return "LunarTune"
        }
        if (st.preferLocalMode || localState.isPlaying) {
            selectedPackage = sessions.first().packageName
            _state.value = st.copy(
                activeSession = sessions.first(),
                preferLocalMode = false
            )
            return sessions.first().appLabel
        }
        val currentPkg = st.activeSession?.packageName
        val idx = sessions.indexOfFirst { it.packageName == currentPkg }
        return if (idx in 0 until sessions.lastIndex) {
            val next = sessions[idx + 1]
            selectedPackage = next.packageName
            _state.value = st.copy(
                activeSession = next,
                preferLocalMode = false
            )
            next.appLabel
        } else {
            // 外部ソースを一巡したら LunarTune に戻る
            selectedPackage = null
            _state.value = st.copy(activeSession = null, preferLocalMode = true)
            stopTicker()
            "LunarTune"
        }
    }

    fun setMediaSwitcherOpen(open: Boolean) {
        if (_mediaSwitcherOpen.value != open) {
            _mediaSwitcherOpen.value = open
        }
    }

    fun toggleMediaSwitcher(): Boolean {
        val next = !_mediaSwitcherOpen.value
        _mediaSwitcherOpen.value = next
        return next
    }

    fun closeMediaSwitcher() {
        if (_mediaSwitcherOpen.value) {
            _mediaSwitcherOpen.value = false
        }
    }

    /** ドロップダウンから LunarTune（内蔵プレーヤー）を明示選択する */
    fun selectLocalSource() {
        clearPendingMicResume()
        selectedPackage = null
        val st = _state.value
        _state.value = st.copy(
            activeSession = null,
            preferLocalMode = true,
            tickNonce = st.tickNonce + 1L
        )
        stopTicker()
    }

    /** ドロップダウンから指定パッケージの外部メディアを明示選択する */
    fun selectExternalPackage(packageName: String): Boolean {
        clearPendingMicResume()
        val st = _state.value
        val target = st.availableSessions.firstOrNull { it.packageName == packageName } ?: return false
        selectedPackage = target.packageName
        _state.value = st.copy(
            activeSession = target,
            preferLocalMode = false,
            tickNonce = st.tickNonce + 1L
        )
        appContext?.let { scheduleRefresh(it) }
        return true
    }

    fun openActiveSourceApp(context: Context): Boolean {
        val controller = resolveActiveController()
        if (controller != null) {
            val pending = runCatching { controller.sessionActivity }.getOrNull()
            if (pending != null) {
                val sent = runCatching {
                    pending.send()
                    true
                }.getOrDefault(false)
                if (sent) return true
            }
        }
        val pkg = _state.value.activeSession?.packageName ?: return false
        val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    /**
     * MusicActivity や WallpaperDesigner から開く外部メディア連携設定ダイアログ。
     */
    fun showSettingsDialog(context: Context) {
        ensureStarted(context)
        val hasPerm = isNotificationAccessEnabled(context)
        val enabled = isEnabled(context)
        val sessions = _state.value.availableSessions
        val dp = context.resources.displayMetrics.density

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * dp).toInt(), (14 * dp).toInt(), (22 * dp).toInt(), (6 * dp).toInt())
        }

        val statusView = TextView(context).apply {
            textSize = 13.5f
            text = buildString {
                append("通知へのアクセス: ")
                append(if (hasPerm) "許可済み ✅" else "未許可 ⚠️")
                append("\n\nBrave・YouTube・Spotify などの他アプリで再生中のメディアを検知し、ホーム画面／ロック画面の音楽壁紙から直接表示・操作できます。")
                if (hasPerm) {
                    append("\n\n検知中の外部アプリ: ")
                    if (sessions.isEmpty()) {
                        append("なし（他アプリで再生すると自動で表示されます）")
                    } else {
                        append(sessions.joinToString(" / ") {
                            val icon = if (it.isPlaying) "▶" else "⏸"
                            "$icon ${it.appLabel}: ${it.title.ifBlank { "再生中" }}"
                        })
                    }
                } else {
                    append("\n\n下の「通知アクセス設定を開く」から LunarTerminal をONにするとすぐ使えるようになります。")
                }
            }
        }
        container.addView(statusView)

        val toggle = Switch(context).apply {
            text = "外部メディア自動連携を有効にする"
            isChecked = enabled
            setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
            setOnCheckedChangeListener { _, checked ->
                setEnabled(context, checked)
                Toast.makeText(
                    context,
                    if (checked) "外部メディア連携をONにしました" else "外部メディア連携をOFFにしました",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        container.addView(toggle)

        AppleMusicSettingsUi.showPopup(
            context = context,
            title = "外部メディア連携",
            subtitle = "Brave / YouTube / Spotify 等の再生連携",
            contentView = container,
            positiveLabel = "閉じる",
            neutralLabel = if (hasPerm) "通知アクセス設定" else "権限を開く",
            onNeutral = { dlg ->
                dlg.dismiss()
                openNotificationAccessSettings(context)
            }
        )
    }

    private fun resolveActiveController(): MediaController? {
        val pkg = _state.value.activeSession?.packageName ?: return null
        return trackedControllers[pkg]
    }

    private fun unregisterSessionListener() {
        unregisterRecordingCallback()
        if (sessionsListenerRegistered) {
            runCatching {
                sessionManager?.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
            }
            sessionsListenerRegistered = false
        }
    }

    private fun clearTrackedControllers() {
        for ((pkg, controller) in trackedControllers) {
            controllerCallbacks[pkg]?.let { cb ->
                runCatching { controller.unregisterCallback(cb) }
            }
        }
        trackedControllers.clear()
        controllerCallbacks.clear()
        cachedMetaByToken.clear()
        trackedPackagesSnapshot = emptySet()
    }

    private fun scoreController(pkg: String, c: MediaController): Int {
        val pbState = runCatching { c.playbackState?.state }.getOrNull() ?: PlaybackState.STATE_NONE
        val token = c.sessionToken
        val cachedTitle = cachedMetaByToken[token]?.title
        val title = if (cachedTitle != null) {
            cachedTitle
        } else {
            val meta = runCatching { c.metadata }.getOrNull()
            meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                ?.takeIf { it.isNotBlank() }
                ?: meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() }
                ?: ""
        }
        var score = 0
        if (isPlayingPlaybackState(pbState)) {
            score += 1000
        } else if (pbState == PlaybackState.STATE_PAUSED) {
            score += 60
        }
        if (title.isNotBlank()) {
            score += 200
        }
        if (preferredTokenByPkg[pkg] == token) {
            // 直前まで再生中だったセッションを最優先で維持（停止時に古い別曲へ戻るのを防ぐ）
            score += 160
        } else if (trackedControllers[pkg]?.sessionToken == token) {
            score += 90
        }
        return score
    }

    private fun syncControllers(context: Context, controllers: List<MediaController>) {
        val ownPkg = context.packageName
        val incomingByPkg = LinkedHashMap<String, MediaController>()
        val bestScoreByPkg = HashMap<String, Int>()
        for (c in controllers) {
            val pkg = runCatching { c.packageName }.getOrNull() ?: continue
            if (pkg == ownPkg) continue
            if (isControllerPlaying(c)) {
                preferredTokenByPkg[pkg] = c.sessionToken
            }
            val score = scoreController(pkg, c)
            val prevScore = bestScoreByPkg[pkg]
            if (prevScore == null || score > prevScore) {
                incomingByPkg[pkg] = c
                bestScoreByPkg[pkg] = score
            }
        }

        // 消えたコントローラのコールバック解除
        val removedPkgs = trackedControllers.keys.filter { it !in incomingByPkg.keys }
        for (pkg in removedPkgs) {
            val old = trackedControllers.remove(pkg)
            val cb = controllerCallbacks.remove(pkg)
            if (old != null) {
                cachedMetaByToken.remove(old.sessionToken)
                if (cb != null) {
                    runCatching { old.unregisterCallback(cb) }
                }
            }
        }

        // 新規・更新コントローラへコールバック登録
        for ((pkg, controller) in incomingByPkg) {
            val existing = trackedControllers[pkg]
            if (existing != null && existing.sessionToken == controller.sessionToken) {
                continue
            }
            if (existing != null) {
                cachedMetaByToken.remove(existing.sessionToken)
                controllerCallbacks.remove(pkg)?.let { oldCb ->
                    runCatching { existing.unregisterCallback(oldCb) }
                }
            }
            val token = controller.sessionToken
            val initialMeta = runCatching { controller.metadata }.getOrNull()
            cachedMetaByToken[token] = parseMetadata(pkg, initialMeta)

            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (state != null && isPlayingPlaybackState(state.state)) {
                        preferredTokenByPkg[pkg] = token
                    }
                    rebuildState(context)
                }

                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    cachedMetaByToken[token] = parseMetadata(pkg, metadata)
                    rebuildState(context)
                }

                override fun onSessionDestroyed() {
                    cachedMetaByToken.remove(token)
                    scheduleRefresh(context)
                }
            }
            runCatching {
                controller.registerCallback(cb, mainHandler)
                trackedControllers[pkg] = controller
                controllerCallbacks[pkg] = cb
            }
        }

        // 追跡外トークンのキャッシュを掃除
        val activeTokens = trackedControllers.values.map { it.sessionToken }.toSet()
        cachedMetaByToken.keys.retainAll(activeTokens)
        trackedPackagesSnapshot = trackedControllers.keys.toSet()

        rebuildState(context)
    }

    private fun isEffectivelySameSession(a: ExternalMediaSessionInfo?, b: ExternalMediaSessionInfo?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        return a.packageName == b.packageName &&
            a.title == b.title &&
            a.artist == b.artist &&
            a.album == b.album &&
            a.artworkKey == b.artworkKey &&
            a.isPlaying == b.isPlaying &&
            a.durationMs == b.durationMs &&
            a.canSkipNext == b.canSkipNext &&
            a.canSkipPrevious == b.canSkipPrevious &&
            a.canSeek == b.canSeek &&
            kotlin.math.abs(a.positionMs - b.positionMs) < 500L
    }

    private fun isEffectivelySameState(prev: ExternalMediaState, next: ExternalMediaState): Boolean {
        if (prev.enabled != next.enabled ||
            prev.hasPermission != next.hasPermission ||
            prev.preferLocalMode != next.preferLocalMode
        ) {
            return false
        }
        if (!isEffectivelySameSession(prev.activeSession, next.activeSession)) {
            return false
        }
        if (prev.availableSessions.size != next.availableSessions.size) {
            return false
        }
        for (i in prev.availableSessions.indices) {
            if (!isEffectivelySameSession(prev.availableSessions[i], next.availableSessions[i])) {
                return false
            }
        }
        return true
    }

    private fun rebuildState(context: Context) {
        val sessions = ArrayList<ExternalMediaSessionInfo>(trackedControllers.size)
        for ((pkg, controller) in trackedControllers) {
            val info = buildSessionInfo(context, pkg, controller) ?: continue
            sessions.add(info)
        }

        // 外部アプリが再生開始しても自動的にフォーカスは奪わない（手動切替時のみ表示）
        // ただし LunarTune 側の古い一時停止復帰予約は破棄して音声割り込みを防ぐ
        val nowPlayingPkgs = sessions.filter { it.isPlaying }.map { it.packageName }.toSet()
        val newlyStartedPkg = nowPlayingPkgs.firstOrNull { it !in lastKnownPlayingPackages }
        lastKnownPlayingPackages = nowPlayingPkgs
        if (newlyStartedPkg != null) {
            MusicPlayerController.cancelPendingFocusResume(abandonStaleFocus = true)
        }

        val prevState = _state.value
        var preferLocal = prevState.preferLocalMode
        val active: ExternalMediaSessionInfo? = if (!preferLocal && selectedPackage != null) {
            sessions.firstOrNull { it.packageName == selectedPackage }
        } else {
            null
        }

        if (active == null) {
            selectedPackage = null
            preferLocal = true
        }
        if (sessions.isEmpty()) {
            closeMediaSwitcher()
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val prevActive = prevState.activeSession
        if (active != null && !preferLocal &&
            prevActive != null && prevActive.packageName == active.packageName
        ) {
            if (prevActive.isPlaying && !active.isPlaying) {
                val isManualPause = lastManualPausePkg == active.packageName &&
                    (nowElapsed - lastManualPauseAtMs) <= MANUAL_PAUSE_SUPPRESS_MS
                if (!isManualPause) {
                    recentAutoPausedPkg = active.packageName
                    recentAutoPausedAtMs = nowElapsed
                    if (isMicRecordingActive && !MusicPlayerController.state.value.isPlaying) {
                        pendingMicResumePkg = active.packageName
                        pendingMicResumeArmedAtMs = nowElapsed
                    }
                }
            } else if (active.isPlaying) {
                if (recentAutoPausedPkg == active.packageName) {
                    recentAutoPausedPkg = null
                    recentAutoPausedAtMs = 0L
                }
                if (!isMicRecordingActive && pendingMicResumePkg == active.packageName) {
                    clearPendingMicResume()
                }
            }
        } else if (active == null || preferLocal) {
            clearPendingMicResume()
        }

        val enabled = isEnabled(context)
        val hasPerm = isNotificationAccessEnabled(context)
        val nextState = ExternalMediaState(
            enabled = enabled,
            hasPermission = hasPerm,
            activeSession = active,
            availableSessions = sessions,
            preferLocalMode = preferLocal,
            tickNonce = prevState.tickNonce
        )

        if (!isEffectivelySameState(prevState, nextState)) {
            _state.value = nextState.copy(tickNonce = SystemClock.elapsedRealtime())
        }

        if (displayVisible && active != null && active.isPlaying && enabled) {
            startTicker()
        } else {
            stopTicker()
        }
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                delay(1000L)
                val st = _state.value
                val active = st.activeSession
                if (!displayVisible || !st.enabled || active == null || !active.isPlaying) {
                    break
                }
                val livePos = active.computeLivePositionMs()
                _state.value = st.copy(
                    activeSession = active.copy(
                        positionMs = livePos,
                        lastUpdateElapsedMs = SystemClock.elapsedRealtime()
                    ),
                    tickNonce = SystemClock.elapsedRealtime()
                )
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun parseMetadata(pkg: String, meta: MediaMetadata?): CachedControllerMeta {
        val title = meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() }
            ?: ""

        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                ?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_AUTHOR)
                ?.takeIf { it.isNotBlank() }
            ?: ""

        val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val durationMs = (meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
        val inlinePair = extractSoftwareBitmapCached(pkg, meta)
        val artUri = extractArtworkUri(meta)

        return CachedControllerMeta(
            title = title,
            artist = artist,
            album = album,
            durationMs = durationMs,
            inlineBitmap = inlinePair?.first,
            inlineSig = inlinePair?.second,
            artUri = artUri
        )
    }

    private fun buildSessionInfo(
        context: Context,
        pkg: String,
        controller: MediaController
    ): ExternalMediaSessionInfo? {
        val pb = runCatching { controller.playbackState }.getOrNull()
        val pbState = pb?.state ?: PlaybackState.STATE_NONE
        val token = controller.sessionToken
        val cached = cachedMetaByToken[token] ?: run {
            val fetched = parseMetadata(pkg, runCatching { controller.metadata }.getOrNull())
            cachedMetaByToken[token] = fetched
            fetched
        }

        // タイトルも再生状態も空のゴーストセッションは除外
        if (cached.title.isBlank() && (pbState == PlaybackState.STATE_NONE || pbState == PlaybackState.STATE_STOPPED)) {
            return null
        }

        val rawPos = (pb?.position ?: 0L).coerceAtLeast(0L)
        val speed = pb?.playbackSpeed ?: 1.0f
        val lastUpdate = pb?.lastPositionUpdateTime?.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
        val isPlaying = isPlayingPlaybackState(pbState)
        val actions = pb?.actions ?: 0L

        val resolvedBmp: Bitmap?
        val bmpSig: String
        val inlineBmp = cached.inlineBitmap?.takeIf { !it.isRecycled }
        if (inlineBmp != null && cached.inlineSig != null) {
            resolvedBmp = inlineBmp
            bmpSig = cached.inlineSig
        } else if (cached.artUri != null) {
            val uri = cached.artUri
            resolvedBmp = uriBitmapCache.get(uri)?.takeIf { !it.isRecycled } ?: run {
                requestAsyncUriBitmap(context, uri)
                null
            }
            bmpSig = if (resolvedBmp != null) "uri:${uri.hashCode()}" else "uri-pending:${uri.hashCode()}"
        } else {
            resolvedBmp = null
            bmpSig = "none"
        }
        val artKey = "ext:$pkg:${cached.title}:$bmpSig"
        val appLabel = resolveFriendlyAppLabel(context, pkg)

        return ExternalMediaSessionInfo(
            packageName = pkg,
            appLabel = appLabel,
            title = cached.title.ifBlank { appLabel },
            artist = cached.artist,
            album = cached.album,
            artwork = resolvedBmp,
            artworkKey = artKey,
            isPlaying = isPlaying,
            positionMs = rawPos,
            durationMs = cached.durationMs,
            playbackSpeed = speed,
            lastUpdateElapsedMs = lastUpdate,
            canSkipNext = (actions and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L,
            canSkipPrevious = (actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L,
            canSeek = (actions and PlaybackState.ACTION_SEEK_TO) != 0L || cached.durationMs > 0L
        )
    }

    private fun computeSamplePixelHash(bmp: Bitmap): Long {
        val w = bmp.width
        val h = bmp.height
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        hash = (hash xor w.toLong()) * 1099511628211L
        hash = (hash xor h.toLong()) * 1099511628211L
        val xs = intArrayOf(w / 6, w / 2, (w * 5) / 6)
        val ys = intArrayOf(h / 6, h / 2, (h * 5) / 6)
        for (y in ys) {
            val cy = y.coerceIn(0, h - 1)
            for (x in xs) {
                val cx = x.coerceIn(0, w - 1)
                val px = runCatching { bmp.getPixel(cx, cy) }.getOrDefault(0)
                hash = (hash xor px.toLong()) * 1099511628211L
            }
        }
        return hash
    }

    private fun extractSoftwareBitmapCached(pkg: String, meta: MediaMetadata?): Pair<Bitmap, String>? {
        if (meta == null) return null
        val raw = runCatching {
            meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        }.getOrNull() ?: return null
        if (raw.isRecycled || raw.width <= 0 || raw.height <= 0) return null

        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && raw.config == Bitmap.Config.HARDWARE
        val rawDims = "${raw.width}x${raw.height}"

        // ソフトウェア Bitmap ならコピー前に 9 ピクセルハッシュでキャッシュヒット判定（Binder の generationId 変動を完全回避）
        val preSig: String? = if (!isHardware) {
            val s = "$rawDims:${java.lang.Long.toHexString(computeSamplePixelHash(raw))}"
            inlineBitmapCache.get("$pkg:$s")?.takeIf { !it.isRecycled }?.let { cached ->
                return cached to s
            }
            s
        } else {
            null
        }

        val copied = runCatching {
            val maxDim = 720
            if (raw.width > maxDim || raw.height > maxDim) {
                val scale = maxDim.toFloat() / kotlin.math.max(raw.width, raw.height).toFloat()
                val sw = (raw.width * scale).toInt().coerceAtLeast(1)
                val sh = (raw.height * scale).toInt().coerceAtLeast(1)
                val soft = if (isHardware) {
                    raw.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    raw
                }
                if (soft == null || soft.isRecycled) {
                    null
                } else {
                    val scaled = Bitmap.createScaledBitmap(soft, sw, sh, true)
                    if (soft !== raw && soft !== scaled) {
                        soft.recycle()
                    }
                    scaled
                }
            } else {
                raw.copy(Bitmap.Config.ARGB_8888, false)
            }
        }.getOrNull() ?: if (isHardware) null else raw

        if (copied == null || copied.isRecycled) return null
        val sig = preSig ?: "$rawDims:${java.lang.Long.toHexString(computeSamplePixelHash(copied))}"
        val cacheKey = "$pkg:$sig"
        inlineBitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { cached ->
            if (copied !== raw && copied !== cached) {
                copied.recycle()
            }
            return cached to sig
        }
        inlineBitmapCache.put(cacheKey, copied)
        return copied to sig
    }

    private fun extractArtworkUri(meta: MediaMetadata?): String? {
        if (meta == null) return null
        return meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)?.takeIf { it.isNotBlank() }
            ?: meta.getString(MediaMetadata.METADATA_KEY_ART_URI)?.takeIf { it.isNotBlank() }
            ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)?.takeIf { it.isNotBlank() }
    }

    private fun requestAsyncUriBitmap(context: Context, uriStr: String) {
        if (pendingUriLoads.putIfAbsent(uriStr, true) != null) return
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            try {
                val bmp = loadBitmapFromUri(app, uriStr)
                if (bmp != null) {
                    uriBitmapCache.put(uriStr, bmp)
                    mainHandler.post { rebuildState(app) }
                }
            } finally {
                pendingUriLoads.remove(uriStr)
            }
        }
    }

    private fun decodeDownsampledBytes(bytes: ByteArray, maxDim: Int = 720): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while ((w / sample) > maxDim * 2 || (h / sample) > maxDim * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun loadBitmapFromUri(context: Context, uriStr: String): Bitmap? {
        return runCatching {
            val bytes: ByteArray? = if (uriStr.startsWith("http://", ignoreCase = true) || uriStr.startsWith("https://", ignoreCase = true)) {
                val conn = (URL(uriStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 6000
                    instanceFollowRedirects = true
                }
                try {
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.use { it.readBytes() }
                    } else {
                        null
                    }
                } finally {
                    conn.disconnect()
                }
            } else {
                context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { it.readBytes() }
            }
            if (bytes != null && bytes.isNotEmpty()) decodeDownsampledBytes(bytes) else null
        }.getOrNull()
    }

    private fun isControllerPlaying(controller: MediaController): Boolean {
        val st = runCatching { controller.playbackState?.state }.getOrNull() ?: return false
        return isPlayingPlaybackState(st)
    }

    private fun isPlayingPlaybackState(state: Int): Boolean {
        return state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
    }

    private fun resolveFriendlyAppLabel(context: Context, pkg: String): String {
        appLabelCache[pkg]?.let { return it }
        val resolved = when {
            pkg == "com.brave.browser" || pkg.startsWith("com.brave.") -> "Brave"
            pkg == "com.google.android.youtube" -> "YouTube"
            pkg == "com.google.android.apps.youtube.music" -> "YT Music"
            pkg == "com.spotify.music" -> "Spotify"
            pkg == "com.android.chrome" -> "Chrome"
            pkg.startsWith("org.mozilla.firefox") -> "Firefox"
            pkg == "tv.twitch.android.app" -> "Twitch"
            pkg == "com.soundcloud.android" -> "SoundCloud"
            pkg == "jp.nicovideo.nicobox" || pkg == "jp.nicovideo.android" -> "ニコニコ"
            else -> runCatching {
                val ai = context.packageManager.getApplicationInfo(pkg, 0)
                context.packageManager.getApplicationLabel(ai).toString().ifBlank { pkg }
            }.getOrDefault(pkg.substringAfterLast('.'))
        }
        appLabelCache[pkg] = resolved
        return resolved
    }
}
