package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.content.res.ColorStateList
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import com.bumptech.glide.Glide
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import android.util.Log
import android.util.LruCache
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

/**
 * Drive 同期済みのカスタムビジュアルテーマ（Three.js 3D デスク等）を
 * 縦画面・フルスクリーン WebView でホストする Activity。
 *
 * - ローカルイラストをダウンサンプリングして `https://lunar.local/thumb?i=<idx>` で高速配信
 * - 常に画面上部に安全な脱出用バー（ホームへ戻る / デフォルト一覧UI / テーマ切替）を配置
 */
class VisualThemeActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var modalVisualBridge: ModalVisualBridge
    private lateinit var topOverlayBar: LinearLayout
    private lateinit var errorBanner: LinearLayout
    private lateinit var errorBannerText: TextView
    private lateinit var btnVisualCloudSync: FrameLayout
    private lateinit var ivVisualCloudIcon: ImageView
    private lateinit var pbVisualCloudLoading: ProgressBar
    private lateinit var tvVisualCloudBadge: TextView

    private enum class VisualCloudBtnState {
        IDLE,
        SCANNING,
        HAS_CHANGES,
        UP_TO_DATE
    }

    private var visualCloudState: VisualCloudBtnState = VisualCloudBtnState.IDLE
    private var cachedVisualScan: VisualDiffScanResult? = null

    private val imageDeletionRequester = ImageDeletionRequester(this)
    private var activeThemeId: String = LunarThemeManager.THEME_ID_DEFAULT
    private var visualReadyNotified: Boolean = false
    private var visualReadyFallbackRunnable: Runnable? = null
    private var pipAutoLaunchAttempted: Boolean = false
    private val pipPresenceListener: (Boolean) -> Unit = {
        runOnUiThread { notifyBuilderUpdated("gen_pip") }
    }
    @Volatile
    private var orderedImages: List<ImageEntry> = emptyList()
    @Volatile
    private var imagesByUid: Map<String, ImageEntry> = emptyMap()
    @Volatile
    private var cachedThumbDir: File? = null

    private val loadedGeneratedImages = ConcurrentHashMap<String, AgentGeneratedImage>()
    private val freshDriveThumbCache = ConcurrentHashMap<String, String>()
    private var generatedPrefetchJob: Job? = null
    private var tagAiGenerateJob: Job? = null
    private var tagAiModelsJob: Job? = null
    @Volatile
    private var lastGeneratedPageJson: String = """{"date":"","folderUri":"","append":false,"nextPageToken":"","items":[],"error":""}"""
    private val generatedPageEventQueue = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile
    private var lastGeneratedActionJson: String = "{}"

    // Limit concurrent native Skia/BitmapFactory decodes from WebView IO threads to prevent native heap spikes
    private val thumbDecodeSemaphore = java.util.concurrent.Semaphore(3)
    private val thumbMemCache = object : LruCache<String, ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        TransitionOverlayManager.holdTransitionUntilReady(this)

        DataManager.loadData(this)
        TagManager.loadTags(this)
        PromptCardManager.loadCards(this)
        PresetManager.loadPresets(this)
        BaseModelManager.loadThumbs(this)
        refreshOrderedImages()

        activeThemeId = LunarThemeManager.getActiveVisualThemeId(this)
        if (!LunarThemeManager.hasActiveVisualTheme(this)) {
            openDefaultVisualAndFinish()
            return
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0A10"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        modalVisualBridge = ModalVisualBridge.obtain(
            activity = this,
            ownerToken = System.identityHashCode(this),
            onNotifyModal = { reason -> notifyModalUpdated(reason) },
            onNotifyBuilder = { reason -> notifyBuilderUpdated(reason) },
            onLibraryUpdated = { refreshOrderedImages() }
        )

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0A10"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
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
            addJavascriptInterface(VisualJsBridge(), "LunarVisual")
            addJavascriptInterface(modalVisualBridge, "LunarModal")
            webViewClient = createThemeWebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val msg = consoleMessage.message().orEmpty()
                        runOnUiThread {
                            errorBannerText.text = "テーマ実行エラー: ${msg.take(120)}"
                            errorBanner.visibility = View.VISIBLE
                        }
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
        }
        root.addView(webView)

        // 常時アクセス可能なネイティブ安全バー（戻る / 一覧UI / テーマ）
        topOverlayBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        topOverlayBar.addView(createOverlayPill("‹ ホーム") { finish() })
        topOverlayBar.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        btnVisualCloudSync = createVisualCloudSyncButton().apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        }
        topOverlayBar.addView(btnVisualCloudSync)
        topOverlayBar.addView(createOverlayPill("一覧UI") { openDefaultVisual() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        })
        topOverlayBar.addView(createOverlayPill("テーマ") { openThemePicker() })
        root.addView(topOverlayBar)
        setupVisualCloudSyncButton()

        // 万が一テーマJSが落ちた場合のフォールバックバナー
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
                topMargin = dp(64)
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
            text = "標準UIへ"
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#FA2D48"))
            }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { openDefaultVisualAndFinish() }
        })
        root.addView(errorBanner)

        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(topOverlayBar) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(12) + bars.left, dp(8) + bars.top, dp(12) + bars.right, dp(6))
            (errorBanner.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + dp(58)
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
                        isEnabled = false
                        finish()
                    }
                }
            }
        })

        GenerationPipPresence.addListener(pipPresenceListener)
        observeGenerationProgressForBuilder()
        ThumbnailGenerationCoordinator.ensureWatching(this)
        window.decorView.post { ensureGenerationPipOnLaunch() }

        loadActiveTheme()
        pruneOrphanThumbCacheAsync()
    }

    private fun ensureGenerationPipOnLaunch() {
        if (pipAutoLaunchAttempted || isFinishing || isDestroyed) return
        val hasPending = GenerationAgentClient.hasPendingJob(this) ||
            GenerationAgentClient.hasPendingInsertion(this)
        val state = GenerationProgressManager.state.value
        if (hasPending && !state.isGenerating) {
            GenerationProgressManager.startGeneration(
                batchMode = true,
                total = 1,
                silent = false
            )
        }
        val activeState = GenerationProgressManager.state.value
        val shouldHavePip = (activeState.isGenerating && !activeState.silent) || hasPending
        if (shouldHavePip &&
            !GenerationProgressActivity.isPipActive &&
            !GenerationPipExpandPolicy.shouldSuppressPipRelaunch()
        ) {
            pipAutoLaunchAttempted = true
            startActivity(
                Intent(this, GenerationProgressActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                }
            )
        }
    }

    private fun observeGenerationProgressForBuilder() {
        lifecycleScope.launch {
            var lastGenerating = GenerationProgressManager.state.value.isGenerating
            var lastSilent = GenerationProgressManager.state.value.silent
            var lastBatch = GenerationProgressManager.state.value.currentBatch
            var lastTotal = GenerationProgressManager.state.value.totalBatch
            var lastNotifyMs = 0L
            GenerationProgressManager.state.collect { state ->
                val now = System.currentTimeMillis()
                val structuralChange =
                    state.isGenerating != lastGenerating ||
                    state.silent != lastSilent ||
                    state.currentBatch != lastBatch ||
                    state.totalBatch != lastTotal
                if (structuralChange || (state.isGenerating && now - lastNotifyMs >= 650L)) {
                    val reason = when {
                        lastGenerating && !state.isGenerating -> "gen_done"
                        !lastGenerating && state.isGenerating -> "gen_start"
                        else -> "gen_progress"
                    }
                    lastGenerating = state.isGenerating
                    lastSilent = state.silent
                    lastBatch = state.currentBatch
                    lastTotal = state.totalBatch
                    lastNotifyMs = now
                    notifyBuilderUpdated(reason)
                }
            }
        }
    }

    private fun notifyBuilderUpdated(reason: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::webView.isInitialized) {
                val safeJson = JSONObject.quote(reason)
                webView.evaluateJavascript(
                    "if (window.onLunarBuilderUpdated) window.onLunarBuilderUpdated($safeJson);",
                    null
                )
            }
        }
    }

    private fun notifyModalUpdated(reason: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::webView.isInitialized) {
                val safeJson = JSONObject.quote(reason)
                webView.evaluateJavascript(
                    "if (window.onLunarModalUpdated) window.onLunarModalUpdated($safeJson);",
                    null
                )
            }
        }
    }

    private fun loadActiveTheme() {
        errorBanner.visibility = View.GONE
        activeThemeId = LunarThemeManager.getActiveVisualThemeId(this)
        if (!LunarThemeManager.hasActiveVisualTheme(this)) {
            openDefaultVisualAndFinish()
            return
        }
        webView.loadUrl("https://lunar.local/theme/index.html")
    }

    private fun buildImageUid(entry: ImageEntry): String {
        val raw = "${entry.uri}|${entry.displayUri}"
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 6) sb.append(String.format(Locale.US, "%02x", digest[i]))
        return sb.toString()
    }

    private fun refreshOrderedImages() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val isSortAscending = prefs.getBoolean("sort_ascending", true)
        val list = DataManager.allImages.toMutableList()
        if (!isSortAscending) {
            list.reverse()
        }
        DataManager.pinCurrentWallpaperFirst(this, list)
        val snapshot = list.toList()
        val uidMap = HashMap<String, ImageEntry>(snapshot.size * 2)
        for (entry in snapshot) {
            uidMap[buildImageUid(entry)] = entry
        }
        imagesByUid = uidMap
        orderedImages = snapshot
    }

    private fun resolveEntryFromRequest(uri: Uri): ImageEntry? {
        val uid = uri.getQueryParameter("k")
        if (!uid.isNullOrBlank()) {
            // 安定ID (k) がある場合はインデックスずれによる別画像誤配信を防ぐため必ずIDで解決する
            return imagesByUid[uid]
        }
        val index = uri.getQueryParameter("i")?.toIntOrNull() ?: return null
        return orderedImages.getOrNull(index)
    }

    private fun createThemeWebViewClient(): WebViewClient {
        return object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return true
                // JSブリッジ（LunarVisual / LunarModal）保護のため、https://lunar.local 以外への遷移を遮断する
                val isAllowed = uri.scheme.equals("https", ignoreCase = true) &&
                    uri.host.equals("lunar.local", ignoreCase = true)
                return !isAllowed
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                if (uri.host != "lunar.local") {
                    return null
                }
                val path = uri.path.orEmpty()
                return when {
                    path.startsWith("/theme/") -> serveThemeFile(path.removePrefix("/theme/"))
                    path == "/thumb" -> serveImageThumb(uri)
                    path == "/full" -> serveOriginalImage(uri)
                    path == "/set-cover" -> serveSetCover(uri)
                    path == "/builder-thumb" -> serveBuilderThumb(uri)
                    path == "/generated-folder-thumb" -> serveGeneratedImage(uri, isFull = false)
                    path == "/generated-preview" -> serveGeneratedPreview(uri)
                    path == "/generated-full" -> serveGeneratedImage(uri, isFull = true)
                    else -> emptyNotFound()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Three.js / ギャラリーDOMの初期描画完了を待ってからロード画面を解除
                visualReadyFallbackRunnable?.let { window.decorView.removeCallbacks(it) }
                val r = Runnable { markVisualContentReady() }
                visualReadyFallbackRunnable = r
                window.decorView.postDelayed(r, 380L)
            }
        }
    }

    private fun markVisualContentReady() {
        if (visualReadyNotified) return
        visualReadyNotified = true
        visualReadyFallbackRunnable?.let { window.decorView.removeCallbacks(it) }
        visualReadyFallbackRunnable = null
        TransitionOverlayManager.notifyActivityReady(this)
    }

    private fun serveThemeFile(relativePath: String): WebResourceResponse {
        val cleanRel = relativePath.trimStart('/').ifEmpty { "index.html" }
        if (cleanRel.contains("..") || cleanRel.contains('\u0000')) return emptyNotFound()
        val themeDir = LunarThemeManager.getVisualThemeDir(this, activeThemeId)
        val canonicalDir = runCatching { themeDir.canonicalFile }.getOrNull() ?: return emptyNotFound()
        val file = runCatching { File(canonicalDir, cleanRel).canonicalFile }.getOrNull() ?: return emptyNotFound()
        val dirPrefix = canonicalDir.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        if (!file.path.startsWith(dirPrefix) || !file.isFile) return emptyNotFound()

        val mime = when (file.extension.lowercase(Locale.US)) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "https://lunar.local",
            "Cache-Control" to "no-cache"
        )
        return WebResourceResponse(mime, "UTF-8", 200, "OK", headers, FileInputStream(file))
    }

    /**
     * コンテンツの保存先（本体ストレージ or SDカード）配下に、クラウド非同期の
     * ローカル専用サムネイルキャッシュフォルダ (`MyDigitalRecord/visual/local_theme_thumbs`) を解決する。
     */
    private fun resolveLocalThumbCacheDir(): File {
        cachedThumbDir?.let { if (it.isDirectory && it.canWrite()) return it }
        val preferred = runCatching {
            val base = PersistentStorageResolver.resolveBaseDir(this, StorageDataCategory.VISUAL)
            val dir = File(File(base, "visual"), "local_theme_thumbs")
            if (!dir.exists()) dir.mkdirs()
            if (dir.isDirectory && dir.canWrite()) {
                val nomedia = File(dir, ".nomedia")
                if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
                dir
            } else null
        }.getOrNull()
        val resolved = preferred ?: File(cacheDir, "local_theme_thumbs").apply { if (!exists()) mkdirs() }
        cachedThumbDir = resolved
        return resolved
    }

    private fun buildThumbCacheKey(entry: ImageEntry, maxDim: Int): String {
        val raw = "${entry.displayUri}|${entry.cropRect ?: ""}|${entry.updatedAtMs}|$maxDim"
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }

    private fun deleteThumbFilesForEntries(entries: List<ImageEntry>) {
        if (entries.isEmpty()) return
        val keys = entries.flatMap { e ->
            listOf(buildThumbCacheKey(e, 320), buildThumbCacheKey(e, 640))
        }
        keys.forEach { thumbMemCache.remove(it) }
        Thread {
            runCatching {
                val dir = resolveLocalThumbCacheDir()
                keys.forEach { k ->
                    val f = File(dir, "$k.jpg")
                    if (f.exists()) f.delete()
                }
            }
        }.start()
    }

    private fun pruneOrphanThumbCacheAsync() {
        val snapshot = orderedImages
        Thread {
            runCatching {
                val dir = resolveLocalThumbCacheDir()
                val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") } ?: return@runCatching
                if (files.isEmpty()) return@runCatching
                val validNames = HashSet<String>(snapshot.size * 3)
                for (entry in snapshot) {
                    validNames.add("${buildThumbCacheKey(entry, 320)}.jpg")
                    validNames.add("${buildThumbCacheKey(entry, 640)}.jpg")
                }
                val survivors = mutableListOf<File>()
                var totalBytes = 0L
                for (f in files) {
                    if (f.name !in validNames) {
                        f.delete()
                    } else {
                        survivors.add(f)
                        totalBytes += f.length()
                    }
                }
                // Safety cap: 150MB LRU eviction by lastModified
                val maxBytes = 150L * 1024L * 1024L
                if (totalBytes > maxBytes) {
                    survivors.sortBy { it.lastModified() }
                    for (f in survivors) {
                        if (totalBytes <= maxBytes) break
                        val len = f.length()
                        if (f.delete()) totalBytes -= len
                    }
                }
            }
        }.start()
    }

    private fun serveImageThumb(uri: Uri): WebResourceResponse {
        val maxSize = (uri.getQueryParameter("max")?.toIntOrNull() ?: 512).coerceIn(96, 2048)
        val entry = resolveEntryFromRequest(uri) ?: return emptyNotFound()
        return decodeEntryThumbCached(entry, maxSize)
    }

    /**
     * 全画面閲覧用：サムネイル変換や再圧縮を行わず、オリジナルの画像ファイルを無劣化でそのまま配信する。
     */
    private fun serveOriginalImage(uri: Uri): WebResourceResponse {
        val entry = resolveEntryFromRequest(uri) ?: return emptyNotFound()
        return try {
            val imageUri = entry.displayUri
            val stream = openImageStream(imageUri) ?: return emptyNotFound()
            val pathLower = imageUri.toString().lowercase(Locale.US)
            val mime = when {
                pathLower.endsWith(".png") -> "image/png"
                pathLower.endsWith(".webp") -> "image/webp"
                pathLower.endsWith(".gif") -> "image/gif"
                else -> contentResolver.getType(imageUri)?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
            }
            val headers = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "no-store"
            )
            WebResourceResponse(mime, null, 200, "OK", headers, stream)
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun serveSetCover(uri: Uri): WebResourceResponse {
        val setName = uri.getQueryParameter("name").orEmpty()
        val maxSize = (uri.getQueryParameter("max")?.toIntOrNull() ?: 384).coerceIn(128, 768)
        val set = DataManager.imageSetList.firstOrNull { it.name == setName } ?: return emptyNotFound()
        val firstMatch = set.filterImages(orderedImages).firstOrNull() ?: return emptyNotFound()
        return decodeEntryThumbCached(firstMatch, maxSize)
    }

    private fun serveBuilderThumb(uri: Uri): WebResourceResponse {
        val kind = uri.getQueryParameter("kind").orEmpty()
        val id = uri.getQueryParameter("id").orEmpty()
        val maxSize = (uri.getQueryParameter("max")?.toIntOrNull() ?: 256).coerceIn(96, 512)
        if (id.isBlank()) return emptyNotFound()
        val thumbUri: Uri = when (kind) {
            "card" -> PromptCardManager.promptCards.firstOrNull { it.id == id }?.thumbnailUri
            "preset" -> PresetManager.presets.firstOrNull { it.id == id }?.thumbnailUri
            "model" -> BaseModelManager.thumbnailFor(id)?.let { runCatching { Uri.parse(it) }.getOrNull() }
            else -> null
        } ?: return emptyNotFound()
        return decodeUriThumbCached(thumbUri, maxSize)
    }

    private fun extractDriveFileId(rawUrl: String, explicitFileId: String): String {
        if (explicitFileId.isNotBlank()) return explicitFileId.trim()
        Regex("""#drive-thumb/([^/?#]+)""").find(rawUrl)?.groupValues?.getOrNull(1)?.let {
            if (it.isNotBlank()) return it
        }
        Regex("""/drive/v3/files/([^/?#]+)""").find(rawUrl)?.groupValues?.getOrNull(1)?.let {
            if (it.isNotBlank()) return it
        }
        return ""
    }

    private fun isTrustedGoogleTokenHost(host: String?): Boolean {
        val h = host?.lowercase(Locale.US)?.trim().orEmpty()
        return h == "www.googleapis.com" || h.endsWith(".googleapis.com") || h.endsWith(".googleusercontent.com")
    }

    private fun fetchRemoteImageBytes(urlStr: String, bearerToken: String? = null): ByteArray? {
        if (urlStr.isBlank()) return null
        val parsedUrl = runCatching { URL(urlStr) }.getOrNull() ?: return null
        val hasBearer = !bearerToken.isNullOrBlank()
        if (hasBearer && (!parsedUrl.protocol.equals("https", ignoreCase = true) || !isTrustedGoogleTokenHost(parsedUrl.host))) {
            return null
        }
        val conn = runCatching { parsedUrl.openConnection() as HttpURLConnection }.getOrNull() ?: return null
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 10_000
            conn.readTimeout = 25_000
            // Bearerトークン付与時は外部ドメインへの自動リダイレクトを無効化してトークン漏洩を防ぐ
            conn.instanceFollowRedirects = !hasBearer
            conn.useCaches = true
            if (hasBearer) {
                conn.setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { it.readBytes() }.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchFreshDriveImageBytes(fileId: String, maxSize: Int, isFull: Boolean): ByteArray? {
        val cleanFileId = fileId.trim()
        if (!Regex("^[A-Za-z0-9_-]{8,128}$").matches(cleanFileId)) return null
        return runCatching {
            runBlocking(Dispatchers.IO) {
                DriveGeneratedLibraryClient.withDriveToken(applicationContext) { accessToken ->
                    if (!isFull) {
                        freshDriveThumbCache[cleanFileId]?.let { cachedLink ->
                            val sized = cachedLink.replace(Regex("""=s\d+$"""), "=s$maxSize")
                            fetchRemoteImageBytes(sized)?.let { return@withDriveToken it }
                        }
                        val metaUrl = "https://www.googleapis.com/drive/v3/files/$cleanFileId?fields=thumbnailLink"
                        val metaBytes = fetchRemoteImageBytes(metaUrl, accessToken)
                        if (metaBytes != null) {
                            val link = runCatching {
                                JSONObject(String(metaBytes, Charsets.UTF_8)).optString("thumbnailLink", "").trim()
                            }.getOrDefault("")
                            if (link.isNotBlank()) {
                                if (freshDriveThumbCache.size > 1500) freshDriveThumbCache.clear()
                                freshDriveThumbCache[cleanFileId] = link
                                val sized = link.replace(Regex("""=s\d+$"""), "=s$maxSize")
                                fetchRemoteImageBytes(sized)?.let { return@withDriveToken it }
                            }
                        }
                    } else {
                        freshDriveThumbCache[cleanFileId]?.let { cachedLink ->
                            val hi = cachedLink.replace(Regex("""=s\d+$"""), "=s1600")
                            fetchRemoteImageBytes(hi)?.let { return@withDriveToken it }
                        }
                    }
                    fetchRemoteImageBytes("https://www.googleapis.com/drive/v3/files/$cleanFileId?alt=media", accessToken)
                }
            }
        }.getOrNull()
    }

    private fun serveGeneratedPreview(uri: Uri): WebResourceResponse {
        val rawUrl = uri.getQueryParameter("url").orEmpty().trim()
        val explicitFileId = uri.getQueryParameter("fileId").orEmpty().trim()
        val maxSize = (uri.getQueryParameter("max")?.toIntOrNull() ?: 1600).coerceIn(720, 2048)
        val fileId = extractDriveFileId(rawUrl, explicitFileId)
        if (rawUrl.isBlank() && fileId.isBlank()) return emptyNotFound()
        return try {
            if (rawUrl.startsWith("content://") || rawUrl.startsWith("file://")) {
                return decodeUriThumbCached(Uri.parse(rawUrl), maxSize)
            }
            val cleanBase = rawUrl.substringBefore("#").trim()
            val resolvedUrl = if (cleanBase.startsWith("/")) {
                GenerationAgentClient.absoluteUrl(applicationContext, cleanBase)
            } else {
                cleanBase
            }
            var bytes: ByteArray? = null
            if ((resolvedUrl.startsWith("http://") || resolvedUrl.startsWith("https://")) &&
                !resolvedUrl.contains("googleapis.com/drive/v3/files/")
            ) {
                val upgraded = if (resolvedUrl.contains("googleusercontent.com")) {
                    resolvedUrl.replace(Regex("""=s\d+$"""), "=s$maxSize")
                } else {
                    resolvedUrl
                }
                bytes = fetchRemoteImageBytes(upgraded)
            }
            if (bytes == null && fileId.isNotBlank()) {
                bytes = fetchFreshDriveImageBytes(fileId, maxSize, isFull = true)
            }
            if (bytes == null || bytes.isEmpty()) return emptyNotFound()
            val isJpeg = bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
            WebResourceResponse(if (isJpeg) "image/jpeg" else "image/png", null, ByteArrayInputStream(bytes))
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun serveGeneratedImage(uri: Uri, isFull: Boolean): WebResourceResponse {
        val rawUrl = uri.getQueryParameter("url").orEmpty().trim()
        val explicitFileId = uri.getQueryParameter("fileId").orEmpty().trim()
        val maxSize = (uri.getQueryParameter("max")?.toIntOrNull() ?: if (isFull) 1600 else 420).coerceIn(120, 2048)
        val fileId = extractDriveFileId(rawUrl, explicitFileId)
        if (rawUrl.isBlank() && fileId.isBlank()) return emptyNotFound()

        return try {
            // 1. Local SAF / file URI
            if (rawUrl.startsWith("content://") || rawUrl.startsWith("file://")) {
                val parsed = Uri.parse(rawUrl)
                if (!isFull) {
                    return decodeUriThumbCached(parsed, maxSize)
                }
                val stream = openImageStream(parsed) ?: return emptyNotFound()
                val mime = contentResolver.getType(parsed)?.takeIf { it.startsWith("image/") } ?: "image/png"
                return WebResourceResponse(mime, null, stream)
            }

            // 1b. For full original remote images, use OriginalImageMemoryCache (same cache as FullScreenImageActivity)
            if (isFull && rawUrl.isNotBlank()) {
                val parsedRemote = runCatching { Uri.parse(rawUrl) }.getOrNull()
                if (parsedRemote != null && ImageStoragePolicy.isRemote(parsedRemote)) {
                    val cachedFile = OriginalImageMemoryCache.getFileIfPresent(parsedRemote)
                        ?: runCatching {
                            runBlocking(Dispatchers.IO) { OriginalImageMemoryCache.getFile(parsedRemote) }
                        }.getOrNull()
                    if (cachedFile != null && cachedFile.isFile && cachedFile.length() > 0L) {
                        val lower = cachedFile.name.lowercase(Locale.US)
                        val mime = if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) "image/jpeg" else "image/png"
                        return WebResourceResponse(mime, null, FileInputStream(cachedFile))
                    }
                }
            }

            // 2. Memory cache for thumbnails
            val rawKey = "genimg|$rawUrl|$fileId|$maxSize|$isFull"
            val digest = MessageDigest.getInstance("MD5").digest(rawKey.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
            val cacheKey = sb.toString()
            if (!isFull) {
                thumbMemCache.get(cacheKey)?.let { return jpegResponse(it) }
                // Check existing local disk cache first
                if (rawUrl.isNotBlank()) {
                    ThumbnailLocalCache.existingLibrary(applicationContext, rawUrl)?.let { localUri ->
                        return decodeUriThumbCached(localUri, maxSize)
                    }
                }
            }

            // 3. Direct HTTP fetch (strip #drive-thumb/... fragment)
            val cleanBase = rawUrl.substringBefore("#").trim()
            val resolvedUrl = if (cleanBase.startsWith("/")) {
                GenerationAgentClient.absoluteUrl(applicationContext, cleanBase)
            } else {
                cleanBase
            }
            var bytes: ByteArray? = null
            if (resolvedUrl.startsWith("http://") || resolvedUrl.startsWith("https://")) {
                val isDriveMediaApi = resolvedUrl.contains("googleapis.com/drive/v3/files/")
                if (!isDriveMediaApi) {
                    val fetchUrl = if (isFull && resolvedUrl.contains("googleusercontent.com")) {
                        resolvedUrl.replace(Regex("""=s\d+$"""), "=s1600")
                    } else {
                        resolvedUrl
                    }
                    bytes = fetchRemoteImageBytes(fetchUrl)
                }
            }

            // 4. Drive OAuth fallback when thumbnailLink expired or Drive API URL
            if (bytes == null && fileId.isNotBlank()) {
                bytes = fetchFreshDriveImageBytes(fileId, maxSize, isFull)
            }
            if (bytes == null || bytes.isEmpty()) return emptyNotFound()

            if (isFull) {
                val isJpeg = bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
                val mime = if (isJpeg) "image/jpeg" else "image/png"
                return WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
            }

            val outBytes = run {
                thumbDecodeSemaphore.acquire()
                try {
                    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
                    val w = boundsOpts.outWidth
                    val h = boundsOpts.outHeight
                    if (w <= 0 || h <= 0) return emptyNotFound()
                    var sample = 1
                    while ((w / sample) > maxSize * 2 || (h / sample) > maxSize * 2) sample *= 2
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return emptyNotFound()
                    try {
                        val baos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        baos.toByteArray()
                    } finally {
                        bmp.recycle()
                    }
                } finally {
                    thumbDecodeSemaphore.release()
                }
            }
            thumbMemCache.put(cacheKey, outBytes)
            jpegResponse(outBytes)
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun decodeUriThumbCached(imageUri: Uri, maxDim: Int): WebResourceResponse {
        return try {
            val rawKey = "builder|$imageUri|$maxDim"
            val digest = MessageDigest.getInstance("MD5").digest(rawKey.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
            val cacheKey = sb.toString()

            thumbMemCache.get(cacheKey)?.let { return jpegResponse(it) }

            val bytes = run {
                thumbDecodeSemaphore.acquire()
                try {
                    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    openImageStream(imageUri)?.use { BitmapFactory.decodeStream(it, null, boundsOpts) }
                    val srcW = boundsOpts.outWidth
                    val srcH = boundsOpts.outHeight
                    if (srcW <= 0 || srcH <= 0) return emptyNotFound()

                    var sample = 1
                    while (srcW / sample > maxDim * 2 || srcH / sample > maxDim * 2) {
                        sample *= 2
                    }
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val decoded = openImageStream(imageUri)?.use {
                        BitmapFactory.decodeStream(it, null, decodeOpts)
                    } ?: return emptyNotFound()

                    val finalBitmap = if (decoded.width > maxDim || decoded.height > maxDim) {
                        val scale = maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                        val w = (decoded.width * scale).toInt().coerceAtLeast(1)
                        val h = (decoded.height * scale).toInt().coerceAtLeast(1)
                        val scaled = Bitmap.createScaledBitmap(decoded, w, h, true)
                        if (scaled !== decoded) decoded.recycle()
                        scaled
                    } else {
                        decoded
                    }

                    try {
                        val baos = ByteArrayOutputStream()
                        finalBitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        baos.toByteArray()
                    } finally {
                        finalBitmap.recycle()
                    }
                } finally {
                    thumbDecodeSemaphore.release()
                }
            }
            thumbMemCache.put(cacheKey, bytes)
            jpegResponse(bytes)
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun jpegResponse(bytes: ByteArray): WebResourceResponse {
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "public, max-age=86400"
        )
        return WebResourceResponse("image/jpeg", null, 200, "OK", headers, ByteArrayInputStream(bytes))
    }

    private fun decodeEntryThumbCached(entry: ImageEntry, maxDim: Int): WebResourceResponse {
        return try {
            val cacheKey = buildThumbCacheKey(entry, maxDim)

            // 1. RAMキャッシュ即返却
            thumbMemCache.get(cacheKey)?.let { return jpegResponse(it) }

            // 2. 永続ストレージキャッシュ（本体 or SDカード）から即返却
            val cacheDir = resolveLocalThumbCacheDir()
            val cacheFile = File(cacheDir, "$cacheKey.jpg")
            if (cacheFile.isFile && cacheFile.length() > 0L) {
                val diskBytes = runCatching { cacheFile.readBytes() }.getOrNull()
                if (diskBytes != null && diskBytes.isNotEmpty()) {
                    thumbMemCache.put(cacheKey, diskBytes)
                    return jpegResponse(diskBytes)
                }
            }

            // 3. 未キャッシュ時のみ原寸からサムネイル変換し、永続キャッシュへ保存
            val imageUri = entry.displayUri
            val bytes = run {
                thumbDecodeSemaphore.acquire()
                try {
                    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    openImageStream(imageUri)?.use { BitmapFactory.decodeStream(it, null, boundsOpts) }
                    val srcW = boundsOpts.outWidth
                    val srcH = boundsOpts.outHeight
                    if (srcW <= 0 || srcH <= 0) return emptyNotFound()

                    var sample = 1
                    while (srcW / sample > maxDim * 2 || srcH / sample > maxDim * 2) {
                        sample *= 2
                    }
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val decoded = openImageStream(imageUri)?.use {
                        BitmapFactory.decodeStream(it, null, decodeOpts)
                    } ?: return emptyNotFound()

                    val finalBitmap = if (decoded.width > maxDim || decoded.height > maxDim) {
                        val scale = maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                        val w = (decoded.width * scale).toInt().coerceAtLeast(1)
                        val h = (decoded.height * scale).toInt().coerceAtLeast(1)
                        val scaled = Bitmap.createScaledBitmap(decoded, w, h, true)
                        if (scaled !== decoded) decoded.recycle()
                        scaled
                    } else {
                        decoded
                    }

                    try {
                        val baos = ByteArrayOutputStream()
                        finalBitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        baos.toByteArray()
                    } finally {
                        finalBitmap.recycle()
                    }
                } finally {
                    thumbDecodeSemaphore.release()
                }
            }

            // アトミック書き込みで永続保存（クラウド非同期）
            runCatching {
                val tmp = File(cacheDir, "$cacheKey.${Thread.currentThread().id}.tmp")
                FileOutputStream(tmp).use { it.write(bytes) }
                if (!tmp.renameTo(cacheFile)) {
                    tmp.copyTo(cacheFile, overwrite = true)
                    tmp.delete()
                }
            }
            thumbMemCache.put(cacheKey, bytes)
            jpegResponse(bytes)
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun isSafeLocalImageFile(file: File): Boolean {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return false
        if (!canonical.isFile) return false
        val path = canonical.path
        val dataDirPath = runCatching { applicationInfo.dataDir }.getOrNull().orEmpty()
        if (dataDirPath.isNotEmpty() && path.startsWith(dataDirPath)) {
            val cachePath = runCatching { cacheDir.canonicalPath }.getOrNull().orEmpty()
            val filesPath = runCatching { filesDir.canonicalPath }.getOrNull().orEmpty()
            val inAllowedPrivate =
                (cachePath.isNotEmpty() && path.startsWith(cachePath + File.separator)) ||
                (filesPath.isNotEmpty() && path.startsWith(filesPath + File.separator))
            if (!inAllowedPrivate) return false
        }
        val lowerName = canonical.name.lowercase(Locale.US)
        if (lowerName.endsWith(".xml") || lowerName.endsWith(".db") || lowerName.endsWith(".sqlite") || lowerName.endsWith(".json")) {
            return false
        }
        return true
    }

    private fun openImageStream(uri: Uri) = when (uri.scheme?.lowercase(Locale.US)) {
        "file" -> uri.path?.let { File(it) }?.takeIf { isSafeLocalImageFile(it) }?.let { FileInputStream(it) }
        else -> contentResolver.openInputStream(uri)
    }

    private fun emptyNotFound(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            404,
            "Not Found",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun createOverlayPill(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(Color.parseColor("#F5F5F7"))
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#AA14141A"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            setPadding(dp(13), dp(7), dp(13), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
    }

    private fun openDefaultVisual() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(HomeSection.EXTRA_KEY, HomeSection.VISUAL.name)
        )
    }

    private fun openDefaultVisualAndFinish() {
        openDefaultVisual()
        finish()
    }

    private fun openThemePicker() {
        LunarThemeManager.showThemePickerDialog(this) {
            if (LunarThemeManager.hasActiveVisualTheme(this)) {
                loadActiveTheme()
            } else {
                openDefaultVisualAndFinish()
            }
        }
    }

    private fun createVisualCloudSyncButton(): FrameLayout {
        val container = FrameLayout(this).apply {
            contentDescription = "Visual Cloud Sync"
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#AA14141A"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        }
        ivVisualCloudIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_music_cloud)
            setColorFilter(Color.parseColor("#FA2D48"))
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        pbVisualCloudLoading = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#FA2D48"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        }
        tvVisualCloudBadge = TextView(this).apply {
            gravity = Gravity.CENTER
            minWidth = dp(20)
            setPadding(dp(5), 0, dp(5), 0)
            setTextColor(Color.WHITE)
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#FA2D48"))
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(20),
                Gravity.CENTER
            )
        }
        container.addView(ivVisualCloudIcon)
        container.addView(pbVisualCloudLoading)
        container.addView(tvVisualCloudBadge)
        return container
    }

    private fun setupVisualCloudSyncButton() {
        renderVisualCloudBtn(VisualCloudBtnState.IDLE)
        btnVisualCloudSync.setOnClickListener { onVisualCloudSyncClicked() }
        lifecycleScope.launch {
            VisualCloudDiffSync.sessionState.collect { st ->
                if (st.running) {
                    renderVisualCloudBtn(VisualCloudBtnState.SCANNING)
                } else if (!st.completedSummary.isNullOrBlank()) {
                    val summary = VisualCloudDiffSync.consumeCompletedSummary()
                    if (!summary.isNullOrBlank()) {
                        Toast.makeText(this@VisualThemeActivity, summary, Toast.LENGTH_LONG).show()
                    }
                    cachedVisualScan = null
                    refreshThemeDataAfterSync()
                    val remainingDirty = CloudDirtyTracker.visualCount.value
                    if (remainingDirty > 0) {
                        renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = remainingDirty)
                    } else {
                        renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
                    }
                }
            }
        }
        CloudDirtyTracker.init(this)
        lifecycleScope.launch {
            CloudDirtyTracker.visualCount.collect { dirtyCount ->
                if (VisualCloudDiffSync.isSyncRunning() || visualCloudState == VisualCloudBtnState.SCANNING) {
                    return@collect
                }
                if (dirtyCount > 0) {
                    cachedVisualScan = null
                    renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = dirtyCount)
                } else if (cachedVisualScan == null && visualCloudState == VisualCloudBtnState.HAS_CHANGES) {
                    renderVisualCloudBtn(VisualCloudBtnState.IDLE)
                }
            }
        }
    }

    private fun onVisualCloudSyncClicked() {
        if (VisualCloudDiffSync.isSyncRunning()) {
            openVisualCloudDialog()
            return
        }
        when (visualCloudState) {
            VisualCloudBtnState.IDLE -> startVisualCloudCheck()
            VisualCloudBtnState.SCANNING,
            VisualCloudBtnState.HAS_CHANGES,
            VisualCloudBtnState.UP_TO_DATE -> openVisualCloudDialog()
        }
    }

    private fun startVisualCloudCheck() {
        renderVisualCloudBtn(VisualCloudBtnState.SCANNING)
        lifecycleScope.launch {
            val scan = VisualCloudDiffSync.scanDiffs(this@VisualThemeActivity) {}
            if (!scan.errorMessage.isNullOrBlank()) {
                cachedVisualScan = null
                renderVisualCloudBtn(VisualCloudBtnState.IDLE)
                VisualCloudSyncDialog.show(
                    context = this@VisualThemeActivity,
                    preloadedScan = scan,
                    onSyncCompleted = {
                        cachedVisualScan = null
                        refreshThemeDataAfterSync()
                        renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
                    }
                )
                return@launch
            }
            cachedVisualScan = scan
            if (scan.hasAnyDiff) {
                renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = scan.items.size)
            } else {
                CloudDirtyTracker.clearAll(this@VisualThemeActivity, SyncDomain.VISUAL)
                renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
            }
        }
    }

    private fun openVisualCloudDialog() {
        VisualCloudSyncDialog.show(
            context = this,
            preloadedScan = cachedVisualScan,
            onSyncCompleted = {
                cachedVisualScan = null
                refreshThemeDataAfterSync()
                val remainingDirty = CloudDirtyTracker.visualCount.value
                if (remainingDirty > 0) {
                    renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = remainingDirty)
                } else {
                    renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
                }
            }
        )
    }

    private fun renderVisualCloudBtn(state: VisualCloudBtnState, changeCount: Int = 0) {
        visualCloudState = state
        when (state) {
            VisualCloudBtnState.IDLE -> {
                pbVisualCloudLoading.visibility = View.GONE
                tvVisualCloudBadge.visibility = View.GONE
                ivVisualCloudIcon.visibility = View.VISIBLE
                ivVisualCloudIcon.setImageResource(R.drawable.ic_music_cloud)
                ivVisualCloudIcon.setColorFilter(Color.parseColor("#FA2D48"))
            }
            VisualCloudBtnState.SCANNING -> {
                ivVisualCloudIcon.visibility = View.GONE
                tvVisualCloudBadge.visibility = View.GONE
                pbVisualCloudLoading.visibility = View.VISIBLE
            }
            VisualCloudBtnState.HAS_CHANGES -> {
                pbVisualCloudLoading.visibility = View.GONE
                ivVisualCloudIcon.visibility = View.GONE
                tvVisualCloudBadge.visibility = View.VISIBLE
                tvVisualCloudBadge.text = changeCount.toString()
                tvVisualCloudBadge.scaleX = 0.7f
                tvVisualCloudBadge.scaleY = 0.7f
                tvVisualCloudBadge.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
            }
            VisualCloudBtnState.UP_TO_DATE -> {
                pbVisualCloudLoading.visibility = View.GONE
                tvVisualCloudBadge.visibility = View.GONE
                ivVisualCloudIcon.visibility = View.VISIBLE
                ivVisualCloudIcon.setImageResource(R.drawable.ic_md3_check)
                ivVisualCloudIcon.setColorFilter(Color.parseColor("#30D158"))
                ivVisualCloudIcon.scaleX = 0.7f
                ivVisualCloudIcon.scaleY = 0.7f
                ivVisualCloudIcon.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
            }
        }
    }

    private fun refreshThemeDataAfterSync() {
        DataManager.loadData(this, forceReload = true)
        TagManager.loadTags(this, forceReload = true)
        PromptCardManager.loadCards(this)
        PresetManager.loadPresets(this)
        BaseModelManager.loadThumbs(this)
        refreshOrderedImages()
        if (::webView.isInitialized) {
            webView.evaluateJavascript(
                "if (window.onLunarVisualResume) window.onLunarVisualResume(); if (window.onLunarBuilderUpdated) window.onLunarBuilderUpdated('sync');",
                null
            )
        }
        LiveBatchCoordinator.scheduleFromBuilder(this) { pending ->
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val gen = BuilderGenSettingPolicy.sanitize(
                BuilderGenSettingPolicy.Settings(
                    width = prefs.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH),
                    height = prefs.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT),
                    steps = prefs.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS),
                    batch = prefs.getInt("gen_batch_count", BuilderGenSettingPolicy.DEFAULT_BATCH),
                    sampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                        ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
                )
            )
            val cfgScale = BuilderGenSettingPolicy.sanitizeCfgScale(
                prefs.getFloat("gen_cfg_scale", BuilderGenSettingPolicy.DEFAULT_CFG_SCALE)
            )
            val seedLock = if (prefs.contains("gen_seed_lock")) {
                prefs.getLong("gen_seed_lock", -1L).takeIf { it >= 0L }
            } else {
                null
            }
            val baseNegative = prefs.getString("gen_base_negative", "") ?: ""
            val selected = PromptCardManager.promptCards.mapNotNull { card ->
                val lv = PromptCardManager.selectionLevels[card.id] ?: 0
                if (lv > 0) card to lv else null
            }
            GeneratedImageTagBinding.snapshotAtStart(
                selected = selected,
                roster = PromptCardManager.promptCards.toList(),
                randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
                randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
                width = gen.width,
                height = gen.height,
                steps = gen.steps,
                sampler = gen.sampler,
                batchCount = pending,
                cfgScale = cfgScale,
                seed = seedLock,
                baseNegativePrompt = baseNegative,
                cardColorConfigs = PromptCardManager.cardColorConfigs.toMap(),
                cardWeightOverrides = PromptCardManager.cardWeightOverrides.toMap()
            )
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onResume() {
        super.onResume()
        PromptCardManager.loadCards(this)
        PresetManager.loadPresets(this)
        BaseModelManager.loadThumbs(this)
        refreshOrderedImages()
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
            webView.evaluateJavascript(
                "if (window.onLunarVisualResume) window.onLunarVisualResume(); if (window.onLunarBuilderUpdated) window.onLunarBuilderUpdated('resume');",
                null
            )
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching {
                PromptBuilderCloudSync.syncNow(this@VisualThemeActivity)
            }.getOrNull() ?: return@launch
            if (result.hasChanges) {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        refreshThemeDataAfterSync()
                    }
                }
            }
        }
    }

    override fun onPause() {
        PromptBuilderCloudSync.flushPendingPushesAsync(this)
        if (::webView.isInitialized) {
            webView.onPause()
            // NOTE: Do NOT call webView.pauseTimers() here. pauseTimers() is process-wide across ALL WebViews
            // and freezes MenuThemeActivity's Live2D WebView (timers / texture decode) when returning to home.
        }
        super.onPause()
    }

    override fun onDestroy() {
        GenerationPipPresence.removeListener(pipPresenceListener)
        tagAiGenerateJob?.cancel()
        tagAiModelsJob?.cancel()
        if (::modalVisualBridge.isInitialized) modalVisualBridge.detachUi(System.identityHashCode(this))
        if (::webView.isInitialized) {
            // NOTE: Do NOT call loadUrl("about:blank") right before destroy() on a detached WebView.
            // VisualThemeActivity.onDestroy() runs right after MenuThemeActivity.onResume(), and starting
            // an async navigation immediately before destroy() stalls Android's shared WebView renderer/GPU
            // compositor and freezes MenuThemeActivity's Live2D canvas for 10-20s.
            webView.stopLoading()
            webView.onPause()
            webView.removeJavascriptInterface("LunarVisual")
            webView.removeJavascriptInterface("LunarModal")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun dispatchTagAiEvent(fnName: String, payload: JSONObject) {
        val quoted = JSONObject.quote(payload.toString())
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::webView.isInitialized) {
                webView.evaluateJavascript(
                    "try { if (window.$fnName) window.$fnName(JSON.parse($quoted)); } catch (e) { console.error(e); }",
                    null
                )
            }
        }
    }

    private fun parseOpenRouterModelsJson(rawJson: String?): JSONArray {
        val out = JSONArray()
        if (rawJson.isNullOrBlank()) return out
        try {
            val dataArray = JSONObject(rawJson).optJSONArray("data") ?: return out
            data class ModelItem(
                val id: String,
                val name: String,
                val isFree: Boolean,
                val contextLength: Int,
                val pricePerMillion: Double,
                val created: Long
            )
            val list = mutableListOf<ModelItem>()
            for (i in 0 until dataArray.length()) {
                val obj = dataArray.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isEmpty() || !OpenRouterModelVisibility.isSelectable(id)) continue
                val pricing = obj.optJSONObject("pricing")
                val isFree = (pricing?.optString("prompt") == "0" || pricing?.optDouble("prompt", 1.0) == 0.0) &&
                    (pricing?.optString("completion") == "0" || pricing?.optDouble("completion", 1.0) == 0.0)
                val price = pricing?.optDouble("prompt", 0.0) ?: 0.0
                list.add(
                    ModelItem(
                        id = id,
                        name = obj.optString("name", id),
                        isFree = isFree,
                        contextLength = obj.optInt("context_length", 0),
                        pricePerMillion = price * 1_000_000.0,
                        created = obj.optLong("created", 0L)
                    )
                )
            }
            list.sortedByDescending { it.created }.forEach { m ->
                out.put(JSONObject().apply {
                    put("id", m.id)
                    put("name", m.name)
                    put("isFree", m.isFree)
                    put("contextLength", m.contextLength)
                    put("pricePerMillion", m.pricePerMillion)
                    put("created", m.created)
                })
            }
        } catch (e: Exception) {
            Log.e("VisualTheme", "Failed to parse cached OpenRouter models", e)
        }
        return out
    }

    private fun buildTagAiConfigJson(): String {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val provider = prefs.getString("chat_cloud_provider", "GROK") ?: "GROK"
        val openRouterModel = prefs.getString("chat_openrouter_model", "deepseek/deepseek-v4-flash:free")
            ?: "deepseek/deepseek-v4-flash:free"
        val hasGrokKey = !prefs.getString("xai_api_key", "").isNullOrBlank()
        val hasOpenRouterKey = OpenRouterManager.getActiveApiKey(this) != null
        val hasRemoteServer = !prefs.getString("remote_server_url", "").isNullOrBlank()
        val presets = TagInstructionPolicy.parse(
            prefs.getString(TagInstructionPolicy.PROFILES_KEY, null),
            prefs.getString(TagInstructionPolicy.LEGACY_KEY, null)
        )
        val presetsArr = JSONArray()
        presets.forEach { p ->
            presetsArr.put(JSONObject().apply {
                put("name", p.name)
                put("content", p.content)
            })
        }
        val modelsArr = parseOpenRouterModelsJson(prefs.getString("cached_openrouter_models", null))
        return JSONObject().apply {
            put("provider", provider)
            put("grokModel", "grok-4-1-fast-non-reasoning")
            put("openRouterModel", openRouterModel)
            put("hasGrokKey", hasGrokKey)
            put("hasOpenRouterKey", hasOpenRouterKey)
            put("hasRemoteServer", hasRemoteServer)
            put("defaultPrompt", TagInstructionPolicy.DEFAULT_PROMPT)
            put("presets", presetsArr)
            put("openRouterModels", modelsArr)
        }.toString()
    }

    private inner class VisualJsBridge {

        @JavascriptInterface
        fun notifyContentReady() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    markVisualContentReady()
                }
            }
        }

        @JavascriptInterface
        fun getVisualDataJson(): String {
            refreshOrderedImages()
            val root = JSONObject()
            val themeMeta = LunarThemeManager.getActiveThemeMeta(this@VisualThemeActivity)
            root.put("themeId", activeThemeId)
            root.put("themeName", themeMeta?.name ?: activeThemeId)
            root.put("totalImages", orderedImages.size)

            val activeWallpaperUri = DataManager.getActiveWallpaperImage(this@VisualThemeActivity, false)?.uri?.toString()
            val activeIndex = orderedImages.indexOfFirst { it.uri.toString() == activeWallpaperUri }.coerceAtLeast(0)
            root.put("activeWallpaperIndex", if (orderedImages.isEmpty()) -1 else activeIndex)

            val imagesArr = JSONArray()
            val limit = minOf(orderedImages.size, 150)
            for (i in 0 until limit) {
                val entry = orderedImages[i]
                val obj = JSONObject()
                obj.put("index", i)
                obj.put("thumbUrl", "https://lunar.local/thumb?i=$i&max=480")
                obj.put("description", entry.description.orEmpty())
                obj.put("isActive", entry.isActive)
                val tagsArr = JSONArray()
                entry.tags.sorted().forEach { tagsArr.put(it) }
                obj.put("tags", tagsArr)
                imagesArr.put(obj)
            }
            root.put("images", imagesArr)

            val setsArr = JSONArray()
            DataManager.imageSetList.forEach { set ->
                val matched = set.filterImages(orderedImages)
                val setObj = JSONObject()
                setObj.put("name", set.name)
                setObj.put("count", matched.size)
                setObj.put("isActive", set.isActive)
                setObj.put("usage", set.usage.name)
                setObj.put("coverUrl", "https://lunar.local/set-cover?name=${Uri.encode(set.name)}&max=384")
                val tagArr = JSONArray()
                set.targetTags.sorted().forEach { tagArr.put(it) }
                setObj.put("tags", tagArr)
                val sampleIdxArr = JSONArray()
                matched.take(24).forEach { m ->
                    val idx = orderedImages.indexOfFirst { it.uri == m.uri }
                    if (idx >= 0) sampleIdxArr.put(idx)
                }
                setObj.put("sampleIndices", sampleIdxArr)
                setsArr.put(setObj)
            }
            root.put("sets", setsArr)
            root.put("pins", runCatching { JSONObject(LunarThemeManager.getDeskPinsJson(this@VisualThemeActivity)) }.getOrDefault(JSONObject()))
            return root.toString()
        }

        @JavascriptInterface
        fun saveDeskPin(slotKey: String, imageIndex: Int) {
            LunarThemeManager.saveDeskPin(this@VisualThemeActivity, slotKey, imageIndex)
        }

        @JavascriptInterface
        fun openImagePreview(albumName: String, startIndex: Int) {
            runOnUiThread {
                val intent = Intent(this@VisualThemeActivity, ImagePreviewActivity::class.java).apply {
                    putExtra("ALBUM_NAME", albumName)
                    putExtra("START_INDEX", startIndex.coerceAtLeast(0))
                }
                startActivity(intent)
            }
        }

        @JavascriptInterface
        fun openDefaultVisual() {
            runOnUiThread {
                this@VisualThemeActivity.openDefaultVisual()
            }
        }

        @JavascriptInterface
        fun openThemePicker() {
            runOnUiThread {
                this@VisualThemeActivity.openThemePicker()
            }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@VisualThemeActivity, message, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun getFullVisualDataJson(): String {
            refreshOrderedImages()
            TagManager.loadTags(this@VisualThemeActivity)
            val root = JSONObject()
            val themeMeta = LunarThemeManager.getActiveThemeMeta(this@VisualThemeActivity)
            root.put("themeId", activeThemeId)
            root.put("themeName", themeMeta?.name ?: activeThemeId)
            root.put("totalImages", orderedImages.size)

            val activeWallpaperUri = DataManager.getActiveWallpaperImage(this@VisualThemeActivity, false)?.uri?.toString()
            val activeIndex = orderedImages.indexOfFirst { it.uri.toString() == activeWallpaperUri }.coerceAtLeast(0)
            root.put("activeWallpaperIndex", if (orderedImages.isEmpty()) -1 else activeIndex)

            val catsArr = JSONArray()
            TagManager.categories.forEach { cat ->
                val cObj = JSONObject()
                cObj.put("name", cat.name)
                cObj.put("parentCategoryName", cat.parentCategoryName ?: "")
                val tArr = JSONArray()
                cat.tags.forEach { tArr.put(it) }
                cObj.put("tags", tArr)
                catsArr.put(cObj)
            }
            root.put("categories", catsArr)

            val styleResult = StyleLookExtractor.analyzeLibrary(this@VisualThemeActivity, orderedImages)
            val imagesArr = JSONArray()
            for (i in orderedImages.indices) {
                val entry = orderedImages[i]
                val uid = buildImageUid(entry)
                val obj = JSONObject()
                obj.put("index", i)
                obj.put("uid", uid)
                obj.put("thumbUrl", "https://lunar.local/thumb?k=$uid&max=320")
                obj.put("hiThumbUrl", "https://lunar.local/thumb?k=$uid&max=640")
                obj.put("fullUrl", "https://lunar.local/full?k=$uid")
                obj.put("description", entry.description.orEmpty())
                obj.put("isActive", entry.isActive)
                obj.put("isCropped", entry.cropRect != null || entry.croppedUri != null)
                obj.put("hasLinkedChat", !entry.linkedChatId.isNullOrBlank())
                obj.put("createdAtMs", entry.createdAtMs)
                obj.put("updatedAtMs", entry.updatedAtMs)
                val tagsArr = JSONArray()
                entry.tags.sorted().forEach { tagsArr.put(it) }
                obj.put("tags", tagsArr)
                val effArr = JSONArray()
                TagManager.getEffectiveTags(entry.tags).sorted().forEach { effArr.put(it) }
                obj.put("effectiveTags", effArr)
                val look = styleResult.byIndex.getOrNull(i)
                if (look != null) {
                    obj.put("lookKey", look.lookKey)
                    obj.put("lookLabel", look.lookLabel)
                    obj.put("styleStrength", look.maxWeight)
                    val styleLorasArr = JSONArray()
                    look.styleLoras.forEach { hit ->
                        val sObj = JSONObject()
                        sObj.put("key", hit.key)
                        sObj.put("label", hit.label)
                        sObj.put("weight", hit.weight)
                        styleLorasArr.put(sObj)
                    }
                    obj.put("styleLoras", styleLorasArr)
                }
                imagesArr.put(obj)
            }
            root.put("images", imagesArr)

            val styleCatalogArr = JSONArray()
            styleResult.styleCatalog.forEach { item ->
                val scObj = JSONObject()
                scObj.put("key", item.key)
                scObj.put("label", item.label)
                scObj.put("count", item.count)
                scObj.put("avgWeight", item.avgWeight)
                styleCatalogArr.put(scObj)
            }
            root.put("styleCatalog", styleCatalogArr)

            val lookCatalogArr = JSONArray()
            styleResult.lookCatalog.forEach { item ->
                val lcObj = JSONObject()
                lcObj.put("key", item.key)
                lcObj.put("label", item.label)
                lcObj.put("count", item.count)
                lookCatalogArr.put(lcObj)
            }
            root.put("lookCatalog", lookCatalogArr)

            val setsArr = JSONArray()
            DataManager.imageSetList.forEach { set ->
                val matched = set.filterImages(orderedImages)
                val setObj = JSONObject()
                setObj.put("name", set.name)
                setObj.put("count", matched.size)
                setObj.put("isActive", set.isActive)
                setObj.put("usage", set.usage.name)
                setObj.put("coverUrl", "https://lunar.local/set-cover?name=${Uri.encode(set.name)}&max=384")
                val tagArr = JSONArray()
                set.targetTags.sorted().forEach { tagArr.put(it) }
                setObj.put("tags", tagArr)
                val sampleIdxArr = JSONArray()
                matched.take(24).forEach { m ->
                    val idx = orderedImages.indexOfFirst { it.uri == m.uri }
                    if (idx >= 0) sampleIdxArr.put(idx)
                }
                setObj.put("sampleIndices", sampleIdxArr)
                setsArr.put(setObj)
            }
            root.put("sets", setsArr)
            root.put("pins", runCatching { JSONObject(LunarThemeManager.getDeskPinsJson(this@VisualThemeActivity)) }.getOrDefault(JSONObject()))
            root.put("smartViews", runCatching { JSONArray(getSmartViewsJson()) }.getOrDefault(JSONArray()))
            return root.toString()
        }

        private fun openChatForEntry(entry: ImageEntry) {
            val intent = Intent(this@VisualThemeActivity, ChatOverlayActivity::class.java).apply {
                putExtra("IMAGE_URI", entry.uri.toString())
            }
            startActivity(intent)
        }

        private fun openTagEditorForEntry(entry: ImageEntry) {
            val intent = Intent(this@VisualThemeActivity, ImageTagEditorActivity::class.java).apply {
                putExtra("IMAGE_URI", entry.uri.toString())
            }
            startActivity(intent)
        }

        private fun toggleActiveForEntry(entry: ImageEntry): Boolean {
            entry.isActive = !entry.isActive
            DataManager.saveData(this@VisualThemeActivity)
            sendBroadcast(Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                setPackage(packageName)
            })
            return entry.isActive
        }

        private fun notifyWebViewImageDeleted(deletedUid: String) {
            val quoted = JSONObject.quote(deletedUid)
            webView.evaluateJavascript(
                "(function(){ if (typeof window.onLunarVisualImageDeleted === 'function') { window.onLunarVisualImageDeleted($quoted); } else if (typeof window.onLunarVisualForceReload === 'function') { window.onLunarVisualForceReload(); } else if (typeof window.onLunarVisualResume === 'function') { window.onLunarVisualResume(); } })();",
                null
            )
        }

        private fun notifyWebViewLibraryUpdated(reason: String = "library_changed", addedCount: Int = 0) {
            runOnUiThread {
                if (::webView.isInitialized) {
                    val safeReason = JSONObject.quote(reason)
                    webView.evaluateJavascript(
                        "(function(){ if (typeof window.onLunarVisualLibraryUpdated === 'function') { window.onLunarVisualLibraryUpdated($safeReason, $addedCount); } else if (typeof window.onLunarVisualResume === 'function') { window.onLunarVisualResume(); } })();",
                        null
                    )
                }
            }
        }

        private suspend fun ensureFreshTagsSeededFromDrive(
            context: Context,
            pairs: List<Pair<String, Uri>>,
            fallbackDate: String
        ) {
            val missingByDate = LinkedHashMap<String, MutableList<Pair<String, Uri>>>()
            for ((uriStr, parsed) in pairs) {
                val existingDraft = GeneratedImageDraftStore.get(context, GeneratedImageDraftStore.keyFor(parsed))
                if (existingDraft != null && existingDraft.tags.isNotEmpty()) continue
                val ref = GeneratedImageIdentity.remoteRef(uriStr)
                val targetDate = (ref?.date ?: fallbackDate).trim()
                val fileName = (ref?.name ?: parsed.lastPathSegment?.substringAfterLast('/')).orEmpty().trim()
                if (targetDate.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$")) && fileName.isNotEmpty()) {
                    missingByDate.getOrPut(targetDate) { mutableListOf() }.add(fileName to parsed)
                }
            }
            if (missingByDate.isEmpty()) return
            for ((targetDate, entries) in missingByDate) {
                val metaByName = DriveGeneratedLibraryClient.lookupMetadataForFiles(
                    context = context,
                    date = targetDate,
                    fileNames = entries.map { it.first },
                    forceRefresh = true
                )
                if (metaByName.isEmpty()) continue
                for ((fileName, parsed) in entries) {
                    val meta = metaByName[fileName] ?: continue
                    val freshTags = mutableListOf<String>()
                    meta.optJSONArray("tags")?.let { tArr ->
                        for (i in 0 until tArr.length()) {
                            val t = tArr.optString(i, "").trim()
                            if (t.isNotEmpty()) freshTags.add(t)
                        }
                    }
                    if (freshTags.isNotEmpty()) {
                        runCatching {
                            GeneratedImageDraftStore.seedGeneratedTags(context, parsed, freshTags)
                        }
                    }
                }
            }
        }

        private fun ensureDraftSeededBeforeSave(uriStr: String, parsed: Uri) {
            val cached = loadedGeneratedImages[uriStr] ?: return
            runCatching {
                GeneratedImageDraftStore.seedGeneratedSource(
                    this@VisualThemeActivity,
                    parsed,
                    cached.tags,
                    cached.cardStates,
                    cached.width,
                    cached.height,
                    cached.steps,
                    cached.sampler,
                    cached.prompt,
                    cached.randomPickedIds,
                    cached.randomEnabledCategories,
                    cached.seed,
                    cached.negativePrompt
                )
            }
        }

        private fun confirmAndDeleteEntry(entry: ImageEntry) {
            val deletedUid = buildImageUid(entry)
            AlertDialog.Builder(this@VisualThemeActivity)
                .setTitle("画像の削除")
                .setMessage("選択した画像をどうしますか？")
                .setPositiveButton("リストから外す") { _, _ ->
                    GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, entry.uri)
                    DataManager.allImages.remove(entry)
                    DataManager.saveData(this@VisualThemeActivity)
                    deleteThumbFilesForEntries(listOf(entry))
                    refreshOrderedImages()
                    Toast.makeText(this@VisualThemeActivity, "リストから除外しました。", Toast.LENGTH_SHORT).show()
                    notifyWebViewImageDeleted(deletedUid)
                }
                .setNeutralButton("ファイルごと削除") { _, _ ->
                    imageDeletionRequester.request(listOf(entry)) { outcome ->
                        if (outcome.deleted.isNotEmpty()) {
                            GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, entry.uri)
                            DataManager.allImages.remove(entry)
                            DataManager.saveData(this@VisualThemeActivity)
                            deleteThumbFilesForEntries(listOf(entry))
                            refreshOrderedImages()
                            Toast.makeText(this@VisualThemeActivity, "ファイルを削除しました。", Toast.LENGTH_SHORT).show()
                            notifyWebViewImageDeleted(deletedUid)
                        } else {
                            Toast.makeText(
                                this@VisualThemeActivity,
                                ImageDeleteReportPolicy.singleFailure(outcome.userDeclined),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        @JavascriptInterface
        fun openImageChat(imageIndex: Int) {
            runOnUiThread {
                val entry = orderedImages.getOrNull(imageIndex) ?: return@runOnUiThread
                openChatForEntry(entry)
            }
        }

        @JavascriptInterface
        fun openImageChatByUid(uid: String) {
            runOnUiThread {
                val entry = imagesByUid[uid] ?: return@runOnUiThread
                openChatForEntry(entry)
            }
        }

        @JavascriptInterface
        fun openTagEditor(imageIndex: Int) {
            runOnUiThread {
                val entry = orderedImages.getOrNull(imageIndex) ?: return@runOnUiThread
                openTagEditorForEntry(entry)
            }
        }

        @JavascriptInterface
        fun openTagEditorByUid(uid: String) {
            runOnUiThread {
                val entry = imagesByUid[uid] ?: return@runOnUiThread
                openTagEditorForEntry(entry)
            }
        }

        @JavascriptInterface
        fun toggleImageActive(imageIndex: Int): Boolean {
            val entry = orderedImages.getOrNull(imageIndex) ?: return false
            return toggleActiveForEntry(entry)
        }

        @JavascriptInterface
        fun toggleImageActiveByUid(uid: String): Boolean {
            val entry = imagesByUid[uid] ?: return false
            return toggleActiveForEntry(entry)
        }

        @JavascriptInterface
        fun deleteImage(imageIndex: Int) {
            runOnUiThread {
                val entry = orderedImages.getOrNull(imageIndex) ?: return@runOnUiThread
                confirmAndDeleteEntry(entry)
            }
        }

        @JavascriptInterface
        fun deleteImageByUid(uid: String) {
            runOnUiThread {
                val entry = imagesByUid[uid] ?: return@runOnUiThread
                confirmAndDeleteEntry(entry)
            }
        }

        @JavascriptInterface
        fun getLibraryRevision(): String {
            refreshOrderedImages()
            val list = orderedImages
            val activeWpUri = DataManager.getActiveWallpaperImage(this@VisualThemeActivity, false)?.uri?.toString().orEmpty()
            var hash = 17L
            for (e in list) {
                hash = hash * 31L + e.uri.toString().hashCode()
                hash = hash * 31L + (if (e.isActive) 1L else 0L)
                hash = hash * 31L + e.tags.size
                hash = hash * 31L + e.updatedAtMs
            }
            return "${list.size}|${activeWpUri.hashCode()}|$hash"
        }

        @JavascriptInterface
        fun toggleImageTagByUid(uid: String, tag: String): Boolean {
            val cleanTag = tag.trim()
            if (cleanTag.isEmpty()) return false
            val entry = imagesByUid[uid] ?: return false
            val added = if (entry.tags.contains(cleanTag)) {
                entry.tags.remove(cleanTag)
                false
            } else {
                entry.tags.add(cleanTag)
                true
            }
            entry.updatedAtMs = System.currentTimeMillis()
            DataManager.saveData(this@VisualThemeActivity)
            refreshOrderedImages()
            return added
        }

        private fun parseUidList(uidsJson: String): List<ImageEntry> {
            val arr = runCatching { JSONArray(uidsJson) }.getOrNull() ?: return emptyList()
            val map = imagesByUid
            val result = mutableListOf<ImageEntry>()
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val u = arr.optString(i)
                if (u.isNotBlank() && seen.add(u)) {
                    map[u]?.let { result.add(it) }
                }
            }
            return result
        }

        @JavascriptInterface
        fun batchSetActiveByUids(uidsJson: String, isActive: Boolean): Int {
            val entries = parseUidList(uidsJson)
            if (entries.isEmpty()) return 0
            val now = System.currentTimeMillis()
            entries.forEach {
                it.isActive = isActive
                it.updatedAtMs = now
            }
            DataManager.saveData(this@VisualThemeActivity)
            refreshOrderedImages()
            sendBroadcast(Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                setPackage(packageName)
            })
            return entries.size
        }

        @JavascriptInterface
        fun batchAddTagByUids(uidsJson: String, tag: String): Int {
            val cleanTag = tag.trim()
            if (cleanTag.isEmpty()) return 0
            val entries = parseUidList(uidsJson)
            if (entries.isEmpty()) return 0
            val now = System.currentTimeMillis()
            var changed = 0
            entries.forEach {
                if (it.tags.add(cleanTag)) {
                    it.updatedAtMs = now
                    changed++
                }
            }
            if (changed > 0) {
                DataManager.saveData(this@VisualThemeActivity)
                refreshOrderedImages()
            }
            return changed
        }

        @JavascriptInterface
        fun batchDeleteByUids(uidsJson: String) {
            runOnUiThread {
                val entries = parseUidList(uidsJson)
                if (entries.isEmpty()) return@runOnUiThread
                val count = entries.size
                AlertDialog.Builder(this@VisualThemeActivity)
                    .setTitle("${count}枚の画像を削除")
                    .setMessage("選択した${count}枚の画像をどうしますか？")
                    .setPositiveButton("リストから外す") { _, _ ->
                        entries.forEach { e ->
                            GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, e.uri)
                            DataManager.allImages.remove(e)
                        }
                        DataManager.saveData(this@VisualThemeActivity)
                        deleteThumbFilesForEntries(entries)
                        refreshOrderedImages()
                        Toast.makeText(this@VisualThemeActivity, "${count}枚をリストから除外しました。", Toast.LENGTH_SHORT).show()
                        notifyWebViewImageDeleted("")
                    }
                    .setNeutralButton("ファイルごと削除") { _, _ ->
                        imageDeletionRequester.request(entries) { outcome ->
                            if (outcome.deleted.isNotEmpty()) {
                                outcome.deleted.forEach { e ->
                                    GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, e.uri)
                                    DataManager.allImages.remove(e)
                                }
                                DataManager.saveData(this@VisualThemeActivity)
                                deleteThumbFilesForEntries(outcome.deleted)
                                refreshOrderedImages()
                                Toast.makeText(this@VisualThemeActivity, "${outcome.deleted.size}枚のファイルを削除しました。", Toast.LENGTH_SHORT).show()
                                notifyWebViewImageDeleted("")
                            } else {
                                Toast.makeText(
                                    this@VisualThemeActivity,
                                    ImageDeleteReportPolicy.singleFailure(outcome.userDeclined),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }

        @JavascriptInterface
        fun getSmartViewsJson(): String {
            val prefs = getSharedPreferences("lunar_theme_prefs", Context.MODE_PRIVATE)
            return prefs.getString("smart_prism_views_json", "[]")?.takeIf { it.isNotBlank() } ?: "[]"
        }

        @JavascriptInterface
        fun saveSmartViewsJson(json: String) {
            val clean = runCatching { JSONArray(json).toString() }.getOrDefault("[]")
            getSharedPreferences("lunar_theme_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("smart_prism_views_json", clean)
                .apply()
        }

        // ===== Prompt Builder Bridge =====

        private fun <T> runOnUiThreadBlocking(block: () -> T): T {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                return block()
            }
            val resultRef = java.util.concurrent.atomic.AtomicReference<T>()
            val errorRef = java.util.concurrent.atomic.AtomicReference<Throwable>()
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                try {
                    resultRef.set(block())
                } catch (t: Throwable) {
                    errorRef.set(t)
                } finally {
                    latch.countDown()
                }
            }
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            errorRef.get()?.let { throw it }
            return resultRef.get()
        }

        private fun ensurePromptCardsLoaded() {
            if (PromptCardManager.promptCards.isEmpty()) {
                PromptCardManager.loadCards(this@VisualThemeActivity)
            }
        }

        private fun loadBuilderGenSettings(): BuilderGenSettingPolicy.Settings {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            return BuilderGenSettingPolicy.sanitize(
                BuilderGenSettingPolicy.Settings(
                    width = prefs.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH),
                    height = prefs.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT),
                    steps = prefs.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS),
                    batch = prefs.getInt("gen_batch_count", BuilderGenSettingPolicy.DEFAULT_BATCH),
                    sampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                        ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
                )
            )
        }

        private fun loadBuilderExtendedGenSettings(): Triple<Float, Long?, String> {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val cfgScale = prefs.getFloat("gen_cfg_scale", BuilderGenSettingPolicy.DEFAULT_CFG_SCALE)
            val seedLock = if (prefs.contains("gen_seed_lock")) {
                prefs.getLong("gen_seed_lock", -1L).takeIf { it >= 0L }
            } else {
                null
            }
            val baseNegative = prefs.getString("gen_base_negative", "") ?: ""
            return Triple(cfgScale, seedLock, baseNegative)
        }

        private fun liveBuilderSnapshot(batchCount: Int): GeneratedImageTagBinding.Snapshot {
            val gen = loadBuilderGenSettings()
            val (cfgScale, seedLock, baseNegative) = loadBuilderExtendedGenSettings()
            val selected = PromptCardManager.promptCards.mapNotNull { card ->
                val lv = PromptCardManager.selectionLevels[card.id] ?: 0
                if (lv > 0) card to lv else null
            }
            return GeneratedImageTagBinding.snapshotAtStart(
                selected = selected,
                roster = PromptCardManager.promptCards.toList(),
                randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
                randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
                width = gen.width,
                height = gen.height,
                steps = gen.steps,
                sampler = gen.sampler,
                batchCount = batchCount,
                cfgScale = cfgScale,
                seed = seedLock,
                baseNegativePrompt = baseNegative,
                cardColorConfigs = PromptCardManager.cardColorConfigs.toMap(),
                cardWeightOverrides = PromptCardManager.cardWeightOverrides.toMap()
            )
        }

        private fun notifyLiveBatchBuilderChanged() {
            runOnUiThread {
                LiveBatchCoordinator.scheduleFromBuilder(this@VisualThemeActivity) { pending ->
                    liveBuilderSnapshot(pending)
                }
            }
        }

        private fun saveBuilderGenSettings(settings: BuilderGenSettingPolicy.Settings) {
            val clean = BuilderGenSettingPolicy.sanitize(settings)
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putInt("gen_width", clean.width)
                .putInt("gen_height", clean.height)
                .putInt("gen_steps", clean.steps)
                .putInt("gen_batch_count", clean.batch)
                .putString("gen_sampler", clean.sampler)
                .apply()
            notifyLiveBatchBuilderChanged()
        }


        @Volatile
        private var lastGoodBuilderDataJson: String = "{}"

        @JavascriptInterface
        fun getBuilderDataJson(): String {
            return try {
                val json = runOnUiThreadBlocking {
                    buildBuilderDataJsonOnMain()
                }
                if (!json.isNullOrBlank()) {
                    lastGoodBuilderDataJson = json
                    json
                } else {
                    lastGoodBuilderDataJson
                }
            } catch (t: Throwable) {
                Log.e("VisualTheme", "getBuilderDataJson failed; returning cached snapshot", t)
                lastGoodBuilderDataJson
            }
        }

        private fun buildBuilderDataJsonOnMain(): String {
            val root = JSONObject()

            val modelsArr = JSONArray()
            BaseModelManager.models.toList().forEach { m ->
                modelsArr.put(JSONObject().apply {
                    put("name", m.name)
                    put("displayName", BaseModelManager.displayName(m.name))
                    put("hasThumb", !BaseModelManager.thumbnailFor(m.name).isNullOrBlank())
                })
            }
            root.put("baseModels", JSONObject().apply {
                put("activeName", BaseModelManager.activeName ?: "")
                put("activeDisplayName", BaseModelManager.activeName?.let { BaseModelManager.displayName(it) } ?: "")
                put("models", modelsArr)
            })

            val presetsArr = JSONArray()
            PresetManager.presets.toList().forEach { p ->
                val statesObj = JSONObject()
                p.activePromptStates.forEach { (k, v) -> statesObj.put(k, v) }
                val randArr = JSONArray()
                p.randomEnabledCategories.forEach { randArr.put(it) }
                presetsArr.put(JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("category", p.category)
                    put("activePromptStates", statesObj)
                    put("width", p.width)
                    put("height", p.height)
                    put("steps", p.steps)
                    put("batchCount", p.batchCount)
                    put("sampler", p.sampler)
                    put("randomEnabledCategories", randArr)
                    put("hasThumb", p.thumbnailUri != null)
                })
            }
            root.put("presets", presetsArr)
            root.put("presetCategories", JSONArray(PresetManager.categoryOrder.toList()))
            root.put("presetCollapsed", JSONArray(PresetManager.collapsedCategories.toList()))

            val cardsArr = JSONArray()
            PromptCardManager.promptCards.toList().forEach { c ->
                cardsArr.put(JSONObject().apply {
                    put("id", c.id)
                    put("label", c.label)
                    put("mainPrompt", c.mainPrompt)
                    put("negativePrompt", c.negativePrompt)
                    put("category", c.category)
                    put("appliedTags", JSONArray(c.appliedTags.toList()))
                    put("useIndividualRandomizer", c.useIndividualRandomizer)
                    put("randomizerProbability", c.randomizerProbability)
                    put("hasThumb", c.thumbnailUri != null)
                })
            }
            root.put("cards", cardsArr)
            root.put("cardCategories", JSONArray(PromptCardManager.categoryOrder.toList()))
            root.put("cardCollapsed", JSONArray(PromptCardManager.collapsedCategories.toList()))

            val levelsObj = JSONObject()
            PromptCardManager.selectionLevels.entries.toList().forEach { (id, lv) ->
                if (lv > 0) levelsObj.put(id, lv)
            }
            root.put("selectionLevels", levelsObj)
            root.put("randomEnabledCategories", JSONArray(PromptCardManager.randomEnabledCategories.toList()))
            root.put("randomizerIncludedIds", JSONArray(PromptCardManager.randomizerIncludedIds.toList()))
            root.put("cardColorConfigs", CardColorPolicy.encodeConfigMap(PromptCardManager.cardColorConfigs))
            root.put("cardWeightOverrides", CardWeightPolicy.encodeWeightMap(PromptCardManager.cardWeightOverrides))
            root.put("colorPresets", CardColorPolicy.presetsToJsonArray())

            val gen = loadBuilderGenSettings()
            val (cfgScale, seedLock, baseNegative) = loadBuilderExtendedGenSettings()
            root.put("settings", JSONObject().apply {
                put("width", gen.width)
                put("height", gen.height)
                put("steps", gen.steps)
                put("batchCount", gen.batch)
                put("sampler", gen.sampler)
                put("cfgScale", if (cfgScale.isFinite()) cfgScale.toDouble() else 7.0)
                put("seedLock", seedLock ?: -1L)
                put("baseNegativePrompt", baseNegative)
            })
            root.put("samplers", JSONArray(BuilderGenSettingPolicy.SAMPLERS))
            val sizePresetsArr = JSONArray()
            BuilderGenSettingPolicy.SIZE_PRESETS.forEach { sp ->
                sizePresetsArr.put(JSONObject().apply {
                    put("label", sp.label)
                    put("width", sp.width)
                    put("height", sp.height)
                })
            }
            root.put("sizePresets", sizePresetsArr)

            val genState = GenerationProgressManager.state.value
            val isGenerating = genState.isGenerating ||
                GenerationAgentClient.hasPendingJob(this@VisualThemeActivity) ||
                GenerationAgentClient.hasPendingInsertion(this@VisualThemeActivity)
            root.put("isGenerating", isGenerating)
            root.put("isSilentGenerating", genState.isGenerating && genState.silent)
            root.put("isPipActive", GenerationProgressActivity.isPipActive)
            root.put("genProgress", (genState.progress * 100f).toInt().coerceIn(0, 100))
            root.put("genCurrentBatch", genState.currentBatch)
            root.put("genTotalBatch", genState.totalBatch)
            root.put("genStatusText", genState.statusText)
            return root.toString()
        }

        @JavascriptInterface
        fun refreshBaseModels() {
            if (ModalImageGenStore.isCloudGpuActive(this@VisualThemeActivity)) {
                notifyBuilderUpdated("models")
                return
            }
            lifecycleScope.launch {
                runCatching {
                    BaseModelManager.load(this@VisualThemeActivity)
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    runOnUiThread {
                        Toast.makeText(
                            this@VisualThemeActivity,
                            "PCからベースモデルを取得できませんでした",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                notifyBuilderUpdated("models")
            }
        }

        @JavascriptInterface
        fun selectBaseModel(name: String) {
            if (name.isBlank()) return
            lifecycleScope.launch {
                val switched = runCatching {
                    BaseModelManager.select(this@VisualThemeActivity, name)
                }.getOrNull()
                runOnUiThread {
                    val msg = if (switched != null) {
                        "モデル切替: ${BaseModelManager.displayName(switched)}"
                    } else {
                        "モデル切替に失敗しました"
                    }
                    Toast.makeText(this@VisualThemeActivity, msg, Toast.LENGTH_SHORT).show()
                }
                notifyBuilderUpdated("models")
            }
        }

        @JavascriptInterface
        fun setCardLevel(cardId: String, level: Int): Boolean {
            if (cardId.isBlank()) return false
            return runOnUiThreadBlocking {
                if (level <= 0) {
                    PromptCardManager.selectionLevels.remove(cardId)
                    PromptCardManager.cardWeightOverrides.remove(cardId)
                } else {
                    PromptCardManager.selectionLevels[cardId] = level.coerceIn(1, 3)
                    PromptCardManager.cardWeightOverrides.remove(cardId)
                }
                PromptCardManager.saveInteractiveState(this@VisualThemeActivity)
                notifyLiveBatchBuilderChanged()
                true
            }
        }

        @JavascriptInterface
        fun toggleCategoryRandom(category: String): Boolean {
            if (category.isBlank()) return false
            return runOnUiThreadBlocking {
                PromptCardManager.toggleRandom(this@VisualThemeActivity, category)
                notifyLiveBatchBuilderChanged()
                PromptCardManager.randomEnabledCategories.contains(category)
            }
        }

        @JavascriptInterface
        fun toggleCardCategoryCollapsed(category: String): Boolean {
            if (category.isBlank()) return false
            return runOnUiThreadBlocking {
                PromptCardManager.toggleCollapsed(this@VisualThemeActivity, category)
                PromptCardManager.collapsedCategories.contains(category)
            }
        }

        @JavascriptInterface
        fun togglePresetCategoryCollapsed(category: String): Boolean {
            if (category.isBlank()) return false
            PresetManager.toggleCollapsed(this@VisualThemeActivity, category)
            return PresetManager.collapsedCategories.contains(category)
        }

        @JavascriptInterface
        fun setCardColorConfig(cardId: String, configJson: String): Boolean {
            if (cardId.isBlank()) return false
            return runOnUiThreadBlocking {
                val cfg = runCatching {
                    if (configJson.isBlank()) CardColorPolicy.ColorConfig()
                    else CardColorPolicy.fromJsonObject(JSONObject(configJson))
                }.getOrDefault(CardColorPolicy.ColorConfig())
                PromptCardManager.setCardColorConfig(this@VisualThemeActivity, cardId, cfg)
                notifyLiveBatchBuilderChanged()
                true
            }
        }

        @JavascriptInterface
        fun setCardWeightOverride(cardId: String, weight: Double): Boolean {
            if (cardId.isBlank()) return false
            return runOnUiThreadBlocking {
                val clean = if (weight <= 0.0 || weight.isNaN() || weight.isInfinite()) null else CardWeightPolicy.sanitize(weight)
                if (clean != null && (PromptCardManager.selectionLevels[cardId] ?: 0) <= 0) {
                    PromptCardManager.selectionLevels[cardId] = 1
                }
                PromptCardManager.setCardWeightOverride(this@VisualThemeActivity, cardId, clean)
                notifyLiveBatchBuilderChanged()
                true
            }
        }

        @JavascriptInterface
        fun resetBuilderSelection() {
            runOnUiThreadBlocking {
                PromptCardManager.selectionLevels.clear()
                PromptCardManager.randomEnabledCategories.clear()
                PromptCardManager.cardColorConfigs.clear()
                PromptCardManager.cardWeightOverrides.clear()
                PromptCardManager.saveInteractiveState(this@VisualThemeActivity)
                notifyLiveBatchBuilderChanged()
            }
        }

        @JavascriptInterface
        fun applyBuilderPreset(presetId: String): Boolean {
            return runOnUiThreadBlocking {
                val preset = PresetManager.presets.firstOrNull { it.id == presetId } ?: return@runOnUiThreadBlocking false
                val validCardIds = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
                PromptCardManager.selectionLevels.clear()
                preset.activePromptStates.forEach { (id, lv) ->
                    if (id in validCardIds && lv > 0) {
                        PromptCardManager.selectionLevels[id] = lv.coerceIn(1, 3)
                    }
                }
                PromptCardManager.randomEnabledCategories.clear()
                PromptCardManager.randomEnabledCategories.addAll(preset.randomEnabledCategories)
                PromptCardManager.cardWeightOverrides.clear()
                PromptCardManager.saveInteractiveState(this@VisualThemeActivity)
                saveBuilderGenSettings(
                    BuilderGenSettingPolicy.Settings(
                        width = preset.width,
                        height = preset.height,
                        steps = preset.steps,
                        batch = preset.batchCount,
                        sampler = preset.sampler
                    )
                )
                true
            }
        }

        @JavascriptInterface
        fun saveBuilderPreset(name: String, category: String): String {
            val cleanName = name.trim()
            if (cleanName.isEmpty()) return ""
            val cleanCat = category.trim().ifEmpty { PresetManager.categoryOrder.firstOrNull() ?: "未分類" }
            val gen = loadBuilderGenSettings()
            val preset = Preset(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                category = cleanCat,
                activePromptStates = PromptCardManager.selectionLevels.filterValues { it > 0 }.toMap(),
                width = gen.width,
                height = gen.height,
                steps = gen.steps,
                batchCount = gen.batch,
                sampler = gen.sampler,
                randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
                thumbnailUri = null
            )
            PresetManager.addPreset(this@VisualThemeActivity, preset)
            return preset.id
        }

        @JavascriptInterface
        fun deleteBuilderPreset(presetId: String): Boolean {
            val preset = PresetManager.presets.firstOrNull { it.id == presetId } ?: return false
            PresetManager.deletePreset(this@VisualThemeActivity, preset)
            return true
        }

        @JavascriptInterface
        fun updateGenSettings(width: Int, height: Int, steps: Int, batchCount: Int, sampler: String) {
            saveBuilderGenSettings(
                BuilderGenSettingPolicy.Settings(
                    width = width,
                    height = height,
                    steps = steps,
                    batch = batchCount,
                    sampler = sampler
                )
            )
        }

        @JavascriptInterface
        fun updateGenSettingsExtended(
            width: Int,
            height: Int,
            steps: Int,
            batchCount: Int,
            sampler: String,
            cfgScale: Float,
            seedLockStr: String,
            baseNegativePrompt: String
        ) {
            val cleanCfg = cfgScale.coerceIn(1.0f, 30.0f)
            val parsedSeed = seedLockStr.trim().toLongOrNull()?.takeIf { it >= 0L }
            val editor = getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putFloat("gen_cfg_scale", cleanCfg)
                .putString("gen_base_negative", baseNegativePrompt.trim())
            if (parsedSeed != null) {
                editor.putLong("gen_seed_lock", parsedSeed)
            } else {
                editor.remove("gen_seed_lock")
            }
            editor.apply()
            saveBuilderGenSettings(
                BuilderGenSettingPolicy.Settings(
                    width = width,
                    height = height,
                    steps = steps,
                    batch = batchCount,
                    sampler = sampler
                )
            )
        }

        @JavascriptInterface
        fun openGeneratedViewer() {
            runOnUiThread {
                startActivity(Intent(this@VisualThemeActivity, GeneratedFolderPickerActivity::class.java))
            }
        }

        @JavascriptInterface
        fun getGeneratedFoldersJson(): String {
            val today = GenerationPipExpandPolicy.todayDate()
            val live = GeneratedLibraryLiveUpdate.snapshot.value.folders
            val remoteEntries = if (live.isNotEmpty()) {
                live.map { GeneratedFolderCachePolicy.Entry(it.date, it.count, it.thumbnailUrl) }
            } else {
                GeneratedFolderCachePolicy.decode(
                    getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .getString(GeneratedFolderCachePolicy.KEY, null)
                )
            }
            val remoteDates = remoteEntries.map { it.date }.toSet()
            val arr = JSONArray()
            remoteEntries.forEach { entry ->
                arr.put(JSONObject().apply {
                    put("date", entry.date)
                    put("name", entry.date)
                    put("count", entry.count)
                    put("thumbnailUrl", entry.thumbnailUrl ?: "")
                    put("remoteDate", entry.date)
                    put("folderUri", "")
                    put("isToday", entry.date == today)
                })
            }
            runCatching {
                val folderUri = getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getString("gen_save_folder_uri", null)?.let(Uri::parse) ?: return@runCatching
                val root = DocumentFile.fromTreeUri(this@VisualThemeActivity, folderUri)
                    ?.takeIf { it.exists() } ?: return@runCatching
                root.listFiles()
                    .filter { it.isDirectory }
                    .sortedByDescending { it.name }
                    .forEach { folder ->
                        val rawName = folder.name ?: "Unknown"
                        val dispName = if (rawName in remoteDates) "$rawName (端末)" else rawName
                        arr.put(JSONObject().apply {
                            put("date", rawName)
                            put("name", dispName)
                            put("count", -1)
                            put("thumbnailUrl", "")
                            put("remoteDate", "")
                            put("folderUri", folder.uri.toString())
                            put("isToday", rawName == today)
                        })
                    }
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun refreshGeneratedFolders() {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val fetched = DriveGeneratedLibraryClient.fetchFolders(this@VisualThemeActivity)
                    getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                        .putString(
                            GeneratedFolderCachePolicy.KEY,
                            GeneratedFolderCachePolicy.encode(
                                fetched.map { GeneratedFolderCachePolicy.Entry(it.date, it.count, it.thumbnailUrl) }
                            )
                        )
                        .apply()
                } catch (_: Exception) {
                    // ignore; keep cached folders
                } finally {
                    notifyBuilderUpdated("generated_folders")
                }
            }
        }

        @JavascriptInterface
        fun openGeneratedDateFolder(remoteDate: String, folderUri: String, displayName: String) {
            // Kept for backwards compatibility; Prism v4.2 uses loadGeneratedDateImages inline instead.
            loadGeneratedDateImages(remoteDate, folderUri, "")
        }

        @JavascriptInterface
        fun loadGeneratedDateImages(remoteDate: String, folderUri: String, pageToken: String) {
            loadGeneratedDateImagesInternal(remoteDate, folderUri, pageToken, GenerationAgentClient.LIBRARY_PAGE_SIZE)
        }

        @JavascriptInterface
        fun loadGeneratedDateImagesBulk(remoteDate: String, folderUri: String, pageToken: String, pageSize: Int) {
            loadGeneratedDateImagesInternal(remoteDate, folderUri, pageToken, pageSize.coerceIn(60, 500))
        }

        private fun loadGeneratedDateImagesInternal(remoteDate: String, folderUri: String, pageToken: String, pageSize: Int) {
            val cleanRemote = remoteDate.trim()
            val cleanLocal = folderUri.trim()
            val cleanCursor = pageToken.trim().takeIf { it.isNotEmpty() }
            lifecycleScope.launch(Dispatchers.IO) {
                val root = JSONObject()
                root.put("date", cleanRemote)
                root.put("folderUri", cleanLocal)
                root.put("append", cleanCursor != null)
                root.put("nextPageToken", "")
                root.put("error", "")
                val itemsArr = JSONArray()
                try {
                    PromptCardManager.loadCards(this@VisualThemeActivity)
                    val roster = PromptCardManager.promptCards.map {
                        GeneratedImagePresetPolicy.InferableCard(
                            id = it.id,
                            appliedTags = it.appliedTags.toSet(),
                            mainPrompt = it.mainPrompt,
                            useIndividualRandomizer = it.useIndividualRandomizer
                        )
                    }
                    if (cleanRemote.isNotEmpty()) {
                        val page = DriveGeneratedLibraryClient.fetchImagePage(
                            this@VisualThemeActivity,
                            cleanRemote,
                            cleanCursor,
                            pageSize = pageSize,
                            skipMissRefresh = cleanCursor != null && pageSize > GenerationAgentClient.LIBRARY_PAGE_SIZE
                        )
                        if (page.images.isNotEmpty()) {
                            runCatching {
                                GeneratedImageDraftStore.seedPage(this@VisualThemeActivity, page.images)
                            }
                        }
                        val savedKeys = runCatching {
                            GeneratedSavedImages.keys(this@VisualThemeActivity, cleanRemote)
                        }.getOrDefault(emptySet())

                        page.images.forEach { img ->
                            loadedGeneratedImages[img.url] = img
                            val fileId = extractDriveFileId(img.url, extractDriveFileId(img.thumbnailUrl, ""))
                            val source = GeneratedImagePresetPolicy.sourceFrom(
                                storedCards = img.cardStates,
                                imageTags = img.tags.toSet(),
                                roster = roster,
                                width = img.width,
                                height = img.height,
                                steps = img.steps,
                                sampler = img.sampler,
                                thumbnail = img.thumbnailUrl,
                                prompt = img.prompt,
                                randomPickedIds = img.randomPickedIds,
                                randomEnabledCategories = img.randomEnabledCategories,
                                storedWeightOverrides = img.cardWeightOverrides
                            )
                            val isSaved = runCatching {
                                GeneratedSavedPolicy.isSaved(img.url, savedKeys)
                            }.getOrDefault(false)
                            itemsArr.put(JSONObject().apply {
                                put("name", img.name)
                                put("uri", img.url)
                                put("fileId", fileId)
                                put("thumbnailUrl", img.thumbnailUrl)
                                put("createdAt", img.createdAt)
                                put("date", cleanRemote)
                                put("prompt", img.prompt ?: "")
                                put("negativePrompt", img.negativePrompt ?: "")
                                put("width", img.width ?: 0)
                                put("height", img.height ?: 0)
                                put("steps", img.steps ?: 0)
                                put("sampler", img.sampler ?: "")
                                put("seed", img.seed ?: -1L)
                                put("isSaved", isSaved)
                                put("canRestoreCards", source != null)
                                put("hasRandomizer", source?.hasRandomizerChoice == true)
                                put("cardCount", source?.cardStates?.size ?: 0)
                                put("cardStates", JSONObject().apply {
                                    source?.cardStates?.forEach { (k, v) ->
                                        if (k.isNotBlank() && v > 0) put(k, v)
                                    }
                                })
                                put(
                                    "cardWeightOverrides",
                                    CardWeightPolicy.encodeWeightMap(
                                        source?.cardWeightOverrides?.takeIf { it.isNotEmpty() } ?: img.cardWeightOverrides
                                    )
                                )
                                put("randomPickedIds", JSONArray(source?.randomPickedIds?.toList().orEmpty()))
                                put("randomCategories", JSONArray(source?.randomEnabledCategories?.toList().orEmpty()))
                            })
                        }
                        root.put("nextPageToken", page.nextCursor ?: "")
                    } else if (cleanLocal.isNotEmpty()) {
                        val doc = DocumentFile.fromTreeUri(this@VisualThemeActivity, Uri.parse(cleanLocal))
                        val files = doc?.listFiles()
                            ?.filter { it.isFile && (it.type?.startsWith("image/") == true || it.name?.lowercase(Locale.US)?.let { n -> n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".webp") } == true) }
                            ?.sortedByDescending { it.lastModified() }
                            .orEmpty()
                        files.forEach { f ->
                            val uriStr = f.uri.toString()
                            val source = runCatching {
                                GeneratedImagePresetFactory.resolveSource(this@VisualThemeActivity, f.uri)
                            }.getOrNull()
                            val draft = runCatching {
                                GeneratedImageDraftStore.get(this@VisualThemeActivity, GeneratedImageDraftStore.keyFor(f.uri))
                            }.getOrNull()
                            itemsArr.put(JSONObject().apply {
                                put("name", f.name ?: "image")
                                put("uri", uriStr)
                                put("fileId", "")
                                put("thumbnailUrl", uriStr)
                                put("createdAt", "")
                                put("date", doc?.name ?: "")
                                put("prompt", draft?.prompt ?: "")
                                put("negativePrompt", "")
                                put("width", draft?.width ?: 0)
                                put("height", draft?.height ?: 0)
                                put("steps", draft?.steps ?: 0)
                                put("sampler", draft?.sampler ?: "")
                                put("seed", -1L)
                                put("isSaved", true)
                                put("canRestoreCards", source != null)
                                put("hasRandomizer", source?.hasRandomizerChoice == true)
                                put("cardCount", source?.cardStates?.size ?: 0)
                                put("cardStates", JSONObject().apply {
                                    source?.cardStates?.forEach { (k, v) ->
                                        if (k.isNotBlank() && v > 0) put(k, v)
                                    }
                                })
                                put(
                                    "cardWeightOverrides",
                                    CardWeightPolicy.encodeWeightMap(
                                        source?.cardWeightOverrides?.takeIf { it.isNotEmpty() } ?: draft?.cardWeightOverrides.orEmpty()
                                    )
                                )
                                put("randomPickedIds", JSONArray(source?.randomPickedIds?.toList().orEmpty()))
                                put("randomCategories", JSONArray(source?.randomEnabledCategories?.toList().orEmpty()))
                            })
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    root.put("error", e.message ?: "画像の読み込みに失敗しました")
                }
                root.put("items", itemsArr)
                val pageJsonStr = root.toString()
                lastGeneratedPageJson = pageJsonStr
                generatedPageEventQueue.offer(pageJsonStr)
                while (generatedPageEventQueue.size > 32) {
                    generatedPageEventQueue.poll()
                }
                notifyBuilderUpdated("generated_images")
            }
        }

        @JavascriptInterface
        fun getGeneratedDateImagesJson(): String = generatedPageEventQueue.poll() ?: lastGeneratedPageJson

        @JavascriptInterface
        fun applyGeneratedImageCards(imageUri: String, mode: String): String {
            return try {
                PromptCardManager.loadCards(this@VisualThemeActivity)
                val roster = PromptCardManager.promptCards.map {
                    GeneratedImagePresetPolicy.InferableCard(
                        id = it.id,
                        appliedTags = it.appliedTags.toSet(),
                        mainPrompt = it.mainPrompt,
                        useIndividualRandomizer = it.useIndividualRandomizer
                    )
                }
                val cachedImg = loadedGeneratedImages[imageUri]
                val source = if (cachedImg != null) {
                    GeneratedImagePresetPolicy.sourceFrom(
                        storedCards = cachedImg.cardStates,
                        imageTags = cachedImg.tags.toSet(),
                        roster = roster,
                        width = cachedImg.width,
                        height = cachedImg.height,
                        steps = cachedImg.steps,
                        sampler = cachedImg.sampler,
                        thumbnail = cachedImg.thumbnailUrl,
                        prompt = cachedImg.prompt,
                        randomPickedIds = cachedImg.randomPickedIds,
                        randomEnabledCategories = cachedImg.randomEnabledCategories,
                        storedWeightOverrides = cachedImg.cardWeightOverrides
                    )
                } else {
                    GeneratedImagePresetFactory.resolveSource(this@VisualThemeActivity, Uri.parse(imageUri))
                }

                if (source == null) {
                    return JSONObject().apply {
                        put("status", "missing")
                        put("message", BuilderCardSetApplyPolicy.MISSING_CARDS)
                    }.toString()
                }

                if (mode == "auto" && source.hasRandomizerChoice) {
                    return JSONObject().apply {
                        put("status", "choose_mode")
                        put("cardCount", source.cardStates.size)
                        put("randomCatCount", source.randomEnabledCategories.size)
                    }.toString()
                }

                val applyMode = if (mode == "keep_randomizer") {
                    GeneratedImagePresetPolicy.FromImageMode.KEEP_RANDOMIZER
                } else {
                    GeneratedImagePresetPolicy.FromImageMode.INDIVIDUAL_CARDS
                }
                val available = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
                val selection = BuilderCardSetApplyPolicy.selectionFor(source, applyMode, available)
                val randomCategories = BuilderCardSetApplyPolicy.randomCategoriesFor(source, applyMode)
                if (selection.isEmpty() && randomCategories.isEmpty()) {
                    return JSONObject().apply {
                        put("status", "empty")
                        put("message", BuilderCardSetApplyPolicy.EMPTY_CARDS)
                    }.toString()
                }

                val resolution = BuilderCardSetApplyPolicy.resolutionFor(source)
                runOnUiThreadBlocking {
                    PromptCardManager.selectionLevels.clear()
                    selection.forEach { (id, lv) ->
                        if (lv > 0) PromptCardManager.selectionLevels[id] = lv.coerceIn(1, 3)
                    }
                    PromptCardManager.randomEnabledCategories.clear()
                    PromptCardManager.randomEnabledCategories.addAll(randomCategories)
                    PromptCardManager.cardWeightOverrides.clear()
                    source.cardWeightOverrides.forEach { (id, w) ->
                        if (id in selection) {
                            CardWeightPolicy.sanitize(w)?.let { PromptCardManager.cardWeightOverrides[id] = it }
                        }
                    }
                    PromptCardManager.saveInteractiveState(this@VisualThemeActivity)

                    val editor = getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                    var settingsChanged = false
                    if (resolution != null) {
                        editor.putInt("gen_width", resolution.first)
                        editor.putInt("gen_height", resolution.second)
                        settingsChanged = true
                    }
                    source.steps?.takeIf { it in 1..150 }?.let { st ->
                        editor.putInt("gen_steps", st)
                        settingsChanged = true
                    }
                    source.sampler?.trim()?.takeIf { it.isNotEmpty() }?.let { sm ->
                        editor.putString("gen_sampler", sm)
                        settingsChanged = true
                    }
                    if (settingsChanged) editor.apply()
                    notifyLiveBatchBuilderChanged()
                }
                notifyBuilderUpdated("cards_restored")
                val restoredWeightCount = source.cardWeightOverrides.count { it.key in selection }
                val baseLabel = BuilderCardSetApplyPolicy.appliedLabel(selection.size, randomCategories, resolution)
                val label = if (restoredWeightCount > 0) "$baseLabel（当時の重み上書き${restoredWeightCount}件も自動復元）" else baseLabel
                JSONObject().apply {
                    put("status", "ok")
                    put("message", label)
                    put("cardCount", selection.size)
                }.toString()
            } catch (e: Exception) {
                JSONObject().apply {
                    put("status", "error")
                    put("message", e.message ?: "復元に失敗しました")
                }.toString()
            }
        }

        @JavascriptInterface
        fun downloadGeneratedImage(imageUri: String, date: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val res = JSONObject().apply {
                    put("type", "download")
                    put("uri", imageUri)
                }
                try {
                    val parsedUri = Uri.parse(imageUri)
                    ensureDraftSeededBeforeSave(imageUri, parsedUri)
                    runCatching {
                        ensureFreshTagsSeededFromDrive(
                            this@VisualThemeActivity.applicationContext,
                            listOf(imageUri to parsedUri),
                            date
                        )
                    }
                    val saved = GeneratedImageDeviceStore.save(
                        this@VisualThemeActivity,
                        parsedUri,
                        date.ifBlank { "downloaded" }
                    )
                    if (saved != null) {
                        if (saved.addedToLibrary) {
                            refreshOrderedImages()
                            notifyWebViewLibraryUpdated("download", 1)
                        }
                        res.put("ok", true)
                        res.put("addedToLibrary", saved.addedToLibrary)
                        res.put("message", if (saved.addedToLibrary) "端末へ保存し、全画像に追加しました" else "端末へ保存しました")
                    } else {
                        res.put("ok", false)
                        res.put("message", "保存できませんでした。保存先設定を確認してください")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    res.put("ok", false)
                    res.put("message", e.message ?: "保存に失敗しました")
                }
                lastGeneratedActionJson = res.toString()
                notifyBuilderUpdated("generated_action")
            }
        }

        @JavascriptInterface
        fun getLastGeneratedActionJson(): String = lastGeneratedActionJson

        @JavascriptInterface
        fun prefetchGeneratedViewer(currentUri: String, neighborUrisJson: String, keepUrisJson: String) {
            val cleanCurrent = currentUri.trim()
            if (cleanCurrent.isBlank()) return
            val parsedCurrent = runCatching { Uri.parse(cleanCurrent) }.getOrNull() ?: return
            if (!ImageStoragePolicy.isRemote(parsedCurrent)) return

            val neighbors = buildList {
                runCatching {
                    val arr = JSONArray(neighborUrisJson)
                    for (i in 0 until arr.length()) {
                        val u = arr.optString(i).trim()
                        if (u.isNotEmpty()) {
                            runCatching { Uri.parse(u) }.getOrNull()?.let { parsed ->
                                if (ImageStoragePolicy.isRemote(parsed)) add(parsed)
                            }
                        }
                    }
                }
            }
            val keepSet = buildSet {
                add(cleanCurrent)
                runCatching {
                    val arr = JSONArray(keepUrisJson)
                    for (i in 0 until arr.length()) {
                        val u = arr.optString(i).trim()
                        if (u.isNotEmpty()) add(u)
                    }
                }
            }

            generatedPrefetchJob?.cancel()
            OriginalImageMemoryCache.cancelStalePrefetches(keepSet)
            ImageMemoryGovernor.onViewerWorkingSet(this@VisualThemeActivity, keepSet)

            generatedPrefetchJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    if (OriginalImageMemoryCache.getFileIfPresent(parsedCurrent) == null) {
                        runCatching { OriginalImageMemoryCache.getFile(parsedCurrent) }
                    }
                    for (neighbor in neighbors) {
                        OriginalImageMemoryCache.prefetch(neighbor)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }

        @JavascriptInterface
        fun deleteGeneratedImage(imageUri: String) {
            val clean = imageUri.trim()
            if (clean.isBlank()) return
            val parsed = runCatching { Uri.parse(clean) }.getOrNull() ?: return

            fun finalizeDelete(ok: Boolean, message: String) {
                if (ok) {
                    runCatching { GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, parsed) }
                    runCatching {
                        DataManager.allImages.removeAll { it.uri.toString() == clean }
                        DataManager.saveData(this@VisualThemeActivity)
                    }
                    loadedGeneratedImages.remove(clean)
                }
                lastGeneratedActionJson = JSONObject().apply {
                    put("type", "delete")
                    put("uri", clean)
                    put("ok", ok)
                    put("message", message)
                }.toString()
                notifyBuilderUpdated("generated_action")
            }

            if (ImageStoragePolicy.isRemote(parsed)) {
                lifecycleScope.launch(Dispatchers.IO) {
                    val deleted = try {
                        GenerationAgentClient.deleteLibraryImage(this@VisualThemeActivity, parsed)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        false
                    }
                    finalizeDelete(deleted, if (deleted) "画像を削除しました" else "削除に失敗しました")
                }
            } else {
                runOnUiThread {
                    imageDeletionRequester.request(listOf(ImageEntry(parsed))) { outcome ->
                        val ok = outcome.deleted.isNotEmpty()
                        val msg = if (ok) "画像を削除しました" else ImageDeleteReportPolicy.singleFailure(outcome.userDeclined)
                        finalizeDelete(ok, msg)
                    }
                }
            }
        }

        @JavascriptInterface
        fun batchAddTagGeneratedImages(urisJson: String, tag: String): String {
            val cleanTag = tag.trim()
            if (cleanTag.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "タグが空です").toString()
            }
            val uris = mutableListOf<String>()
            runCatching {
                val arr = JSONArray(urisJson)
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim()
                    if (u.isNotEmpty()) uris.add(u)
                }
            }
            if (uris.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "対象画像がありません").toString()
            }
            val now = System.currentTimeMillis()
            var taggedCount = 0
            var libraryChanged = false
            uris.forEach { uriStr ->
                val parsed = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return@forEach
                val key = GeneratedImageDraftStore.keyFor(parsed)
                runCatching {
                    val entry = GeneratedImageDraftStore.entryFor(this@VisualThemeActivity, parsed)
                    entry.tags.add(cleanTag)
                    GeneratedImageDraftStore.save(this@VisualThemeActivity, parsed, entry)
                }
                DataManager.allImages.forEach { img ->
                    if (img.uri.toString() == uriStr || GeneratedImageIdentity.canonicalKey(img.uri.toString()) == key) {
                        if (img.tags.add(cleanTag)) {
                            img.updatedAtMs = now
                            libraryChanged = true
                        }
                    }
                }
                taggedCount++
            }
            if (libraryChanged) {
                DataManager.saveData(this@VisualThemeActivity)
                refreshOrderedImages()
            }
            return JSONObject().apply {
                put("status", "ok")
                put("count", taggedCount)
                put("tag", cleanTag)
            }.toString()
        }

        @JavascriptInterface
        fun batchDownloadGeneratedImages(urisJson: String, date: String) {
            val uris = mutableListOf<String>()
            runCatching {
                val arr = JSONArray(urisJson)
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim()
                    if (u.isNotEmpty()) uris.add(u)
                }
            }
            if (uris.isEmpty()) return
            val appCtx = this@VisualThemeActivity.applicationContext
            val parsedPairs = uris.mapNotNull { uriStr ->
                runCatching { Uri.parse(uriStr) }.getOrNull()?.let { uriStr to it }
            }
            if (parsedPairs.isEmpty()) return

            // バッチ内の全メタデータ（タグ・プロンプト・カード状態）を一括で1回だけ DraftStore へシード
            val cachedImages = parsedPairs.mapNotNull { (uriStr, _) -> loadedGeneratedImages[uriStr] }
            if (cachedImages.isNotEmpty()) {
                runCatching {
                    GeneratedImageDraftStore.seedPage(appCtx, cachedImages)
                }
            }

            val safeDate = date.ifBlank { "downloaded" }
            // 未タグ状態の画像が含まれる場合は、ダウンロード前に最新の _index.json からタグを1回だけ補完してからバッチを開始する
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    ensureFreshTagsSeededFromDrive(appCtx, parsedPairs, safeDate)
                }
                // Activity の lifecycleScope ではなくアプリ共通の batchScope で実行し、
                // 画面スリープ・アプリ切替・画面遷移でも300枚級のダウンロードが途中中断されないようにする
                GeneratedImageDeviceStore.launchBatch(
                context = appCtx,
                sourceUris = parsedPairs,
                date = safeDate,
                maxConcurrency = 6,
                commitChunkSize = 8,
                onChunkCommitted = { _, addedSoFar, _ ->
                    if (addedSoFar > 0 && !isFinishing && !isDestroyed) {
                        runCatching {
                            refreshOrderedImages()
                            notifyWebViewLibraryUpdated("batch_download_progress", addedSoFar)
                        }
                    }
                },
                onFinished = { batchResult ->
                    val savedUris = JSONArray()
                    batchResult.savedSourceUris.forEach { savedUris.put(it) }
                    val totalSaved = savedUris.length()
                    val secStr = String.format(java.util.Locale.US, "%.1f", batchResult.elapsedMs / 1000.0)
                    val summaryMsg = if (totalSaved > 0) {
                        if (batchResult.failedCount > 0) {
                            "${totalSaved}/${parsedPairs.size}枚を6並列で保存しました（新規: ${batchResult.addedCount}枚・失敗: ${batchResult.failedCount}枚・${secStr}秒）"
                        } else {
                            "${totalSaved}枚を6並列で保存しました（新規追加: ${batchResult.addedCount}枚・${secStr}秒）"
                        }
                    } else {
                        "保存できませんでした。保存先設定を確認してください"
                    }

                    if (!isFinishing && !isDestroyed) {
                        runCatching {
                            if (batchResult.addedCount > 0) {
                                refreshOrderedImages()
                                notifyWebViewLibraryUpdated("batch_download_done", batchResult.addedCount)
                            }
                            lastGeneratedActionJson = JSONObject().apply {
                                put("type", "batch_download")
                                put("savedUris", savedUris)
                                put("ok", totalSaved > 0)
                                put("count", totalSaved)
                                put("addedCount", batchResult.addedCount)
                                put("failedCount", batchResult.failedCount)
                                put("elapsedMs", batchResult.elapsedMs)
                                put("message", summaryMsg)
                            }.toString()
                            notifyBuilderUpdated("generated_action")
                        }
                    } else {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            Toast.makeText(appCtx, summaryMsg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            )
            }
        }

        @JavascriptInterface
        fun batchDeleteGeneratedImages(urisJson: String) {
            val uris = mutableListOf<String>()
            runCatching {
                val arr = JSONArray(urisJson)
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim()
                    if (u.isNotEmpty()) uris.add(u)
                }
            }
            if (uris.isEmpty()) return

            val remoteUris = mutableListOf<Pair<String, Uri>>()
            val localEntries = mutableListOf<ImageEntry>()
            uris.forEach { u ->
                val parsed = runCatching { Uri.parse(u) }.getOrNull() ?: return@forEach
                if (ImageStoragePolicy.isRemote(parsed)) {
                    remoteUris.add(u to parsed)
                } else {
                    localEntries.add(ImageEntry(parsed))
                }
            }

            fun finishBatchDelete(deletedList: List<String>) {
                var libChanged = false
                deletedList.forEach { uriStr ->
                    val parsed = runCatching { Uri.parse(uriStr) }.getOrNull()
                    if (parsed != null) {
                        runCatching { GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, parsed) }
                    }
                    if (DataManager.allImages.removeAll { it.uri.toString() == uriStr }) {
                        libChanged = true
                    }
                    loadedGeneratedImages.remove(uriStr)
                }
                if (libChanged) {
                    DataManager.saveData(this@VisualThemeActivity)
                    refreshOrderedImages()
                }
                val arr = JSONArray()
                deletedList.forEach { arr.put(it) }
                lastGeneratedActionJson = JSONObject().apply {
                    put("type", "batch_delete")
                    put("deletedUris", arr)
                    put("ok", deletedList.isNotEmpty())
                    put("count", deletedList.size)
                    put(
                        "message",
                        if (deletedList.isNotEmpty()) "${deletedList.size}枚の完成イラストを削除しました"
                        else "削除に失敗しました"
                    )
                }.toString()
                notifyBuilderUpdated("generated_action")
            }

            lifecycleScope.launch(Dispatchers.IO) {
                val deleted = mutableListOf<String>()
                remoteUris.forEach { (raw, parsed) ->
                    val ok = try {
                        GenerationAgentClient.deleteLibraryImage(this@VisualThemeActivity, parsed)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        false
                    }
                    if (ok) deleted.add(raw)
                }
                if (localEntries.isEmpty()) {
                    finishBatchDelete(deleted)
                } else {
                    withContext(Dispatchers.Main) {
                        imageDeletionRequester.request(localEntries) { outcome ->
                            outcome.deleted.forEach { deleted.add(it.uri.toString()) }
                            finishBatchDelete(deleted)
                        }
                    }
                }
            }
        }

        @JavascriptInterface
        fun startGeneratedTempChat(imageUri: String, thumbnailUri: String) {
            val clean = imageUri.trim()
            if (clean.isBlank()) return
            runOnUiThread {
                startActivity(Intent(this@VisualThemeActivity, ChatOverlayActivity::class.java).apply {
                    putExtra("IMAGE_URI", clean)
                    thumbnailUri.trim().takeIf { it.isNotEmpty() }?.let { putExtra("THUMBNAIL_URI", it) }
                    putExtra("GENERATED_TEMP_CHAT", true)
                })
            }
        }

        @JavascriptInterface
        fun saveGeneratedAsPreset(imageUri: String, thumbnailUri: String) {
            val clean = imageUri.trim()
            if (clean.isBlank()) return
            runOnUiThread {
                val parsed = Uri.parse(clean)
                val parsedThumb = thumbnailUri.trim().takeIf { it.isNotEmpty() }?.let(Uri::parse) ?: parsed
                GeneratedImagePresetFactory.saveFromImage(this@VisualThemeActivity, parsed, parsedThumb)
            }
        }

        @JavascriptInterface
        fun replayGeneratedImage(imageUri: String, steps: Int, newSeed: Boolean, batch: Int): String {
            return try {
                val clean = imageUri.trim()
                val cached = loadedGeneratedImages[clean]
                val recipe = if (cached != null && !cached.prompt.isNullOrBlank()) {
                    GeneratedImageReplayPolicy.Recipe(
                        prompt = cached.prompt.trim(),
                        negativePrompt = cached.negativePrompt.orEmpty(),
                        width = cached.width?.takeIf { it > 0 } ?: 720,
                        height = cached.height?.takeIf { it > 0 } ?: 1280,
                        steps = GeneratedImageReplayPolicy.clampSteps(cached.steps),
                        sampler = cached.sampler?.takeIf { it.isNotBlank() } ?: "Euler a",
                        seed = GeneratedImageReplayPolicy.parseSeed(cached.seed),
                        tags = cached.tags.toList(),
                        cardStates = cached.cardStates,
                        randomPickedIds = cached.randomPickedIds,
                        randomEnabledCategories = cached.randomEnabledCategories
                    )
                } else {
                    val draft = GeneratedImageDraftStore.get(this@VisualThemeActivity, GeneratedImageDraftStore.keyFor(Uri.parse(clean)))
                    GeneratedImageReplayPolicy.recipeFrom(draft)
                }
                if (recipe == null) {
                    return JSONObject().apply {
                        put("ok", false)
                        put("message", GeneratedImageReplayPolicy.MISSING_PROMPT)
                    }.toString()
                }
                val safeSteps = GeneratedImageReplayPolicy.clampSteps(if (steps > 0) steps else recipe.steps)
                val seedMode = if (newSeed || recipe.seed == null) {
                    GeneratedImageReplayPolicy.SeedMode.NEW
                } else {
                    GeneratedImageReplayPolicy.SeedMode.SAME
                }
                val safeBatch = if (seedMode == GeneratedImageReplayPolicy.SeedMode.SAME) {
                    1
                } else {
                    GeneratedImageReplayPolicy.clampBatch(batch)
                }
                val reqs = GeneratedImageReplayPolicy.requests(recipe, safeSteps, seedMode, safeBatch)
                runOnUiThread {
                    ImageGenerationCoordinator.start(this@VisualThemeActivity, reqs)
                }
                JSONObject().apply {
                    put("ok", true)
                    put("message", "再生成を送信しました（${safeSteps} steps / ${reqs.size}枚）")
                }.toString()
            } catch (e: Exception) {
                JSONObject().apply {
                    put("ok", false)
                    put("message", e.message ?: "再生成に失敗しました")
                }.toString()
            }
        }

        @JavascriptInterface
        fun openGenerationProgress() {
            runOnUiThread {
                startActivity(
                    Intent(this@VisualThemeActivity, GenerationProgressActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    }
                )
            }
        }

        @JavascriptInterface
        fun restoreGenerationPip() {
            runOnUiThread {
                val hasPending = GenerationAgentClient.hasPendingJob(this@VisualThemeActivity) ||
                    GenerationAgentClient.hasPendingInsertion(this@VisualThemeActivity)
                if (hasPending && !GenerationProgressManager.state.value.isGenerating) {
                    GenerationProgressManager.startGeneration(
                        batchMode = true,
                        total = 1,
                        silent = false
                    )
                }
                startActivity(
                    Intent(this@VisualThemeActivity, GenerationProgressActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    }
                )
            }
        }

        @JavascriptInterface
        fun startPcGeneration() {
            runOnUiThread {
                if (GenerationProgressManager.state.value.isGenerating ||
                    GenerationAgentClient.hasPendingJob(this@VisualThemeActivity) ||
                    GenerationAgentClient.hasPendingInsertion(this@VisualThemeActivity)
                ) {
                    AlertDialog.Builder(this@VisualThemeActivity)
                        .setTitle("生成中の操作")
                        .setItems(arrayOf("進捗画面を開く", "この1枚で終了", "今すぐ中断")) { _, action ->
                            when (action) {
                                0 -> openGenerationProgress()
                                1 -> GenerationProgressManager.shouldStopGracefully = true
                                2 -> GenerationProgressManager.shouldInterrupt = true
                            }
                        }
                        .show()
                    return@runOnUiThread
                }

                val selectedCards = PromptCardManager.promptCards.mapNotNull { card ->
                    val lv = PromptCardManager.selectionLevels[card.id] ?: 0
                    if (lv > 0) card to lv else null
                }
                if (selectedCards.isEmpty() && PromptCardManager.randomEnabledCategories.isEmpty()) {
                    Toast.makeText(
                        this@VisualThemeActivity,
                        "プロンプトカードを選ぶか、カテゴリランダムをONにしてください。",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@runOnUiThread
                }

                val gen = loadBuilderGenSettings()
                val startSnapshot = liveBuilderSnapshot(gen.batch)
                val preparedImages = GeneratedImageTagBinding.buildPreparedImages(
                    startSnapshot,
                    chance = { Random.nextInt(100) },
                    pickIndex = { size -> Random.nextInt(size) }
                )
                val totalImages = preparedImages.size

                GenerationProgressManager.startGeneration(batchMode = true, total = totalImages.coerceAtLeast(1))
                notifyBuilderUpdated("gen_start")
                startActivity(Intent(this@VisualThemeActivity, GenerationProgressActivity::class.java))

                lifecycleScope.launch {
                    val requests = LiveBatchCoordinator.requestsFromPrepared(preparedImages)

                    if (requests.isEmpty()) {
                        GenerationProgressManager.endGeneration(force = true)
                        notifyBuilderUpdated("gen_end")
                        Toast.makeText(
                            this@VisualThemeActivity,
                            "生成できるプロンプトがありません。",
                            Toast.LENGTH_LONG
                        ).show()
                        return@launch
                    }

                    if (ModalImageGenStore.isCloudGpuActive(this@VisualThemeActivity)) {
                        modalVisualBridge.runModalGenerationBatch(startSnapshot, preparedImages)
                        return@launch
                    }

                    val probe = GenerationAgentClient.probe(this@VisualThemeActivity)
                    if (probe.code == AgentConnectionClassifier.OK ||
                        probe.code == AgentConnectionClassifier.SD_DOWN
                    ) {
                        if (probe.code == AgentConnectionClassifier.SD_DOWN) {
                            Toast.makeText(
                                this@VisualThemeActivity,
                                "エージェントには届いたがSDが応答していない。キューには載せる。",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        try {
                            val accepted = GenerationAgentClient.submit(this@VisualThemeActivity, requests)
                            LiveBatchCoordinator.recordInitial(
                                accepted.id,
                                preparedImages,
                                LiveBatchPromptPolicy.fingerprint(startSnapshot)
                            )
                            val completed = GenerationAgentClient.monitor(this@VisualThemeActivity, accepted)
                            val preparedForUrls = LiveBatchCoordinator.currentPrepared().ifEmpty { preparedImages }
                            val tagsByUrl = GeneratedImageTagBinding.tagsForCompletedUrls(completed.legacyImageUrls, preparedForUrls).toMap()
                            val cardsByUrl = GeneratedImageTagBinding.cardStatesForCompletedUrls(completed.legacyImageUrls, preparedForUrls).toMap()
                            completed.legacyImageUrls.forEachIndexed { order, url ->
                                val prepared = GeneratedImageTagBinding.taskIndexFromUrl(url)
                                    ?.let { preparedForUrls.getOrNull(it - 1) }
                                    ?: preparedForUrls.getOrNull(order)
                                GeneratedImageDraftStore.seedGeneratedSource(
                                    this@VisualThemeActivity,
                                    Uri.parse(url),
                                    tagsByUrl[url] ?: prepared?.tags.orEmpty(),
                                    cardsByUrl[url] ?: prepared?.cardStates.orEmpty(),
                                    prepared?.width?.takeIf { it > 0 } ?: startSnapshot.width,
                                    prepared?.height?.takeIf { it > 0 } ?: startSnapshot.height,
                                    prepared?.steps?.takeIf { it > 0 } ?: startSnapshot.steps,
                                    prepared?.sampler?.takeIf { it.isNotBlank() } ?: startSnapshot.sampler,
                                    prepared?.prompt,
                                    prepared?.randomPickedIds.orEmpty(),
                                    prepared?.randomEnabledCategories.orEmpty(),
                                    prepared?.seed,
                                    prepared?.negativePrompt,
                                    prepared?.cardWeightOverrides.orEmpty()
                                )
                            }
                            notifyBuilderUpdated("gen_done")
                            Toast.makeText(
                                this@VisualThemeActivity,
                                "PC生成完了: ${completed.completed}/${completed.total}枚（閲覧から確認できます）",
                                Toast.LENGTH_LONG
                            ).show()
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            GenerationProgressManager.endGeneration(force = true)
                            notifyBuilderUpdated("gen_end")
                            Log.e("VisualThemeBuilder", "PC agent job failed", error)
                            AgentConnectionUi.showDiagnosis(
                                this@VisualThemeActivity,
                                AgentConnectionLog.last ?: AgentConnectionClassifier.fromException(error),
                                "PC生成エージェントとの通信に失敗"
                            )
                        }
                    } else {
                        GenerationProgressManager.endGeneration(force = true)
                        notifyBuilderUpdated("gen_end")
                        AgentConnectionUi.showDiagnosis(
                            this@VisualThemeActivity,
                            probe,
                            "PC生成エージェントに接続できない"
                        )
                    }
                }
            }
        }

        // ===== Image Sets & Tags Management Bridge =====

        private fun notifyWallpaperChanged() {
            sendBroadcast(Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                setPackage(packageName)
            })
        }

        @JavascriptInterface
        fun getImageSetsJson(): String {
            val arr = JSONArray()
            val images = orderedImages
            DataManager.imageSetList.forEach { set ->
                val matched = set.filterImages(images)
                val matchedUids = JSONArray()
                matched.forEach { matchedUids.put(buildImageUid(it)) }
                arr.put(JSONObject().apply {
                    put("name", set.name)
                    put("targetTags", JSONArray(set.targetTags.toList()))
                    put("matchMode", set.matchMode.name)
                    put("isActive", set.isActive)
                    put("isAutoGenerated", set.isAutoGenerated)
                    put("usage", set.usage.name)
                    put("count", matched.size)
                    put("hasCover", matched.isNotEmpty())
                    put("matchingUids", matchedUids)
                })
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun toggleImageSetActive(name: String): Boolean {
            val target = DataManager.imageSetList.firstOrNull { it.name == name } ?: return false
            target.isActive = !target.isActive
            DataManager.saveData(this@VisualThemeActivity)
            notifyWallpaperChanged()
            return target.isActive
        }

        @JavascriptInterface
        fun upsertImageSet(
            oldName: String,
            name: String,
            tagsJson: String,
            matchMode: String,
            usage: String,
            isActive: Boolean
        ): Boolean {
            val cleanName = name.trim()
            if (cleanName.isEmpty()) return false
            val tags = mutableSetOf<String>()
            runCatching {
                val arr = JSONArray(tagsJson)
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty()) tags.add(t)
                }
            }
            val modeEnum = runCatching { MatchMode.valueOf(matchMode) }.getOrDefault(MatchMode.ANY)
            val usageEnum = runCatching { ImageSetUsage.valueOf(usage) }.getOrDefault(ImageSetUsage.BOTH)

            val existing = if (oldName.isNotBlank()) {
                DataManager.imageSetList.firstOrNull { it.name == oldName }
            } else {
                null
            }
            if (existing != null) {
                existing.name = cleanName
                existing.targetTags.clear()
                existing.targetTags.addAll(tags)
                existing.matchMode = modeEnum
                existing.usage = usageEnum
                existing.isActive = isActive
            } else {
                DataManager.imageSetList.add(
                    ImageSet(
                        name = cleanName,
                        targetTags = tags,
                        matchMode = modeEnum,
                        isActive = isActive,
                        isAutoGenerated = false,
                        usage = usageEnum
                    )
                )
            }
            DataManager.saveData(this@VisualThemeActivity)
            notifyWallpaperChanged()
            return true
        }

        @JavascriptInterface
        fun deleteImageSet(name: String): Boolean {
            val removed = DataManager.imageSetList.removeAll { it.name == name }
            if (removed) {
                DataManager.saveData(this@VisualThemeActivity)
                notifyWallpaperChanged()
            }
            return removed
        }

        @JavascriptInterface
        fun addTagToCategory(tagName: String, categoryName: String): Boolean {
            val cleanTag = tagName.trim()
            if (cleanTag.isEmpty()) return false
            val cleanCat = categoryName.trim().ifEmpty { "その他" }
            if (TagManager.allTags.contains(cleanTag)) return false
            var cat = TagManager.categories.firstOrNull { it.name == cleanCat }
            if (cat == null) {
                cat = TagCategory(cleanCat)
                TagManager.categories.add(cat)
            }
            cat.tags.add(cleanTag)
            TagManager.saveTags(this@VisualThemeActivity)
            return true
        }

        @JavascriptInterface
        fun renameTagGlobal(oldName: String, newName: String): Boolean {
            val oldClean = oldName.trim()
            val newClean = newName.trim()
            if (oldClean.isEmpty() || newClean.isEmpty() || oldClean == newClean) return false
            TagManager.renameTag(this@VisualThemeActivity, oldClean, newClean)
            var dataChanged = false
            val now = System.currentTimeMillis()
            DataManager.allImages.forEach { img ->
                if (img.tags.remove(oldClean)) {
                    img.tags.add(newClean)
                    img.updatedAtMs = now
                    dataChanged = true
                }
            }
            DataManager.imageSetList.forEach { set ->
                if (set.targetTags.remove(oldClean)) {
                    set.targetTags.add(newClean)
                    dataChanged = true
                }
            }
            if (dataChanged) {
                DataManager.saveData(this@VisualThemeActivity)
                refreshOrderedImages()
            }
            return true
        }

        @JavascriptInterface
        fun moveTagToCategory(tagName: String, targetCategory: String): Boolean {
            val cleanTag = tagName.trim()
            val cleanCat = targetCategory.trim()
            if (cleanTag.isEmpty() || cleanCat.isEmpty()) return false
            TagManager.categories.forEach { it.tags.remove(cleanTag) }
            var dest = TagManager.categories.firstOrNull { it.name == cleanCat }
            if (dest == null) {
                dest = TagCategory(cleanCat)
                TagManager.categories.add(dest)
            }
            if (!dest.tags.contains(cleanTag)) {
                dest.tags.add(cleanTag)
            }
            TagManager.saveTags(this@VisualThemeActivity)
            return true
        }

        @JavascriptInterface
        fun deleteTagGlobal(tagName: String): Boolean {
            val cleanTag = tagName.trim()
            if (cleanTag.isEmpty()) return false
            TagManager.deleteTag(this@VisualThemeActivity, cleanTag)
            var dataChanged = false
            val now = System.currentTimeMillis()
            DataManager.allImages.forEach { img ->
                if (img.tags.remove(cleanTag)) {
                    img.updatedAtMs = now
                    dataChanged = true
                }
            }
            DataManager.imageSetList.forEach { set ->
                if (set.targetTags.remove(cleanTag)) {
                    dataChanged = true
                }
            }
            if (dataChanged) {
                DataManager.saveData(this@VisualThemeActivity)
                refreshOrderedImages()
            }
            return true
        }

        @JavascriptInterface
        fun getTagDetailJson(tagName: String): String {
            val clean = tagName.trim()
            val out = JSONObject()
            out.put("tag", clean)
            val cat = TagManager.categories.firstOrNull { it.tags.contains(clean) }?.name ?: "その他"
            out.put("category", cat)
            val usedImages = DataManager.allImages.count { it.tags.contains(clean) }
            val usedSets = DataManager.imageSetList.count { it.targetTags.contains(clean) }
            out.put("usedImagesCount", usedImages)
            out.put("usedSetsCount", usedSets)

            val variantsArr = JSONArray()
            TagManager.getTagPromptVariants(clean).forEach { v ->
                variantsArr.put(JSONObject().apply {
                    put("name", v.name)
                    put("text", v.text)
                    put("chars", v.text.length)
                    put("tokens", TagManager.estimateTokenCount(v.text))
                })
            }
            out.put("variants", variantsArr)

            val impliedArr = JSONArray()
            TagManager.getImpliedTags(clean).forEach { impliedArr.put(it) }
            out.put("impliedTags", impliedArr)

            PromptCardManager.loadCards(this@VisualThemeActivity)
            val linked = PromptCardManager.promptCards.firstOrNull { it.appliedTags.contains(clean) }
            if (linked != null) {
                out.put("linkedCard", JSONObject().apply {
                    put("id", linked.id)
                    put("label", linked.label)
                    put("category", linked.category)
                    put("hasThumb", linked.thumbnailUri != null)
                })
            } else {
                out.put("linkedCard", JSONObject.NULL)
            }

            val allCardsArr = JSONArray()
            PromptCardManager.promptCards.forEach { c ->
                allCardsArr.put(JSONObject().apply {
                    put("id", c.id)
                    put("label", c.label)
                    put("category", c.category)
                    put("hasThumb", c.thumbnailUri != null)
                })
            }
            out.put("allCards", allCardsArr)
            return out.toString()
        }

        @JavascriptInterface
        fun saveTagDetail(
            originalTag: String,
            newTagName: String,
            variantsJson: String,
            impliedTagsJson: String
        ): String {
            val oldClean = originalTag.trim()
            val newClean = newTagName.trim()
            if (oldClean.isEmpty() || newClean.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "タグ名を入力してください").toString()
            }
            var dataChanged = false
            var cardsChanged = false
            val now = System.currentTimeMillis()
            if (newClean != oldClean) {
                DataManager.allImages.forEach { entry ->
                    if (entry.tags.remove(oldClean)) {
                        entry.tags.add(newClean)
                        entry.updatedAtMs = now
                        dataChanged = true
                    }
                }
                DataManager.imageSetList.forEach { set ->
                    if (set.targetTags.remove(oldClean)) {
                        set.targetTags.add(newClean)
                        dataChanged = true
                    }
                }
                PromptCardManager.loadCards(this@VisualThemeActivity)
                PromptCardManager.promptCards.forEach { c ->
                    if (c.appliedTags.remove(oldClean)) {
                        c.appliedTags.add(newClean)
                        cardsChanged = true
                    }
                }
                val remoteId = TagManager.tagRemoteCardIds.remove(oldClean)
                if (remoteId != null) TagManager.tagRemoteCardIds[newClean] = remoteId
                TagManager.renameTag(this@VisualThemeActivity, oldClean, newClean)
            }

            val parsedVariants = mutableListOf<TagPromptVariant>()
            runCatching {
                val arr = JSONArray(variantsJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    parsedVariants.add(
                        TagPromptVariant(
                            name = obj.optString("name", TagVariantPolicy.ORIGINAL_NAME),
                            text = obj.optString("text", "")
                        )
                    )
                }
            }
            val safeVariants = TagVariantPolicy.ensureNonEmpty(parsedVariants)
            TagManager.setTagPromptVariants(this@VisualThemeActivity, newClean, safeVariants)

            val impliedSet = mutableSetOf<String>()
            runCatching {
                val arr = JSONArray(impliedTagsJson)
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i, "").trim()
                    if (t.isNotEmpty() && t != newClean) impliedSet.add(t)
                }
            }
            TagManager.setImpliedTags(this@VisualThemeActivity, newClean, impliedSet)

            if (dataChanged) {
                DataManager.saveData(this@VisualThemeActivity)
                refreshOrderedImages()
            }
            if (cardsChanged) {
                PromptCardManager.saveCards(this@VisualThemeActivity)
                notifyLiveBatchBuilderChanged()
            }
            return JSONObject().put("status", "ok").put("tag", newClean).toString()
        }

        @JavascriptInterface
        fun linkTagToPromptCard(tagName: String, cardId: String): Boolean {
            val cleanTag = tagName.trim()
            if (cleanTag.isEmpty()) return false
            PromptCardManager.loadCards(this@VisualThemeActivity)
            PromptCardManager.promptCards.forEach { it.appliedTags.remove(cleanTag) }
            val cleanCardId = cardId.trim()
            if (cleanCardId.isNotEmpty()) {
                val target = PromptCardManager.promptCards.firstOrNull { it.id == cleanCardId }
                if (target != null) {
                    target.appliedTags.add(cleanTag)
                }
            }
            PromptCardManager.saveCards(this@VisualThemeActivity)
            notifyLiveBatchBuilderChanged()
            return true
        }

        @JavascriptInterface
        fun migrateTag(sourceTag: String, destTagsJson: String, deleteSource: Boolean): String {
            val srcClean = sourceTag.trim()
            if (srcClean.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "元タグが指定されていません").toString()
            }
            val destSet = mutableSetOf<String>()
            runCatching {
                val arr = JSONArray(destTagsJson)
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i, "").trim()
                    if (t.isNotEmpty() && t != srcClean) destSet.add(t)
                }
            }
            if (destSet.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "移住先のタグを選択してください").toString()
            }
            var migratedCount = 0
            val now = System.currentTimeMillis()
            DataManager.allImages.forEach { entry ->
                if (entry.tags.contains(srcClean)) {
                    entry.tags.addAll(destSet)
                    if (deleteSource) entry.tags.remove(srcClean)
                    entry.updatedAtMs = now
                    migratedCount++
                }
            }
            DataManager.imageSetList.forEach { set ->
                if (set.targetTags.contains(srcClean)) {
                    set.targetTags.addAll(destSet)
                    if (deleteSource) set.targetTags.remove(srcClean)
                }
            }
            if (deleteSource) {
                TagManager.deleteTag(this@VisualThemeActivity, srcClean)
            }
            DataManager.saveData(this@VisualThemeActivity)
            refreshOrderedImages()
            return JSONObject()
                .put("status", "ok")
                .put("migratedImages", migratedCount)
                .put("deletedSource", deleteSource)
                .toString()
        }

        @JavascriptInterface
        fun updatePromptCardContent(
            cardId: String,
            label: String,
            mainPrompt: String,
            negativePrompt: String
        ): String {
            val cleanId = cardId.trim()
            if (cleanId.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "カードIDが指定されていません").toString()
            }
            return runOnUiThreadBlocking {
                ensurePromptCardsLoaded()
                val card = PromptCardManager.promptCards.firstOrNull { it.id == cleanId }
                    ?: return@runOnUiThreadBlocking JSONObject().put("status", "error").put("message", "対象のカードが見つかりません").toString()
                val cleanLabel = label.trim()
                if (cleanLabel.isNotEmpty()) {
                    card.label = cleanLabel
                }
                card.mainPrompt = mainPrompt
                card.negativePrompt = negativePrompt
                PromptCardManager.saveCards(this@VisualThemeActivity)
                notifyLiveBatchBuilderChanged()
                JSONObject()
                    .put("status", "ok")
                    .put("cardId", card.id)
                    .put("label", card.label)
                    .toString()
            }
        }

        @JavascriptInterface
        fun updatePromptCardRandomizer(
            cardId: String,
            enabled: Boolean,
            probability: Int
        ): String {
            val cleanId = cardId.trim()
            if (cleanId.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "カードIDが指定されていません").toString()
            }
            return runOnUiThreadBlocking {
                ensurePromptCardsLoaded()
                val card = PromptCardManager.promptCards.firstOrNull { it.id == cleanId }
                    ?: return@runOnUiThreadBlocking JSONObject().put("status", "error").put("message", "対象のカードが見つかりません").toString()
                val clampedProb = probability.coerceIn(0, 100)
                card.useIndividualRandomizer = enabled
                card.randomizerProbability = clampedProb
                PromptCardManager.saveCards(this@VisualThemeActivity)
                notifyLiveBatchBuilderChanged()
                JSONObject()
                    .put("status", "ok")
                    .put("cardId", card.id)
                    .put("useIndividualRandomizer", card.useIndividualRandomizer)
                    .put("randomizerProbability", card.randomizerProbability)
                    .toString()
            }
        }

        @JavascriptInterface
        fun setCardRandomizerIncluded(cardId: String, included: Boolean): String {
            val cleanId = cardId.trim()
            if (cleanId.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "カードIDが指定されていません").toString()
            }
            return runOnUiThreadBlocking {
                ensurePromptCardsLoaded()
                if (included) {
                    PromptCardManager.randomizerIncludedIds.add(cleanId)
                } else {
                    PromptCardManager.randomizerIncludedIds.remove(cleanId)
                }
                PromptCardManager.saveInteractiveState(this@VisualThemeActivity)
                notifyLiveBatchBuilderChanged()
                JSONObject()
                    .put("status", "ok")
                    .put("cardId", cleanId)
                    .put("included", PromptCardManager.randomizerIncludedIds.contains(cleanId))
                    .toString()
            }
        }

        @JavascriptInterface
        fun duplicatePromptCard(cardId: String): String {
            val cleanId = cardId.trim()
            if (cleanId.isEmpty()) {
                return JSONObject().put("status", "error").put("message", "カードIDが指定されていません").toString()
            }
            ensurePromptCardsLoaded()
            val srcIndex = PromptCardManager.promptCards.indexOfFirst { it.id == cleanId }
            if (srcIndex < 0) {
                return JSONObject().put("status", "error").put("message", "対象のカードが見つかりません").toString()
            }
            val src = PromptCardManager.promptCards[srcIndex]
            val baseLabel = src.label.trim()
                .replace(Regex("""\s*[（(]複製(?:\s*\d+)?[)）]$"""), "")
                .ifEmpty { "カード" }
            val existingLabels = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.label.trim() }
            var newLabel = "$baseLabel (複製)"
            var suffix = 2
            while (existingLabels.contains(newLabel)) {
                newLabel = "$baseLabel (複製 $suffix)"
                suffix++
            }
            val newCard = PromptCard(
                id = UUID.randomUUID().toString(),
                label = newLabel,
                mainPrompt = src.mainPrompt,
                negativePrompt = src.negativePrompt,
                thumbnailUri = src.thumbnailUri,
                category = src.category,
                appliedTags = src.appliedTags.toMutableSet(),
                useIndividualRandomizer = src.useIndividualRandomizer,
                randomizerProbability = src.randomizerProbability
            )
            PromptCardManager.promptCards.add(srcIndex + 1, newCard)
            if (!PromptCardManager.categoryOrder.contains(newCard.category)) {
                PromptCardManager.categoryOrder.add(newCard.category)
            }
            if (PromptCardManager.randomizerIncludedIds.contains(src.id)) {
                PromptCardManager.randomizerIncludedIds.add(newCard.id)
            }
            PromptCardManager.saveCards(this@VisualThemeActivity)
            return JSONObject()
                .put("status", "ok")
                .put("cardId", newCard.id)
                .put("label", newCard.label)
                .put("category", newCard.category)
                .toString()
        }

        @JavascriptInterface
        fun openNativeTagPromptEditor(tagName: String): Boolean {
            val clean = tagName.trim()
            if (clean.isEmpty()) return false
            runOnUiThread {
                val intent = Intent(this@VisualThemeActivity, TagPromptEditorActivity::class.java).apply {
                    putExtra("TAG_NAME", clean)
                }
                startActivity(intent)
            }
            return true
        }

        @JavascriptInterface
        fun getTagAiConfigJson(): String {
            return buildTagAiConfigJson()
        }

        @JavascriptInterface
        fun setTagAiProviderModel(provider: String, modelId: String): String {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val cleanProvider = if (provider.equals("OPENROUTER", ignoreCase = true)) "OPENROUTER" else "GROK"
            val editor = prefs.edit().putString("chat_cloud_provider", cleanProvider)
            val cleanModel = modelId.trim()
            if (cleanProvider == "OPENROUTER" && cleanModel.isNotEmpty()) {
                editor.putString("chat_openrouter_model", cleanModel)
            }
            editor.apply()
            return JSONObject().apply {
                put("status", "ok")
                put("provider", cleanProvider)
                put("grokModel", "grok-4-1-fast-non-reasoning")
                put(
                    "openRouterModel",
                    prefs.getString("chat_openrouter_model", "deepseek/deepseek-v4-flash:free")
                        ?: "deepseek/deepseek-v4-flash:free"
                )
            }.toString()
        }

        @JavascriptInterface
        fun refreshTagAiOpenRouterModels(): Boolean {
            tagAiModelsJob?.cancel()
            tagAiModelsJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val url = URL("https://openrouter.ai/api/v1/models")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 20_000
                        readTimeout = 30_000
                    }
                    val code = conn.responseCode
                    if (code == 200) {
                        val response = conn.inputStream.bufferedReader().use { it.readText() }
                        conn.disconnect()
                        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                            .putString("cached_openrouter_models", response)
                            .apply()
                        val modelsArr = parseOpenRouterModelsJson(response)
                        dispatchTagAiEvent(
                            "__onPrismTagAiModelsUpdated",
                            JSONObject().apply {
                                put("status", "ok")
                                put("models", modelsArr)
                            }
                        )
                    } else {
                        conn.disconnect()
                        dispatchTagAiEvent(
                            "__onPrismTagAiModelsUpdated",
                            JSONObject().apply {
                                put("status", "error")
                                put("message", "モデルリスト取得失敗 (HTTP $code)")
                            }
                        )
                    }
                } catch (e: CancellationException) {
                    // ignore cancellation
                } catch (e: Exception) {
                    Log.e("VisualTheme", "Failed to fetch OpenRouter models", e)
                    dispatchTagAiEvent(
                        "__onPrismTagAiModelsUpdated",
                        JSONObject().apply {
                            put("status", "error")
                            put("message", e.message ?: "モデルリストの取得に失敗しました")
                        }
                    )
                }
            }
            return true
        }

        @JavascriptInterface
        fun saveTagInstructionPresetsJson(presetsJson: String): String {
            return try {
                val arr = JSONArray(presetsJson)
                val parsed = mutableListOf<TagInstructionPolicy.Profile>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim().ifEmpty { "無題" }
                    val content = obj.optString("content", "")
                    parsed.add(TagInstructionPolicy.Profile(name, content))
                }
                val safe = TagInstructionPolicy.ensureNonEmpty(parsed)
                val encoded = TagInstructionPolicy.encode(safe)
                getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                    .putString(TagInstructionPolicy.PROFILES_KEY, encoded)
                    .apply()
                val outArr = JSONArray()
                safe.forEach { p ->
                    outArr.put(JSONObject().apply {
                        put("name", p.name)
                        put("content", p.content)
                    })
                }
                JSONObject().apply {
                    put("status", "ok")
                    put("presets", outArr)
                }.toString()
            } catch (e: Exception) {
                JSONObject().apply {
                    put("status", "error")
                    put("message", e.message ?: "プリセットの保存に失敗しました")
                }.toString()
            }
        }

        @JavascriptInterface
        fun startTagAiGenerate(paramsJson: String): String {
            val req = try {
                JSONObject(paramsJson)
            } catch (e: Exception) {
                return JSONObject().put("status", "error").put("message", "リクエスト解析エラー").toString()
            }
            val tagName = req.optString("tagName", "").trim()
            val instruction = req.optString("instruction", "").trim()
            val existingPrompt = req.optString("existingPrompt", "")
            val useTagName = req.optBoolean("useTagName", tagName.isNotEmpty())
            val useExisting = req.optBoolean("useExisting", existingPrompt.isNotBlank())
            val systemPrompt = req.optString("systemPrompt", "").ifBlank { TagInstructionPolicy.DEFAULT_PROMPT }
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val provider = req.optString("provider", "")
                .ifBlank { prefs.getString("chat_cloud_provider", "GROK") ?: "GROK" }
                .uppercase(Locale.ROOT)
            val openRouterModel = req.optString("model", "")
                .ifBlank {
                    prefs.getString("chat_openrouter_model", "deepseek/deepseek-v4-flash:free")
                        ?: "deepseek/deepseek-v4-flash:free"
                }

            val userText = TagPromptStreamPolicy.userMessage(
                tagName = tagName,
                instruction = instruction,
                existingPrompt = existingPrompt,
                useTagName = useTagName,
                useExisting = useExisting
            )

            tagAiGenerateJob?.cancel()
            tagAiGenerateJob = lifecycleScope.launch(Dispatchers.IO) {
                dispatchTagAiEvent(
                    "__onPrismTagAiStream",
                    JSONObject().apply {
                        put("event", "start")
                        put("provider", provider)
                        put("model", if (provider == "OPENROUTER") openRouterModel else "grok-4-1-fast-non-reasoning")
                    }
                )
                try {
                    var lastEmitMs = 0L
                    val onDelta: (String) -> Unit = { accumulated ->
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 45L) {
                            lastEmitMs = now
                            dispatchTagAiEvent(
                                "__onPrismTagAiStream",
                                JSONObject().apply {
                                    put("event", "delta")
                                    put("text", accumulated)
                                }
                            )
                        }
                    }

                    val reply = if (provider == "OPENROUTER") {
                        val apiKey = OpenRouterManager.getActiveApiKey(this@VisualThemeActivity)
                            ?: throw IllegalStateException("OpenRouterのAPIキーが設定されていません。アプリ設定から登録してください。")
                        val result = TagPromptStreamClient.stream(
                            TagPromptStreamClient.Endpoint(
                                url = "https://openrouter.ai/api/v1/chat/completions",
                                apiKey = apiKey,
                                model = openRouterModel,
                                extraHeaders = mapOf(
                                    "HTTP-Referer" to "https://github.com/example/android-toolkits",
                                    "X-Title" to "Android Toolkits"
                                )
                            ),
                            systemPrompt = systemPrompt,
                            userText = userText,
                            imageDataUrl = null,
                            isActive = { tagAiGenerateJob?.isActive == true },
                            onDelta = onDelta
                        )
                        if (result.isNotEmpty()) {
                            OpenRouterManager.countFreeUsage(this@VisualThemeActivity, apiKey, openRouterModel)
                        }
                        result
                    } else {
                        var xaiApiKey = prefs.getString("xai_api_key", "")?.trim().orEmpty()
                        if (xaiApiKey.isNotEmpty() && !xaiApiKey.startsWith("xai-")) {
                            xaiApiKey = "xai-$xaiApiKey"
                        }
                        if (xaiApiKey.isNotEmpty()) {
                            TagPromptStreamClient.stream(
                                TagPromptStreamClient.Endpoint(
                                    url = "https://api.x.ai/v1/chat/completions",
                                    apiKey = xaiApiKey,
                                    model = "grok-4-1-fast-non-reasoning"
                                ),
                                systemPrompt = systemPrompt,
                                userText = userText,
                                imageDataUrl = null,
                                isActive = { tagAiGenerateJob?.isActive == true },
                                onDelta = onDelta
                            )
                        } else {
                            val baseUrl = prefs.getString("remote_server_url", "")?.trim().orEmpty()
                            if (baseUrl.isEmpty()) {
                                throw IllegalStateException("xAI (Grok) のAPIキーまたはリモートサーバーが未設定です。")
                            }
                            val url = URL("$baseUrl/api/generate-prompt")
                            val conn = (url.openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                setRequestProperty("Content-Type", "application/json")
                                val agentKey = prefs.getString("generation_agent_api_key", "")?.trim().orEmpty()
                                if (agentKey.isNotEmpty()) setRequestProperty("Authorization", "Bearer $agentKey")
                                connectTimeout = 30_000
                                readTimeout = 180_000
                                doOutput = true
                            }
                            val requestBody = JSONObject().apply {
                                put("tagName", if (useTagName) tagName else "")
                                put("instruction", instruction)
                                put("existingPrompt", if (useExisting) existingPrompt.trim() else "")
                                put("systemPrompt", systemPrompt)
                            }
                            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(requestBody.toString()) }
                            val resText = if (conn.responseCode == 200) {
                                JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("prompt")
                            } else {
                                ""
                            }
                            conn.disconnect()
                            resText
                        }
                    }

                    if (tagAiGenerateJob?.isActive != true) {
                        dispatchTagAiEvent("__onPrismTagAiStream", JSONObject().put("event", "cancelled"))
                    } else if (reply.isNotEmpty()) {
                        dispatchTagAiEvent(
                            "__onPrismTagAiStream",
                            JSONObject().apply {
                                put("event", "done")
                                put("text", reply)
                            }
                        )
                    } else {
                        dispatchTagAiEvent(
                            "__onPrismTagAiStream",
                            JSONObject().apply {
                                put("event", "error")
                                put("message", "AIからの応答が空でした。モデルやAPIキー設定を確認してください。")
                            }
                        )
                    }
                } catch (e: CancellationException) {
                    dispatchTagAiEvent("__onPrismTagAiStream", JSONObject().put("event", "cancelled"))
                } catch (e: Exception) {
                    Log.e("VisualTheme", "Tag AI generation failed", e)
                    dispatchTagAiEvent(
                        "__onPrismTagAiStream",
                        JSONObject().apply {
                            put("event", "error")
                            put("message", e.message ?: "AI生成に失敗しました")
                        }
                    )
                }
            }
            return JSONObject().put("status", "started").toString()
        }

        @JavascriptInterface
        fun cancelTagAiGenerate(): Boolean {
            tagAiGenerateJob?.cancel()
            tagAiGenerateJob = null
            return true
        }

        @JavascriptInterface
        fun addTagCategory(categoryName: String): Boolean {
            val clean = categoryName.trim()
            if (clean.isEmpty()) return false
            if (TagManager.categories.any { it.name == clean }) return false
            TagManager.addCategory(this@VisualThemeActivity, clean)
            return true
        }

        @JavascriptInterface
        fun deleteTagCategory(categoryName: String): Boolean {
            val clean = categoryName.trim()
            if (clean.isEmpty() || clean == "その他") return false
            if (TagManager.categories.none { it.name == clean }) return false
            TagManager.deleteCategory(this@VisualThemeActivity, clean)
            return true
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread { finish() }
        }
    }
}
