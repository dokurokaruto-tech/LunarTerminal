package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class FocusWhitelistEntry(
    val title: String,
    val url: String,
    val matchMode: String = MATCH_DOMAIN
) {
    companion object {
        const val MATCH_EXACT = "exact"
        const val MATCH_PREFIX = "prefix"
        const val MATCH_DOMAIN = "domain"

        fun normalizeMode(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US)) {
            MATCH_EXACT -> MATCH_EXACT
            MATCH_PREFIX -> MATCH_PREFIX
            else -> MATCH_DOMAIN
        }
    }
}

private data class DetectedMediaItem(
    val url: String,
    val kind: String,
    val source: String,
    val detail: String = ""
)

/**
 * Lunar パワーブラウザのブックマーク／デトックス用ホワイトリストと
 * デトックス期間を端末へ永続化するストア。
 */
object FocusDetoxStore {
    private const val PREFS_NAME = "lunar_focus_detox_prefs"
    private const val KEY_DETOX_ACTIVE = "detox_active"
    private const val KEY_DETOX_END_MS = "detox_end_ms"
    private const val KEY_CURRENT_URL = "current_url"
    private const val KEY_WHITELIST_JSON = "whitelist_json"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun startSession(
        context: Context,
        startUrl: String,
        whitelistJson: String,
        detoxMinutes: Int
    ): Long {
        val cleanUrl = startUrl.trim()
        val p = prefs(context)
        val editor = p.edit()
        if (cleanUrl.isNotEmpty()) {
            editor.putString(KEY_CURRENT_URL, cleanUrl)
        }
        if (whitelistJson.isNotBlank()) {
            val merged = mergeWhitelistJsonInternal(context, whitelistJson)
            editor.putString(KEY_WHITELIST_JSON, merged)
        }
        val endMs = if (detoxMinutes < 0) {
            getEndTimeMs(context)
        } else if (detoxMinutes > 0) {
            val calculated = System.currentTimeMillis() + detoxMinutes.toLong() * 60_000L
            editor.putBoolean(KEY_DETOX_ACTIVE, true).putLong(KEY_DETOX_END_MS, calculated)
            calculated
        } else {
            editor.putBoolean(KEY_DETOX_ACTIVE, false).putLong(KEY_DETOX_END_MS, 0L)
            0L
        }
        editor.apply()
        return endMs
    }

    fun startDetoxOnly(context: Context, detoxMinutes: Int): Long {
        if (detoxMinutes <= 0) {
            stopDetox(context)
            return 0L
        }
        val endMs = System.currentTimeMillis() + detoxMinutes.toLong() * 60_000L
        prefs(context).edit()
            .putBoolean(KEY_DETOX_ACTIVE, true)
            .putLong(KEY_DETOX_END_MS, endMs)
            .apply()
        return endMs
    }

    fun stopDetox(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_DETOX_ACTIVE, false)
            .putLong(KEY_DETOX_END_MS, 0L)
            .apply()
    }

    fun isDetoxActive(context: Context): Boolean {
        val p = prefs(context)
        if (!p.getBoolean(KEY_DETOX_ACTIVE, false)) return false
        val endMs = p.getLong(KEY_DETOX_END_MS, 0L)
        if (endMs <= System.currentTimeMillis()) {
            p.edit().putBoolean(KEY_DETOX_ACTIVE, false).putLong(KEY_DETOX_END_MS, 0L).apply()
            return false
        }
        return true
    }

    fun getEndTimeMs(context: Context): Long {
        if (!isDetoxActive(context)) return 0L
        return prefs(context).getLong(KEY_DETOX_END_MS, 0L)
    }

    fun remainingMs(context: Context): Long {
        val endMs = getEndTimeMs(context)
        if (endMs <= 0L) return 0L
        return (endMs - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    fun getCurrentUrl(context: Context): String {
        return prefs(context).getString(KEY_CURRENT_URL, "").orEmpty()
    }

    fun setCurrentUrl(context: Context, url: String) {
        if (url.isBlank()) return
        prefs(context).edit().putString(KEY_CURRENT_URL, url.trim()).apply()
    }

    fun getWhitelist(context: Context): List<FocusWhitelistEntry> {
        val raw = prefs(context).getString(KEY_WHITELIST_JSON, "[]").orEmpty()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<FocusWhitelistEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url", "").trim()
            if (url.isEmpty()) continue
            val title = obj.optString("title", "").trim().ifBlank { url }
            val mode = FocusWhitelistEntry.normalizeMode(obj.optString("matchMode", FocusWhitelistEntry.MATCH_DOMAIN))
            out.add(FocusWhitelistEntry(title = title, url = url, matchMode = mode))
        }
        return out
    }

    private fun serializeWhitelist(entries: List<FocusWhitelistEntry>): String {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("title", e.title)
                    .put("url", e.url)
                    .put("matchMode", e.matchMode)
            )
        }
        return arr.toString()
    }

    private fun mergeWhitelistJsonInternal(context: Context, incomingJson: String): String {
        val existing = getWhitelist(context).toMutableList()
        val incomingArr = runCatching { JSONArray(incomingJson) }.getOrNull() ?: return serializeWhitelist(existing)
        for (i in 0 until incomingArr.length()) {
            val obj = incomingArr.optJSONObject(i) ?: continue
            val url = obj.optString("url", "").trim()
            if (url.isEmpty()) continue
            val title = obj.optString("title", "").trim().ifBlank { url }
            val mode = FocusWhitelistEntry.normalizeMode(obj.optString("matchMode", FocusWhitelistEntry.MATCH_DOMAIN))
            if (existing.none { it.url.equals(url, ignoreCase = true) }) {
                existing.add(FocusWhitelistEntry(title = title, url = url, matchMode = mode))
            }
        }
        return serializeWhitelist(existing)
    }

    fun addWhitelistEntry(context: Context, entry: FocusWhitelistEntry) {
        val current = getWhitelist(context).toMutableList()
        val existingIdx = current.indexOfFirst { it.url.equals(entry.url, ignoreCase = true) }
        if (existingIdx >= 0) {
            current[existingIdx] = entry
        } else {
            current.add(entry)
        }
        prefs(context).edit().putString(KEY_WHITELIST_JSON, serializeWhitelist(current)).apply()
    }

    fun removeWhitelistEntry(context: Context, url: String) {
        val current = getWhitelist(context).filterNot { it.url.equals(url, ignoreCase = true) }
        prefs(context).edit().putString(KEY_WHITELIST_JSON, serializeWhitelist(current)).apply()
    }

    fun toStatusJson(context: Context): JSONObject {
        val active = isDetoxActive(context)
        val endMs = if (active) getEndTimeMs(context) else 0L
        val remMs = if (active) remainingMs(context) else 0L
        return JSONObject()
            .put("active", active)
            .put("endTimeMs", endMs)
            .put("remainingMs", remMs)
            .put("currentUrl", getCurrentUrl(context))
            .put("whitelistCount", getWhitelist(context).size)
    }

    fun isUrlAllowed(context: Context, candidateUrl: String?): Boolean {
        val raw = candidateUrl?.trim().orEmpty()
        if (raw.isEmpty()) return false
        if (raw.equals("about:blank", ignoreCase = true)) return true

        val targetUri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        val scheme = targetUri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val targetHost = normalizeHost(targetUri.host)
        if (targetHost.isEmpty()) return false
        val targetPath = normalizePath(targetUri.path)

        val entries = getWhitelist(context)
        if (entries.isEmpty()) {
            val cur = getCurrentUrl(context)
            return cur.isNotEmpty() && matchesEntry(
                targetHost,
                targetPath,
                targetUri.query,
                FocusWhitelistEntry(cur, cur, FocusWhitelistEntry.MATCH_DOMAIN)
            )
        }
        return entries.any { entry -> matchesEntry(targetHost, targetPath, targetUri.query, entry) }
    }

    private fun matchesEntry(
        targetHost: String,
        targetPath: String,
        targetQuery: String?,
        entry: FocusWhitelistEntry
    ): Boolean {
        val allowedUri = runCatching { Uri.parse(entry.url) }.getOrNull() ?: return false
        val allowedHost = normalizeHost(allowedUri.host)
        if (allowedHost.isEmpty()) return false
        val allowedPath = normalizePath(allowedUri.path)

        return when (entry.matchMode) {
            FocusWhitelistEntry.MATCH_DOMAIN -> {
                targetHost == allowedHost || targetHost.endsWith(".$allowedHost")
            }
            FocusWhitelistEntry.MATCH_PREFIX -> {
                if (targetHost != allowedHost && !targetHost.endsWith(".$allowedHost")) return false
                if (allowedPath == "/") true
                else targetPath == allowedPath || targetPath.startsWith("$allowedPath/")
            }
            else -> {
                if (targetHost != allowedHost) return false
                if (targetPath != allowedPath) return false
                val allowedQuery = allowedUri.query
                if (allowedQuery.isNullOrEmpty()) true else targetQuery == allowedQuery
            }
        }
    }

    private fun normalizeHost(host: String?): String {
        val lower = host?.trim()?.lowercase(Locale.US).orEmpty()
        return if (lower.startsWith("www.")) lower.removePrefix("www.") else lower
    }

    private fun normalizePath(path: String?): String {
        val raw = path?.trim().orEmpty()
        if (raw.isEmpty() || raw == "/") return "/"
        return raw.trimEnd('/').ifEmpty { "/" }
    }

    fun formatRemaining(ms: Long): String {
        val totalSec = ((ms + 999L) / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}

/**
 * 自分専用の多機能パワーブラウザ（Lunar パワーブラウザ）。
 * 通常時はアドレスバーで自由に閲覧でき、埋め込み動画・音声の強制抽出、PC版表示切替、
 * 任意JSコマンド実行などの拡張ツールを備える。
 * デトックスモードをオンにすると、事前登録したホワイトリストURLのみ閲覧可能になり、
 * 他アプリ・ホーム画面への離脱をユーザー補助サービス連携でロックする。
 */
class FocusBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_START_URL = "extra_start_url"
        private const val DEFAULT_HOME_URL = "https://www.google.com/"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

        fun createLaunchIntent(context: Context, url: String? = null): Intent {
            return Intent(context, FocusBrowserActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                if (!url.isNullOrBlank()) {
                    putExtra(EXTRA_START_URL, url.trim())
                }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sniffedMedia = ConcurrentHashMap<String, DetectedMediaItem>()

    private lateinit var topBar: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var lockedTitleView: TextView
    private lateinit var timerBadge: TextView
    private lateinit var actionBtn: TextView
    private lateinit var backBtn: TextView
    private lateinit var forwardBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var whitelistBtn: TextView
    private lateinit var toolsBtn: TextView
    private lateinit var mediaCountBadge: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var webView: WebView

    private var defaultUserAgent: String = ""
    private var desktopMode: Boolean = false
    private var wasDetoxActive: Boolean = false

    private val tickerRunnable = object : Runnable {
        override fun run() {
            updateDetoxUi()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                    return
                }
                if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                    val rem = FocusDetoxStore.formatRemaining(FocusDetoxStore.remainingMs(this@FocusBrowserActivity))
                    Toast.makeText(
                        this@FocusBrowserActivity,
                        "デトックス集中モード中です（残り $rem・テスト時は右上の DEV解除 で終了できます）",
                        Toast.LENGTH_SHORT
                    ).show()
                    return
                }
                finish()
            }
        })

        wasDetoxActive = FocusDetoxStore.isDetoxActive(this)
        updateDetoxUi()

        val initialUrl = intent?.getStringExtra(EXTRA_START_URL)?.trim().orEmpty()
            .ifBlank { FocusDetoxStore.getCurrentUrl(this) }
            .ifBlank {
                if (wasDetoxActive) {
                    FocusDetoxStore.getWhitelist(this).firstOrNull()?.url.orEmpty()
                } else {
                    DEFAULT_HOME_URL
                }
            }
            .ifBlank { DEFAULT_HOME_URL }

        navigateToUrl(initialUrl)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextUrl = intent.getStringExtra(EXTRA_START_URL)?.trim().orEmpty()
        wasDetoxActive = FocusDetoxStore.isDetoxActive(this)
        updateDetoxUi()
        if (nextUrl.isNotEmpty() && nextUrl != webView.url) {
            navigateToUrl(nextUrl)
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching { webView.onResume() }
        mainHandler.removeCallbacks(tickerRunnable)
        mainHandler.post(tickerRunnable)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(tickerRunnable)
        runCatching { webView.onPause() }
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(tickerRunnable)
        if (::webView.isInitialized) {
            runCatching {
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            }
        }
        super.onDestroy()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun pillBg(fill: Int, radiusDp: Int = 10, strokeColor: Int = Color.TRANSPARENT): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0F14"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#161923"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        ViewCompat.setOnApplyWindowInsetsListener(topBar) { v, insets ->
            val topInset = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            v.setPadding(dp(10), topInset + dp(8), dp(10), dp(8))
            insets
        }

        // Row 1: Editable URL bar (Normal) OR Locked title (Detox) + Timer + DEV Unlock / Close
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        urlInput = EditText(this).apply {
            hint = "URL または検索ワードを入力..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 13f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = pillBg(Color.parseColor("#0B0E15"), 10, Color.parseColor("#2A3245"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnEditorActionListener { v, actionId, event ->
                val isGo = actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_DONE ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (isGo) {
                    val query = v.text?.toString().orEmpty().trim()
                    if (query.isNotEmpty()) {
                        navigateFromAddressBar(query)
                    }
                    hideKeyboard(v)
                    v.clearFocus()
                    true
                } else {
                    false
                }
            }
        }
        row1.addView(urlInput)

        lockedTitleView = TextView(this).apply {
            text = "🔒 許可URLのみ閲覧可能"
            setTextColor(Color.parseColor("#F5F7FA"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        row1.addView(lockedTitleView)

        timerBadge = TextView(this).apply {
            text = "🔒 00:00"
            setTextColor(Color.parseColor("#FCA5A5"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = pillBg(Color.parseColor("#450A0A"), 99, Color.parseColor("#EF4444"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
        }
        row1.addView(timerBadge)

        actionBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            background = pillBg(Color.parseColor("#334155"), 10)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                    FocusDetoxStore.stopDetox(this@FocusBrowserActivity)
                    wasDetoxActive = false
                    updateDetoxUi()
                    Toast.makeText(
                        this@FocusBrowserActivity,
                        "【DEV】デトックスロックを解除しました",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    finish()
                }
            }
        }
        row1.addView(actionBtn)
        topBar.addView(row1)

        // Row 2: Nav buttons + Whitelist/Bookmarks + Power Tools (Video Extract, JS, Desktop, Detox)
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        fun navButton(label: String, bgHex: String = "#222736", onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = pillBg(Color.parseColor(bgHex), 8)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { onClick() }
        }

        backBtn = navButton("←") { if (webView.canGoBack()) webView.goBack() }
        forwardBtn = navButton("→") { if (webView.canGoForward()) webView.goForward() }
        reloadBtn = navButton("↻") { webView.reload() }
        row2.addView(backBtn)
        row2.addView(forwardBtn)
        row2.addView(reloadBtn)

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        row2.addView(spacer)

        mediaCountBadge = TextView(this).apply {
            text = "🎬 0"
            setTextColor(Color.parseColor("#86EFAC"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = pillBg(Color.parseColor("#14532D"), 8, Color.parseColor("#22C55E"))
            setPadding(dp(8), dp(5), dp(8), dp(5))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { runMediaExtractorCommand() }
        }
        row2.addView(mediaCountBadge)

        whitelistBtn = navButton("★ 一覧", "#1E3A8A") { showWhitelistPickerDialog() }
        row2.addView(whitelistBtn)

        toolsBtn = navButton("⚡ ツール", "#7C3AED") { showPowerToolsDialog() }
        (toolsBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        row2.addView(toolsBtn)

        topBar.addView(row2)
        root.addView(topBar)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        root.addView(progressBar)

        val webWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F14"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
                setSupportMultipleWindows(false)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                defaultUserAgent = userAgentString
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity) &&
                    !FocusDetoxStore.isUrlAllowed(this@FocusBrowserActivity, url)
                ) {
                    Toast.makeText(this@FocusBrowserActivity, "デトックス中は許可外のダウンロードをブロックします", Toast.LENGTH_SHORT).show()
                    return@setDownloadListener
                }
                enqueueDownload(url, userAgent, contentDisposition, mimeType)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val targetUrl = request?.url?.toString().orEmpty()
                    val scheme = request?.url?.scheme?.lowercase(Locale.US).orEmpty()
                    if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                        if (FocusDetoxStore.isUrlAllowed(this@FocusBrowserActivity, targetUrl)) {
                            return false
                        }
                        // 許可済みサイトからのサーバーリダイレクト先（例: google.com -> google.co.jp 等）は派生URLとして自動許可
                        val isRedirect = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
                            request?.isRedirect == true
                        val currentAllowed = FocusDetoxStore.isUrlAllowed(this@FocusBrowserActivity, view?.url)
                        if (isRedirect && currentAllowed && (scheme == "http" || scheme == "https")) {
                            val host = runCatching { Uri.parse(targetUrl).host }.getOrNull().orEmpty()
                            if (host.isNotEmpty()) {
                                FocusDetoxStore.addWhitelistEntry(
                                    this@FocusBrowserActivity,
                                    FocusWhitelistEntry(
                                        title = "$host (自動派生)",
                                        url = targetUrl,
                                        matchMode = FocusWhitelistEntry.MATCH_DOMAIN
                                    )
                                )
                                return false
                            }
                        }
                        Toast.makeText(
                            this@FocusBrowserActivity,
                            "デトックス中：許可リスト外のURLはブロックされました",
                            Toast.LENGTH_SHORT
                        ).show()
                        return true
                    }
                    // 通常モード: http/https はそのまま WebView 内で開く（外部アプリへの意図しない遷移は抑止）
                    if (scheme == "http" || scheme == "https" || targetUrl.equals("about:blank", ignoreCase = true)) {
                        return false
                    }
                    return true
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString().orEmpty()
                    if (reqUrl.isNotEmpty()) {
                        inspectNetworkMediaUrl(reqUrl)
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    sniffedMedia.clear()
                    updateMediaBadge()
                    if (!url.isNullOrBlank() && !urlInput.hasFocus()) {
                        urlInput.setText(url)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank()) {
                        FocusDetoxStore.setCurrentUrl(this@FocusBrowserActivity, url)
                        if (!urlInput.hasFocus()) {
                            urlInput.setText(url)
                        }
                        val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
                        val pageTitle = view?.title?.trim().orEmpty()
                        lockedTitleView.text = if (pageTitle.isNotEmpty()) "🔒 $pageTitle" else "🔒 $host"
                    }
                    updateNavButtons()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress in 1..99) {
                        progressBar.visibility = View.VISIBLE
                        progressBar.progress = newProgress
                    } else {
                        progressBar.visibility = View.GONE
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    val t = title?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        lockedTitleView.text = "🔒 $t"
                    }
                }
            }
        }
        webWrap.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(webWrap)
        return root
    }

    private fun hideKeyboard(view: View) {
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    private fun navigateFromAddressBar(rawInput: String) {
        if (FocusDetoxStore.isDetoxActive(this)) {
            Toast.makeText(this, "デトックス中はアドレスバー入力はロックされています", Toast.LENGTH_SHORT).show()
            return
        }
        val trimmed = rawInput.trim()
        val url = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            !trimmed.contains(" ") && trimmed.contains(".") -> "https://$trimmed"
            else -> "https://www.google.com/search?q=" + URLEncoder.encode(trimmed, "UTF-8")
        }
        navigateToUrl(url)
    }

    private fun navigateToUrl(url: String) {
        if (FocusDetoxStore.isDetoxActive(this) && !FocusDetoxStore.isUrlAllowed(this, url)) {
            Toast.makeText(this, "デトックス中：許可リスト外のURLは開けません", Toast.LENGTH_SHORT).show()
            return
        }
        FocusDetoxStore.setCurrentUrl(this, url)
        urlInput.setText(url)
        webView.loadUrl(url)
        updateNavButtons()
    }

    private fun updateNavButtons() {
        backBtn.alpha = if (webView.canGoBack()) 1f else 0.35f
        forwardBtn.alpha = if (webView.canGoForward()) 1f else 0.35f
    }

    private fun updateDetoxUi() {
        val active = FocusDetoxStore.isDetoxActive(this)
        if (wasDetoxActive && !active) {
            Toast.makeText(this, "デトックス期間が終了しました！通常ブラウザへ戻りました", Toast.LENGTH_LONG).show()
        }
        wasDetoxActive = active

        if (active) {
            val rem = FocusDetoxStore.formatRemaining(FocusDetoxStore.remainingMs(this))
            urlInput.visibility = View.GONE
            lockedTitleView.visibility = View.VISIBLE
            timerBadge.visibility = View.VISIBLE
            timerBadge.text = "🔒 $rem"
            actionBtn.text = "DEV解除"
            actionBtn.background = pillBg(Color.parseColor("#D97706"), 10)
        } else {
            urlInput.visibility = View.VISIBLE
            lockedTitleView.visibility = View.GONE
            timerBadge.visibility = View.GONE
            actionBtn.text = "✕"
            actionBtn.background = pillBg(Color.parseColor("#334155"), 10)
        }
    }

    // --- Network Media Sniffer (Passive) ---

    private fun inspectNetworkMediaUrl(url: String) {
        val lower = url.lowercase(Locale.US)
        if (lower.startsWith("data:") || lower.startsWith("about:")) return
        val pathOnly = lower.substringBefore('?').substringBefore('#')
        val kind = when {
            pathOnly.endsWith(".mp4") || lower.contains("mime=video%2fmp4") || lower.contains("mime=video/mp4") -> "MP4"
            pathOnly.endsWith(".m3u8") || lower.contains(".m3u8?") -> "HLS (m3u8)"
            pathOnly.endsWith(".webm") || lower.contains("mime=video%2fwebm") -> "WEBM"
            pathOnly.endsWith(".mov") || pathOnly.endsWith(".m4v") -> "VIDEO"
            pathOnly.endsWith(".mpd") -> "DASH (mpd)"
            pathOnly.endsWith(".mp3") || pathOnly.endsWith(".m4a") || pathOnly.endsWith(".aac") ||
                pathOnly.endsWith(".ogg") || pathOnly.endsWith(".wav") -> "AUDIO"
            lower.contains("/videoplayback") && lower.contains("mime=video") -> "STREAM"
            else -> return
        }
        if (sniffedMedia.size >= 40) return
        val added = sniffedMedia.putIfAbsent(
            url,
            DetectedMediaItem(url = url, kind = kind, source = "NET")
        ) == null
        if (added) {
            mainHandler.post { updateMediaBadge() }
        }
    }

    private fun updateMediaBadge() {
        val count = sniffedMedia.size
        if (count > 0) {
            mediaCountBadge.visibility = View.VISIBLE
            mediaCountBadge.text = "🎬 $count"
        } else {
            mediaCountBadge.visibility = View.GONE
        }
    }

    // --- Power Tools Menu ---

    private fun showPowerToolsDialog() {
        val detoxActive = FocusDetoxStore.isDetoxActive(this)
        val items = arrayOf(
            "🎬 埋め込み動画・音声を強制抽出（検出: ${sniffedMedia.size}件＋DOM解析）",
            if (desktopMode) "📱 モバイル表示に戻す" else "🖥️ PC版サイト表示に切替",
            "🧩 任意 JavaScript コマンドを実行",
            "🔗 ページ内の全リンクを抽出",
            "★ 今のページをホワイトリスト／一覧へ追加",
            if (detoxActive) "🔓 [DEV] デトックスロックを解除" else "🔒 このブラウザからデトックスを開始"
        )
        AlertDialog.Builder(this)
            .setTitle("⚡ パワーブラウザ ツール")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> runMediaExtractorCommand()
                    1 -> toggleDesktopMode()
                    2 -> showRunJsDialog()
                    3 -> runExtractLinksCommand()
                    4 -> bookmarkCurrentPage()
                    5 -> {
                        if (detoxActive) {
                            FocusDetoxStore.stopDetox(this)
                            wasDetoxActive = false
                            updateDetoxUi()
                            Toast.makeText(this, "【DEV】デトックスロックを解除しました", Toast.LENGTH_SHORT).show()
                        } else {
                            showQuickDetoxStartDialog()
                        }
                    }
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun toggleDesktopMode() {
        desktopMode = !desktopMode
        webView.settings.userAgentString = if (desktopMode) DESKTOP_USER_AGENT else defaultUserAgent
        webView.reload()
        Toast.makeText(
            this,
            if (desktopMode) "PC版サイト表示に切り替えました" else "モバイル表示に戻しました",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun bookmarkCurrentPage() {
        val curUrl = webView.url?.trim().orEmpty()
        if (curUrl.isEmpty() || (!curUrl.startsWith("http://") && !curUrl.startsWith("https://"))) {
            Toast.makeText(this, "保存できるURLが開かれていません", Toast.LENGTH_SHORT).show()
            return
        }
        val curTitle = webView.title?.trim().orEmpty().ifBlank {
            runCatching { Uri.parse(curUrl).host }.getOrNull().orEmpty().ifBlank { curUrl }
        }
        val modes = arrayOf(
            "派生URLも自動許可・おすすめ (domain)",
            "このパス配下を許可 (prefix)",
            "このURL完全固定 (exact)"
        )
        val modeKeys = arrayOf(
            FocusWhitelistEntry.MATCH_DOMAIN,
            FocusWhitelistEntry.MATCH_PREFIX,
            FocusWhitelistEntry.MATCH_EXACT
        )
        AlertDialog.Builder(this)
            .setTitle("許可リスト／一覧に追加: $curTitle")
            .setItems(modes) { _, idx ->
                FocusDetoxStore.addWhitelistEntry(
                    this,
                    FocusWhitelistEntry(title = curTitle, url = curUrl, matchMode = modeKeys[idx])
                )
                Toast.makeText(this, "一覧へ追加しました（デトックス時も閲覧可能）", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showQuickDetoxStartDialog() {
        val wl = FocusDetoxStore.getWhitelist(this)
        if (wl.isEmpty()) {
            Toast.makeText(this, "先に「★ 今のページを一覧へ追加」等で許可URLを1つ以上登録してください", Toast.LENGTH_LONG).show()
            return
        }
        val labels = arrayOf("15分デトックス", "30分デトックス", "60分デトックス", "90分デトックス")
        val mins = intArrayOf(15, 30, 60, 90)
        AlertDialog.Builder(this)
            .setTitle("🔒 デトックスモードを開始")
            .setItems(labels) { _, which ->
                val curUrl = webView.url?.trim().orEmpty()
                FocusDetoxStore.startDetoxOnly(this, mins[which])
                wasDetoxActive = true
                updateDetoxUi()
                if (!FocusDetoxStore.isUrlAllowed(this, curUrl)) {
                    navigateToUrl(wl.first().url)
                }
                Toast.makeText(this, "${mins[which]}分間のデトックスを開始しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun runMediaExtractorCommand() {
        val js = """
            (function() {
              try {
                var out = [];
                var seen = {};
                function add(u, kind, detail) {
                  if (!u || typeof u !== 'string') return;
                  u = u.trim();
                  if (!u || seen[u]) return;
                  seen[u] = true;
                  out.push({ url: u, kind: kind || 'MEDIA', source: 'DOM', detail: detail || '' });
                }
                document.querySelectorAll('video').forEach(function(v) {
                  var info = (v.videoWidth && v.videoHeight ? (v.videoWidth + 'x' + v.videoHeight) : '') +
                             (v.duration && isFinite(v.duration) ? (' ' + Math.round(v.duration) + 's') : '');
                  if (v.currentSrc) add(v.currentSrc, 'VIDEO', info.trim());
                  if (v.src) add(v.src, 'VIDEO', info.trim());
                  v.querySelectorAll('source').forEach(function(s) {
                    if (s.src) add(s.src, s.type || 'VIDEO', info.trim());
                  });
                });
                document.querySelectorAll('audio').forEach(function(a) {
                  if (a.currentSrc) add(a.currentSrc, 'AUDIO', '');
                  if (a.src) add(a.src, 'AUDIO', '');
                  a.querySelectorAll('source').forEach(function(s) {
                    if (s.src) add(s.src, s.type || 'AUDIO', '');
                  });
                });
                document.querySelectorAll('iframe').forEach(function(f) {
                  if (f.src && /youtube|vimeo|dailymotion|nicovideo|tiktok|player|embed|video/i.test(f.src)) {
                    add(f.src, 'IFRAME', '埋め込みプレーヤー');
                  }
                });
                if (window.performance && typeof performance.getEntriesByType === 'function') {
                  performance.getEntriesByType('resource').forEach(function(r) {
                    var u = r && r.name ? String(r.name) : '';
                    if (/\.(mp4|m3u8|webm|mov|m4v|mpd|mp3|m4a|ogg)(\?|$)/i.test(u)) {
                      add(u, 'RES', '');
                    }
                  });
                }
                return JSON.stringify(out);
              } catch (e) {
                return JSON.stringify([]);
              }
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { raw ->
            val combined = LinkedHashMap<String, DetectedMediaItem>()
            // 1. DOM 検出分
            runCatching {
                val decoded = JSONTokenerUnwrap(raw)
                val arr = JSONArray(decoded)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val u = obj.optString("url", "").trim()
                    if (u.isEmpty()) continue
                    combined[u] = DetectedMediaItem(
                        url = u,
                        kind = obj.optString("kind", "MEDIA"),
                        source = obj.optString("source", "DOM"),
                        detail = obj.optString("detail", "")
                    )
                }
            }
            // 2. ネットワークスニッファー検出分
            sniffedMedia.values.forEach { item ->
                combined.putIfAbsent(item.url, item)
            }

            val list = combined.values.toList()
            if (list.isEmpty()) {
                Toast.makeText(
                    this,
                    "埋め込み動画・音声は見つかりませんでした（動画を一度再生してから再実行すると検出しやすくなります）",
                    Toast.LENGTH_LONG
                ).show()
                return@evaluateJavascript
            }

            val labels = list.map { item ->
                val shortUrl = if (item.url.length > 72) item.url.take(69) + "..." else item.url
                val extra = if (item.detail.isNotEmpty()) " (${item.detail})" else ""
                "[${item.kind}/${item.source}]$extra\n$shortUrl"
            }.toTypedArray()

            AlertDialog.Builder(this)
                .setTitle("🎬 検出された動画・メディア (${list.size}件)")
                .setItems(labels) { _, which ->
                    val chosen = list.getOrNull(which) ?: return@setItems
                    showMediaActionDialog(chosen)
                }
                .setNegativeButton("閉じる", null)
                .show()
        }
    }

    private fun showMediaActionDialog(item: DetectedMediaItem) {
        val isBlob = item.url.startsWith("blob:", ignoreCase = true)
        val isStream = item.url.lowercase(Locale.US).let { it.contains(".m3u8") || it.contains(".mpd") }
        val actions = if (isBlob) {
            arrayOf("URLをコピー（blob URL）")
        } else if (isStream) {
            arrayOf("URLをコピー（m3u8/mpd ストリーム）", "そのままダウンロードを試行", "このURLをブラウザで直接開く")
        } else {
            arrayOf("端末へダウンロード（Downloads）", "URLをコピー", "このURLをブラウザで直接開く")
        }

        AlertDialog.Builder(this)
            .setTitle("${item.kind} メディア操作")
            .setItems(actions) { _, which ->
                when {
                    isBlob -> copyText("Media URL", item.url)
                    isStream && which == 0 -> copyText("Stream URL", item.url)
                    isStream && which == 1 -> enqueueDownload(item.url, webView.settings.userAgentString, null, null)
                    isStream && which == 2 -> navigateToUrl(item.url)
                    which == 0 -> enqueueDownload(item.url, webView.settings.userAgentString, null, null)
                    which == 1 -> copyText("Media URL", item.url)
                    which == 2 -> navigateToUrl(item.url)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun enqueueDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            if (scheme != "http" && scheme != "https") {
                copyText("Media URL", url)
                Toast.makeText(this, "直接DL非対応のURLのためクリップボードへコピーしました", Toast.LENGTH_LONG).show()
                return
            }
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                .ifBlank { "lunar_media_${System.currentTimeMillis()}.mp4" }
            val req = DownloadManager.Request(uri).apply {
                setTitle(fileName)
                setDescription("Lunar パワーブラウザからダウンロード")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
                if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
                val referer = webView.url
                if (!referer.isNullOrBlank()) addRequestHeader("Referer", referer)
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            Toast.makeText(this, "ダウンロードを開始しました: $fileName", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            copyText("Media URL", url)
            Toast.makeText(this, "ダウンロード失敗のためURLをコピーしました: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showRunJsDialog() {
        val input = EditText(this).apply {
            hint = "例: document.title"
            minLines = 3
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("🧩 JavaScript コマンド実行")
            .setView(input)
            .setPositiveButton("実行") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.isEmpty()) return@setPositiveButton
                webView.evaluateJavascript(code) { res ->
                    val out = res ?: "null"
                    AlertDialog.Builder(this)
                        .setTitle("実行結果")
                        .setMessage(out)
                        .setPositiveButton("コピー") { _, _ -> copyText("JS Result", out) }
                        .setNegativeButton("閉じる", null)
                        .show()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun runExtractLinksCommand() {
        val js = """
            (function() {
              var out = [], seen = {};
              document.querySelectorAll('a[href]').forEach(function(a) {
                var h = a.href;
                if (!h || !/^https?:\/\//i.test(h) || seen[h]) return;
                seen[h] = true;
                out.push({ text: (a.innerText || '').trim().slice(0, 50) || h, url: h });
              });
              return JSON.stringify(out.slice(0, 60));
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { raw ->
            val items = ArrayList<Pair<String, String>>()
            runCatching {
                val arr = JSONArray(JSONTokenerUnwrap(raw))
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    items.add(o.optString("text", "") to o.optString("url", ""))
                }
            }
            if (items.isEmpty()) {
                Toast.makeText(this, "抽出できるリンクがありませんでした", Toast.LENGTH_SHORT).show()
                return@evaluateJavascript
            }
            val labels = items.map { (t, u) -> "$t\n${u.take(70)}" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("🔗 ページ内リンク (${items.size}件)")
                .setItems(labels) { _, which ->
                    val (_, url) = items[which]
                    AlertDialog.Builder(this)
                        .setTitle("リンク操作")
                        .setItems(arrayOf("このURLを開く", "URLをコピー")) { _, a ->
                            if (a == 0) navigateToUrl(url) else copyText("Link URL", url)
                        }
                        .show()
                }
                .setNegativeButton("閉じる", null)
                .show()
        }
    }

    private fun JSONTokenerUnwrap(raw: String?): String {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s == "null") return "[]"
        return if (s.startsWith("\"") && s.endsWith("\"")) {
            runCatching { JSONObject("{\"v\":$s}").getString("v") }.getOrDefault("[]")
        } else {
            s
        }
    }

    private fun copyText(label: String, text: String) {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showManualAddWhitelistDialog() {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(4))
        }
        val titleIn = EditText(this).apply {
            hint = "表示名（空欄ならドメイン名）"
            isSingleLine = true
        }
        val urlIn = EditText(this).apply {
            hint = "URL（例: google.com / https://...）"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        wrap.addView(titleIn)
        wrap.addView(urlIn)

        AlertDialog.Builder(this)
            .setTitle("＋ URLを一覧へ追加（派生URL自動許可）")
            .setView(wrap)
            .setPositiveButton("追加") { _, _ ->
                var rawUrl = urlIn.text?.toString()?.trim().orEmpty()
                if (rawUrl.isEmpty()) return@setPositiveButton
                if (!rawUrl.startsWith("http://", ignoreCase = true) &&
                    !rawUrl.startsWith("https://", ignoreCase = true)
                ) {
                    rawUrl = "https://$rawUrl"
                }
                val host = runCatching { Uri.parse(rawUrl).host }.getOrNull().orEmpty()
                if (host.isEmpty()) {
                    Toast.makeText(this, "正しいURL形式で入力してください", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val title = titleIn.text?.toString()?.trim().orEmpty().ifBlank { host }
                FocusDetoxStore.addWhitelistEntry(
                    this,
                    FocusWhitelistEntry(title = title, url = rawUrl, matchMode = FocusWhitelistEntry.MATCH_DOMAIN)
                )
                Toast.makeText(this, "「$title」を追加しました（配下の派生URLも自動許可）", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showDeleteWhitelistDialog(entries: List<FocusWhitelistEntry>) {
        if (entries.isEmpty()) {
            Toast.makeText(this, "削除できるURLがありません", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = entries.map { "${it.title}\n${it.url}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("🗑️ 一覧から削除するURLを選択")
            .setItems(labels) { _, which ->
                val target = entries.getOrNull(which) ?: return@setItems
                FocusDetoxStore.removeWhitelistEntry(this, target.url)
                Toast.makeText(this, "「${target.title}」を削除しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showWhitelistPickerDialog() {
        val entries = FocusDetoxStore.getWhitelist(this)
        val detoxActive = FocusDetoxStore.isDetoxActive(this)
        val labels = ArrayList<String>()
        val headerActions = if (!detoxActive) 3 else 0
        if (!detoxActive) {
            labels.add("＋ 今のページを一覧へ追加（派生URL自動許可）")
            labels.add("＋ URLを手入力して追加")
            labels.add("🗑️ 登録済みURLを削除")
        }
        entries.forEach { e ->
            val modeTag = when (e.matchMode) {
                FocusWhitelistEntry.MATCH_DOMAIN -> "[派生OK]"
                FocusWhitelistEntry.MATCH_PREFIX -> "[配下OK]"
                else -> "[固定]"
            }
            val host = runCatching { Uri.parse(e.url).host }.getOrNull().orEmpty()
            labels.add("$modeTag ${e.title}\n$host")
        }

        if (labels.isEmpty()) {
            Toast.makeText(this, "一覧にURLがありません", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle(if (detoxActive) "🔒 デトックス許可URLリスト" else "★ ブックマーク／デトックス許可一覧")
            .setItems(labels.toTypedArray()) { _, which ->
                if (!detoxActive) {
                    when (which) {
                        0 -> { bookmarkCurrentPage(); return@setItems }
                        1 -> { showManualAddWhitelistDialog(); return@setItems }
                        2 -> { showDeleteWhitelistDialog(entries); return@setItems }
                    }
                }
                val entryIdx = which - headerActions
                val target = entries.getOrNull(entryIdx) ?: return@setItems
                navigateToUrl(target.url)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }
}
