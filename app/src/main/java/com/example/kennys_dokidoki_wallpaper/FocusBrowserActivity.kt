package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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
import java.util.Locale

data class FocusWhitelistEntry(
    val title: String,
    val url: String,
    val matchMode: String = MATCH_EXACT
) {
    companion object {
        const val MATCH_EXACT = "exact"
        const val MATCH_PREFIX = "prefix"
        const val MATCH_DOMAIN = "domain"

        fun normalizeMode(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US)) {
            MATCH_DOMAIN -> MATCH_DOMAIN
            MATCH_PREFIX -> MATCH_PREFIX
            else -> MATCH_EXACT
        }
    }
}

/**
 * 集中デトックスブラウザの許可URLリストとデトックス期間を端末へ永続化するストア。
 * SharedPreferences に終了時刻を保存するため、アプリ終了や再起動をまたいでも状態が維持される。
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
            .putString(KEY_CURRENT_URL, cleanUrl)
            .putString(KEY_WHITELIST_JSON, whitelistJson)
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
            val mode = FocusWhitelistEntry.normalizeMode(obj.optString("matchMode", FocusWhitelistEntry.MATCH_EXACT))
            out.add(FocusWhitelistEntry(title = title, url = url, matchMode = mode))
        }
        return out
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
            // 万一ホワイトリスト空でも現在URLと完全一致なら許可
            val cur = getCurrentUrl(context)
            return cur.isNotEmpty() && matchesEntry(targetHost, targetPath, targetUri.query, FocusWhitelistEntry(cur, cur, FocusWhitelistEntry.MATCH_EXACT))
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
 * 事前登録されたホワイトリスト URL のみを閲覧できる集中専用ブラウザ。
 * デトックス期間中は他アプリ・ホーム画面への離脱をユーザー補助サービス側と連携して抑止する。
 */
class FocusBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_START_URL = "extra_start_url"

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
    private lateinit var topBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var timerBadge: TextView
    private lateinit var whitelistBtn: TextView
    private lateinit var actionBtn: TextView
    private lateinit var backBtn: TextView
    private lateinit var forwardBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var hostLabel: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var webView: WebView

    private var wasDetoxActive = false

    private val tickerRunnable = object : Runnable {
        override fun run() {
            updateDetoxBar()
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
        updateDetoxBar()

        val initialUrl = intent?.getStringExtra(EXTRA_START_URL)?.trim().orEmpty()
            .ifBlank { FocusDetoxStore.getCurrentUrl(this) }
            .ifBlank { FocusDetoxStore.getWhitelist(this).firstOrNull()?.url.orEmpty() }

        if (initialUrl.isNotEmpty()) {
            loadWhitelistedUrl(initialUrl)
        } else {
            Toast.makeText(this, "開ける許可URLが登録されていません", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextUrl = intent.getStringExtra(EXTRA_START_URL)?.trim().orEmpty()
        wasDetoxActive = FocusDetoxStore.isDetoxActive(this)
        updateDetoxBar()
        if (nextUrl.isNotEmpty() && nextUrl != webView.url) {
            loadWhitelistedUrl(nextUrl)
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
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        ViewCompat.setOnApplyWindowInsetsListener(topBar) { v, insets ->
            val topInset = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            v.setPadding(dp(12), topInset + dp(8), dp(12), dp(8))
            insets
        }

        // Row 1: Title + Timer + Whitelist switcher + DEV Unlock / Close
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        titleView = TextView(this).apply {
            text = "Focus Browser"
            setTextColor(Color.parseColor("#F5F7FA"))
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        row1.addView(titleView)

        timerBadge = TextView(this).apply {
            text = "FREE"
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = pillBg(Color.parseColor("#1E293B"), 99, Color.parseColor("#334155"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
        }
        row1.addView(timerBadge)

        whitelistBtn = TextView(this).apply {
            text = "一覧"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            background = pillBg(Color.parseColor("#2563EB"), 10)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { showWhitelistPickerDialog() }
        }
        row1.addView(whitelistBtn)

        actionBtn = TextView(this).apply {
            text = "閉じる"
            setTextColor(Color.WHITE)
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = pillBg(Color.parseColor("#334155"), 10)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                    FocusDetoxStore.stopDetox(this@FocusBrowserActivity)
                    wasDetoxActive = false
                    updateDetoxBar()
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

        // Row 2: Back / Forward / Reload + current host indicator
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

        fun navButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 14f
            gravity = Gravity.CENTER
            background = pillBg(Color.parseColor("#222736"), 8)
            setPadding(dp(10), dp(3), dp(10), dp(3))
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

        hostLabel = TextView(this).apply {
            text = "許可URLのみ閲覧可能"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
        }
        row2.addView(hostLabel)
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
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val targetUrl = request?.url?.toString().orEmpty()
                    if (FocusDetoxStore.isUrlAllowed(this@FocusBrowserActivity, targetUrl)) {
                        return false
                    }
                    Toast.makeText(
                        this@FocusBrowserActivity,
                        "許可リスト外のURLはブロックされました",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank()) {
                        FocusDetoxStore.setCurrentUrl(this@FocusBrowserActivity, url)
                        hostLabel.text = "🔒 " + (runCatching { Uri.parse(url).host }.getOrNull() ?: url)
                    }
                    val pageTitle = view?.title?.trim().orEmpty()
                    if (pageTitle.isNotEmpty()) {
                        titleView.text = pageTitle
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
                    if (t.isNotEmpty()) titleView.text = t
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

    private fun loadWhitelistedUrl(url: String) {
        if (!FocusDetoxStore.isUrlAllowed(this, url)) {
            Toast.makeText(this, "許可リスト外のURLは開けません", Toast.LENGTH_SHORT).show()
            return
        }
        FocusDetoxStore.setCurrentUrl(this, url)
        hostLabel.text = "🔒 " + (runCatching { Uri.parse(url).host }.getOrNull() ?: url)
        webView.loadUrl(url)
        updateNavButtons()
    }

    private fun updateNavButtons() {
        backBtn.alpha = if (webView.canGoBack()) 1f else 0.35f
        forwardBtn.alpha = if (webView.canGoForward()) 1f else 0.35f
    }

    private fun updateDetoxBar() {
        val active = FocusDetoxStore.isDetoxActive(this)
        if (wasDetoxActive && !active) {
            Toast.makeText(this, "デトックス期間が終了しました！お疲れ様でした", Toast.LENGTH_LONG).show()
        }
        wasDetoxActive = active

        if (active) {
            val rem = FocusDetoxStore.formatRemaining(FocusDetoxStore.remainingMs(this))
            timerBadge.text = "🔒 $rem"
            timerBadge.setTextColor(Color.parseColor("#FCA5A5"))
            timerBadge.background = pillBg(Color.parseColor("#450A0A"), 99, Color.parseColor("#EF4444"))
            actionBtn.text = "DEV解除"
            actionBtn.background = pillBg(Color.parseColor("#D97706"), 10)
        } else {
            timerBadge.text = "FREE"
            timerBadge.setTextColor(Color.parseColor("#93C5FD"))
            timerBadge.background = pillBg(Color.parseColor("#1E293B"), 99, Color.parseColor("#334155"))
            actionBtn.text = "閉じる"
            actionBtn.background = pillBg(Color.parseColor("#334155"), 10)
        }
    }

    private fun showWhitelistPickerDialog() {
        val entries = FocusDetoxStore.getWhitelist(this)
        if (entries.isEmpty()) {
            Toast.makeText(this, "ホワイトリストにURLがありません", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = entries.map { e ->
            val modeTag = when (e.matchMode) {
                FocusWhitelistEntry.MATCH_DOMAIN -> "[ドメイン]"
                FocusWhitelistEntry.MATCH_PREFIX -> "[配下OK]"
                else -> "[固定]"
            }
            val host = runCatching { Uri.parse(e.url).host }.getOrNull().orEmpty()
            "$modeTag ${e.title}\n$host"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("許可URLリストから移動")
            .setItems(labels) { _, which ->
                val target = entries.getOrNull(which) ?: return@setItems
                titleView.text = target.title
                loadWhitelistedUrl(target.url)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }
}
