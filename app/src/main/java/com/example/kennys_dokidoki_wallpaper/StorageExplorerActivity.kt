package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.util.LruCache
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google Drive（My digital record/scripts/storage_explorer.html）から UI を同期して表示する
 * 端末ストレージエクスプローラー 兼 カスタム動画プレーヤー・簡易動画編集ホスト。
 *
 * WebView の shouldInterceptRequest 経由の <video> 再生は Android WebView で
 * 206 Partial Content / シークが失敗しやすいため、127.0.0.1 上の軽量 HTTP/1.1
 * ローカルサーバー（セッショントークン付き）から HTML / 動画 / サムネイルを配信する。
 */
class StorageExplorerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_FILE_PATH = "extra_initial_file_path"
        const val EXTRA_AUTO_OPEN_EDITOR = "extra_auto_open_editor"
        const val EXPLORER_DRIVE_FILENAME = "storage_explorer.html"

        private val PROTECTED_TOP_DIRS = setOf(
            "dcim", "download", "downloads", "pictures", "movies",
            "music", "documents", "android", "mydigitalrecord", "alarms", "notifications", "ringtones"
        )

        fun createIntent(
            context: Context,
            initialFilePath: String? = null,
            autoOpenEditor: Boolean = false
        ): Intent {
            return Intent(context, StorageExplorerActivity::class.java).apply {
                if (!initialFilePath.isNullOrBlank()) {
                    putExtra(EXTRA_INITIAL_FILE_PATH, initialFilePath)
                }
                putExtra(EXTRA_AUTO_OPEN_EDITOR, autoOpenEditor)
            }
        }

        fun cachedHtmlFile(context: Context): File {
            val dir = File(context.applicationContext.filesDir, "lunar_scripts")
            if (!dir.exists()) dir.mkdirs()
            return File(dir, EXPLORER_DRIVE_FILENAME)
        }
    }

    private lateinit var webView: WebView
    private var mediaServer: LocalMediaHttpServer? = null
    private var initialFilePath: String = ""
    private var autoOpenEditor: Boolean = false
    private var isSyncingUi = false
    @Volatile
    private var isExporting = false
    private var activeExportCancelFlag: AtomicBoolean? = null
    private var pageReady = false

    private val thumbCache = object : LruCache<String, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    private fun serverOrigin(): String {
        val srv = mediaServer ?: return ""
        return "http://127.0.0.1:${srv.port}"
    }

    private fun appUrl(): String {
        val srv = mediaServer ?: return "about:blank"
        return "http://127.0.0.1:${srv.port}/app/$EXPLORER_DRIVE_FILENAME?token=${srv.token}"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0A0E17")
        window.navigationBarColor = Color.parseColor("#0A0E17")

        initialFilePath = intent.getStringExtra(EXTRA_INITIAL_FILE_PATH).orEmpty()
        autoOpenEditor = intent.getBooleanExtra(EXTRA_AUTO_OPEN_EDITOR, false)

        mediaServer = LocalMediaHttpServer().also { it.start() }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0E17"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0E17"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            webChromeClient = object : WebChromeClient() {
                override fun getDefaultVideoPoster(): Bitmap {
                    // デフォルトの巨大な灰色再生アイコンを無効化
                    return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageReady = true
                }
            }
            addJavascriptInterface(ExplorerBridge(), "LunarExplorer")
        }

        root.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)

        val cached = cachedHtmlFile(this)
        if (cached.exists() && cached.length() > 100L) {
            webView.loadUrl(appUrl())
            // 編集中に強制リロードしないよう、バックグラウンド同期はキャッシュ更新のみ行う
            if (isDriveConfigured()) {
                syncExplorerHtmlFromDrive(silent = true, reloadIfChanged = false)
            }
        } else if (isDriveConfigured()) {
            webView.loadUrl(appUrl())
            syncExplorerHtmlFromDrive(silent = false, reloadIfChanged = true)
        } else {
            webView.loadUrl(appUrl())
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newPath = intent.getStringExtra(EXTRA_INITIAL_FILE_PATH).orEmpty()
        val newAutoEdit = intent.getBooleanExtra(EXTRA_AUTO_OPEN_EDITOR, false)
        initialFilePath = newPath
        autoOpenEditor = newAutoEdit
        if (pageReady && newPath.isNotBlank()) {
            val escaped = JSONObject.quote(newPath)
            webView.evaluateJavascript(
                "window.__openExternalVideo && window.__openExternalVideo($escaped, $newAutoEdit);",
                null
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (pageReady) {
            val hasPerm = PersistentStorageResolver.hasAllFilesAccess()
            webView.evaluateJavascript(
                "window.__onPermissionChanged && window.__onPermissionChanged($hasPerm);",
                null
            )
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isExporting) {
            activeExportCancelFlag?.set(true)
            Toast.makeText(this, "書き出しをキャンセルしています...", Toast.LENGTH_SHORT).show()
            return
        }
        webView.evaluateJavascript(
            "(function(){ return (window.__handleAndroidBack && window.__handleAndroidBack()) ? 'handled' : 'exit'; })()"
        ) { res ->
            if (res == null || !res.contains("handled")) {
                finish()
            }
        }
    }

    override fun onDestroy() {
        activeExportCancelFlag?.set(true)
        thumbCache.evictAll()
        runCatching {
            webView.stopLoading()
            webView.destroy()
        }
        runCatching { mediaServer?.stop() }
        mediaServer = null
        super.onDestroy()
    }

    private fun isDriveConfigured(): Boolean {
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(this)
        return url.isNotBlank() && token.isNotBlank() && DriveRootResolver.getRootFolderId(this) != null
    }

    /**
     * アプリ内部の認証情報（shared_prefs 等）へのパス侵入を防ぐ許可領域チェック。
     */
    private fun isAllowedFile(file: File): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return false
        val allowedRoots = buildList {
            runCatching { Environment.getExternalStorageDirectory().canonicalPath }.getOrNull()?.let { add(it) }
            runCatching { PersistentStorageResolver.sdCardBaseDir(applicationContext)?.parentFile?.canonicalPath }
                .getOrNull()?.let { add(it) }
            runCatching { getExternalFilesDir(null)?.canonicalPath }.getOrNull()?.let { add(it) }
            runCatching { File(filesDir, "unsaved_recordings").canonicalPath }.getOrNull()?.let { add(it) }
        }
        return allowedRoots.any { root ->
            canonical == root || canonical.startsWith("$root/")
        }
    }

    /**
     * 誤操作でストレージルートや主要システムフォルダを丸ごと削除しないための保護チェック。
     */
    private fun isProtectedDirectory(file: File): Boolean {
        if (!file.isDirectory) return false
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return true
        val internalRoot = runCatching { Environment.getExternalStorageDirectory().canonicalPath }.getOrNull()
        val sdRoot = runCatching { PersistentStorageResolver.sdCardBaseDir(applicationContext)?.parentFile?.canonicalPath }.getOrNull()
        if (canonical == internalRoot || canonical == sdRoot || canonical == "/" || canonical == "/storage" || canonical == "/storage/emulated") {
            return true
        }
        val parentCanonical = runCatching { file.parentFile?.canonicalPath }.getOrNull()
        if ((parentCanonical == internalRoot || parentCanonical == sdRoot) &&
            file.name.lowercase(Locale.US) in PROTECTED_TOP_DIRS
        ) {
            return true
        }
        return false
    }

    private fun readExplorerHtmlBytes(): ByteArray {
        val cached = cachedHtmlFile(this)
        return if (cached.exists() && cached.length() > 100L) {
            cached.readBytes()
        } else {
            buildBootstrapFallbackHtml().toByteArray(Charsets.UTF_8)
        }
    }

    private fun getOrBuildThumbnailBytes(file: File): ByteArray? {
        val cacheKey = "${file.absolutePath}|${file.lastModified()}"
        thumbCache.get(cacheKey)?.let { return it }

        val ext = file.extension.lowercase(Locale.US)
        val bmp: Bitmap? = runCatching {
            if (ext in setOf("mp4", "mkv", "webm", "mov", "3gp", "m4v")) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    mmr.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: mmr.getFrameAtTime(0L)
                } finally {
                    runCatching { mmr.release() }
                }
            } else if (ext in setOf("jpg", "jpeg", "png", "webp", "bmp")) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, opts)
                val maxDim = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
                val sample = (maxDim / 320).coerceAtLeast(1)
                BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                )
            } else null
        }.getOrNull() ?: return null

        val scaled = scaleBitmapDown(bmp, 320)
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        if (scaled !== bmp) scaled.recycle()
        bmp.recycle()
        val bytes = baos.toByteArray()
        thumbCache.put(cacheKey, bytes)
        return bytes
    }

    private fun scaleBitmapDown(src: Bitmap, maxEdge: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = maxOf(w, h)
        if (longest <= maxEdge) return src
        val ratio = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (w * ratio).toInt().coerceAtLeast(1),
            (h * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    /**
     * 127.0.0.1 専用・HTTP/1.1 Range (206 Partial Content) 完全準拠の軽量ローカル配信サーバー。
     * WebView の <video> 要素が確実に動画読み込み・シーク・ループ再生できるようにする。
     */
    private inner class LocalMediaHttpServer {
        val token: String = UUID.randomUUID().toString().replace("-", "")
        private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = serverSocket.localPort
        private val running = AtomicBoolean(false)
        private val executor: ExecutorService = Executors.newCachedThreadPool()
        private var acceptThread: Thread? = null

        fun start() {
            if (!running.compareAndSet(false, true)) return
            acceptThread = Thread({
                while (running.get() && !serverSocket.isClosed) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    executor.execute { handleClient(client) }
                }
            }, "LunarExplorerHttpAccept").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            running.set(false)
            runCatching { serverSocket.close() }
            runCatching { executor.shutdownNow() }
        }

        private fun handleClient(socket: Socket) {
            socket.use { s ->
                runCatching { s.soTimeout = 15_000 }
                val input = BufferedInputStream(s.getInputStream())
                val output = BufferedOutputStream(s.getOutputStream())

                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    writeSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request".toByteArray())
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                val target = parts[1]

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase(Locale.US)
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                    }
                }

                if (method == "OPTIONS") {
                    val resp = "HTTP/1.1 204 No Content\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: Range\r\n" +
                        "Connection: close\r\n\r\n"
                    output.write(resp.toByteArray(Charsets.US_ASCII))
                    output.flush()
                    return
                }

                if (method != "GET" && method != "HEAD") {
                    writeSimpleResponse(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", ByteArray(0))
                    return
                }

                val uri = Uri.parse("http://127.0.0.1$target")
                val reqToken = uri.getQueryParameter("token").orEmpty()
                if (reqToken != token) {
                    writeSimpleResponse(output, 403, "Forbidden", "text/plain; charset=utf-8", "Forbidden".toByteArray())
                    return
                }

                when (uri.path) {
                    "/app/$EXPLORER_DRIVE_FILENAME" -> {
                        val htmlBytes = readExplorerHtmlBytes()
                        writeSimpleResponse(
                            output,
                            200,
                            "OK",
                            "text/html; charset=utf-8",
                            if (method == "HEAD") ByteArray(0) else htmlBytes,
                            contentLengthOverride = htmlBytes.size.toLong()
                        )
                    }
                    "/media" -> serveMediaSocket(uri, headers["range"], method == "HEAD", output)
                    "/thumb" -> {
                        val path = uri.getQueryParameter("path").orEmpty()
                        val file = File(path)
                        if (path.isBlank() || !file.exists() || !file.isFile || !isAllowedFile(file)) {
                            writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", ByteArray(0))
                            return
                        }
                        val bytes = getOrBuildThumbnailBytes(file)
                        if (bytes == null) {
                            writeSimpleResponse(output, 404, "No Thumb", "text/plain; charset=utf-8", ByteArray(0))
                            return
                        }
                        writeSimpleResponse(
                            output,
                            200,
                            "OK",
                            "image/jpeg",
                            if (method == "HEAD") ByteArray(0) else bytes,
                            contentLengthOverride = bytes.size.toLong(),
                            extraHeaders = "Cache-Control: max-age=600\r\n"
                        )
                    }
                    else -> writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found".toByteArray())
                }
            }
        }

        private fun serveMediaSocket(
            uri: Uri,
            rangeHeader: String?,
            headOnly: Boolean,
            output: OutputStream
        ) {
            val path = uri.getQueryParameter("path").orEmpty()
            val file = File(path)
            if (path.isBlank() || !file.exists() || !file.isFile || !isAllowedFile(file)) {
                writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "File not found".toByteArray())
                return
            }

            val fileLen = file.length()
            val mime = GeminiVideoShareHelper.inferMimeType(file)

            var start = 0L
            var end = (fileLen - 1L).coerceAtLeast(0L)
            var isPartial = false

            if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
                val rangeSpec = rangeHeader.removePrefix("bytes=").substringBefore(",").trim()
                val dashIdx = rangeSpec.indexOf('-')
                if (dashIdx >= 0 && fileLen > 0L) {
                    val startStr = rangeSpec.substring(0, dashIdx).trim()
                    val endStr = rangeSpec.substring(dashIdx + 1).trim()
                    if (startStr.isEmpty() && endStr.isNotEmpty()) {
                        val suffix = endStr.toLongOrNull()
                        if (suffix != null && suffix > 0L) {
                            start = (fileLen - suffix).coerceAtLeast(0L)
                            end = fileLen - 1L
                            isPartial = true
                        }
                    } else {
                        val parsedStart = startStr.toLongOrNull()
                        if (parsedStart != null) {
                            start = parsedStart
                            end = (endStr.toLongOrNull() ?: (fileLen - 1L)).coerceAtMost(fileLen - 1L)
                            isPartial = true
                        }
                    }
                }
            }

            if (isPartial && (start < 0L || start >= fileLen || end < start)) {
                val resp = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    "Content-Range: bytes */$fileLen\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(resp.toByteArray(Charsets.US_ASCII))
                output.flush()
                return
            }

            val contentLen = if (fileLen == 0L) 0L else (end - start + 1L)
            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
            val headerBuilder = StringBuilder()
                .append(statusLine).append("\r\n")
                .append("Content-Type: ").append(mime).append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Content-Length: ").append(contentLen).append("\r\n")
                .append("Access-Control-Allow-Origin: *\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Connection: close\r\n")
            if (isPartial) {
                headerBuilder.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(fileLen).append("\r\n")
            }
            headerBuilder.append("\r\n")

            output.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
            output.flush()
            if (headOnly || contentLen <= 0L) return

            FileInputStream(file).use { fis ->
                if (start > 0L) {
                    fis.channel.position(start)
                }
                val buf = ByteArray(64 * 1024)
                var remaining = contentLen
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = fis.read(buf, 0, toRead)
                    if (n <= 0) break
                    try {
                        output.write(buf, 0, n)
                    } catch (_: Throwable) {
                        // クライアント側シークによる中断は正常
                        return
                    }
                    remaining -= n
                }
                runCatching { output.flush() }
            }
        }

        private fun writeSimpleResponse(
            output: OutputStream,
            status: Int,
            reason: String,
            contentType: String,
            body: ByteArray,
            contentLengthOverride: Long? = null,
            extraHeaders: String = "Cache-Control: no-store\r\n"
        ) {
            val len = contentLengthOverride ?: body.size.toLong()
            val headers = "HTTP/1.1 $status $reason\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: $len\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                extraHeaders +
                "Connection: close\r\n\r\n"
            output.write(headers.toByteArray(Charsets.US_ASCII))
            if (body.isNotEmpty()) {
                output.write(body)
            }
            runCatching { output.flush() }
        }

        private fun readAsciiLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            var readAny = false
            while (true) {
                val b = input.read()
                if (b == -1) return if (readAny) sb.toString() else null
                readAny = true
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
                if (sb.length > 8192) break
            }
            return sb.toString()
        }
    }

    private fun syncExplorerHtmlFromDrive(silent: Boolean, reloadIfChanged: Boolean) {
        if (isSyncingUi) return
        isSyncingUi = true
        lifecycleScope.launch {
            val resultJson = JSONObject()
            try {
                val changed = withContext(Dispatchers.IO) {
                    val app = applicationContext
                    val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
                    val rootFolderId = DriveRootResolver.getRootFolderId(app)
                        ?: throw IllegalStateException("My digital record ルートフォルダが未設定です")

                    DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                        val scriptsFolderId = DriveRootResolver.resolveOrEnsureScriptsFolderId(
                            context = app,
                            accessToken = session.accessToken,
                            rootFolderId = rootFolderId
                        ) ?: throw IllegalStateException("scripts フォルダが見つかりません")

                        val remoteFiles = GoogleDriveClient.listFolderFilesDirect(session.accessToken, scriptsFolderId)
                        val fileId = remoteFiles.entries
                            .firstOrNull { it.key.equals(EXPLORER_DRIVE_FILENAME, ignoreCase = true) }
                            ?.value
                            ?: throw IllegalStateException("Drive の scripts フォルダに $EXPLORER_DRIVE_FILENAME が見つかりません")

                        val html = GoogleDriveClient.downloadFileTextDirect(session.accessToken, fileId)
                        val localFile = cachedHtmlFile(app)
                        val prev = if (localFile.exists()) localFile.readText(Charsets.UTF_8) else ""
                        if (html != prev) {
                            localFile.writeText(html, Charsets.UTF_8)
                            true
                        } else {
                            false
                        }
                    }
                }
                resultJson.put("ok", true)
                resultJson.put("changed", changed)
                resultJson.put("reloaded", changed && reloadIfChanged)
                resultJson.put("message", if (changed) "最新UIを同期しました" else "すでに最新です")
                if (changed && reloadIfChanged) {
                    webView.loadUrl(appUrl())
                } else if (!silent) {
                    Toast.makeText(this@StorageExplorerActivity, resultJson.optString("message"), Toast.LENGTH_SHORT).show()
                }
            } catch (t: Throwable) {
                resultJson.put("ok", false)
                resultJson.put("error", t.message ?: "Drive同期エラー")
                if (!silent) {
                    Toast.makeText(this@StorageExplorerActivity, "Drive同期エラー: ${t.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                isSyncingUi = false
                val escaped = JSONObject.quote(resultJson.toString())
                webView.evaluateJavascript("window.__onDriveUiSyncResult && window.__onDriveUiSyncResult(JSON.parse($escaped));", null)
            }
        }
    }

    private fun buildFileJson(f: File): JSONObject {
        val ext = f.extension.lowercase(Locale.US)
        val isVideo = !f.isDirectory && ext in setOf("mp4", "mkv", "webm", "mov", "3gp", "m4v")
        val isImage = !f.isDirectory && ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
        return JSONObject().apply {
            put("name", f.name)
            put("path", f.absolutePath)
            put("isDir", f.isDirectory)
            put("size", if (f.isFile) f.length() else 0L)
            put("lastModified", f.lastModified())
            put("ext", ext)
            put("isVideo", isVideo)
            put("isImage", isImage)
        }
    }

    private inner class ExplorerBridge {

        @JavascriptInterface
        fun getInitialPayload(): String {
            val visualRecDir = PersistentStorageResolver.visualRecordingsDir(applicationContext)
            return JSONObject().apply {
                put("initialFilePath", initialFilePath)
                put("autoOpenEditor", autoOpenEditor)
                put("hasAllFilesAccess", PersistentStorageResolver.hasAllFilesAccess())
                put("driveConfigured", isDriveConfigured())
                put("visualRecordingsDir", visualRecDir.absolutePath)
                put("serverOrigin", serverOrigin())
                put("mediaToken", mediaServer?.token.orEmpty())
            }.toString()
        }

        @JavascriptInterface
        fun getRoots(): String {
            val arr = JSONArray()
            val added = HashSet<String>()

            fun addRoot(id: String, label: String, icon: String, dir: File?) {
                if (dir == null) return
                val abs = dir.absolutePath
                if (abs in added) return
                if (!dir.exists()) runCatching { dir.mkdirs() }
                if (dir.exists()) {
                    added.add(abs)
                    arr.put(JSONObject().apply {
                        put("id", id)
                        put("label", label)
                        put("icon", icon)
                        put("path", abs)
                    })
                }
            }

            addRoot("recordings", "録画クリップ", "🎬", PersistentStorageResolver.visualRecordingsDir(applicationContext))
            addRoot("visual", "ビジュアル保存先", "🖼️", PersistentStorageResolver.visualImagesDir(applicationContext).parentFile)
            addRoot("internal", "本体ストレージ", "📱", Environment.getExternalStorageDirectory())
            val sdBase = PersistentStorageResolver.sdCardBaseDir(applicationContext)?.parentFile
            if (sdBase != null && sdBase.exists()) {
                addRoot("sdcard", "SDカード", "💾", sdBase)
            }
            addRoot("downloads", "Downloads", "📥", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
            addRoot("dcim", "DCIM", "📷", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM))
            addRoot("movies", "Movies", "🎞️", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))
            return arr.toString()
        }

        @JavascriptInterface
        fun listDir(path: String): String {
            val target = if (path.isBlank()) {
                PersistentStorageResolver.visualRecordingsDir(applicationContext)
            } else {
                File(path)
            }
            val result = JSONObject()
            result.put("path", target.absolutePath)
            val parentFile = target.parentFile
            val canGoUp = parentFile != null && isAllowedFile(parentFile)
            result.put("parent", if (canGoUp) parentFile!!.absolutePath else "")
            val entries = JSONArray()
            if (!isAllowedFile(target)) {
                result.put("ok", false)
                result.put("error", "アクセス対象外のフォルダです")
                result.put("entries", entries)
                return result.toString()
            }
            try {
                val children = target.listFiles().orEmpty()
                    .filter { !it.name.startsWith(".lunar_") }
                    .sortedWith(
                        compareByDescending<File> { it.isDirectory }
                            .thenByDescending { it.lastModified() }
                    )
                for (child in children) {
                    entries.put(buildFileJson(child))
                }
                result.put("ok", true)
            } catch (t: Throwable) {
                result.put("ok", false)
                result.put("error", t.message ?: "読み取りエラー")
            }
            result.put("entries", entries)
            return result.toString()
        }

        @JavascriptInterface
        fun getFileInfo(path: String): String {
            val f = File(path)
            if (!f.exists() || !isAllowedFile(f)) return JSONObject().put("ok", false).toString()
            return buildFileJson(f).put("ok", true).toString()
        }

        @JavascriptInterface
        fun deleteFile(path: String): String {
            val f = File(path)
            val res = JSONObject()
            if (!f.exists() || !isAllowedFile(f)) {
                res.put("ok", false).put("error", "対象ファイルにアクセスできません")
                return res.toString()
            }
            if (isProtectedDirectory(f)) {
                res.put("ok", false).put("error", "システム保護フォルダは削除できません")
                return res.toString()
            }
            val ok = runCatching {
                if (f.isDirectory) f.deleteRecursively() else f.delete()
            }.getOrDefault(false)
            res.put("ok", ok)
            if (!ok) res.put("error", "削除できませんでした")
            return res.toString()
        }

        @JavascriptInterface
        fun renameFile(path: String, newName: String): String {
            val f = File(path)
            val clean = newName.trim().replace("/", "_").replace("\\", "_")
            val res = JSONObject()
            if (!f.exists() || !isAllowedFile(f) || clean.isBlank() || clean == "." || clean == "..") {
                res.put("ok", false).put("error", "無効なファイル名です")
                return res.toString()
            }
            val dst = File(f.parentFile, clean)
            if (dst.exists()) {
                res.put("ok", false).put("error", "同じ名前のファイルが既に存在します")
                return res.toString()
            }
            val ok = runCatching { f.renameTo(dst) }.getOrDefault(false)
            res.put("ok", ok)
            if (ok) res.put("newPath", dst.absolutePath) else res.put("error", "名前変更に失敗しました")
            return res.toString()
        }

        @JavascriptInterface
        fun shareToGemini(path: String) {
            runOnUiThread {
                val f = File(path)
                if (isAllowedFile(f)) {
                    GeminiVideoShareHelper.shareToGemini(this@StorageExplorerActivity, f)
                }
            }
        }

        @JavascriptInterface
        fun shareFile(path: String) {
            runOnUiThread {
                val f = File(path)
                if (isAllowedFile(f)) {
                    GeminiVideoShareHelper.shareWithChooser(this@StorageExplorerActivity, f)
                }
            }
        }

        @JavascriptInterface
        fun requestAllFilesPermission() {
            runOnUiThread {
                runCatching {
                    startActivity(PersistentStorageResolver.createAllFilesPermissionIntent(this@StorageExplorerActivity))
                }
            }
        }

        @JavascriptInterface
        fun syncExplorerUiFromDrive() {
            runOnUiThread {
                syncExplorerHtmlFromDrive(silent = false, reloadIfChanged = true)
            }
        }

        @JavascriptInterface
        fun reloadExplorerUi() {
            runOnUiThread {
                webView.loadUrl(appUrl())
            }
        }

        @JavascriptInterface
        fun cancelExport() {
            activeExportCancelFlag?.set(true)
        }

        @JavascriptInterface
        fun exportEditedVideo(
            path: String,
            startMs: Double,
            endMs: Double,
            aspectRatio: String,
            offsetRatio: Double,
            overwrite: Boolean
        ) {
            if (isExporting) {
                runOnUiThread {
                    Toast.makeText(this@StorageExplorerActivity, "別の書き出し処理を実行中です", Toast.LENGTH_SHORT).show()
                }
                return
            }
            val inputFile = File(path)
            if (!inputFile.exists() || !isAllowedFile(inputFile)) {
                runOnUiThread {
                    Toast.makeText(this@StorageExplorerActivity, "元動画にアクセスできません", Toast.LENGTH_SHORT).show()
                }
                return
            }
            isExporting = true
            val cancelFlag = AtomicBoolean(false)
            activeExportCancelFlag = cancelFlag

            lifecycleScope.launch {
                val resJson = JSONObject()
                try {
                    val result = withContext(Dispatchers.IO) {
                        LunarVideoEditorEngine.processVideo(
                            context = applicationContext,
                            inputFile = inputFile,
                            startMs = startMs.toLong().coerceAtLeast(0L),
                            endMs = endMs.toLong().coerceAtLeast(0L),
                            aspectRatio = aspectRatio,
                            offsetRatio = offsetRatio.toFloat().coerceIn(-1f, 1f),
                            overwrite = overwrite,
                            cancelFlag = cancelFlag
                        ) { pct, label ->
                            runOnUiThread {
                                val safeLabel = JSONObject.quote(label)
                                webView.evaluateJavascript(
                                    "window.__onExportProgress && window.__onExportProgress($pct, $safeLabel);",
                                    null
                                )
                            }
                        }
                    }
                    resJson.put("ok", true)
                    resJson.put("outputPath", result.outputFile.absolutePath)
                    resJson.put("outputName", result.outputFile.name)
                    resJson.put("size", result.outputFile.length())
                    resJson.put("width", result.width)
                    resJson.put("height", result.height)
                    resJson.put("durationMs", result.durationMs)
                    resJson.put("lossless", result.wasLosslessTrim)
                    resJson.put("audioDropped", result.audioDropped)
                } catch (c: CancellationException) {
                    resJson.put("ok", false)
                    resJson.put("cancelled", true)
                    resJson.put("error", "書き出しをキャンセルしました")
                } catch (t: Throwable) {
                    resJson.put("ok", false)
                    resJson.put("error", t.message ?: t.javaClass.simpleName)
                } finally {
                    isExporting = false
                    activeExportCancelFlag = null
                    val escaped = JSONObject.quote(resJson.toString())
                    webView.evaluateJavascript(
                        "window.__onExportDone && window.__onExportDone(JSON.parse($escaped));",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun showToast(msg: String) {
            runOnUiThread {
                Toast.makeText(this@StorageExplorerActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun closeExplorer() {
            runOnUiThread { finish() }
        }
    }

    private fun buildBootstrapFallbackHtml(): String = """
        <!DOCTYPE html>
        <html lang="ja">
        <head>
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no" />
          <title>Lunar Storage Explorer</title>
          <style>
            body { margin:0; font-family: system-ui, sans-serif; background:#0A0E17; color:#E2E8F0; display:flex; align-items:center; justify-content:center; min-height:100vh; padding:24px; box-sizing:border-box; }
            .card { max-width:360px; width:100%; background:#141B2D; border:1px solid #2A3654; border-radius:18px; padding:22px; text-align:center; }
            h2 { margin:0 0 8px; font-size:18px; color:#F8FAFC; }
            p { margin:0 0 18px; font-size:13px; color:#94A3B8; line-height:1.6; }
            button { width:100%; padding:13px; border:none; border-radius:12px; font-size:14px; font-weight:700; background:#2563EB; color:#FFF; cursor:pointer; }
          </style>
        </head>
        <body>
          <div class="card">
            <h2>ストレージエクスプローラー</h2>
            <p>Google Drive（My digital record/scripts/storage_explorer.html）から最新UIを取得しています...</p>
            <button onclick="window.LunarExplorer && LunarExplorer.syncExplorerUiFromDrive()">Driveから再同期</button>
          </div>
        </body>
        </html>
    """.trimIndent()
}
