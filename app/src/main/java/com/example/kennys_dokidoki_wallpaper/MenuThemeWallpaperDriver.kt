package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import java.lang.ref.WeakReference
import android.widget.FrameLayout
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import android.content.MutableContextWrapper
import android.app.Activity
import android.os.PowerManager
import android.app.KeyguardManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Offscreen hardware-accelerated WebView driver that renders the active custom menu theme
 * (e.g. Vivid Wave + Live2D Cubism WebGL + interactive UI) into live wallpaper frames via
 * VirtualDisplay + ImageReader.
 *
 * - Keeps all menu UI buttons visible and interactive via forwarded wallpaper MotionEvents.
 * - Executes in-place actions (character switch, costume update, catalog sync, layout/tone)
 *   directly on the Home Screen.
 * - Launches target app Activities after the theme's OUT animation completes via onLaunchActivity.
 */
/**
 * ホーム画面（ランチャー）表示中に Vivid Wave 等のメニューボタン領域だけへ
 * 極小透明オーバーレイ（TYPE_ACCESSIBILITY_OVERLAY）を重ねてランチャー側のエッジ誤爆を防ぐ共有ストア。
 */
internal object MenuWallpaperTouchShieldStore {
    private const val PREFS_NAME = "settings"
    private const val KEY_SHOW_OUTLINE = "menu_wallpaper_shield_show_outline"

    data class ShieldRect(
        val id: String,
        val leftRatio: Float,
        val topRatio: Float,
        val rightRatio: Float,
        val bottomRatio: Float
    )

    data class ShieldState(
        val wallpaperActive: Boolean = false,
        val modalOpen: Boolean = false,
        val showOutline: Boolean = true,
        val rects: List<ShieldRect> = emptyList()
    )

    private val _state = MutableStateFlow(ShieldState())
    val state: StateFlow<ShieldState> = _state.asStateFlow()

    @Volatile
    private var touchTarget: ((MotionEvent, Int, Int) -> Unit)? = null

    @Volatile
    private var frameProvider: (() -> Bitmap?)? = null

    @Volatile
    private var frameListener: (() -> Unit)? = null

    fun attachDriver(
        handler: ((MotionEvent, Int, Int) -> Unit)?,
        bitmapProvider: (() -> Bitmap?)? = null
    ) {
        touchTarget = handler
        frameProvider = bitmapProvider
    }

    fun setFrameListener(listener: (() -> Unit)?) {
        frameListener = listener
    }

    fun currentFrame(): Bitmap? = frameProvider?.invoke()

    fun notifyFrameUpdated() {
        frameListener?.invoke()
    }

    fun isShowOutlineEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_OUTLINE, true)
    }

    fun syncPrefs(context: Context) {
        val show = isShowOutlineEnabled(context)
        val cur = _state.value
        if (cur.showOutline != show) {
            _state.value = cur.copy(showOutline = show)
        }
    }

    fun setShowOutline(context: Context, show: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHOW_OUTLINE, show)
            .apply()
        val cur = _state.value
        if (cur.showOutline != show) {
            _state.value = cur.copy(showOutline = show)
        }
    }

    fun buildOutlineModeSummary(context: Context): String {
        return if (isShowOutlineEnabled(context)) {
            "シアン枠線を表示（動作確認・デバッグ用）"
        } else {
            "完全透明（枠線・発光なし）"
        }
    }

    fun showOutlineModeDialog(context: Context, onChanged: () -> Unit) {
        val items = arrayOf(
            "完全透明（枠線・発光なし）",
            "シアン枠線を表示（動作確認・デバッグ用）"
        )
        AppleMusicSettingsUi.showChoicePopup(
            context = context,
            title = "タッチシールドの枠線表示",
            items = items
        ) { which ->
            setShowOutline(context, show = (which == 1))
            onChanged()
        }
    }

    fun setWallpaperActive(active: Boolean) {
        val cur = _state.value
        if (cur.wallpaperActive == active) return
        _state.value = cur.copy(wallpaperActive = active)
    }

    fun updateRectsFromJson(jsonStr: String) {
        runCatching {
            val root = JSONObject(jsonStr)
            val modalOpen = root.optBoolean("modalOpen", false)
            val arr = root.optJSONArray("rects")
            val parsed = ArrayList<ShieldRect>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "r$i")
                    val l = obj.optDouble("l", 0.0).toFloat().coerceIn(0f, 1f)
                    val t = obj.optDouble("t", 0.0).toFloat().coerceIn(0f, 1f)
                    val r = obj.optDouble("r", 0.0).toFloat().coerceIn(0f, 1f)
                    val b = obj.optDouble("b", 0.0).toFloat().coerceIn(0f, 1f)
                    if (r - l >= 0.01f && b - t >= 0.01f) {
                        parsed.add(ShieldRect(id, l, t, r, b))
                    }
                }
            }
            val cur = _state.value
            if (cur.modalOpen == modalOpen && cur.rects == parsed) return
            _state.value = cur.copy(modalOpen = modalOpen, rects = parsed)
        }
    }

    fun dispatchScreenTouch(event: MotionEvent, screenWidth: Int, screenHeight: Int): Boolean {
        val handler = touchTarget ?: return false
        handler(event, screenWidth, screenHeight)
        return true
    }
}


internal interface MenuJsBridgeDelegate {
    fun getInitStateJson(): String
    fun getLive2dStatusJson(): String
    fun saveConfigJson(jsonStr: String)
    fun copyToClipboard(text: String): Boolean
    fun openSection(sectionKey: String)
    fun openAiChat()
    fun openOverlaySettings()
    fun triggerOverlay(triggerType: String, triggerTarget: String): String = ""
    fun previewOverlayAnimation(animationId: String) {}
    fun notifyContentReady()
    fun markOverlayTargetReady(token: String) {}
    fun openThemePicker()
    fun openDefaultMenu()
    fun openHomeSettings()
    fun openCloudSyncSettings()
    fun syncLive2dCatalog()
    fun downloadLive2dFolder(folderName: String)
    fun downloadAllLive2dModels()
    fun deleteLocalLive2dFolder(folderName: String)
    fun saveLive2dThumbnail(modelId: String, folderName: String, dataUrl: String, isManual: Boolean)
    fun saveLive2dOutTiming(modelId: String, outEndSec: Double, updatedAtMs: Long)
    fun cancelLive2dDownload()
    fun setSystemBarTone(tone: String) {}
    fun showToast(msg: String)
    fun reportInteractiveRectsJson(jsonStr: String) {}
}

/**
 * ホーム画面のライブ壁紙（MenuThemeWallpaperDriver）とアプリ内メニュー（MenuThemeActivity）で
 * 1つの WebView（PixiJS + Live2D WebGL コンテキスト）を共有・付け替え（reparent）するホスト。
 * 二重メモリ消費を防ぎ、ホーム ⇄ アプリ内メニュー間の切り替えをほぼ0秒で繋ぐ。
 */
internal object SharedMenuWebViewHost {
    enum class Owner { NONE, WALLPAPER, ACTIVITY }

    data class AcquireResult(
        val webView: WebView,
        val reusedLoadedPage: Boolean,
        val wasPaused: Boolean = false,
        val reparented: Boolean = false
    )

    private const val BRIDGE_NAME = "LunarMenu"

    private var appContextRef: Context? = null
    private var contextWrapper: MutableContextWrapper? = null
    private var sharedWebView: WebView? = null

    @Volatile
    private var activeBridgeDelegate: MenuJsBridgeDelegate? = null

    @Volatile
    private var activeWebViewClient: WebViewClient? = null

    @Volatile
    private var activeWebChromeClient: WebChromeClient? = null

    private var currentOwner: Owner = Owner.NONE
    private var activeWallpaperDriverRef: WeakReference<MenuThemeWallpaperDriver>? = null
    private var activeActivityRef: WeakReference<Activity>? = null

    private var loadedThemeId: String = ""
    private var loadedThemeStamp: Long = 0L
    private var pageLoaded: Boolean = false
    private var webViewPaused: Boolean = false

    private val delegatingBridge = object {
        @JavascriptInterface fun getInitStateJson(): String = activeBridgeDelegate?.getInitStateJson().orEmpty().ifBlank { "{}" }
        @JavascriptInterface fun getLive2dStatusJson(): String = activeBridgeDelegate?.getLive2dStatusJson().orEmpty().ifBlank { "{}" }
        @JavascriptInterface fun saveConfigJson(jsonStr: String) { activeBridgeDelegate?.saveConfigJson(jsonStr) }
        @JavascriptInterface fun copyToClipboard(text: String): Boolean = activeBridgeDelegate?.copyToClipboard(text) == true
        @JavascriptInterface fun openSection(sectionKey: String) { activeBridgeDelegate?.openSection(sectionKey) }
        @JavascriptInterface fun openAiChat() { activeBridgeDelegate?.openAiChat() }
        @JavascriptInterface fun openOverlaySettings() { activeBridgeDelegate?.openOverlaySettings() }
        @JavascriptInterface fun triggerOverlay(triggerType: String, triggerTarget: String): String =
            activeBridgeDelegate?.triggerOverlay(triggerType, triggerTarget).orEmpty()
        @JavascriptInterface fun previewOverlayAnimation(animationId: String) { activeBridgeDelegate?.previewOverlayAnimation(animationId) }
        @JavascriptInterface fun notifyContentReady() { activeBridgeDelegate?.notifyContentReady() }
        @JavascriptInterface fun markOverlayTargetReady(token: String) { activeBridgeDelegate?.markOverlayTargetReady(token) }
        @JavascriptInterface fun openThemePicker() { activeBridgeDelegate?.openThemePicker() }
        @JavascriptInterface fun openDefaultMenu() { activeBridgeDelegate?.openDefaultMenu() }
        @JavascriptInterface fun openHomeSettings() { activeBridgeDelegate?.openHomeSettings() }
        @JavascriptInterface fun openCloudSyncSettings() { activeBridgeDelegate?.openCloudSyncSettings() }
        @JavascriptInterface fun syncLive2dCatalog() { activeBridgeDelegate?.syncLive2dCatalog() }
        @JavascriptInterface fun downloadLive2dFolder(folderName: String) { activeBridgeDelegate?.downloadLive2dFolder(folderName) }
        @JavascriptInterface fun downloadAllLive2dModels() { activeBridgeDelegate?.downloadAllLive2dModels() }
        @JavascriptInterface fun deleteLocalLive2dFolder(folderName: String) { activeBridgeDelegate?.deleteLocalLive2dFolder(folderName) }
        @JavascriptInterface fun saveLive2dThumbnail(modelId: String, folderName: String, dataUrl: String, isManual: Boolean) {
            activeBridgeDelegate?.saveLive2dThumbnail(modelId, folderName, dataUrl, isManual)
        }
        @JavascriptInterface fun saveLive2dOutTiming(modelId: String, outEndSec: Double, updatedAtMs: Long) {
            activeBridgeDelegate?.saveLive2dOutTiming(modelId, outEndSec, updatedAtMs)
        }
        @JavascriptInterface fun cancelLive2dDownload() { activeBridgeDelegate?.cancelLive2dDownload() }
        @JavascriptInterface fun setSystemBarTone(tone: String) { activeBridgeDelegate?.setSystemBarTone(tone) }
        @JavascriptInterface fun showToast(msg: String) { activeBridgeDelegate?.showToast(msg) }
        @JavascriptInterface fun reportInteractiveRectsJson(jsonStr: String) { activeBridgeDelegate?.reportInteractiveRectsJson(jsonStr) }
    }

    private val delegatingWebViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            return activeWebViewClient?.shouldInterceptRequest(view, request)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (!url.isNullOrBlank() && url != "about:blank") {
                pageLoaded = true
            }
            activeWebViewClient?.onPageFinished(view, url)
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            val handled = activeWebViewClient?.onRenderProcessGone(view, detail) ?: true
            handleRenderProcessGone()
            return handled
        }
    }

    private val delegatingWebChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            return activeWebChromeClient?.onConsoleMessage(consoleMessage)
                ?: super.onConsoleMessage(consoleMessage)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun getOrCreateWebView(baseContext: Context): WebView {
        val appCtx = baseContext.applicationContext
        appContextRef = appCtx
        val existing = sharedWebView
        if (existing != null) {
            contextWrapper?.baseContext = baseContext
            return existing
        }
        val wrapper = MutableContextWrapper(baseContext)
        contextWrapper = wrapper
        val view = WebView(wrapper).apply {
            setBackgroundColor(Color.parseColor("#13141A"))
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = false
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            addJavascriptInterface(delegatingBridge, BRIDGE_NAME)
            webViewClient = delegatingWebViewClient
            webChromeClient = delegatingWebChromeClient
        }
        sharedWebView = view
        return view
    }

    fun acquireForWallpaper(
        presentationContext: Context,
        container: FrameLayout,
        themeId: String,
        themeStamp: Long,
        driver: MenuThemeWallpaperDriver,
        bridgeDelegate: MenuJsBridgeDelegate,
        client: WebViewClient
    ): AcquireResult {
        val view = getOrCreateWebView(presentationContext)
        activeBridgeDelegate = bridgeDelegate
        activeWebViewClient = client
        activeWebChromeClient = null
        currentOwner = Owner.WALLPAPER
        activeWallpaperDriverRef = WeakReference(driver)

        view.isFocusable = false
        view.isFocusableInTouchMode = false
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }

        val reparented = view.parent !== container
        if (reparented) {
            (view.parent as? ViewGroup)?.removeView(view)
            container.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        val wasPaused = webViewPaused
        if (wasPaused || reparented) {
            runCatching { view.onResume() }
            runCatching { view.resumeTimers() }
            webViewPaused = false
        }

        val reused = pageLoaded && loadedThemeId == themeId && loadedThemeStamp == themeStamp
        return AcquireResult(view, reused, wasPaused = wasPaused, reparented = reparented)
    }

    fun acquireForActivity(
        activity: Activity,
        container: FrameLayout,
        themeId: String,
        themeStamp: Long,
        forceClearCache: Boolean,
        bridgeDelegate: MenuJsBridgeDelegate,
        client: WebViewClient,
        chromeClient: WebChromeClient
    ): AcquireResult {
        val view = getOrCreateWebView(activity)
        activeBridgeDelegate = bridgeDelegate
        activeWebViewClient = client
        activeWebChromeClient = chromeClient
        currentOwner = Owner.ACTIVITY
        activeActivityRef = WeakReference(activity)

        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_AUTO
        }

        val reparented = view.parent !== container
        if (reparented) {
            (view.parent as? ViewGroup)?.removeView(view)
            container.addView(
                view,
                0,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        val wasPaused = webViewPaused
        if (wasPaused || reparented) {
            runCatching { view.onResume() }
            runCatching { view.resumeTimers() }
            webViewPaused = false
        }

        val reused = !forceClearCache && pageLoaded && loadedThemeId == themeId && loadedThemeStamp == themeStamp
        return AcquireResult(view, reused, wasPaused = wasPaused, reparented = reparented)
    }

    fun markThemeLoadStarted(themeId: String, themeStamp: Long) {
        loadedThemeId = themeId
        loadedThemeStamp = themeStamp
        pageLoaded = false
    }

    fun invalidateLoadedPage() {
        pageLoaded = false
    }

    fun isOwnedByWallpaper(driver: MenuThemeWallpaperDriver): Boolean {
        return currentOwner == Owner.WALLPAPER && activeWallpaperDriverRef?.get() === driver
    }

    fun isOwnedByActivity(activity: Activity): Boolean {
        return currentOwner == Owner.ACTIVITY && activeActivityRef?.get() === activity
    }

    fun releaseFromWallpaper(driver: MenuThemeWallpaperDriver) {
        if (activeWallpaperDriverRef?.get() === driver) {
            activeWallpaperDriverRef = null
        }
        if (currentOwner != Owner.WALLPAPER) return
        currentOwner = Owner.NONE
        // VirtualDisplay 破棄後に別ディスプレイへ付け替えると WebGL コンテキストが暗転・停止するケースがあるため、
        // 次回取得時にクリーンに再描画できるよう pageLoaded を無効化しておく（Activity 所有時はここを通らない）。
        pageLoaded = false
        webViewPaused = true
        sharedWebView?.let { view ->
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            runCatching { view.onPause() }
        }
        appContextRef?.let { contextWrapper?.baseContext = it }
    }

    fun releaseFromActivity(activity: Activity) {
        if (activeActivityRef?.get() === activity) {
            activeActivityRef = null
        }
        if (currentOwner != Owner.ACTIVITY) return
        currentOwner = Owner.NONE
        sharedWebView?.let { view ->
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        }
        appContextRef?.let { contextWrapper?.baseContext = it }
        activeWallpaperDriverRef?.get()?.reclaimSharedWebViewIfActive()
    }

    fun handleRenderProcessGone() {
        sharedWebView?.let { view ->
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            runCatching { view.destroy() }
        }
        sharedWebView = null
        pageLoaded = false
        webViewPaused = false
        loadedThemeId = ""
        loadedThemeStamp = 0L
        currentOwner = Owner.NONE
    }
}

class MenuThemeWallpaperDriver(
    private val appContext: Context,
    private val onFrameReady: () -> Unit,
    private val onLaunchActivity: (Intent, Int) -> Unit
) {
    companion object {
        private const val TAG = "MenuThemeWallpaperDriver"
        private const val DISPLAY_NAME = "KennysMenuThemeWallpaper"
        private const val BRIDGE_NAME = "LunarMenu"
        private const val UTF8 = "UTF-8"
        private const val BLANK_URL = "about:blank"
        private const val MAX_QUEUE_IMAGES = 4
        private const val MAX_DRAIN_ITERATIONS = 8
        private const val PIXEL_BYTES_RGBA = 4
        private const val HTTP_NOT_FOUND = 404
        private const val COLD_START_SETTLE_MS = 280L
        private const val RESIZE_DEBOUNCE_MS = 450L
        private const val FRAME_WATCHDOG_MS = 2200L
        private const val DEEP_PAUSE_DELAY_MS = 180_000L
        private const val PREWARM_TIMEOUT_MS = 1200L
        private const val BG_SNAPSHOT_WINDOW_MS = 220L

        fun prewarmActiveForHomeReturn() {
            lastInstance?.prewarmForHomeReturn()
        }
        private const val MAX_RENDER_EDGE_PX = 3840
        private const val PREFS_MENU_CONFIG = "lunar_menu_live2d_prefs"
        private const val KEY_CONFIG_JSON = "menu_theme_config_json"
        private const val REQ_CODE_BASE = 2400

        @Volatile
        private var lastInstance: MenuThemeWallpaperDriver? = null

        fun peekLatestFrameCopy(): Bitmap? {
            val frame = lastInstance?.latestFrame ?: return null
            if (frame.isRecycled) return null
            return try {
                frame.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val driverScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeDownloadJob: Job? = null

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: MenuThemePresentation? = null
    private var webView: WebView? = null

    private var heldHardwareImage: Image? = null
    private val softwareBuffers = arrayOfNulls<Bitmap>(2)
    private var softwareIndex = 0
    private var paddedScratchBitmap: Bitmap? = null

    @Volatile
    private var latestFrame: Bitmap? = null

    private var activeThemeId: String = LunarThemeManager.THEME_ID_DEFAULT
    private var loadedThemeStamp: Long = 0L
    private var surfaceWidthPx = 0
    private var surfaceHeightPx = 0
    private var renderWidth = 0
    private var renderHeight = 0
    private var renderDensityDpi = 320
    private var pendingResizeWidth = 0
    private var pendingResizeHeight = 0
    private var pipelineReady = false
    private var active = false
    private var pageReady = false

    private var coldBuildRunnable: Runnable? = null
    private var resizeRunnable: Runnable? = null
    private var watchdogRunnable: Runnable? = null
    private var deepPauseRunnable: Runnable? = null
    private var prewarmTimeoutRunnable: Runnable? = null
    private var bgSnapshotDoneRunnable: Runnable? = null
    private var deepPaused = false
    private var prewarming = false
    private var capturingBgSnapshot = false
    private var lastPushedSectionsJson: String? = null

    private var pendingConfigSync = false
    private var configPrefsListenerRegistered = false

    @Volatile
    private var lastWrittenConfigJson: String? = null

    private val menuConfigPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key != KEY_CONFIG_JSON) return@OnSharedPreferenceChangeListener
        val latest = prefs.getString(KEY_CONFIG_JSON, null)
        if (latest != null && latest == lastWrittenConfigJson) {
            lastWrittenConfigJson = null
            return@OnSharedPreferenceChangeListener
        }
        lastWrittenConfigJson = null
        mainHandler.post {
            if (active && pageReady && webView != null) {
                evaluateConfigSyncOnWebView()
            } else {
                pendingConfigSync = true
            }
        }
    }

    init {
        lastInstance = this
        MenuWallpaperTouchShieldStore.syncPrefs(appContext)
        MenuWallpaperTouchShieldStore.attachDriver(
            handler = { ev, sw, sh -> dispatchTouchEvent(ev, sw, sh) },
            bitmapProvider = { latestFrame }
        )
        appContext.getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(menuConfigPrefsListener)
        configPrefsListenerRegistered = true
    }

    fun currentFrame(): Bitmap? = latestFrame

    fun showActiveTheme(surfaceWidth: Int, surfaceHeight: Int) {
        lastInstance = this
        surfaceWidthPx = surfaceWidth.coerceAtLeast(1)
        surfaceHeightPx = surfaceHeight.coerceAtLeast(1)

        val nextThemeId = LunarThemeManager.getActiveMenuThemeId(appContext)
        if (!LunarThemeManager.hasActiveMenuTheme(appContext)) {
            active = false
            MenuWallpaperTouchShieldStore.setWallpaperActive(false)
            return
        }
        val themeDir = LunarThemeManager.getMenuThemeDir(appContext, nextThemeId)
        val stamp = computeThemeVersionStamp(themeDir)

        val dims = computeNativeRenderSize(surfaceWidthPx, surfaceHeightPx)
        val nextDpi = computeScaledDensityDpi(dims.width, surfaceWidthPx)

        val themeChanged = (nextThemeId != activeThemeId) || (stamp != loadedThemeStamp)
        activeThemeId = nextThemeId
        active = true
        MenuWallpaperTouchShieldStore.syncPrefs(appContext)
        MenuWallpaperTouchShieldStore.attachDriver(
            handler = { ev, sw, sh -> dispatchTouchEvent(ev, sw, sh) },
            bitmapProvider = { latestFrame }
        )
        MenuWallpaperTouchShieldStore.setWallpaperActive(true)

        if (!pipelineReady) {
            renderDensityDpi = nextDpi
            loadedThemeStamp = stamp
            scheduleColdBuild(dims.width, dims.height)
            return
        }

        if (themeChanged) {
            loadedThemeStamp = stamp
            pageReady = false
            imageReader?.let { reader ->
                drainImageReader(reader)
                reader.setOnImageAvailableListener({ r -> consumeFrame(r) }, mainHandler)
            }
            webView?.let { view ->
                try {
                    view.onResume()
                    view.clearCache(true)
                    view.loadUrl(buildThemeUrl(activeThemeId, loadedThemeStamp))
                } catch (t: Throwable) {
                    Log.w(TAG, "Theme reload failed", t)
                }
            }
            armFrameWatchdog()
        } else {
            resumeExistingPipeline()
        }

        if (dims.width != renderWidth || dims.height != renderHeight) {
            renderDensityDpi = nextDpi
            scheduleInPlaceResize(dims.width, dims.height)
        }
    }

    fun onSurfaceResize(surfaceWidth: Int, surfaceHeight: Int) {
        if (!active || !pipelineReady) return
        surfaceWidthPx = surfaceWidth.coerceAtLeast(1)
        surfaceHeightPx = surfaceHeight.coerceAtLeast(1)
        val dims = computeNativeRenderSize(surfaceWidthPx, surfaceHeightPx)
        val nextDpi = computeScaledDensityDpi(dims.width, surfaceWidthPx)
        if (dims.width != renderWidth || dims.height != renderHeight) {
            renderDensityDpi = nextDpi
            scheduleInPlaceResize(dims.width, dims.height)
        }
    }

    /**
     * Forwards wallpaper touch events into the offscreen WebView (scaled to render coordinates)
     * so interactive menu buttons, modals, and Live2D tap reactions fire directly on the Home Screen.
     */
    fun dispatchTouchEvent(event: MotionEvent, surfaceWidth: Int, surfaceHeight: Int) {
        if (!active || !pipelineReady) return
        val view = webView ?: return
        val w = renderWidth
        val h = renderHeight
        if (w <= 0 || h <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0) return

        val action = event.actionMasked
        if (action != MotionEvent.ACTION_DOWN &&
            action != MotionEvent.ACTION_POINTER_DOWN &&
            action != MotionEvent.ACTION_MOVE &&
            action != MotionEvent.ACTION_POINTER_UP &&
            action != MotionEvent.ACTION_UP &&
            action != MotionEvent.ACTION_CANCEL
        ) {
            return
        }

        val scaleX = w.toFloat() / surfaceWidth.toFloat()
        val scaleY = h.toFloat() / surfaceHeight.toFloat()
        val copy = MotionEvent.obtain(event)
        val matrix = Matrix().apply { setScale(scaleX, scaleY) }
        copy.transform(matrix)
        try {
            view.dispatchTouchEvent(copy)
        } catch (t: Throwable) {
            Log.w(TAG, "WebView touch dispatch failed", t)
        } finally {
            copy.recycle()
        }
    }

    fun dispatchTap() {
        if (!active || !pageReady) return
        webView?.let { view ->
            try {
                view.evaluateJavascript(
                    "try { if (typeof window.onLunarWallpaperTap === 'function') window.onLunarWallpaperTap(); } catch(e) {}",
                    null
                )
            } catch (_: Throwable) {
            }
        }
    }

    fun pause() {
        active = false
        MenuWallpaperTouchShieldStore.setWallpaperActive(false)
        cancelPendingCallbacks()

        val pm = appContext.getSystemService(PowerManager::class.java)
        val km = appContext.getSystemService(KeyguardManager::class.java)
        val screenOffOrLocked = (pm?.isInteractive != true) || (km?.isKeyguardLocked == true)

        if (!SharedMenuWebViewHost.isOwnedByWallpaper(this)) {
            imageReader?.let { drainImageReader(it) }
            return
        }

        val view = webView
        if (view == null) {
            imageReader?.let { drainImageReader(it) }
            return
        }

        if (screenOffOrLocked) {
            // 画面消灯・ロック時は即座に深い省電力モードへ移行
            imageReader?.let { drainImageReader(it) }
            runCatching {
                view.evaluateJavascript(
                    "try { if (typeof window.onLunarMenuPause === 'function') window.onLunarMenuPause(); } catch(e) {}"
                ) {
                    if (!active && !prewarming && SharedMenuWebViewHost.isOwnedByWallpaper(this)) {
                        runCatching { view.onPause() }
                        deepPaused = true
                    }
                }
            }.onFailure {
                runCatching { view.onPause() }
                deepPaused = true
            }
            return
        }

        // 画面点灯中の他アプリ閲覧時：
        // 1) アウト演出直後なら裏で1フレームだけ待機フレームを仕込んで latestFrame を更新
        // 2) JS ticker を止めて CPU/GPU 負荷をほぼ 0 にしつつ、Chromium コンポジタは温かいまま保持（即復帰用）
        // 3) 3分以上戻らなければ自動的に view.onPause() で深い省電力へ移行
        capturingBgSnapshot = true
        runCatching {
            view.evaluateJavascript(
                "try { if (typeof window.onLunarMenuPrepareBackgroundSnapshot === 'function') window.onLunarMenuPrepareBackgroundSnapshot(); else if (typeof window.onLunarMenuPause === 'function') window.onLunarMenuPause(); } catch(e) {}",
                null
            )
        }
        val doneSnap = Runnable {
            bgSnapshotDoneRunnable = null
            capturingBgSnapshot = false
            if (!active && !prewarming) {
                imageReader?.let { drainImageReader(it) }
            }
        }
        bgSnapshotDoneRunnable = doneSnap
        mainHandler.postDelayed(doneSnap, BG_SNAPSHOT_WINDOW_MS)

        val deepTask = Runnable {
            deepPauseRunnable = null
            if (!active && !prewarming && SharedMenuWebViewHost.isOwnedByWallpaper(this)) {
                webView?.let { wv ->
                    runCatching { wv.onPause() }
                    deepPaused = true
                }
            }
        }
        deepPauseRunnable = deepTask
        mainHandler.postDelayed(deepTask, DEEP_PAUSE_DELAY_MS)
    }

    /**
     * ホームジェスチャーや Recents 遷移の兆候を検知した瞬間に先読みで描画を再開する。
     * 実際にホーム画面へ戻らなかった場合は 1.2 秒後に自動停止して省電力を維持する。
     */
    fun prewarmForHomeReturn() {
        mainHandler.post {
            if (active || prewarming || !pipelineReady || !pageReady) return@post
            if (!SharedMenuWebViewHost.isOwnedByWallpaper(this)) return@post
            val view = webView ?: return@post

            deepPauseRunnable?.let { mainHandler.removeCallbacks(it) }
            deepPauseRunnable = null
            bgSnapshotDoneRunnable?.let { mainHandler.removeCallbacks(it) }
            bgSnapshotDoneRunnable = null
            capturingBgSnapshot = false
            prewarming = true

            imageReader?.let { reader ->
                reader.setOnImageAvailableListener({ r -> consumeFrame(r) }, mainHandler)
            }
            if (deepPaused) {
                runCatching {
                    view.onResume()
                    view.resumeTimers()
                }
                deepPaused = false
            }
            runCatching {
                view.invalidate()
                view.evaluateJavascript(
                    "try { if (typeof window.onLunarMenuPrewarm === 'function') window.onLunarMenuPrewarm(); else if (typeof window.onLunarMenuResume === 'function') window.onLunarMenuResume(); } catch(e) {}",
                    null
                )
            }

            prewarmTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            val timeout = Runnable {
                prewarmTimeoutRunnable = null
                if (!active && prewarming) {
                    prewarming = false
                    if (SharedMenuWebViewHost.isOwnedByWallpaper(this)) {
                        webView?.let { wv ->
                            runCatching {
                                wv.evaluateJavascript(
                                    "try { if (typeof window.onLunarMenuPause === 'function') window.onLunarMenuPause(); } catch(e) {}",
                                    null
                                )
                            }
                        }
                    }
                    imageReader?.let { drainImageReader(it) }
                }
            }
            prewarmTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, PREWARM_TIMEOUT_MS)
        }
    }

    fun purgeIdleTextures(reason: String = "wallpaper_bg_idle") {
        if (active || !pipelineReady || !SharedMenuWebViewHost.isOwnedByWallpaper(this)) return
        val reasonLiteral = JSONObject.quote(reason)
        webView?.let { view ->
            try {
                view.evaluateJavascript(
                    "try { if (typeof window.onLunarMenuIdlePurge === 'function') window.onLunarMenuIdlePurge($reasonLiteral); } catch(e) {}",
                    null
                )
            } catch (t: Throwable) {
                Log.w(TAG, "JS idle purge failed", t)
            }
        }
    }

    fun stop() {
        active = false
        MenuWallpaperTouchShieldStore.setWallpaperActive(false)
        pipelineReady = false
        pageReady = false
        deepPaused = false
        lastPushedSectionsJson = null
        renderWidth = 0
        renderHeight = 0
        cancelPendingCallbacks()
        activeDownloadJob?.cancel()
        activeDownloadJob = null

        imageReader?.let { reader ->
            reader.setOnImageAvailableListener(null, null)
            drainImageReader(reader)
        }
        releaseFrameBuffers()

        if (SharedMenuWebViewHost.isOwnedByWallpaper(this)) {
            webView?.let { view ->
                try {
                    view.evaluateJavascript(
                        "try { if (typeof window.onLunarMenuPause === 'function') window.onLunarMenuPause(); } catch(e) {}",
                        null
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "WebView pause on stop failed", t)
                }
            }
        }
        SharedMenuWebViewHost.releaseFromWallpaper(this)

        try {
            presentation?.dismiss()
        } catch (t: Throwable) {
            Log.w(TAG, "Presentation dismiss failed", t)
        }
        presentation = null
        webView = null

        try {
            virtualDisplay?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "VirtualDisplay release failed", t)
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "ImageReader close failed", t)
        }
        imageReader = null

        if (lastInstance === this) {
            lastInstance = null
        }
    }

    fun destroy() {
        MenuWallpaperTouchShieldStore.setWallpaperActive(false)
        if (lastInstance === this) {
            MenuWallpaperTouchShieldStore.attachDriver(null, null)
        }
        if (configPrefsListenerRegistered) {
            runCatching {
                appContext.getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
                    .unregisterOnSharedPreferenceChangeListener(menuConfigPrefsListener)
            }
            configPrefsListenerRegistered = false
        }
        stop()
        driverScope.cancel()
    }

    private fun computeNativeRenderSize(surfaceWidth: Int, surfaceHeight: Int): RenderDimensions {
        val safeW = surfaceWidth.coerceAtLeast(ThreeJsPolicy.MIN_RENDER_EDGE_PX)
        val safeH = surfaceHeight.coerceAtLeast(ThreeJsPolicy.MIN_RENDER_EDGE_PX)
        val longest = maxOf(safeW, safeH)
        if (longest <= MAX_RENDER_EDGE_PX) {
            return RenderDimensions(
                width = (safeW and 1.inv()).coerceAtLeast(ThreeJsPolicy.MIN_RENDER_EDGE_PX),
                height = (safeH and 1.inv()).coerceAtLeast(ThreeJsPolicy.MIN_RENDER_EDGE_PX)
            )
        }
        val scale = MAX_RENDER_EDGE_PX.toFloat() / longest.toFloat()
        val scaledW = (safeW * scale).roundToInt()
        val scaledH = (safeH * scale).roundToInt()
        return RenderDimensions(
            width = (scaledW and 1.inv()).coerceAtLeast(ThreeJsPolicy.MIN_RENDER_EDGE_PX),
            height = (scaledH and 1.inv()).coerceAtLeast(ThreeJsPolicy.MIN_RENDER_EDGE_PX)
        )
    }

    private fun computeScaledDensityDpi(renderW: Int, physW: Int): Int {
        val baseDpi = appContext.resources.displayMetrics.densityDpi.coerceAtLeast(160)
        val safePhysW = physW.coerceAtLeast(1)
        if (kotlin.math.abs(renderW - safePhysW) <= 2) {
            return baseDpi.coerceIn(120, 720)
        }
        val ratio = renderW.toFloat() / safePhysW.toFloat()
        return (baseDpi * ratio).roundToInt().coerceIn(120, 720)
    }

    private fun resolveSystemBarInsetDp(name: String, fallbackDp: Int): Int {
        return try {
            val res = appContext.resources
            val id = res.getIdentifier(name, "dimen", "android")
            if (id > 0) {
                val px = res.getDimensionPixelSize(id)
                val density = res.displayMetrics.density.coerceAtLeast(1f)
                (px / density).roundToInt().coerceAtLeast(0)
            } else {
                fallbackDp
            }
        } catch (_: Throwable) {
            fallbackDp
        }
    }

    private fun computeThemeVersionStamp(themeDir: File): Long {
        var latest = themeDir.lastModified()
        val keyFiles = arrayOf("index.html", "app.js", "style.css", "vivid_bg.js")
        for (name in keyFiles) {
            val f = File(themeDir, name)
            if (f.isFile && f.lastModified() > latest) {
                latest = f.lastModified()
            }
        }
        return if (latest > 0L) latest else 1L
    }

    private fun buildThemeUrl(themeId: String, stamp: Long): String {
        return "https://lunar.local/theme/index.html?wallpaper=1&t=$themeId&v=$stamp"
    }

    private fun buildSectionsPayload(): JSONObject {
        val sections = HomeSectionOrder.load(appContext)
        val arr = JSONArray()
        sections.forEach { sec ->
            arr.put(JSONObject().apply {
                put("key", sec.name)
                put("label", sec.label)
                put("accent", sectionAccentHex(sec))
                put("icon", sectionGlyph(sec))
            })
        }
        return JSONObject().put("sections", arr)
    }

    private fun sectionAccentHex(section: HomeSection): String = when (section) {
        HomeSection.VISUAL -> "#FA2D48"
        HomeSection.MUSIC -> "#FF6B8A"
        HomeSection.DIARY -> "#5AC8FA"
        HomeSection.SCRIPTS -> "#A855F7"
        HomeSection.SETTINGS -> "#94A3B8"
    }

    private fun sectionGlyph(section: HomeSection): String = when (section) {
        HomeSection.VISUAL -> "🖼️"
        HomeSection.MUSIC -> "🎵"
        HomeSection.DIARY -> "📅"
        HomeSection.SCRIPTS -> "⚡"
        HomeSection.SETTINGS -> "⚙️"
    }

    private fun intentFor(section: HomeSection): Intent = when (section) {
        HomeSection.VISUAL -> if (LunarThemeManager.hasActiveVisualTheme(appContext)) {
            Intent(appContext, VisualThemeActivity::class.java)
        } else {
            Intent(appContext, MainActivity::class.java).putExtra(HomeSection.EXTRA_KEY, section.name)
        }
        HomeSection.MUSIC -> Intent(appContext, MusicActivity::class.java)
        HomeSection.DIARY -> Intent(appContext, DiaryCalendarActivity::class.java)
        HomeSection.SCRIPTS -> Intent(appContext, ScriptsActivity::class.java)
        else -> Intent(appContext, MainActivity::class.java).putExtra(HomeSection.EXTRA_KEY, section.name)
    }

    private fun evaluateConfigSyncOnWebView() {
        val view = webView ?: return
        try {
            view.evaluateJavascript(
                "try { if (typeof window.onLunarMenuConfigSynced === 'function') window.onLunarMenuConfigSynced(); else if (typeof window.onLunarWallpaperReloadConfig === 'function') window.onLunarWallpaperReloadConfig(); } catch(e) {}",
                null
            )
        } catch (t: Throwable) {
            Log.w(TAG, "JS config sync failed", t)
        }
    }

    private fun pushJsCallback(fnName: String, payload: JSONObject) {
        val view = webView ?: return
        val json = payload.toString()
        mainHandler.post {
            try {
                view.evaluateJavascript(
                    "try { if (typeof window.$fnName === 'function') window.$fnName($json); } catch(e) {}",
                    null
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun cancelPendingCallbacks() {
        coldBuildRunnable?.let { mainHandler.removeCallbacks(it) }
        coldBuildRunnable = null
        resizeRunnable?.let { mainHandler.removeCallbacks(it) }
        resizeRunnable = null
        disarmFrameWatchdog()
    }

    private fun scheduleColdBuild(width: Int, height: Int) {
        coldBuildRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            coldBuildRunnable = null
            if (!active || pipelineReady) return@Runnable
            buildPipeline(width, height)
        }
        coldBuildRunnable = task
        mainHandler.postDelayed(task, COLD_START_SETTLE_MS)
    }

    private fun scheduleInPlaceResize(width: Int, height: Int) {
        pendingResizeWidth = width
        pendingResizeHeight = height
        resizeRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            resizeRunnable = null
            if (!active || !pipelineReady) return@Runnable
            resizePipelineInPlace(pendingResizeWidth, pendingResizeHeight)
        }
        resizeRunnable = task
        mainHandler.postDelayed(task, RESIZE_DEBOUNCE_MS)
    }

    private fun armFrameWatchdog() {
        disarmFrameWatchdog()
        val task = Runnable {
            watchdogRunnable = null
            if (!active || latestFrame != null) return@Runnable
            val width = renderWidth.takeIf { it > 0 } ?: return@Runnable
            val height = renderHeight.takeIf { it > 0 } ?: return@Runnable
            Log.w(TAG, "No menu theme frame received; rebuilding pipeline")
            SharedMenuWebViewHost.invalidateLoadedPage()
            stop()
            active = true
            buildPipeline(width, height)
        }
        watchdogRunnable = task
        mainHandler.postDelayed(task, FRAME_WATCHDOG_MS)
    }

    private fun disarmFrameWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
        deepPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        deepPauseRunnable = null
        prewarmTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        prewarmTimeoutRunnable = null
        bgSnapshotDoneRunnable?.let { mainHandler.removeCallbacks(it) }
        bgSnapshotDoneRunnable = null
        prewarming = false
        capturingBgSnapshot = false
    }

    private fun buildPipeline(width: Int, height: Int) {
        val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val reader = createImageReader(width, height) ?: return
        reader.setOnImageAvailableListener({ r -> consumeFrame(r) }, mainHandler)

        val opened = openVirtualPresentation(displayManager, width, height, reader.surface)
        if (opened == null) {
            reader.setOnImageAvailableListener(null, null)
            runCatching { reader.close() }
            return
        }

        imageReader = reader
        virtualDisplay = opened.first
        presentation = opened.second
        renderWidth = width
        renderHeight = height
        pipelineReady = true
        armFrameWatchdog()
    }

    private fun openVirtualPresentation(
        displayManager: DisplayManager,
        width: Int,
        height: Int,
        surface: Surface
    ): Pair<VirtualDisplay, MenuThemePresentation>? {
        val primaryFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val primary = tryShowPresentation(displayManager, width, height, surface, primaryFlags)
        if (primary != null) return primary

        val fallbackFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        return tryShowPresentation(displayManager, width, height, surface, fallbackFlags)
    }

    private fun tryShowPresentation(
        displayManager: DisplayManager,
        width: Int,
        height: Int,
        surface: Surface,
        flags: Int
    ): Pair<VirtualDisplay, MenuThemePresentation>? {
        val vd = try {
            displayManager.createVirtualDisplay(
                DISPLAY_NAME,
                width,
                height,
                renderDensityDpi,
                surface,
                flags
            )
        } catch (t: Throwable) {
            Log.w(TAG, "createVirtualDisplay failed for flags=$flags", t)
            null
        } ?: return null

        val targetDisplay = vd.display
        if (targetDisplay == null) {
            runCatching { vd.release() }
            return null
        }

        return try {
            val pres = MenuThemePresentation(appContext, targetDisplay)
            pres.show()
            vd to pres
        } catch (t: Throwable) {
            Log.w(TAG, "Presentation.show failed for flags=$flags", t)
            runCatching { vd.release() }
            null
        }
    }

    internal fun reclaimSharedWebViewIfActive() {
        mainHandler.post {
            if (active && pipelineReady) {
                presentation?.attachSharedWebView()
            }
        }
    }

    private fun resumeExistingPipeline() {
        deepPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        deepPauseRunnable = null
        prewarmTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        prewarmTimeoutRunnable = null
        bgSnapshotDoneRunnable?.let { mainHandler.removeCallbacks(it) }
        bgSnapshotDoneRunnable = null
        val wasPrewarming = prewarming
        prewarming = false
        capturingBgSnapshot = false

        imageReader?.let { reader ->
            if (!wasPrewarming) {
                drainImageReader(reader)
            }
            reader.setOnImageAvailableListener({ r -> consumeFrame(r) }, mainHandler)
        }
        val wasAlreadyOwned = SharedMenuWebViewHost.isOwnedByWallpaper(this)
        presentation?.attachSharedWebView(skipResumeJs = true)
        webView?.let { view ->
            try {
                if (deepPaused || !wasAlreadyOwned) {
                    view.onResume()
                    view.resumeTimers()
                    deepPaused = false
                }
                view.invalidate()
                if (pageReady) {
                    val needConfigSync = pendingConfigSync || !wasAlreadyOwned
                    pendingConfigSync = false
                    val sectionsStr = buildSectionsPayload().toString()
                    val sectionsChanged = sectionsStr != lastPushedSectionsJson
                    if (sectionsChanged) {
                        lastPushedSectionsJson = sectionsStr
                    }
                    val payloadArg = if (sectionsChanged) sectionsStr else "null"
                    val modeCall = if (!wasAlreadyOwned) {
                        "if (typeof window.setLunarWallpaperMode === 'function') window.setLunarWallpaperMode(true); "
                    } else {
                        ""
                    }
                    val configCall = if (needConfigSync) {
                        "if (typeof window.onLunarMenuConfigSynced === 'function') window.onLunarMenuConfigSynced(); else if (typeof window.onLunarWallpaperReloadConfig === 'function') window.onLunarWallpaperReloadConfig(); "
                    } else {
                        ""
                    }
                    view.evaluateJavascript(
                        "try { ${modeCall}${configCall}if (typeof window.onLunarMenuResume === 'function') window.onLunarMenuResume($payloadArg); } catch(e) {}",
                        null
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "WebView resume failed", t)
            }
        }
        armFrameWatchdog()
    }

    private fun resizePipelineInPlace(width: Int, height: Int) {
        val vd = virtualDisplay ?: return
        if (width == renderWidth && height == renderHeight) return

        val newReader = createImageReader(width, height) ?: return
        newReader.setOnImageAvailableListener({ r -> consumeFrame(r) }, mainHandler)
        val oldReader = imageReader
        oldReader?.setOnImageAvailableListener(null, null)

        try {
            vd.resize(width, height, renderDensityDpi)
            vd.setSurface(newReader.surface)
        } catch (t: Throwable) {
            Log.w(TAG, "VirtualDisplay in-place resize failed", t)
            newReader.setOnImageAvailableListener(null, null)
            runCatching { newReader.close() }
            oldReader?.setOnImageAvailableListener({ r -> consumeFrame(r) }, mainHandler)
            return
        }

        releaseFrameBuffers()
        if (oldReader != null) {
            drainImageReader(oldReader)
            runCatching { oldReader.close() }
        }

        imageReader = newReader
        renderWidth = width
        renderHeight = height
        if (active) {
            webView?.invalidate()
        }
    }

    private fun drainImageReader(reader: ImageReader) {
        var count = 0
        while (count < MAX_DRAIN_ITERATIONS) {
            val next = try {
                reader.acquireNextImage()
            } catch (_: Throwable) {
                null
            } ?: break
            closeQuietly(next)
            count++
        }
    }

    private fun releaseFrameBuffers() {
        latestFrame = null
        closeQuietly(heldHardwareImage)
        heldHardwareImage = null
        softwareBuffers[0] = null
        softwareBuffers[1] = null
        paddedScratchBitmap = null
    }

    private fun createImageReader(width: Int, height: Int): ImageReader? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val usage = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                    HardwareBuffer.USAGE_CPU_READ_RARELY
                return ImageReader.newInstance(
                    width,
                    height,
                    PixelFormat.RGBA_8888,
                    MAX_QUEUE_IMAGES,
                    usage
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Hardware ImageReader unavailable, falling back to CPU reader", t)
            }
        }

        return try {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_QUEUE_IMAGES)
        } catch (t: Throwable) {
            Log.e(TAG, "Software ImageReader creation failed", t)
            null
        }
    }

    private fun consumeFrame(reader: ImageReader) {
        if (!active && !prewarming && !capturingBgSnapshot) {
            drainImageReader(reader)
            return
        }

        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        disarmFrameWatchdog()

        val hwBitmap = wrapHardwareBitmap(image)
        if (hwBitmap != null) {
            val previousHeld = heldHardwareImage
            heldHardwareImage = image
            latestFrame = hwBitmap
            closeQuietly(previousHeld)
            onFrameReady()
            if (MenuWallpaperTouchShieldStore.state.value.modalOpen) {
                MenuWallpaperTouchShieldStore.notifyFrameUpdated()
            }
            return
        }

        val swBitmap = copySoftwareBitmap(image)
        closeQuietly(image)
        if (swBitmap != null) {
            latestFrame = swBitmap
            onFrameReady()
            if (MenuWallpaperTouchShieldStore.state.value.modalOpen) {
                MenuWallpaperTouchShieldStore.notifyFrameUpdated()
            }
        }
    }

    private fun wrapHardwareBitmap(image: Image): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val hwBuffer = try {
            image.hardwareBuffer
        } catch (_: Throwable) {
            null
        } ?: return null

        return try {
            Bitmap.wrapHardwareBuffer(hwBuffer, ColorSpace.get(ColorSpace.Named.SRGB))
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { hwBuffer.close() }
        }
    }

    private fun copySoftwareBitmap(image: Image): Bitmap? {
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return null

            val buffer = plane.buffer
            buffer.rewind()

            val pixelStride = plane.pixelStride.takeIf { it > 0 } ?: PIXEL_BYTES_RGBA
            val rowStride = plane.rowStride
            val nextSlot = (softwareIndex + 1) % softwareBuffers.size
            val target = ensureMutableBitmap(softwareBuffers[nextSlot], width, height)
            softwareBuffers[nextSlot] = target
            softwareIndex = nextSlot

            if (rowStride == width * pixelStride) {
                target.copyPixelsFromBuffer(buffer)
                return target
            }

            val paddedWidth = rowStride / pixelStride
            if (paddedWidth < width) return null

            val scratch = ensureMutableBitmap(paddedScratchBitmap, paddedWidth, height)
            paddedScratchBitmap = scratch
            scratch.copyPixelsFromBuffer(buffer)

            val rect = Rect(0, 0, width, height)
            Canvas(target).drawBitmap(scratch, rect, rect, null)
            target
        } catch (t: Throwable) {
            Log.w(TAG, "Software frame copy failed", t)
            null
        }
    }

    private fun ensureMutableBitmap(existing: Bitmap?, width: Int, height: Int): Bitmap {
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            return existing
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    private fun closeQuietly(image: Image?) {
        if (image == null) return
        runCatching { image.close() }
    }

    private fun handleRendererGone() {
        val wasActive = active
        val w = renderWidth
        val h = renderHeight
        stop()
        if (wasActive && w > 0 && h > 0) {
            active = true
            scheduleColdBuild(w, h)
        }
    }

    private fun interceptRequest(request: WebResourceRequest): WebResourceResponse? {
        val uri = request.url ?: return null
        if (uri.host != "lunar.local") return null
        val path = uri.path.orEmpty()
        return when {
            path.startsWith("/theme/") -> serveThemeFile(path.removePrefix("/theme/"))
            path.startsWith("/live2d/") -> serveLive2dFile(path.removePrefix("/live2d/"))
            else -> emptyNotFound()
        }
    }

    private fun serveThemeFile(relativePath: String): WebResourceResponse {
        val cleanRel = relativePath.trimStart('/').replace("..", "")
        if (cleanRel.isEmpty()) return emptyNotFound()
        val themeDir = LunarThemeManager.getMenuThemeDir(appContext, activeThemeId)
        val file = File(themeDir, cleanRel)
        if (!file.isFile) return emptyNotFound()
        val cacheControl = if (cleanRel.startsWith("vendor/")) {
            "public, max-age=31536000, immutable"
        } else {
            "no-cache"
        }
        return streamFileResponse(file, cacheControl)
    }

    private fun serveLive2dFile(relativePath: String): WebResourceResponse {
        val file = Live2dAssetSyncManager.resolveLocalAssetFile(appContext, relativePath) ?: return emptyNotFound()
        return streamFileResponse(file, "no-cache")
    }

    private fun streamFileResponse(file: File, cacheControl: String = "no-cache"): WebResourceResponse {
        val lower = file.name.lowercase(Locale.US)
        val mime = when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") || lower.endsWith(".model3.json") ||
                lower.endsWith(".physics3.json") || lower.endsWith(".motion3.json") ||
                lower.endsWith(".exp3.json") || lower.endsWith(".cdi3.json") -> "application/json"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".wasm") -> "application/wasm"
            lower.endsWith(".moc3") -> "application/octet-stream"
            lower.endsWith(".woff2") -> "font/woff2"
            lower.endsWith(".ttf") -> "font/ttf"
            else -> "application/octet-stream"
        }
        val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json" || mime == "image/svg+xml") {
            UTF8
        } else {
            null
        }
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to cacheControl
        )
        return WebResourceResponse(mime, encoding, 200, "OK", headers, FileInputStream(file))
    }

    private fun emptyNotFound(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            UTF8,
            HTTP_NOT_FOUND,
            "Not Found",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private inner class WallpaperMenuJsBridge : MenuJsBridgeDelegate {
        @JavascriptInterface
        override fun getInitStateJson(): String {
            val prefs = appContext.getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
            val savedConfig = prefs.getString(KEY_CONFIG_JSON, "{}")?.takeIf { it.isNotBlank() } ?: "{}"
            val meta = LunarThemeManager.getActiveThemeMeta(appContext, ThemeTargetSection.MENU)
            val topInset = resolveSystemBarInsetDp("status_bar_height", 28)
            val bottomInset = resolveSystemBarInsetDp("navigation_bar_height", 24)
            val root = JSONObject().apply {
                put("sections", buildSectionsPayload().getJSONArray("sections"))
                put("theme", JSONObject().apply {
                    put("id", activeThemeId)
                    put("name", meta?.name ?: activeThemeId)
                    put("version", meta?.version ?: "1.0")
                })
                put("config", runCatching { JSONObject(savedConfig) }.getOrDefault(JSONObject()))
                put("live2d", Live2dAssetSyncManager.buildStatusJson(appContext))
                put("insets", JSONObject().apply {
                    put("top", topInset)
                    put("bottom", bottomInset)
                })
                put("wallpaperMode", true)
            }
            return root.toString()
        }

        @JavascriptInterface
        override fun getLive2dStatusJson(): String {
            return Live2dAssetSyncManager.buildStatusJson(appContext).toString()
        }

        @JavascriptInterface
        override fun saveConfigJson(jsonStr: String) {
            val clean = jsonStr.trim()
            if (clean.isEmpty()) return
            runCatching {
                JSONObject(clean)
                val prefs = appContext.getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
                if (prefs.getString(KEY_CONFIG_JSON, null) == clean) return@runCatching
                lastWrittenConfigJson = clean
                prefs.edit()
                    .putString(KEY_CONFIG_JSON, clean)
                    .apply()
            }
        }

        @JavascriptInterface
        override fun openSection(sectionKey: String) {
            mainHandler.post {
                val sec = HomeSection.of(sectionKey)
                val target = intentFor(sec).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                TransitionOverlayManager.triggerFromWallpaper(
                    context = appContext,
                    type = TransitionTriggerType.UI_ACTION,
                    target = TransitionOverlayConfig.TARGET_MENU_ICON_TAP
                ) {
                    onLaunchActivity(target, REQ_CODE_BASE + sec.ordinal)
                }
            }
        }

        @JavascriptInterface
        override fun openAiChat() {
            mainHandler.post {
                val target = Intent(appContext, ChatOverlayActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                TransitionOverlayManager.triggerFromWallpaper(
                    context = appContext,
                    type = TransitionTriggerType.UI_ACTION,
                    target = TransitionOverlayConfig.TARGET_HOME_AI_CHAT_GESTURE
                ) {
                    onLaunchActivity(target, REQ_CODE_BASE + 19)
                }
            }
        }

        @JavascriptInterface
        override fun openThemePicker() {
            mainHandler.post {
                val target = Intent(appContext, MenuThemeActivity::class.java).apply {
                    putExtra(MenuThemeActivity.EXTRA_SEAMLESS_FROM_WALLPAPER, true)
                    putExtra(MenuThemeActivity.EXTRA_PENDING_DIALOG, MenuThemeActivity.DIALOG_THEME_PICKER)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                onLaunchActivity(target, REQ_CODE_BASE + 20)
            }
        }

        @JavascriptInterface
        override fun openDefaultMenu() {
            mainHandler.post {
                val target = Intent(appContext, HomeCarouselActivity::class.java).apply {
                    putExtra(HomeCarouselActivity.EXTRA_FORCE_DEFAULT_MENU, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                onLaunchActivity(target, REQ_CODE_BASE + 21)
            }
        }

        @JavascriptInterface
        override fun openHomeSettings() {
            mainHandler.post {
                val target = Intent(appContext, MenuThemeActivity::class.java).apply {
                    putExtra(MenuThemeActivity.EXTRA_SEAMLESS_FROM_WALLPAPER, true)
                    putExtra(MenuThemeActivity.EXTRA_PENDING_DIALOG, MenuThemeActivity.DIALOG_HOME_SETTINGS)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                onLaunchActivity(target, REQ_CODE_BASE + 22)
            }
        }

        @JavascriptInterface
        override fun openCloudSyncSettings() {
            mainHandler.post {
                val target = Intent(appContext, MainActivity::class.java).apply {
                    putExtra(HomeSection.EXTRA_KEY, HomeSection.SETTINGS.name)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                onLaunchActivity(target, REQ_CODE_BASE + 23)
            }
        }

        @JavascriptInterface
        override fun openOverlaySettings() {
            mainHandler.post {
                val target = Intent(appContext, MenuThemeActivity::class.java).apply {
                    putExtra(MenuThemeActivity.EXTRA_SEAMLESS_FROM_WALLPAPER, true)
                    putExtra(MenuThemeActivity.EXTRA_PENDING_DIALOG, MenuThemeActivity.DIALOG_OVERLAY_SETTINGS)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                onLaunchActivity(target, REQ_CODE_BASE + 24)
            }
        }

        @JavascriptInterface
        override fun triggerOverlay(triggerType: String, triggerTarget: String): String {
            return TransitionOverlayManager.triggerFromWallpaper(
                context = appContext,
                type = TransitionTriggerType.fromWire(triggerType),
                target = triggerTarget
            ).orEmpty()
        }

        @JavascriptInterface
        override fun previewOverlayAnimation(animationId: String) {}

        @JavascriptInterface
        override fun syncLive2dCatalog() {
            mainHandler.post {
                if (activeDownloadJob?.isActive == true) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "busy")
                        put("message", "別のダウンロードが進行中です")
                    })
                    return@post
                }
                activeDownloadJob = driverScope.launch {
                    try {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "progress")
                            put("message", "カタログを同期中...")
                        })
                        val res = Live2dAssetSyncManager.syncCatalogFromDrive(appContext)
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "catalog_done")
                            put("message", res.message)
                            put("status", Live2dAssetSyncManager.buildStatusJson(appContext))
                        })
                    } catch (ce: CancellationException) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "cancelled")
                            put("message", "カタログ同期をキャンセルしました")
                        })
                    } catch (e: Exception) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "error")
                            put("message", e.message ?: "カタログ同期に失敗しました")
                        })
                    }
                }
            }
        }

        @JavascriptInterface
        override fun downloadLive2dFolder(folderName: String) {
            mainHandler.post {
                if (activeDownloadJob?.isActive == true) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "busy")
                        put("message", "別のダウンロードが進行中です")
                    })
                    return@post
                }
                activeDownloadJob = driverScope.launch {
                    try {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "progress")
                            put("folder", folderName)
                            put("message", "$folderName を確認中...")
                        })
                        val res = Live2dAssetSyncManager.downloadModelFolderFromDrive(
                            appContext,
                            folderName
                        ) { detail ->
                            pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                                put("type", "progress")
                                put("folder", folderName)
                                put("message", detail)
                            })
                        }
                        if (res.downloadedFiles > 0) {
                            runCatching {
                                Live2dAssetSyncManager.syncCatalogFromDrive(appContext)
                            }
                            webView?.clearCache(true)
                        }
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "folder_done")
                            put("folder", res.folder)
                            put("downloadedFiles", res.downloadedFiles)
                            put("skippedFiles", res.skippedFiles)
                            put("message", res.message)
                            put("status", Live2dAssetSyncManager.buildStatusJson(appContext))
                        })
                    } catch (ce: CancellationException) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "cancelled")
                            put("folder", folderName)
                            put("message", "ダウンロードをキャンセルしました")
                        })
                    } catch (e: Exception) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "error")
                            put("folder", folderName)
                            put("message", e.message ?: "$folderName の更新に失敗しました")
                        })
                    }
                }
            }
        }

        @JavascriptInterface
        override fun downloadAllLive2dModels() {
            mainHandler.post {
                if (activeDownloadJob?.isActive == true) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "busy")
                        put("message", "別のダウンロードが進行中です")
                    })
                    return@post
                }
                activeDownloadJob = driverScope.launch {
                    try {
                        val res = Live2dAssetSyncManager.downloadAllModelsFromDrive(appContext) { done, total, currentFolder, detail ->
                            pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                                put("type", "bulk_progress")
                                put("done", done)
                                put("total", total)
                                put("folder", currentFolder)
                                put("message", detail)
                            })
                        }
                        if (res.downloadedFiles > 0) {
                            webView?.clearCache(true)
                        }
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "bulk_done")
                            put("downloadedFiles", res.downloadedFiles)
                            put("skippedFiles", res.skippedFiles)
                            put("message", res.message)
                            put("status", Live2dAssetSyncManager.buildStatusJson(appContext))
                        })
                    } catch (ce: CancellationException) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "cancelled")
                            put("message", "一括ダウンロードを中断しました")
                            put("status", Live2dAssetSyncManager.buildStatusJson(appContext))
                        })
                    } catch (e: Exception) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "error")
                            put("message", e.message ?: "一括ダウンロードに失敗しました")
                        })
                    }
                }
            }
        }

        @JavascriptInterface
        override fun deleteLocalLive2dFolder(folderName: String) {
            driverScope.launch {
                try {
                    val res = Live2dAssetSyncManager.deleteLocalModelFolder(appContext, folderName)
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "folder_deleted")
                        put("folder", res.folder)
                        put("deleted", res.deleted)
                        put("message", res.message)
                        put("status", Live2dAssetSyncManager.buildStatusJson(appContext))
                    })
                } catch (e: Exception) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "error")
                        put("folder", folderName)
                        put("message", e.message ?: "$folderName の削除に失敗しました")
                    })
                }
            }
        }

        @JavascriptInterface
        override fun copyToClipboard(text: String): Boolean {
            return try {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    ?: return false
                cm.setPrimaryClip(android.content.ClipData.newPlainText("LunarTerminal Diagnostics", text))
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        override fun saveLive2dThumbnail(modelId: String, folderName: String, dataUrl: String, isManual: Boolean) {
            if (modelId.isBlank() || folderName.isBlank() || dataUrl.isBlank()) return
            driverScope.launch {
                try {
                    val res = Live2dAssetSyncManager.saveAndSyncThumbnail(
                        context = appContext,
                        modelId = modelId,
                        folderName = folderName,
                        dataUrl = dataUrl,
                        isManual = isManual
                    )
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "thumbnail_saved")
                        put("modelId", res.modelId)
                        put("folder", res.folder)
                        put("saved", res.saved)
                        put("uploaded", res.uploaded)
                        put("keptExistingRemote", res.keptExistingRemote)
                        put("isManual", isManual)
                        put("relativePath", res.relativePath)
                        put("mtime", res.mtimeMs)
                        put("message", res.message)
                        put("status", Live2dAssetSyncManager.buildStatusJson(appContext))
                    })
                } catch (e: Exception) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "thumbnail_error")
                        put("modelId", modelId)
                        put("isManual", isManual)
                        put("message", e.message ?: "サムネイル保存に失敗しました")
                    })
                }
            }
        }

        @JavascriptInterface
        override fun saveLive2dOutTiming(modelId: String, outEndSec: Double, updatedAtMs: Long) {
            if (modelId.isBlank()) return
            val nullableSec = if (outEndSec.isFinite() && outEndSec > 0.0) outEndSec else null
            val safeTs = if (updatedAtMs > 0L) updatedAtMs else System.currentTimeMillis()
            driverScope.launch {
                try {
                    val res = Live2dAssetSyncManager.saveAndSyncOutTiming(
                        context = appContext,
                        modelId = modelId,
                        outEndSec = nullableSec,
                        updatedAtMs = safeTs
                    )
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "out_timing_saved")
                        put("modelId", res.modelId)
                        put("outEndSec", res.outEndSec ?: JSONObject.NULL)
                        put("updatedAt", res.updatedAt)
                        put("uploaded", res.uploaded)
                        put("message", res.message)
                        put("status", Live2dAssetSyncManager.buildStatusJson(appContext))
                    })
                } catch (e: Throwable) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "out_timing_error")
                        put("modelId", modelId)
                        put("message", e.message ?: "OUTタイミング保存に失敗しました")
                    })
                }
            }
        }

        @JavascriptInterface
        override fun cancelLive2dDownload() {
            mainHandler.post {
                activeDownloadJob?.cancel()
            }
        }

        @JavascriptInterface
        override fun reportInteractiveRectsJson(jsonStr: String) {
            if (jsonStr.isBlank()) return
            MenuWallpaperTouchShieldStore.updateRectsFromJson(jsonStr)
        }

        @JavascriptInterface
        override fun notifyContentReady() {
            mainHandler.post {
                pageReady = true
                if (pendingConfigSync) {
                    pendingConfigSync = false
                    evaluateConfigSyncOnWebView()
                }
            }
        }

        @JavascriptInterface
        override fun markOverlayTargetReady(token: String) {}

        @JavascriptInterface
        override fun setSystemBarTone(tone: String) {}

        @JavascriptInterface
        override fun showToast(msg: String) {
            if (msg.isBlank()) return
            mainHandler.post {
                Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val wallpaperJsBridgeDelegate = WallpaperMenuJsBridge()

    private val wallpaperWebViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            if (request == null) return emptyNotFound()
            return interceptRequest(request)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            pageReady = true
            view?.evaluateJavascript(
                "try { if (typeof window.setLunarWallpaperMode === 'function') window.setLunarWallpaperMode(true); } catch(e) {}",
                null
            )
        }

        override fun onRenderProcessGone(
            view: WebView?,
            detail: RenderProcessGoneDetail?
        ): Boolean {
            mainHandler.post { handleRendererGone() }
            return true
        }
    }

    private inner class MenuThemePresentation(
        outerContext: Context,
        display: Display
    ) : Presentation(outerContext, display, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {

        private lateinit var rootContainer: FrameLayout

        init {
            setCancelable(false)
            setCanceledOnTouchOutside(false)
        }

        @SuppressLint("SetJavaScriptEnabled")
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)

            window?.apply {
                val flags = WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                setFlags(flags, flags)
                setWindowAnimations(0)
                setBackgroundDrawable(ColorDrawable(Color.parseColor("#13141A")))
                setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            rootContainer = FrameLayout(context).apply {
                setBackgroundColor(Color.parseColor("#13141A"))
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            setContentView(rootContainer)
            attachSharedWebView()
        }

        fun attachSharedWebView(skipResumeJs: Boolean = false) {
            if (!::rootContainer.isInitialized) return
            val acquired = SharedMenuWebViewHost.acquireForWallpaper(
                presentationContext = context,
                container = rootContainer,
                themeId = activeThemeId,
                themeStamp = loadedThemeStamp,
                driver = this@MenuThemeWallpaperDriver,
                bridgeDelegate = wallpaperJsBridgeDelegate,
                client = wallpaperWebViewClient
            )
            val view = acquired.webView
            webView = view
            if (deepPaused || !acquired.reusedLoadedPage || acquired.wasPaused || acquired.reparented) {
                view.onResume()
                view.resumeTimers()
                deepPaused = false
            }
            view.requestLayout()
            if (acquired.reusedLoadedPage) {
                pageReady = true
                if (!skipResumeJs) {
                    val sectionsJson = buildSectionsPayload().toString()
                    lastPushedSectionsJson = sectionsJson
                    view.evaluateJavascript(
                        "try { if (typeof window.setLunarWallpaperMode === 'function') window.setLunarWallpaperMode(true); if (typeof window.onLunarMenuResume === 'function') window.onLunarMenuResume($sectionsJson); } catch(e) {}",
                        null
                    )
                }
                view.invalidate()
            } else {
                pageReady = false
                SharedMenuWebViewHost.markThemeLoadStarted(activeThemeId, loadedThemeStamp)
                view.loadUrl(buildThemeUrl(activeThemeId, loadedThemeStamp))
            }
        }
    }
}
