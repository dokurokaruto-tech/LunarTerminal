package com.example.kennys_dokidoki_wallpaper

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.max
import kotlin.math.min
import kotlin.math.abs

/**
 * ロック画面オーバーレイの表示抑止判定を行う純粋ポリシー。
 * PIN・パターン・パスワード入力画面（キーガードバウンサー）やクイック設定展開中に
 * 透明タッチ帯がシステム UI のタップを奪わないよう判定する。
 */
internal object MusicLockOverlayPolicy {

    private val BLOCKING_PACKAGES = setOf(
        "com.android.phone",
        "com.android.emergency",
        "com.google.android.dialer"
    )

    // SystemUI の PIN / パターン / パスワード入力（AOSP・Xperia・Samsung One UI）およびクイック設定の代表 ID
    private val BLOCKING_VIEW_ID_TOKENS = listOf(
        "keyguard_bouncer",
        "bouncer_container",
        "keyguard_security_container",
        "keyguard_host_view",
        "keyguard_pin_view",
        "keyguard_password_view",
        "keyguard_pattern_view",
        "keyguard_sim_pin",
        "keyguard_sim_puk",
        "keyguard_sec_pin",
        "keyguard_sec_password",
        "keyguard_sec_pattern",
        "sec_keyguard_bouncer",
        "kg_pin_",
        "kg_password_",
        "kg_pattern_",
        "kg_bouncer",
        "pinentry",
        "passwordentry",
        "simpinentry",
        "lockpatternview",
        "pin_pad",
        "num_pad",
        "key_enter",
        "delete_button",
        "emergency_call_button",
        "auth_credential",
        "biometric_icon",
        "quick_settings_panel",
        "qs_detail",
        "qs_footer",
        "qs_customize",
        "brightness_slider",
        "brightness_mirror"
    )

    // SystemUI テンキーの完全一致 ID（他画面との誤一致を防ぐため短い ID は完全一致で判定）
    private val BLOCKING_EXACT_SYSTEMUI_IDS = setOf(
        "key0", "key1", "key2", "key3", "key4",
        "key5", "key6", "key7", "key8", "key9",
        "key_enter", "delete_button", "cancel_button",
        "digit_text", "klondike_text"
    )

    private val BLOCKING_CLASS_TOKENS = listOf(
        "lockpatternview",
        "passwordtextview",
        "numpadkey",
        "keyguardpinview",
        "keyguardpasswordview",
        "keyguardpatternview",
        "keyguardsecuritycontainer",
        "keyguardbouncer",
        "keyguardsecpinview",
        "keyguardsecpasswordview",
        "keyguardsecpatternview",
        "biometricprompt"
    )

    fun isSystemUiPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        return pkg == "com.android.systemui" || pkg.startsWith("com.android.systemui.")
    }

    fun isBlockingPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        return pkg in BLOCKING_PACKAGES || pkg.contains("emergency") || pkg.contains("biometric")
    }

    /**
     * 画面上の 1 ノードが PIN / パターン / パスワード入力またはクイック設定の要素かどうかを判定する。
     * 非表示ノード（プリロード済みの隠しバウンサー等）は誤検知防止のため必ず除外する。
     */
    fun isBlockingNode(
        packageName: String?,
        viewIdResourceName: String?,
        className: String?,
        isPassword: Boolean,
        isVisibleToUser: Boolean
    ): Boolean {
        if (!isVisibleToUser) {
            return false
        }
        if (isPassword) {
            return true
        }
        if (isBlockingPackage(packageName)) {
            return true
        }
        val cls = className?.trim()?.lowercase().orEmpty()
        if (cls.isNotEmpty() && BLOCKING_CLASS_TOKENS.any { cls.contains(it) }) {
            return true
        }
        val rawId = viewIdResourceName?.trim()?.lowercase().orEmpty()
        if (rawId.isEmpty()) {
            return false
        }
        val shortId = rawId.substringAfterLast('/')
        if (BLOCKING_VIEW_ID_TOKENS.any { shortId.contains(it) }) {
            return true
        }
        if (isSystemUiPackage(packageName) && shortId in BLOCKING_EXACT_SYSTEMUI_IDS) {
            return true
        }
        return false
    }

    fun shouldShowLockOverlay(
        isInteractive: Boolean,
        isKeyguardLocked: Boolean,
        isMusicWallpaperActive: Boolean,
        isLockInputOrShadeActive: Boolean
    ): Boolean {
        return isInteractive &&
            isKeyguardLocked &&
            isMusicWallpaperActive &&
            !isLockInputOrShadeActive
    }
}

/**
 * ロック画面の時計やメール通知を一切隠さず、下部の壁紙音楽コントロール領域だけに
 * 完全透明な TYPE_ACCESSIBILITY_OVERLAY タッチ帯を重ねるユーザー補助サービス。
 *
 * PIN・パターン・パスワード入力画面やクイック設定展開中は自動で透明タッチ帯を退避し、
 * ロック解除操作やシステム UI のタップを妨げない。
 */
class MusicLockOverlayService : AccessibilityService() {

    companion object {
        private const val TAP_SLOP_DP = 18f
        private const val CONTENT_SYNC_DEBOUNCE_MS = 45L
        private const val WINDOWS_CHANGED_DEBOUNCE_MS = 80L
        private const val MAX_INSPECT_NODES = 180
        private const val MAX_INSPECT_DEPTH = 14

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, MusicLockOverlayService::class.java)
                .flattenToString()
            val expectedShort = ComponentName(context, MusicLockOverlayService::class.java)
                .flattenToShortString()
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            return enabled.split(':').any { entry ->
                entry.equals(expected, ignoreCase = true) ||
                    entry.equals(expectedShort, ignoreCase = true)
            }
        }

        fun openAccessibilitySettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var layoutJob: Job? = null
    private var dataLoadJob: Job? = null
    private var windowManager: WindowManager? = null
    private val menuShieldViews = ArrayList<View>()
    private var lastAppliedMenuShieldRects: List<MenuWallpaperTouchShieldStore.ShieldRect> = emptyList()
    private var lastAppliedModalOpen: Boolean = false
    private var lastAppliedShowOutline: Boolean = true
    private var lastAppliedMenuShieldPixelRects: List<Rect> = emptyList()
    private var currentForegroundPackage: String? = null
    private var cachedLauncherPackage: String? = null
    private var lastLauncherResolveMs: Long = 0L
    private var overlayView: View? = null
    private var downX = 0f
    private var downY = 0f
    private var downButtonHandled = false
    private var lastContentCheckMs = 0L

    private val deferredSyncRunnable = Runnable {
        runCatching { syncOverlayVisibility() }
    }

    private val windowsChangedSyncRunnable = Runnable {
        runCatching { syncOverlayVisibility() }
        runCatching { statusBarQuickMenuController?.syncStripVisibility() }
    }

    private var statusBarQuickMenuController: StatusBarQuickMenuController? = null

    private var detoxBlockerView: View? = null
    private var detoxBlockerTimerView: TextView? = null
    private var lastDetoxPullBackMs: Long = 0L
    private val detoxTickerRunnable = object : Runnable {
        override fun run() {
            if (!FocusDetoxStore.isDetoxActive(this@MusicLockOverlayService)) {
                removeDetoxBlocker()
                return
            }
            detoxBlockerTimerView?.text = "残り " + FocusDetoxStore.formatRemaining(
                FocusDetoxStore.remainingMs(this@MusicLockOverlayService)
            )
            if (detoxBlockerView != null) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            runCatching {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        syncOverlayVisibility()
                        statusBarQuickMenuController?.syncStripVisibility()
                        mainHandler.removeCallbacks(deferredSyncRunnable)
                        mainHandler.postDelayed(deferredSyncRunnable, 220L)
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        mainHandler.removeCallbacks(deferredSyncRunnable)
                        MusicWallpaperLayoutStore.setSystemOverlayActive(false)
                        removeOverlay()
                        statusBarQuickMenuController?.syncStripVisibility()
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        mainHandler.removeCallbacks(deferredSyncRunnable)
                        MusicWallpaperLayoutStore.setSystemOverlayActive(false)
                        removeOverlay()
                        MusicWallpaperLayoutStore.notifyDeviceUnlocked()
                        statusBarQuickMenuController?.syncStripVisibility()
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            windowManager = getSystemService(WindowManager::class.java)
            // バックグラウンド接続時の ANR（外部ストレージ I/O によるメインスレッド専有）を防ぐため IO スレッドで初期化する
            serviceScope.launch(Dispatchers.IO) {
                runCatching { MusicLibraryStore.ensureLoaded(applicationContext) }
                runCatching { MusicWallpaperLayoutStore.ensureLoaded(applicationContext) }
                runCatching { MusicTapSoundPlayer.preload(applicationContext) }
                mainHandler.post {
                    runCatching { syncOverlayVisibility() }
                }
            }

            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )

            statusBarQuickMenuController?.destroy()
            statusBarQuickMenuController = StatusBarQuickMenuController(this, mainHandler)

            dataLoadJob?.cancel()
        dataLoadJob = null
        layoutJob?.cancel()
            layoutJob = serviceScope.launch {
                launch {
                    StatusBarQuickMenuStore.syncPrefs(this@MusicLockOverlayService)
                    launch {
                        StatusBarQuickMenuStore.enabled.collect {
                            statusBarQuickMenuController?.syncStripVisibility()
                        }
                    }
                    launch {
                        StatusBarQuickMenuStore.triggerZone.collect {
                            statusBarQuickMenuController?.syncStripVisibility()
                        }
                    }
                }
                launch {
                    MenuWallpaperTouchShieldStore.syncPrefs(this@MusicLockOverlayService)
                    TransitionOverlayManager.setExternalShutterHost(wallpaperShutterHost)
                    MenuWallpaperTouchShieldStore.state.collect {
                        syncMenuTouchShields()
                    }
                }
                launch {
                    MusicWallpaperLayoutStore.activeLockLayout.collect {
                        if (overlayView != null) {
                            updateOverlayPosition()
                        }
                    }
                }
                launch {
                    ExternalMediaHub.mediaSwitcherOpen.collect {
                        if (overlayView != null) {
                            updateOverlayPosition()
                        }
                    }
                }
                launch {
                    var lastSwitchable = false
                    ExternalMediaHub.state.collect { extState ->
                        val localState = MusicPlayerController.state.value
                        val switchable = MusicWallpaperRenderer.hasSwitchableExternalMedia(
                            extState = extState,
                            externalSession = ExternalMediaHub.activeDisplaySession(localState)
                        )
                        if (overlayView != null && (ExternalMediaHub.mediaSwitcherOpen.value || switchable != lastSwitchable)) {
                            updateOverlayPosition()
                        }
                        lastSwitchable = switchable
                    }
                }
            }
            syncOverlayVisibility()
            statusBarQuickMenuController?.syncStripVisibility()
            mainHandler.postDelayed({ runCatching { syncDetoxLock(null) } }, 350L)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        runCatching {
            when (type) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    updateForegroundPackage(event)
                    updateSystemOverlayFlag(event)
                    maybePrewarmWallpaperForHomeReturn(event)
                    syncDetoxLock(event)
                    syncOverlayVisibility()
                    statusBarQuickMenuController?.syncStripVisibility()
                }
                AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                    maybePrewarmWallpaperForHomeReturn(event)
                    syncDetoxLock(event)
                    mainHandler.removeCallbacks(windowsChangedSyncRunnable)
                    mainHandler.postDelayed(windowsChangedSyncRunnable, WINDOWS_CHANGED_DEBOUNCE_MS)
                }
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                    val km = getSystemService(KeyguardManager::class.java)
                    if (km?.isKeyguardLocked != true) {
                        if (overlayView != null) {
                            removeOverlay()
                        }
                        return
                    }
                    val now = SystemClock.uptimeMillis()
                    if (now - lastContentCheckMs >= CONTENT_SYNC_DEBOUNCE_MS) {
                        lastContentCheckMs = now
                        syncOverlayVisibility()
                    } else {
                        mainHandler.removeCallbacks(deferredSyncRunnable)
                        mainHandler.postDelayed(deferredSyncRunnable, CONTENT_SYNC_DEBOUNCE_MS)
                    }
                }
            }
        }
    }

    private fun updateSystemOverlayFlag(event: AccessibilityEvent) {
        val cls = event.className?.toString().orEmpty().lowercase()
        if (cls.isEmpty()) {
            return
        }
        // 音量パネル・トースト・一時ダイアログ等はホーム操作を妨げないため判定対象から除外する
        if (cls.contains("volume") || cls.contains("toast") || cls.contains("popup")) {
            return
        }
        val isRecents = cls.contains("recents") ||
            cls.contains("overview") ||
            cls.contains("taskstack") ||
            cls.contains("recentapps")
        MusicWallpaperLayoutStore.setSystemOverlayActive(isRecents)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        runCatching { statusBarQuickMenuController?.onConfigurationChanged() }
    }

    override fun onInterrupt() {
        mainHandler.removeCallbacks(deferredSyncRunnable)
        mainHandler.removeCallbacks(windowsChangedSyncRunnable)
        mainHandler.removeCallbacks(detoxTickerRunnable)
        removeOverlay()
        removeMenuShieldWindows()
        removeDetoxBlocker()
        statusBarQuickMenuController?.destroy()
    }

    override fun onDestroy() {
        TransitionOverlayManager.setExternalShutterHost(null)
        mainHandler.removeCallbacks(deferredSyncRunnable)
        mainHandler.removeCallbacks(windowsChangedSyncRunnable)
        mainHandler.removeCallbacks(detoxTickerRunnable)
        removeOverlay()
        removeMenuShieldWindows()
        removeDetoxBlocker()
        statusBarQuickMenuController?.destroy()
        statusBarQuickMenuController = null
        layoutJob?.cancel()
        serviceScope.cancel()
        runCatching { unregisterReceiver(screenReceiver) }
        super.onDestroy()
    }

    private var lastObservedLocked: Boolean = false

    private fun syncOverlayVisibility() {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val interactive = pm?.isInteractive == true
        val locked = km?.isKeyguardLocked == true
        val justUnlocked = lastObservedLocked && !locked && interactive
        lastObservedLocked = locked

        statusBarQuickMenuController?.syncStripVisibility()
        if (!interactive || !locked) {
            removeOverlay()
            if (justUnlocked) {
                MusicWallpaperLayoutStore.notifyDeviceUnlocked()
            }
            syncDetoxLock(null)
            syncMenuTouchShields()
            return
        }
        removeDetoxBlocker()
        removeMenuShieldWindows()

        val musicActive = isMusicWallpaperActive()
        val blockedByPinOrShade = if (musicActive) isLockInputOrSystemUiBlocking() else false

        if (MusicLockOverlayPolicy.shouldShowLockOverlay(
                isInteractive = interactive,
                isKeyguardLocked = locked,
                isMusicWallpaperActive = musicActive,
                isLockInputOrShadeActive = blockedByPinOrShade
            )
        ) {
            showOverlay()
        } else {
            removeOverlay()
        }
    }

    /**
     * ロック画面上に PIN・パターン・パスワード入力（キーガードバウンサー）や
     * クイック設定パネル・緊急通報画面が表示されているかを UI ツリーから検知する。
     */
    private fun isLockInputOrSystemUiBlocking(): Boolean {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        try {
            val windowList = runCatching { windows }.getOrNull()
            if (!windowList.isNullOrEmpty()) {
                for (w in windowList) {
                    val root = runCatching { w.root }.getOrNull() ?: continue
                    val pkg = root.packageName?.toString().orEmpty()
                    if (pkg == packageName) {
                        continue
                    }
                    roots.add(root)
                }
            }
            if (roots.isEmpty()) {
                val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
                if (activeRoot != null && activeRoot.packageName?.toString() != packageName) {
                    roots.add(activeRoot)
                }
            }

            var inspected = 0
            val bounds = Rect()
            for (root in roots) {
                val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
                queue.add(root to 0)
                while (queue.isNotEmpty() && inspected < MAX_INSPECT_NODES) {
                    val (node, depth) = queue.removeFirst()
                    inspected++
                    val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
                    if (!visible) {
                        continue
                    }
                    runCatching { node.getBoundsInScreen(bounds) }
                    val hasArea = bounds.width() > 0 && bounds.height() > 0
                    if (hasArea && MusicLockOverlayPolicy.isBlockingNode(
                            packageName = node.packageName?.toString(),
                            viewIdResourceName = node.viewIdResourceName,
                            className = node.className?.toString(),
                            isPassword = node.isPassword,
                            isVisibleToUser = true
                        )
                    ) {
                        return true
                    }
                    if (depth < MAX_INSPECT_DEPTH) {
                        val childCount = runCatching { node.childCount }.getOrDefault(0)
                        for (i in 0 until childCount) {
                            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                            queue.add(child to (depth + 1))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return false
        }
        return false
    }

    private fun isMusicWallpaperActive(): Boolean {
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val activeName = settingsPrefs.getString("active_album_name_homescreen", null)
            ?: settingsPrefs.getString("active_album_name", null)
            ?: return false
        if (!DataManager.isLoaded) {
            if (dataLoadJob?.isActive != true) {
                dataLoadJob = serviceScope.launch(Dispatchers.IO) {
                    runCatching { DataManager.loadData(applicationContext) }
                    mainHandler.post { runCatching { syncOverlayVisibility() } }
                }
            }
            return false
        }
        val set = DataManager.imageSetList.firstOrNull { it.name == activeName } ?: return false
        return set.sourceKind == WallpaperSourceKind.MUSIC
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay() {
        if (overlayView != null) {
            updateOverlayPosition()
            return
        }
        val wm = windowManager ?: return
        val view = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event -> runCatching { handleStripTouch(event) }.getOrDefault(false) }
        }
        val params = buildOverlayParams()
        runCatching {
            wm.addView(view, params)
            overlayView = view
        }
    }

    private fun updateOverlayPosition() {
        val wm = windowManager ?: return
        val view = overlayView ?: return
        runCatching {
            wm.updateViewLayout(view, buildOverlayParams())
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        overlayView = null
        ExternalMediaHub.closeMediaSwitcher()
        runCatching { windowManager?.removeView(view) }
    }

    private fun buildOverlayParams(): WindowManager.LayoutParams {
        val (w, h) = realScreenSize()
        val lockLayout = MusicWallpaperLayoutStore.activeLockLayout.value
        val switcherOpen = ExternalMediaHub.mediaSwitcherOpen.value
        val localState = MusicPlayerController.state.value
        val strip = MusicWallpaperRenderer.controlsStripBounds(
            w = w.toFloat(),
            h = h.toFloat(),
            layout = lockLayout,
            isMediaSwitcherOpen = switcherOpen,
            state = localState,
            library = MusicLibraryStore.snapshot.value,
            extState = ExternalMediaHub.state.value,
            externalSession = ExternalMediaHub.activeDisplaySession(localState)
        )
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (switcherOpen) {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        return WindowManager.LayoutParams(
            strip.width().toInt().coerceAtLeast(1),
            strip.height().toInt().coerceAtLeast(1),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = strip.left.toInt()
            y = strip.top.toInt()
        }
    }

    private fun handleStripTouch(event: MotionEvent): Boolean {
        val (w, h) = realScreenSize()
        val dp = resources.displayMetrics.density
        val x = event.rawX
        val y = event.rawY

        val lockLayout = MusicWallpaperLayoutStore.activeLockLayout.value
        val switcherOpen = ExternalMediaHub.mediaSwitcherOpen.value
        val localState = MusicPlayerController.state.value
        val library = MusicLibraryStore.snapshot.value
        val extState = ExternalMediaHub.state.value
        val extSession = ExternalMediaHub.activeDisplaySession(localState)
        when (event.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> {
                if (switcherOpen) {
                    ExternalMediaHub.closeMediaSwitcher()
                    updateOverlayPosition()
                }
                return false
            }

            MotionEvent.ACTION_DOWN -> {
                // PIN 入力画面の出現直後にイベント到着が僅かに遅れた場合の安全ガード
                if (isLockInputOrSystemUiBlocking()) {
                    removeOverlay()
                    return false
                }
                downX = x
                downY = y
                downButtonHandled = false
                val hit = MusicWallpaperRenderer.hitTestForBounds(
                    w = w.toFloat(),
                    h = h.toFloat(),
                    x = x,
                    y = y,
                    layout = lockLayout,
                    isMediaSwitcherOpen = switcherOpen,
                    state = localState,
                    library = library,
                    extState = extState,
                    externalSession = extSession
                )
                if (hit is MusicWallpaperHit.Seek) {
                    downButtonHandled = true
                    applySeek(hit.fraction)
                } else if (hit == MusicWallpaperHit.PlayPause ||
                    hit == MusicWallpaperHit.Previous ||
                    hit == MusicWallpaperHit.Next
                ) {
                    downButtonHandled = true
                    dispatchHit(hit)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (downButtonHandled) {
                    downButtonHandled = false
                    return true
                }
                val moved = abs(x - downX) + abs(y - downY)
                if (moved <= TAP_SLOP_DP * dp) {
                    val hit = MusicWallpaperRenderer.hitTestForBounds(
                        w = w.toFloat(),
                        h = h.toFloat(),
                        x = x,
                        y = y,
                        layout = lockLayout,
                        isMediaSwitcherOpen = switcherOpen,
                        state = localState,
                        library = library,
                        extState = extState,
                        externalSession = extSession
                    )
                    if (hit != MusicWallpaperHit.PlayPause &&
                        hit != MusicWallpaperHit.Previous &&
                        hit != MusicWallpaperHit.Next &&
                        hit !is MusicWallpaperHit.Seek
                    ) {
                        dispatchHit(hit)
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                downButtonHandled = false
                return true
            }
        }
        return false
    }

    private fun dispatchHit(hit: MusicWallpaperHit) {
        ExternalMediaHub.ensureStarted(applicationContext)
        val lockLayout = MusicWallpaperLayoutStore.activeLockLayout.value
        val localState = MusicPlayerController.state.value
        val extSession = ExternalMediaHub.activeDisplaySession(localState)
        when (hit) {
            MusicWallpaperHit.PlayPause -> {
                if (extSession != null) {
                    ExternalMediaHub.togglePlayPause()
                } else if (localState.currentTrack == null) {
                    val tracks = MusicLibraryStore.snapshot.value.tracks
                    if (tracks.isNotEmpty()) {
                        MusicPlayerController.playQueue(applicationContext, tracks, startIndex = 0)
                    }
                } else {
                    MusicPlayerController.togglePlayPause(applicationContext)
                }
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
            }
            MusicWallpaperHit.Previous -> {
                if (extSession != null) {
                    ExternalMediaHub.skipPrevious()
                } else {
                    MusicPlayerController.previous(applicationContext)
                }
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
            }
            MusicWallpaperHit.Next -> {
                if (extSession != null) {
                    ExternalMediaHub.skipNext()
                } else {
                    MusicPlayerController.next(applicationContext)
                }
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
            }
            MusicWallpaperHit.CyclePlayMode -> {
                if (extSession != null) {
                    ExternalMediaHub.cycleSource(localState)
                } else {
                    MusicPlayerController.cyclePlayMode()
                }
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
            }
            MusicWallpaperHit.OpenQueue -> {
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.NOTES), lockLayout.sfxVolume)
                if (extSession != null) {
                    ExternalMediaHub.openActiveSourceApp(applicationContext)
                } else {
                    runCatching {
                        startActivity(MusicQueueSheetActivity.createIntent(applicationContext))
                    }
                }
            }
            is MusicWallpaperHit.Seek -> applySeek(hit.fraction)
            MusicWallpaperHit.ToggleMediaSwitcher -> {
                ExternalMediaHub.ensureStarted(applicationContext)
                ExternalMediaHub.refresh(applicationContext)
                ExternalMediaHub.toggleMediaSwitcher()
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
                updateOverlayPosition()
            }
            is MusicWallpaperHit.SelectMediaSource -> {
                ExternalMediaHub.closeMediaSwitcher()
                val pkg = hit.packageName
                if (pkg == null) {
                    ExternalMediaHub.selectLocalSource()
                } else {
                    if (localState.isPlaying) {
                        MusicPlayerController.togglePlayPause(applicationContext)
                    }
                    ExternalMediaHub.selectExternalPackage(pkg)
                }
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.NOTES), lockLayout.sfxVolume)
                updateOverlayPosition()
            }
            MusicWallpaperHit.DismissMediaSwitcher -> {
                ExternalMediaHub.closeMediaSwitcher()
                updateOverlayPosition()
            }
            MusicWallpaperHit.OpenExternalMediaSettings -> {
                ExternalMediaHub.closeMediaSwitcher()
                ExternalMediaHub.openNotificationAccessSettings(applicationContext)
                updateOverlayPosition()
            }
            MusicWallpaperHit.OpenColorPicker,
            MusicWallpaperHit.None -> Unit
        }
    }

    private fun applySeek(fraction: Float) {
        val localState = MusicPlayerController.state.value
        val extSession = ExternalMediaHub.activeDisplaySession(localState)
        if (extSession != null) {
            val dur = extSession.durationMs
            if (dur > 0L) {
                ExternalMediaHub.seekTo((dur * fraction).toLong())
            }
            return
        }
        val dur = localState.durationMs
        if (dur > 0L) {
            MusicPlayerController.seekTo((dur * fraction).toLong())
        }
    }

    private fun maybePrewarmWallpaperForHomeReturn(event: AccessibilityEvent?) {
        if (MenuWallpaperTouchShieldStore.state.value.wallpaperActive) return
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        if (pm?.isInteractive != true || km?.isKeyguardLocked == true) return
        val pkg = event?.packageName?.toString().orEmpty()
        val cls = event?.className?.toString().orEmpty().lowercase()
        val homePkg = resolveDefaultLauncherPackage()
        val returningHome = (homePkg != null && pkg == homePkg) ||
            cls.contains("recents") ||
            cls.contains("overview") ||
            isLauncherForeground()
        if (returningHome) {
            MenuThemeWallpaperDriver.prewarmActiveForHomeReturn()
        }
    }

    private fun updateForegroundPackage(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return
        val cls = event.className?.toString().orEmpty().lowercase()
        if (cls.contains("volume") || cls.contains("toast") || cls.contains("popup")) {
            return
        }
        currentForegroundPackage = pkg
    }

    private fun resolveDefaultLauncherPackage(): String? {
        val now = SystemClock.uptimeMillis()
        val cached = cachedLauncherPackage
        if (cached != null && now - lastLauncherResolveMs < 15_000L) {
            return cached
        }
        val resolved = runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()
        cachedLauncherPackage = resolved
        lastLauncherResolveMs = now
        return resolved
    }

    private fun isLauncherForeground(): Boolean {
        val homePkg = resolveDefaultLauncherPackage() ?: return false
        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (!rootPkg.isNullOrBlank()) {
            return rootPkg == homePkg
        }
        return currentForegroundPackage == homePkg
    }

    private fun syncMenuTouchShields() {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val interactive = pm?.isInteractive == true
        val locked = km?.isKeyguardLocked == true
        val shieldState = MenuWallpaperTouchShieldStore.state.value

        val shouldShow = interactive &&
            !locked &&
            shieldState.wallpaperActive &&
            shieldState.rects.isNotEmpty() &&
            !MusicWallpaperLayoutStore.isSystemOverlayActive() &&
            isLauncherForeground() &&
            !isLockInputOrSystemUiBlocking()

        if (!shouldShow) {
            removeMenuShieldWindows()
            return
        }
        showOrUpdateMenuShieldWindows(
            rects = shieldState.rects,
            modalOpen = shieldState.modalOpen,
            showOutline = shieldState.showOutline
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOrUpdateMenuShieldWindows(
        rects: List<MenuWallpaperTouchShieldStore.ShieldRect>,
        modalOpen: Boolean,
        showOutline: Boolean
    ) {
        val wm = windowManager ?: return
        val (screenW, screenH) = realScreenSize()
        if (screenW <= 0 || screenH <= 0) return
        val dp = resources.displayMetrics.density.coerceAtLeast(1f)
        val strokePx = (1f * dp).toInt().coerceAtLeast(1)
        val cornerPx = 10f * dp

        if (modalOpen) {
            if (menuShieldViews.isNotEmpty() &&
                lastAppliedModalOpen &&
                lastAppliedShowOutline == showOutline &&
                lastAppliedMenuShieldRects == rects
            ) {
                return
            }
            removeMenuShieldWindows()

            val framePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (2f * dp).coerceAtLeast(2f)
                color = 0x5500E5FF
            }
            val srcRect = Rect()
            val dstRect = Rect()

            val mirrorView = object : View(this) {
                override fun onDraw(canvas: Canvas) {
                    super.onDraw(canvas)
                    val bmp = MenuWallpaperTouchShieldStore.currentFrame()
                    if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                        srcRect.set(0, 0, bmp.width, bmp.height)
                        dstRect.set(0, 0, width, height)
                        val needsSwFallback = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                            bmp.config == Bitmap.Config.HARDWARE &&
                            !canvas.isHardwareAccelerated
                        if (needsSwFallback) {
                            val swCopy = runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                            if (swCopy != null) {
                                try {
                                    canvas.drawBitmap(swCopy, srcRect, dstRect, framePaint)
                                } finally {
                                    swCopy.recycle()
                                }
                            }
                        } else {
                            runCatching {
                                canvas.drawBitmap(bmp, srcRect, dstRect, framePaint)
                            }
                        }
                    }
                    if (showOutline) {
                        val inset = outlinePaint.strokeWidth * 0.5f
                        canvas.drawRect(inset, inset, width - inset, height - inset, outlinePaint)
                    }
                }
            }.apply {
                setOnTouchListener { v, event ->
                    val copy = MotionEvent.obtain(event)
                    try {
                        MenuWallpaperTouchShieldStore.dispatchScreenTouch(copy, screenW, screenH)
                    } finally {
                        copy.recycle()
                    }
                    v.invalidate()
                    true
                }
            }

            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

            val params = WindowManager.LayoutParams(
                screenW,
                screenH,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            val added = runCatching {
                wm.addView(mirrorView, params)
                true
            }.getOrDefault(false)
            if (added) {
                menuShieldViews.add(mirrorView)
                MenuWallpaperTouchShieldStore.setFrameListener {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        mirrorView.invalidate()
                    } else {
                        mainHandler.post { mirrorView.invalidate() }
                    }
                }
                mirrorView.invalidate()
            }
            lastAppliedModalOpen = true
            lastAppliedShowOutline = showOutline
            lastAppliedMenuShieldRects = rects
            lastAppliedMenuShieldPixelRects = emptyList()
            return
        }

        // PiP（YouTube 等）やフローティング窓と重なる領域を自動でくり抜いてシールド矩形を算出
        val occludingRects = collectOccludingWindowRects(screenW, screenH, dp)
        val minEdgePx = (16f * dp).toInt().coerceAtLeast(16)
        val pixelRects = ArrayList<Rect>()
        for (r in rects) {
            val leftPx = (r.leftRatio * screenW).toInt().coerceIn(0, screenW - 1)
            val topPx = (r.topRatio * screenH).toInt().coerceIn(0, screenH - 1)
            val rightPx = (r.rightRatio * screenW).toInt().coerceIn(leftPx + 1, screenW)
            val bottomPx = (r.bottomRatio * screenH).toInt().coerceIn(topPx + 1, screenH)
            val baseRect = Rect(leftPx, topPx, rightPx, bottomPx)
            if (occludingRects.isEmpty()) {
                pixelRects.add(baseRect)
            } else {
                pixelRects.addAll(subtractRects(baseRect, occludingRects, minEdgePx))
            }
        }

        if (!lastAppliedModalOpen &&
            lastAppliedShowOutline == showOutline &&
            lastAppliedMenuShieldPixelRects == pixelRects &&
            menuShieldViews.size == pixelRects.size
        ) {
            return
        }
        removeMenuShieldWindows()

        for (pr in pixelRects) {
            val leftPx = pr.left
            val topPx = pr.top
            val widthPx = pr.width().coerceAtLeast(1)
            val heightPx = pr.height().coerceAtLeast(1)

            val restBg = if (showOutline) {
                GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    setStroke(strokePx, 0x4400E5FF)
                    cornerRadius = cornerPx
                }
            } else {
                null
            }
            val pressedBg = if (showOutline) {
                GradientDrawable().apply {
                    setColor(0x3300E5FF)
                    setStroke(strokePx, 0xAA00E5FF.toInt())
                    cornerRadius = cornerPx
                }
            } else {
                null
            }

            val shieldView = View(this).apply {
                background = restBg
                setOnTouchListener { v, event ->
                    if (showOutline) {
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> v.background = pressedBg
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.background = restBg
                        }
                    }
                    val copy = MotionEvent.obtain(event)
                    copy.offsetLocation(leftPx.toFloat(), topPx.toFloat())
                    try {
                        MenuWallpaperTouchShieldStore.dispatchScreenTouch(copy, screenW, screenH)
                    } finally {
                        copy.recycle()
                    }
                    true
                }
            }

            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

            val params = WindowManager.LayoutParams(
                widthPx,
                heightPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = leftPx
                y = topPx
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            val added = runCatching {
                wm.addView(shieldView, params)
                true
            }.getOrDefault(false)
            if (added) {
                menuShieldViews.add(shieldView)
            }
        }
        lastAppliedModalOpen = false
        lastAppliedShowOutline = showOutline
        lastAppliedMenuShieldRects = rects
        lastAppliedMenuShieldPixelRects = pixelRects
    }

    private fun collectOccludingWindowRects(screenW: Int, screenH: Int, dp: Float): List<Rect> {
        val windowList = runCatching { windows }.getOrNull() ?: return emptyList()
        val homePkg = resolveDefaultLauncherPackage()
        val padPx = (4f * dp).toInt().coerceAtLeast(2)
        val result = ArrayList<Rect>()

        for (w in windowList) {
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val b = Rect()
            runCatching { w.getBoundsInScreen(b) }
            if (b.isEmpty || b.width() < 24 || b.height() < 24) continue

            val isPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { w.isInPictureInPictureMode }.getOrDefault(false)
            val isFloatingOtherApp = if (isPip) {
                false
            } else if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val pkg = runCatching { w.root?.packageName?.toString() }.getOrNull()
                val coversAlmostAll = b.width() >= (screenW * 0.92f).toInt() &&
                    b.height() >= (screenH * 0.92f).toInt()
                !pkg.isNullOrBlank() && pkg != homePkg && pkg != packageName && !coversAlmostAll
            } else {
                false
            }

            if (isPip || isFloatingOtherApp) {
                result.add(
                    Rect(
                        (b.left - padPx).coerceIn(0, screenW),
                        (b.top - padPx).coerceIn(0, screenH),
                        (b.right + padPx).coerceIn(0, screenW),
                        (b.bottom + padPx).coerceIn(0, screenH)
                    )
                )
            }
        }
        return result
    }

    private fun subtractRects(base: Rect, cutouts: List<Rect>, minEdgePx: Int): List<Rect> {
        var current = listOf(base)
        for (cut in cutouts) {
            if (current.isEmpty()) break
            val next = ArrayList<Rect>(current.size + 3)
            for (r in current) {
                if (!Rect.intersects(r, cut)) {
                    next.add(r)
                    continue
                }
                val il = max(r.left, cut.left)
                val it = max(r.top, cut.top)
                val ir = min(r.right, cut.right)
                val ib = min(r.bottom, cut.bottom)
                if (ir <= il || ib <= it) {
                    next.add(r)
                    continue
                }
                if (it - r.top >= minEdgePx && r.width() >= minEdgePx) {
                    next.add(Rect(r.left, r.top, r.right, it))
                }
                if (r.bottom - ib >= minEdgePx && r.width() >= minEdgePx) {
                    next.add(Rect(r.left, ib, r.right, r.bottom))
                }
                if (il - r.left >= minEdgePx && ib - it >= minEdgePx) {
                    next.add(Rect(r.left, it, il, ib))
                }
                if (r.right - ir >= minEdgePx && ib - it >= minEdgePx) {
                    next.add(Rect(ir, it, r.right, ib))
                }
            }
            current = next
        }
        return current
    }

    private fun removeMenuShieldWindows() {
        MenuWallpaperTouchShieldStore.setFrameListener(null)
        val wm = windowManager
        if (menuShieldViews.isNotEmpty()) {
            for (v in menuShieldViews) {
                runCatching { wm?.removeViewImmediate(v) }
            }
            menuShieldViews.clear()
        }
        lastAppliedModalOpen = false
        lastAppliedMenuShieldRects = emptyList()
        lastAppliedMenuShieldPixelRects = emptyList()
    }

    private val wallpaperShutterHost = object : TransitionOverlayManager.ExternalShutterHost {
        override fun showShutter(
            resolved: ResolvedShutterAssets,
            rule: TransitionOverlayRule,
            onFinished: () -> Unit
        ): ShutterOverlayView? {
            val wm = windowManager ?: return null
            val (screenW, screenH) = realScreenSize()
            if (screenW <= 0 || screenH <= 0) return null
            val view = ShutterOverlayView(
                context = this@MusicLockOverlayService,
                resolved = resolved,
                rule = rule,
                startFullyOpaque = false,
                initialFrame = 0f,
                onFinished = onFinished
            )
            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            val params = WindowManager.LayoutParams(
                screenW,
                screenH,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            val added = runCatching {
                wm.addView(view, params)
                true
            }.getOrDefault(false)
            return if (added) view else null
        }

        override fun removeShutter(view: ShutterOverlayView) {
            runCatching { windowManager?.removeViewImmediate(view) }
        }
    }

    private fun realScreenSize(): Pair<Int, Int> {
        val wm = windowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun isAllowedDuringDetox(pkg: String, cls: String): Boolean {
        val p = pkg.trim().lowercase()
        val c = cls.trim().lowercase()
        if (p.isEmpty()) return true
        if (p == packageName.lowercase()) {
            // デトックス中は FocusBrowserActivity（およびその上のダイアログ）のみ許可し、他画面への逃避を防ぐ
            if (FocusDetoxStore.isFocusBrowserForeground || c.contains("focusbrowser")) {
                return true
            }
            return false
        }
        // ユーザーがホワイトリストに登録したアプリはデトックス中も起動を許可
        if (FocusDetoxStore.isAppAllowed(this, p)) {
            return true
        }
        // 電話・緊急通報・通話UIは安全のため常に許可
        if (p.contains("incallui") || p.contains("dialer") || p.contains("telecom") ||
            p.contains("emergency") || p == "com.android.phone" || p.contains("cellbroadcast")
        ) {
            return true
        }
        // キーボード（IME）は文字入力のため許可
        if (p.contains("inputmethod") || p.contains("gboard") || p.contains("keyboard") ||
            p.contains("wnn") || p.contains("atok") || p.contains("simeji")
        ) {
            return true
        }
        // 音量・トースト・電源メニュー・ロック画面等の一時システムUIは許可（最近使ったアプリ画面は遮断）
        if (p == "com.android.systemui") {
            val isRecents = c.contains("recents") || c.contains("overview") ||
                c.contains("taskstack") || c.contains("recentapps")
            if (!isRecents) return true
        }
        return false
    }

    private fun syncDetoxLock(event: AccessibilityEvent?) {
        if (!FocusDetoxStore.isDetoxActiveFast(this)) {
            if (detoxBlockerView != null) removeDetoxBlocker()
            return
        }
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val interactive = pm?.isInteractive == true
        val locked = km?.isKeyguardLocked == true
        if (!interactive || locked || !FocusDetoxStore.isDetoxActive(this)) {
            removeDetoxBlocker()
            return
        }

        val eventPkg = event?.packageName?.toString()?.trim().orEmpty()
        val eventCls = event?.className?.toString()?.trim().orEmpty()
        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString()?.trim().orEmpty() }.getOrDefault("")
        val activePkg = when {
            rootPkg.isNotEmpty() -> rootPkg
            eventPkg.isNotEmpty() -> eventPkg
            else -> currentForegroundPackage.orEmpty()
        }

        if (isAllowedDuringDetox(activePkg, eventCls)) {
            removeDetoxBlocker()
            return
        }

        // デトックス期間中に他アプリ・ホーム画面・最近使ったアプリへ離脱した場合、集中ブラウザへ引き戻す
        showDetoxBlocker()
        val now = SystemClock.uptimeMillis()
        if (now - lastDetoxPullBackMs >= 700L) {
            lastDetoxPullBackMs = now
            runCatching {
                startActivity(FocusBrowserActivity.createLaunchIntent(this))
            }
        }
    }

    private fun showDetoxBlocker() {
        val wm = windowManager ?: return
        if (detoxBlockerView != null) {
            detoxBlockerTimerView?.text = "残り " + FocusDetoxStore.formatRemaining(
                FocusDetoxStore.remainingMs(this)
            )
            return
        }

        fun dpPx(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
        ).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xF5000000.toInt())
            setPadding(dpPx(24), dpPx(24), dpPx(24), dpPx(24))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(AppleMusicSettingsUi.COLOR_CARD)
                cornerRadius = dpPx(22).toFloat()
                setStroke(dpPx(1).coerceAtLeast(1), AppleMusicSettingsUi.COLOR_BORDER)
            }
            setPadding(dpPx(24), dpPx(26), dpPx(24), dpPx(24))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val badge = TextView(this).apply {
            text = "🔒 DETOX LOCK"
            setTextColor(AppleMusicSettingsUi.COLOR_ACCENT)
            textSize = 11.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(AppleMusicSettingsUi.COLOR_ACCENT_SOFT)
                cornerRadius = dpPx(14).toFloat()
                setStroke(dpPx(1).coerceAtLeast(1), 0x66FA2D48)
            }
            setPadding(dpPx(12), dpPx(5), dpPx(12), dpPx(5))
        }
        card.addView(badge)

        val title = TextView(this).apply {
            text = "デトックス集中モード中"
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            textSize = 20f
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpPx(14) }
        }
        card.addView(title)

        val timer = TextView(this).apply {
            text = "残り " + FocusDetoxStore.formatRemaining(FocusDetoxStore.remainingMs(this@MusicLockOverlayService))
            setTextColor(AppleMusicSettingsUi.COLOR_ACCENT)
            textSize = 32f
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpPx(8)
                bottomMargin = dpPx(10)
            }
        }
        detoxBlockerTimerView = timer
        card.addView(timer)

        val desc = TextView(this).apply {
            text = "期間中は許可URL専用の Lunar Browser のみ利用できます。"
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            textSize = 13f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpPx(22)
            }
        }
        card.addView(desc)

        val backBtn = TextView(this).apply {
            text = "Lunar Browser に戻る"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(AppleMusicSettingsUi.COLOR_ACCENT)
                cornerRadius = dpPx(14).toFloat()
            }
            setPadding(dpPx(20), dpPx(14), dpPx(20), dpPx(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpPx(10)
            }
            setOnClickListener {
                runCatching {
                    startActivity(FocusBrowserActivity.createLaunchIntent(this@MusicLockOverlayService))
                }
            }
        }
        card.addView(backBtn)

        val cooldownHint = TextView(this).apply {
            text = "緊急解除は Lunar Browser のメニュー内\n「音楽クールダウン」から曲を最後まで聴くと実行できます"
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            textSize = 12f
            gravity = Gravity.CENTER
            setLineSpacing(dpPx(2).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpPx(6)
            }
        }
        card.addView(cooldownHint)

        container.addView(card)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        runCatching {
            wm.addView(container, lp)
            detoxBlockerView = container
            mainHandler.removeCallbacks(detoxTickerRunnable)
            mainHandler.postDelayed(detoxTickerRunnable, 1000L)
        }
    }

    private fun removeDetoxBlocker() {
        mainHandler.removeCallbacks(detoxTickerRunnable)
        val view = detoxBlockerView ?: return
        detoxBlockerView = null
        detoxBlockerTimerView = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

}
