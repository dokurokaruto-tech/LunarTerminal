package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.Locale

/**
 * Drive 同期済みのカスタムメニューテーマ（Live2D Disco Stage 等）を
 * フルスクリーン WebView でホストするアプリ起動ホーム画面 Activity。
 *
 * - `https://lunar.local/theme/...` : 選択中メニューテーマの HTML/CSS/JS/vendor
 * - `https://lunar.local/live2d/...`: 共有 Live2D アセット (`ui_assets/live2d_stage/`)
 * - `window.LunarMenu` JS ブリッジ経由でセクション起動・設定永続化・Drive 同期・テーマ切替を提供
 */
class MenuThemeActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private val activityJsBridgeDelegate by lazy { MenuJsBridge() }
    private val activityWebViewClient by lazy { createThemeWebViewClient() }
    private val activityWebChromeClient by lazy {
        object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val msg = consoleMessage.message().orEmpty()
                    runOnUiThread {
                        errorBannerText.text = "メニューテーマエラー: ${msg.take(120)}"
                        errorBanner.visibility = View.VISIBLE
                    }
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
    }
    private lateinit var seamlessSplashView: android.widget.ImageView
    private lateinit var errorBanner: LinearLayout
    private lateinit var errorBannerText: TextView
    private var launchedSeamlesslyFromWallpaper: Boolean = false

    private var activeThemeId: String = LunarThemeManager.THEME_ID_DEFAULT
    private var topInsetDp: Int = 28
    private var bottomInsetDp: Int = 18
    private var activeDownloadJob: Job? = null
    private var hasPausedOnce = false
    private var pendingLoadOverlayToken: String? = null
    private var contentReadyFallbackRunnable: Runnable? = null
    private var idleCachePurgeRunnable: Runnable? = null
    private var idleCachePurged = false
    private var postResumeWebViewKickRunnable: Runnable? = null
    private var isActivityResumed = false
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
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (isActivityResumed && ::webView.isInitialized) {
                evaluateConfigSyncOnWebView()
            } else {
                pendingConfigSync = true
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchedSeamlesslyFromWallpaper = intent.getBooleanExtra(EXTRA_SEAMLESS_FROM_WALLPAPER, false)
        if (launchedSeamlesslyFromWallpaper) {
            applyZeroOpenTransition()
        }
        enableEdgeToEdge()

        activeThemeId = LunarThemeManager.getActiveMenuThemeId(this)
        if (!LunarThemeManager.hasActiveMenuTheme(this)) {
            openDefaultMenuAndFinish(forceDefault = false)
            return
        }
        getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(menuConfigPrefsListener)
        configPrefsListenerRegistered = true

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#13141A"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootContainer = root

        seamlessSplashView = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        if (launchedSeamlesslyFromWallpaper) {
            MenuThemeWallpaperDriver.peekLatestFrameCopy()?.let { snap ->
                seamlessSplashView.setImageBitmap(snap)
                seamlessSplashView.alpha = 1f
                seamlessSplashView.visibility = View.VISIBLE
            }
        }
        root.addView(seamlessSplashView)

        errorBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#E62A1216"))
                setStroke(dp(1), Color.parseColor("#FA2D48"))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                topMargin = dp(52)
                marginStart = dp(14)
                marginEnd = dp(14)
            }
        }
        errorBannerText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#FFD6DC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        errorBanner.addView(errorBannerText)
        errorBanner.addView(TextView(this).apply {
            text = "標準メニューへ"
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#FA2D48"))
            }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { openDefaultMenuAndFinish(forceDefault = true) }
        })
        root.addView(errorBanner)

        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            topInsetDp = (bars.top / density).toInt()
            bottomInsetDp = (bars.bottom / density).toInt()
            (errorBanner.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + dp(12)
            pushJsCallback("onLunarMenuInsets", JSONObject().apply {
                put("top", topInsetDp)
                put("bottom", bottomInsetDp)
            })
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!::webView.isInitialized) {
                    isEnabled = false
                    finish()
                    return
                }
                webView.evaluateJavascript(
                    "(function(){ try { return (typeof window.handleLunarBack === 'function' && window.handleLunarBack()) ? '1' : '0'; } catch(e) { return '0'; } })()"
                ) { result ->
                    val handled = result != null && result.contains("1")
                    if (!handled) {
                        if (getWarmCacheMinutes(this@MenuThemeActivity) != 0) {
                            moveTaskToBack(true)
                        } else {
                            isEnabled = false
                            finish()
                        }
                    }
                }
            }
        })

        loadActiveTheme()

        // 起動時フック（HomeCarouselActivity と同等のチェック・同期を実行）
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            openUpdateCenterIfRequested(intent)
            handlePendingDialogIfRequested(intent)
            LunarCrashReporter.showUnreadCrashDialogIfNeeded(this)
            WallpaperSetupCoordinator.offerIfNeeded(this) {
                promptLockAccessibilityIfNeeded()
                DriveVaultDialog.showStartupPromptIfNeeded(this)
            }
            lifecycleScope.launch {
                val pulled = DriveBackupSync.pullNewerDiaryIfNeeded(this@MenuThemeActivity)
                if (pulled.status == DiaryPullStatus.UPDATED) {
                    Toast.makeText(
                        this@MenuThemeActivity,
                        "Synced latest diary from Drive (${pulled.entryCount} entries)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_SEAMLESS_FROM_WALLPAPER, false)) {
            launchedSeamlesslyFromWallpaper = true
            pendingConfigSync = true
            applyZeroOpenTransition()
        }
        openUpdateCenterIfRequested(intent)
        handlePendingDialogIfRequested(intent)
    }

    private fun applyZeroOpenTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onStart() {
        super.onStart()
        cancelIdleCachePurgeTimer()
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        cancelIdleCachePurgeTimer()
        if (::rootContainer.isInitialized && !SharedMenuWebViewHost.isOwnedByActivity(this)) {
            loadActiveTheme(forceClearCache = false)
        } else if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
            if (idleCachePurged) {
                idleCachePurged = false
                beginReloadOverlayHold()
            }
            if (hasPausedOnce || pendingConfigSync) {
                val wasPaused = hasPausedOnce
                hasPausedOnce = false
                pendingConfigSync = false
                evaluateConfigSyncOnWebView()
                if (wasPaused) {
                    pushJsCallback("onLunarMenuResume", buildSectionsPayload())
                }
            }
            // 子画面（VisualThemeActivity等）の onDestroy が onResume 直後に走った場合でも
            // 共有 WebView タイマー/描画ループが停止したままにならないよう安全に再キックする
            postResumeWebViewKickRunnable?.let { window.decorView.removeCallbacks(it) }
            val kick = Runnable {
                if (isActivityResumed && !isFinishing && !isDestroyed && ::webView.isInitialized &&
                    SharedMenuWebViewHost.isOwnedByActivity(this@MenuThemeActivity)
                ) {
                    webView.onResume()
                    webView.resumeTimers()
                }
            }
            postResumeWebViewKickRunnable = kick
            window.decorView.postDelayed(kick, 250L)
        }
    }

    override fun onPause() {
        isActivityResumed = false
        hasPausedOnce = true
        postResumeWebViewKickRunnable?.let { window.decorView.removeCallbacks(it) }
        postResumeWebViewKickRunnable = null
        if (::webView.isInitialized && SharedMenuWebViewHost.isOwnedByActivity(this)) {
            webView.evaluateJavascript(
                "try { if (typeof window.onLunarMenuPause === 'function') window.onLunarMenuPause(); } catch(e) {}",
                null
            )
            webView.onPause()
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing && !isDestroyed && !isChangingConfigurations) {
            scheduleIdleCachePurgeIfNeeded()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::webView.isInitialized || isFinishing || isDestroyed) return
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE && !hasWindowFocus()) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    purgeIdleLive2dCache("trim_memory_$level")
                }
            }
            return
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && SharedMenuWebViewHost.isOwnedByActivity(this)) {
                    webView.evaluateJavascript(
                        "try { if (typeof window.onLunarMenuTrimMemory === 'function') window.onLunarMenuTrimMemory(); } catch(e) {}",
                        null
                    )
                    webView.clearCache(false)
                }
            }
        }
    }

    override fun onDestroy() {
        if (configPrefsListenerRegistered) {
            runCatching {
                getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
                    .unregisterOnSharedPreferenceChangeListener(menuConfigPrefsListener)
            }
            configPrefsListenerRegistered = false
        }
        cancelIdleCachePurgeTimer()
        postResumeWebViewKickRunnable?.let { window.decorView.removeCallbacks(it) }
        postResumeWebViewKickRunnable = null
        contentReadyFallbackRunnable?.let { window.decorView.removeCallbacks(it) }
        contentReadyFallbackRunnable = null
        activeDownloadJob?.cancel()
        SharedMenuWebViewHost.releaseFromActivity(this)
        super.onDestroy()
    }

    private fun cancelIdleCachePurgeTimer() {
        idleCachePurgeRunnable?.let { window.decorView.removeCallbacks(it) }
        idleCachePurgeRunnable = null
    }

    private fun scheduleIdleCachePurgeIfNeeded() {
        cancelIdleCachePurgeTimer()
        val minutes = getWarmCacheMinutes(this)
        if (minutes < 0) return
        if (minutes == 0) {
            purgeIdleLive2dCache("warm_cache_off")
            return
        }
        val delayMs = minutes.toLong() * 60_000L
        val r = Runnable {
            idleCachePurgeRunnable = null
            if (!isFinishing && !isDestroyed && !hasWindowFocus()) {
                purgeIdleLive2dCache("idle_timeout_${minutes}m")
            }
        }
        idleCachePurgeRunnable = r
        window.decorView.postDelayed(r, delayMs)
    }

    private fun purgeIdleLive2dCache(reason: String) {
        if (!::webView.isInitialized || isFinishing || isDestroyed || idleCachePurged) return
        if (!SharedMenuWebViewHost.isOwnedByActivity(this)) return
        idleCachePurged = true
        val reasonLiteral = JSONObject.quote(reason)
        webView.evaluateJavascript(
            "try { if (typeof window.onLunarMenuIdlePurge === 'function') window.onLunarMenuIdlePurge($reasonLiteral); } catch(e) {}",
            null
        )
        webView.clearCache(false)
    }

    private fun beginReloadOverlayHold() {
        contentReadyFallbackRunnable?.let { window.decorView.removeCallbacks(it) }
        contentReadyFallbackRunnable = null
        if (!launchedSeamlesslyFromWallpaper) {
            TransitionOverlayManager.holdTransitionUntilReady(this)
            pendingLoadOverlayToken = TransitionOverlayManager.trigger(
                type = TransitionTriggerType.LIFECYCLE,
                target = TransitionOverlayConfig.TARGET_SCREEN_LOAD_START,
                activity = this
            )
        }
        val fallback = Runnable { releaseLoadOverlayNow() }
        contentReadyFallbackRunnable = fallback
        window.decorView.postDelayed(fallback, 4500L)
    }

    private fun computeThemeVersionStamp(themeDir: File): Long {
        var latest = themeDir.lastModified()
        val keyFiles = arrayOf("index.html", "app.js", "style.css", "background.js")
        for (name in keyFiles) {
            val f = File(themeDir, name)
            if (f.isFile && f.lastModified() > latest) {
                latest = f.lastModified()
            }
        }
        return if (latest > 0L) latest else 1L
    }

    private fun loadActiveTheme(forceClearCache: Boolean = false) {
        errorBanner.visibility = View.GONE
        idleCachePurged = false
        cancelIdleCachePurgeTimer()
        activeThemeId = LunarThemeManager.getActiveMenuThemeId(this)
        if (!LunarThemeManager.hasActiveMenuTheme(this)) {
            openDefaultMenuAndFinish(forceDefault = false)
            return
        }
        contentReadyFallbackRunnable?.let { window.decorView.removeCallbacks(it) }
        contentReadyFallbackRunnable = null
        val themeDir = LunarThemeManager.getMenuThemeDir(this, activeThemeId)
        val stamp = computeThemeVersionStamp(themeDir)
        val acquired = SharedMenuWebViewHost.acquireForActivity(
            activity = this,
            container = rootContainer,
            themeId = activeThemeId,
            themeStamp = stamp,
            forceClearCache = forceClearCache,
            bridgeDelegate = activityJsBridgeDelegate,
            client = activityWebViewClient,
            chromeClient = activityWebChromeClient
        )
        webView = acquired.webView
        webView.onResume()
        webView.resumeTimers()

        if (acquired.reusedLoadedPage) {
            val sectionsJson = buildSectionsPayload().toString()
            webView.evaluateJavascript(
                "try { if (typeof window.setLunarWallpaperMode === 'function') window.setLunarWallpaperMode(false); if (typeof window.onLunarMenuResume === 'function') window.onLunarMenuResume($sectionsJson); } catch(e) {}",
                null
            )
            pushJsCallback("onLunarMenuInsets", JSONObject().apply {
                put("top", topInsetDp)
                put("bottom", bottomInsetDp)
            })
            releaseLoadOverlayNow()
            return
        }

        TransitionOverlayManager.holdTransitionUntilReady(this)
        pendingLoadOverlayToken = TransitionOverlayManager.trigger(
            type = TransitionTriggerType.LIFECYCLE,
            target = TransitionOverlayConfig.TARGET_SCREEN_LOAD_START,
            activity = this
        )
        if (forceClearCache) {
            webView.clearCache(true)
        }
        SharedMenuWebViewHost.markThemeLoadStarted(activeThemeId, stamp)
        webView.loadUrl("https://lunar.local/theme/index.html?t=${activeThemeId}&v=${stamp}")
    }

    private fun releaseLoadOverlayNow() {
        contentReadyFallbackRunnable?.let { window.decorView.removeCallbacks(it) }
        contentReadyFallbackRunnable = null
        pendingLoadOverlayToken?.let { token ->
            TransitionOverlayManager.markTargetReady(token)
            pendingLoadOverlayToken = null
        }
        TransitionOverlayManager.notifyActivityReady(this)
        if (::seamlessSplashView.isInitialized && seamlessSplashView.visibility == View.VISIBLE) {
            seamlessSplashView.animate()
                .alpha(0f)
                .setDuration(140L)
                .withEndAction {
                    seamlessSplashView.visibility = View.GONE
                    seamlessSplashView.setImageDrawable(null)
                    launchedSeamlesslyFromWallpaper = false
                }
                .start()
        } else {
            launchedSeamlesslyFromWallpaper = false
        }
    }

    private fun openDefaultMenuAndFinish(forceDefault: Boolean) {
        val intent = Intent(this, HomeCarouselActivity::class.java).apply {
            if (forceDefault) {
                putExtra(HomeCarouselActivity.EXTRA_FORCE_DEFAULT_MENU, true)
            }
        }
        startActivity(intent)
        finish()
    }

    private fun handlePendingDialogIfRequested(targetIntent: Intent?) {
        val target = targetIntent?.getStringExtra(EXTRA_PENDING_DIALOG)?.takeIf { it.isNotBlank() } ?: return
        targetIntent.removeExtra(EXTRA_PENDING_DIALOG)
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            when (target) {
                DIALOG_THEME_PICKER -> openThemePickerDialog()
                DIALOG_HOME_SETTINGS -> showHomeSectionOrderDialog()
                DIALOG_OVERLAY_SETTINGS -> TransitionOverlaySettingsDialog.show(this)
            }
        }
    }

    private fun openUpdateCenterIfRequested(targetIntent: Intent?) {
        if (targetIntent?.getBooleanExtra(LunarTerminalUpdater.EXTRA_OPEN_UPDATE_CENTER, false) == true) {
            targetIntent.removeExtra(LunarTerminalUpdater.EXTRA_OPEN_UPDATE_CENTER)
            LunarTerminalUpdater.showUpdateCenterDialog(this)
        }
    }

    private fun promptLockAccessibilityIfNeeded() {
        if (isFinishing || isDestroyed) return
        val serviceState = if (MusicLockOverlayService.isEnabled(this)) ServiceState.ENABLED else ServiceState.DISABLED
        val promptStatus = if (lockHelpAskedThisSession) PromptStatus.SHOWN else PromptStatus.PENDING
        val pickerSupport = WallpaperSetupCoordinator.pickerSupport(this)
        if (!WallpaperSetupPolicy.shouldOfferLockHelp(serviceState, promptStatus, pickerSupport)) return
        lockHelpAskedThisSession = true
        runCatching {
            MaterialAlertDialogBuilder(this)
                .setTitle("Lock Screen Music Controls Are Off")
                .setMessage(
                    "To tap music controls directly on the lock screen wallpaper, enable \"Music Wallpaper Lock Controls\" in Accessibility settings."
                )
                .setPositiveButton("Open Settings") { _, _ ->
                    MusicLockOverlayService.openAccessibilitySettings(this)
                }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun createThemeWebViewClient(): WebViewClient {
        return object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                if (uri.host != "lunar.local") return null
                val path = uri.path.orEmpty()
                return when {
                    path.startsWith("/theme/") -> serveThemeFile(path.removePrefix("/theme/"))
                    path.startsWith("/live2d/") -> serveLive2dFile(path.removePrefix("/live2d/"))
                    else -> emptyNotFound()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Live2Dモデル読込完了の notifyContentReady() を待つ。未対応テーマ向け安全フォールバックを4.5秒後に設定。
                contentReadyFallbackRunnable?.let { window.decorView.removeCallbacks(it) }
                val fallback = Runnable { releaseLoadOverlayNow() }
                contentReadyFallbackRunnable = fallback
                window.decorView.postDelayed(fallback, 4500L)
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                runOnUiThread {
                    SharedMenuWebViewHost.handleRenderProcessGone()
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MenuThemeActivity,
                            "メニュー描画プロセスを再起動します...",
                            Toast.LENGTH_SHORT
                        ).show()
                        recreate()
                    }
                }
                return true
            }
        }
    }

    private fun serveThemeFile(relativePath: String): WebResourceResponse {
        val cleanRel = relativePath.trimStart('/').ifEmpty { "index.html" }
        if (cleanRel.contains("..")) return emptyNotFound()
        val themeDir = LunarThemeManager.getMenuThemeDir(this, activeThemeId)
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
        val file = Live2dAssetSyncManager.resolveLocalAssetFile(this, relativePath) ?: return emptyNotFound()
        // ローカル端末ストレージからの配信のため常に no-cache とし、差分更新後のテクスチャ・定義を即時反映する
        return streamFileResponse(file, "no-cache")
    }

    private fun streamFileResponse(file: File, cacheControl: String = "no-cache"): WebResourceResponse {
        val lower = file.name.lowercase(Locale.US)
        val mime = when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".wasm") -> "application/wasm"
            lower.endsWith(".woff2") -> "font/woff2"
            else -> "application/octet-stream"
        }
        val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json") "UTF-8" else null
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to cacheControl
        )
        return WebResourceResponse(mime, encoding, 200, "OK", headers, FileInputStream(file))
    }

    private fun emptyNotFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(ByteArray(0)))

    private fun intentFor(section: HomeSection): Intent = when (section) {
        HomeSection.VISUAL -> if (LunarThemeManager.hasActiveVisualTheme(this)) {
            Intent(this, VisualThemeActivity::class.java)
        } else {
            Intent(this, MainActivity::class.java).putExtra(HomeSection.EXTRA_KEY, section.name)
        }
        HomeSection.MUSIC -> Intent(this, MusicActivity::class.java)
        HomeSection.DIARY -> Intent(this, DiaryCalendarActivity::class.java)
        HomeSection.SCRIPTS -> Intent(this, ScriptsActivity::class.java)
        else -> Intent(this, MainActivity::class.java).putExtra(HomeSection.EXTRA_KEY, section.name)
    }

    private fun buildSectionsPayload(): JSONObject {
        val sections = HomeSectionOrder.load(this)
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
        HomeSection.SCRIPTS -> "⌘"
        HomeSection.SETTINGS -> "⚙️"
    }

    private fun evaluateConfigSyncOnWebView() {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            "try { if (typeof window.onLunarMenuConfigSynced === 'function') window.onLunarMenuConfigSynced(); else if (typeof window.onLunarWallpaperReloadConfig === 'function') window.onLunarWallpaperReloadConfig(); } catch(e) {}",
            null
        )
    }

    private fun pushJsCallback(fnName: String, payload: JSONObject) {
        if (!::webView.isInitialized) return
        val jsonLiteral = JSONObject.quote(payload.toString())
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(
                    "try { if (typeof window.$fnName === 'function') window.$fnName(JSON.parse($jsonLiteral)); } catch(e) {}",
                    null
                )
            }
        }
    }

    private fun showHomeSectionOrderDialog() {
        val sections = HomeSectionOrder.load(this)
        val (_, view) = AppleMusicSettingsUi.inflatePopupLayout(this, R.layout.dialog_home_carousel_settings)
        val recycler = view.findViewById<RecyclerView>(R.id.recycler_home_section_order)
        val adapter = HomeSectionOrderAdapter(sections) { reordered ->
            HomeSectionOrder.save(this, reordered)
            pushJsCallback("onLunarMenuSectionsUpdated", buildSectionsPayload())
        }
        recycler.layoutManager = LinearLayoutManager(view.context)
        recycler.adapter = adapter
        adapter.attachDrag(recycler)

        val dialog = AppleMusicSettingsUi.showInflatedPopup(this, view)
        view.findViewById<MaterialButton>(R.id.btn_home_theme_presets)?.setOnClickListener {
            dialog.dismiss()
            openThemePickerDialog()
        }
        view.findViewById<MaterialButton>(R.id.btn_home_cloud_storage_settings).setOnClickListener {
            dialog.dismiss()
            AppCloudSyncSettingsDialog.show(this)
        }
        view.findViewById<MaterialButton>(R.id.btn_home_settings_close).setOnClickListener {
            dialog.dismiss()
        }
    }

    private fun openThemePickerDialog() {
        LunarThemeManager.showThemePickerDialog(
            context = this,
            initialSection = ThemeTargetSection.MENU,
            onClosed = {
                val nextId = LunarThemeManager.getActiveMenuThemeId(this)
                if (!LunarThemeManager.hasActiveMenuTheme(this)) {
                    openDefaultMenuAndFinish(forceDefault = false)
                } else if (nextId != activeThemeId) {
                    TransitionOverlayManager.trigger(
                        type = TransitionTriggerType.FEATURE_LAUNCH,
                        target = TransitionOverlayConfig.TARGET_FEATURE_THEME_SWITCH,
                        activity = this
                    ) {
                        loadActiveTheme(forceClearCache = true)
                    }
                }
            }
        )
    }

    private inner class MenuJsBridge : MenuJsBridgeDelegate {

        @JavascriptInterface
        override fun getInitStateJson(): String {
            val prefs = getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
            val savedConfig = prefs.getString(KEY_CONFIG_JSON, "{}")?.takeIf { it.isNotBlank() } ?: "{}"
            val meta = LunarThemeManager.getActiveThemeMeta(this@MenuThemeActivity, ThemeTargetSection.MENU)
            val root = JSONObject().apply {
                put("sections", buildSectionsPayload().getJSONArray("sections"))
                put("theme", JSONObject().apply {
                    put("id", activeThemeId)
                    put("name", meta?.name ?: activeThemeId)
                    put("version", meta?.version ?: "1.0")
                })
                put("config", runCatching { JSONObject(savedConfig) }.getOrDefault(JSONObject()))
                put("live2d", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
                put("insets", JSONObject().apply {
                    put("top", topInsetDp)
                    put("bottom", bottomInsetDp)
                })
            }
            return root.toString()
        }

        @JavascriptInterface
        override fun getLive2dStatusJson(): String {
            return Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity).toString()
        }

        @JavascriptInterface
        override fun saveConfigJson(jsonStr: String) {
            val clean = jsonStr.trim()
            if (clean.isEmpty()) return
            runCatching {
                JSONObject(clean)
                val prefs = getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
                if (prefs.getString(KEY_CONFIG_JSON, null) == clean) return@runCatching
                lastWrittenConfigJson = clean
                prefs.edit()
                    .putString(KEY_CONFIG_JSON, clean)
                    .apply()
            }
        }

        @JavascriptInterface
        override fun copyToClipboard(text: String): Boolean {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    ?: return false
                cm.setPrimaryClip(android.content.ClipData.newPlainText("LunarTerminal Diagnostics", text))
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        override fun openSection(sectionKey: String) {
            runOnUiThread {
                val section = HomeSection.of(sectionKey)
                val targetIntent = intentFor(section)
                TransitionOverlayManager.trigger(
                    type = TransitionTriggerType.UI_ACTION,
                    target = TransitionOverlayConfig.TARGET_MENU_ICON_TAP,
                    activity = this@MenuThemeActivity
                ) {
                    if (!isFinishing && !isDestroyed) {
                        startActivity(targetIntent)
                        @Suppress("DEPRECATION")
                        overridePendingTransition(0, 0)
                    }
                }
            }
        }

        @JavascriptInterface
        override fun openAiChat() {
            runOnUiThread {
                val chatIntent = Intent(this@MenuThemeActivity, ChatOverlayActivity::class.java)
                TransitionOverlayManager.trigger(
                    type = TransitionTriggerType.UI_ACTION,
                    target = TransitionOverlayConfig.TARGET_HOME_AI_CHAT_GESTURE,
                    activity = this@MenuThemeActivity
                ) {
                    if (!isFinishing && !isDestroyed) {
                        startActivity(chatIntent)
                        @Suppress("DEPRECATION")
                        overridePendingTransition(0, 0)
                    }
                }
            }
        }

        @JavascriptInterface
        override fun openOverlaySettings() {
            runOnUiThread {
                TransitionOverlaySettingsDialog.show(this@MenuThemeActivity)
            }
        }

        @JavascriptInterface
        override fun triggerOverlay(triggerType: String, triggerTarget: String): String {
            var token = ""
            runOnUiThread {
                token = TransitionOverlayManager.trigger(
                    type = TransitionTriggerType.fromWire(triggerType),
                    target = triggerTarget,
                    activity = this@MenuThemeActivity
                ).orEmpty()
            }
            return token
        }

        @JavascriptInterface
        override fun previewOverlayAnimation(animationId: String) {
            runOnUiThread {
                TransitionOverlayManager.playPreview(
                    activity = this@MenuThemeActivity,
                    animationId = animationId,
                    minDurationMs = 950L,
                    blockInput = true,
                    fallback = TransitionFallbackPolicy.PROCEDURAL
                )
            }
        }

        @JavascriptInterface
        override fun notifyContentReady() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    releaseLoadOverlayNow()
                }
            }
        }

        @JavascriptInterface
        override fun markOverlayTargetReady(token: String) {
            TransitionOverlayManager.markTargetReady(token.takeIf { it.isNotBlank() })
        }

        @JavascriptInterface
        override fun openThemePicker() {
            runOnUiThread { openThemePickerDialog() }
        }

        @JavascriptInterface
        override fun openDefaultMenu() {
            runOnUiThread { openDefaultMenuAndFinish(forceDefault = true) }
        }

        @JavascriptInterface
        override fun openHomeSettings() {
            runOnUiThread { showHomeSectionOrderDialog() }
        }

        @JavascriptInterface
        override fun openCloudSyncSettings() {
            runOnUiThread { AppCloudSyncSettingsDialog.show(this@MenuThemeActivity) }
        }

        @JavascriptInterface
        override fun syncLive2dCatalog() {
            runOnUiThread {
                if (activeDownloadJob?.isActive == true) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "busy")
                        put("message", "別の同期処理を実行中です")
                    })
                    return@runOnUiThread
                }
                activeDownloadJob = lifecycleScope.launch {
                    try {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "catalog_start")
                            put("message", "Live2D カタログを Drive から同期中...")
                        })
                        val res = Live2dAssetSyncManager.syncCatalogFromDrive(this@MenuThemeActivity) { msg ->
                            pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                                put("type", "progress")
                                put("message", msg)
                            })
                        }
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "catalog_done")
                            put("message", res.message)
                            put("status", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
                        })
                    } catch (ce: CancellationException) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "cancelled")
                            put("message", "同期をキャンセルしました")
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
            runOnUiThread {
                if (activeDownloadJob?.isActive == true) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "busy")
                        put("message", "別のダウンロードが進行中です")
                    })
                    return@runOnUiThread
                }
                activeDownloadJob = lifecycleScope.launch {
                    try {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "folder_start")
                            put("folder", folderName)
                            put("message", "$folderName を Drive から取得中...")
                        })
                        val res = Live2dAssetSyncManager.downloadModelFolderFromDrive(
                            this@MenuThemeActivity,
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
                                Live2dAssetSyncManager.syncCatalogFromDrive(this@MenuThemeActivity)
                            }
                            if (::webView.isInitialized) {
                                webView.clearCache(true)
                            }
                        }
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "folder_done")
                            put("folder", res.folder)
                            put("downloadedFiles", res.downloadedFiles)
                            put("skippedFiles", res.skippedFiles)
                            put("message", res.message)
                            put("status", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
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
                            put("message", e.message ?: "$folderName のダウンロードに失敗しました")
                        })
                    }
                }
            }
        }

        @JavascriptInterface
        override fun downloadAllLive2dModels() {
            runOnUiThread {
                if (activeDownloadJob?.isActive == true) {
                    pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                        put("type", "busy")
                        put("message", "別のダウンロードが進行中です")
                    })
                    return@runOnUiThread
                }
                activeDownloadJob = lifecycleScope.launch {
                    try {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "bulk_start")
                            put("message", "全キャラクターの一括ダウンロードを開始します...")
                        })
                        val res = Live2dAssetSyncManager.downloadAllModelsFromDrive(
                            this@MenuThemeActivity
                        ) { done, total, currentFolder, detail ->
                            pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                                put("type", "bulk_progress")
                                put("done", done)
                                put("total", total)
                                put("folder", currentFolder)
                                put("message", detail)
                            })
                        }
                        if (res.downloadedFiles > 0 && ::webView.isInitialized) {
                            webView.clearCache(true)
                        }
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "bulk_done")
                            put("downloadedFiles", res.downloadedFiles)
                            put("skippedFiles", res.skippedFiles)
                            put("message", res.message)
                            put("status", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
                        })
                    } catch (ce: CancellationException) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "cancelled")
                            put("message", "一括ダウンロードを中断しました（途中まで保存済み）")
                            put("status", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
                        })
                    } catch (e: Exception) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "error")
                            put("message", e.message ?: "一括ダウンロードに失敗しました")
                            put("status", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
                        })
                    }
                }
            }
        }

        @JavascriptInterface
        override fun deleteLocalLive2dFolder(folderName: String) {
            runOnUiThread {
                lifecycleScope.launch {
                    try {
                        val res = Live2dAssetSyncManager.deleteLocalModelFolder(this@MenuThemeActivity, folderName)
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "folder_deleted")
                            put("folder", res.folder)
                            put("deleted", res.deleted)
                            put("message", res.message)
                            put("status", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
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
        }

        @JavascriptInterface
        override fun saveLive2dThumbnail(modelId: String, folderName: String, dataUrl: String, isManual: Boolean) {
            if (modelId.isBlank() || folderName.isBlank() || dataUrl.isBlank()) return
            runOnUiThread {
                lifecycleScope.launch {
                    try {
                        val res = Live2dAssetSyncManager.saveAndSyncThumbnail(
                            context = this@MenuThemeActivity,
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
                            put("status", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
                        })
                    } catch (e: Exception) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "thumbnail_error")
                            put("modelId", modelId)
                            put("isManual", isManual)
                            put("message", e.message ?: "サムネイルの保存に失敗しました")
                        })
                    }
                }
            }
        }

        @JavascriptInterface
        override fun saveLive2dOutTiming(modelId: String, outEndSec: Double, updatedAtMs: Long) {
            if (modelId.isBlank()) return
            val nullableSec = if (outEndSec.isFinite() && outEndSec > 0.0) outEndSec else null
            val safeTs = if (updatedAtMs > 0L) updatedAtMs else System.currentTimeMillis()
            runOnUiThread {
                lifecycleScope.launch {
                    try {
                        val res = Live2dAssetSyncManager.saveAndSyncOutTiming(
                            context = this@MenuThemeActivity,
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
                            put("status", Live2dAssetSyncManager.buildStatusJson(this@MenuThemeActivity))
                        })
                    } catch (e: Throwable) {
                        pushJsCallback("onLunarLive2dEvent", JSONObject().apply {
                            put("type", "out_timing_error")
                            put("modelId", modelId)
                            put("message", "Outタイミング同期エラー: ${e.message ?: e.javaClass.simpleName}")
                        })
                    }
                }
            }
        }

        @JavascriptInterface
        override fun cancelLive2dDownload() {
            runOnUiThread {
                activeDownloadJob?.cancel()
            }
        }

        @JavascriptInterface
        override fun setSystemBarTone(tone: String) {
            val isLight = tone.equals("light", ignoreCase = true)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    val controller = WindowInsetsControllerCompat(window, window.decorView)
                    controller.isAppearanceLightStatusBars = isLight
                    controller.isAppearanceLightNavigationBars = isLight
                }
            }
        }

        @JavascriptInterface
        override fun showToast(msg: String) {
            runOnUiThread {
                Toast.makeText(this@MenuThemeActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val EXTRA_SEAMLESS_FROM_WALLPAPER = "extra_seamless_from_wallpaper"
        const val EXTRA_PENDING_DIALOG = "extra_pending_dialog"
        const val DIALOG_THEME_PICKER = "theme_picker"
        const val DIALOG_HOME_SETTINGS = "home_settings"
        const val DIALOG_OVERLAY_SETTINGS = "overlay_settings"
        private const val PREFS_MENU_CONFIG = "lunar_menu_live2d_prefs"
        private const val KEY_CONFIG_JSON = "menu_theme_config_json"
        private const val KEY_WARM_CACHE_MINUTES = "menu_warm_cache_minutes"
        const val DEFAULT_WARM_CACHE_MINUTES = 5

        @Volatile
        private var lockHelpAskedThisSession = false

        fun getWarmCacheMinutes(context: Context): Int {
            return context.getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
                .getInt(KEY_WARM_CACHE_MINUTES, DEFAULT_WARM_CACHE_MINUTES)
        }

        fun setWarmCacheMinutes(context: Context, minutes: Int) {
            context.getSharedPreferences(PREFS_MENU_CONFIG, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_WARM_CACHE_MINUTES, minutes)
                .apply()
        }

        fun buildWarmCacheSummary(context: Context): String {
            val minutes = getWarmCacheMinutes(context)
            return when {
                minutes == 0 -> "OFF（閉じると毎回解放・メモリ最小）"
                minutes < 0 -> "ずっと保持（OSが回収するまで即復帰）"
                else -> "${minutes}分間保持（放置で自動解放・高速復帰）"
            }
        }

        fun showWarmCacheSettingsDialog(context: Context, onUpdated: (() -> Unit)? = null) {
            val values = intArrayOf(0, 1, 3, 5, 10, 30, -1)
            val labels = arrayOf(
                "OFF（保持しない・メモリ最優先）",
                "1分間保持",
                "3分間保持",
                "5分間保持（標準・おすすめ）",
                "10分間保持",
                "30分間保持",
                "ずっと保持（時間制限なし）"
            )
            val current = getWarmCacheMinutes(context)
            val checkedIndex = values.indexOf(current).let { if (it >= 0) it else 3 }
            MaterialAlertDialogBuilder(context)
                .setTitle("メニューの高速復帰（メモリ保持時間）")
                .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                    val chosen = values[which]
                    setWarmCacheMinutes(context, chosen)
                    Toast.makeText(
                        context,
                        "メニュー保持時間を変更しました: ${labels[which]}",
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                    onUpdated?.invoke()
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
    }
}
