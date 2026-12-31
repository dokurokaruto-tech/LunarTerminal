package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.Dialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean
import com.bumptech.glide.Glide
import android.content.pm.PackageInstaller
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Switch
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal data class LunarReleaseInfo(
    val tagName: String,
    val title: String,
    val releaseNotes: String,
    val publishedAt: String,
    val releasePageUrl: String,
    val apkName: String?,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long,
    val remoteBuildCode: Long?
)

internal data class GasStatusSnapshot(
    val latestRun: CloudBuildRunInfo?,
    val latestRelease: LunarReleaseInfo?,
    val buildErrorLog: String? = null
)

internal data class GasBuildTriggerResult(
    val ok: Boolean,
    val message: String,
    val changedCount: Int = 0,
    val changedFiles: List<String> = emptyList(),
    val supportsStatusProxy: Boolean = false,
    val statusSnapshot: GasStatusSnapshot? = null
)

internal data class CloudBuildRunInfo(
    val status: String,      // queued, in_progress, completed
    val conclusion: String,  // success, failure, cancelled, ""
    val htmlUrl: String
) {
    val isActive: Boolean
        get() = status.equals("in_progress", ignoreCase = true) ||
            status.equals("queued", ignoreCase = true) ||
            status.equals("waiting", ignoreCase = true) ||
            status.equals("pending", ignoreCase = true) ||
            status.equals("requested", ignoreCase = true)
}

/**
 * LunarTerminal のアプリ内ワンタップ更新センター。
 * 確認ボタンを押すとバックグラウンドで「ドライブ変更の反映 → クラウドビルド監視（時間制限付き自動ポーリング）→ 最新APK通知」まで実行します。
 */
/**
 * PackageInstaller セッションコミット結果を受け取り、
 * OS の更新確認画面を安全に開くレシーバー（One UI での自己上書き詰まり対策）。
 */
class LunarUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val started = runCatching {
                        context.startActivity(confirmIntent)
                        true
                    }.getOrDefault(false)
                    // バックグラウンド起動制限（Android 10+ BAL）で弾かれた場合でも通知から確実に開けるようにする
                    if (!started) {
                        LunarTerminalUpdater.postInstallConfirmNotification(context, confirmIntent)
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Toast.makeText(context, "LunarTerminal のアップデートが完了しました", Toast.LENGTH_SHORT).show()
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                // ユーザーキャンセル時は静かに終了
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                Toast.makeText(
                    context,
                    if (msg.isNotBlank()) "インストール失敗: $msg" else "インストールを完了できませんでした (code=$status)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

internal object LunarTerminalUpdater {

    const val EXTRA_OPEN_UPDATE_CENTER = "extra_open_lunar_update_center"

    private const val GITHUB_OWNER = "dokurokaruto-tech"
    private const val GITHUB_REPO = "LunarTerminal"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val BUILD_ERROR_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/tags/build-error-latest"
    private const val LATEST_RUNS_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/actions/workflows/build-apk.yml/runs?per_page=1"
    private const val ACTIONS_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/actions"
    private const val ACTIONS_BUILD_WORKFLOW_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/actions/workflows/build-apk.yml"
    private const val RELEASES_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

    private const val PREFS_NAME = "lunar_terminal_updater_prefs"
    private const val KEY_GAS_TRIGGER_URL = "gas_sync_trigger_url"
    private const val KEY_GAS_PROXY_CONFIRMED_URL = "gas_status_proxy_confirmed_url"
    private const val KEY_TOAST_ALERTS_ENABLED = "toast_alerts_enabled_v1"
    private const val KEY_CACHED_RELEASE_ETAG = "cached_release_etag"
    private const val KEY_CACHED_RELEASE_JSON = "cached_release_json"
    private const val KEY_CACHED_RUNS_ETAG = "cached_runs_etag"
    private const val KEY_CACHED_RUNS_JSON = "cached_runs_json"
    private const val APK_CACHE_DIR = "apk_updates"

    private const val NOTIF_CHANNEL_ID = "lunar_terminal_updates"
    private const val NOTIF_ID_READY = 9041

    private const val POLL_INITIAL_WARMUP_MS = 60_000L
    private const val POLL_INITIAL_INTERVAL_MS = 30_000L
    private const val POLL_INTERVAL_MS = 5_000L
    private const val RELEASES_LATEST_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"

    @Volatile private var cachedAppContext: Context? = null
    @Volatile private var cacheLoadedFromPrefs: Boolean = false
    @Volatile private var gasSupportsStatusProxy: Boolean = false
    @Volatile private var cachedReleaseEtag: String? = null
    @Volatile private var cachedReleaseInfo: LunarReleaseInfo? = null
    @Volatile private var cachedRunsEtag: String? = null
    @Volatile private var cachedRunsInfo: CloudBuildRunInfo? = null
    @Volatile private var activeDownloadConnection: HttpURLConnection? = null
    private const val MAX_POLL_DURATION_MS = 6 * 60 * 1000L // 最大6分間バックグラウンドで完成を自動監視

    // Apple Music 風の温かみのあるダークパレット
    private const val COLOR_BG = 0xFF0A0A0D.toInt()
    private const val COLOR_CARD = 0xFF17171B.toInt()
    private const val COLOR_CARD_HERO_TOP = 0xFF2B141C.toInt()
    private const val COLOR_CARD_HERO_MID = 0xFF19141A.toInt()
    private const val COLOR_ELEVATED = 0xFF26262C.toInt()
    private const val COLOR_BORDER = 0x22FFFFFF
    private const val COLOR_TRACK = 0xFF2C2C32.toInt()
    private const val COLOR_TEXT_PRIMARY = 0xFFFAFAFC.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFFA1A1AA.toInt()
    private const val COLOR_TEXT_MUTED = 0xFF71717A.toInt()
    private const val COLOR_ACCENT = 0xFFFA2D48.toInt()      // Apple Music Rose Red
    private const val COLOR_ACCENT_SOFT = 0xFFFF6482.toInt()
    private const val COLOR_ACCENT_TINT = 0x2AFA2D48
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_DANGER = 0xFFFF453A.toInt()

    private val BUILD_CODE_REGEX = Regex("""-b(\d+)""", RegexOption.IGNORE_CASE)

    private enum class StepState {
        WAITING,
        RUNNING,
        BUILDING,
        DONE,
        ERROR
    }

    private data class UpdaterUiState(
        val heroTitle: String = "Preparing Update Check",
        val heroSubtitle: String = "Tap the button to check Drive changes and wait for the latest build in the background.",
        val progress: Int = 0,
        val progressIndeterminate: Boolean = false,
        val progressLabel: String = "Idle",
        val primaryLabel: String = "Check for Updates",
        val primaryAccent: Boolean = true,
        val busy: Boolean = false,
        val polling: Boolean = false,
        val manualChecking: Boolean = false,
        val downloading: Boolean = false,
        val step1State: StepState = StepState.WAITING,
        val step1Detail: String = "Checks Google Drive for new updates",
        val step2State: StepState = StepState.WAITING,
        val step2Detail: String = "Checks whether a new app build is running",
        val step3State: StepState = StepState.WAITING,
        val step3Detail: String = "Checks for the latest downloadable APK",
        val latestRelease: LunarReleaseInfo? = null,
        val downloadedApkFile: File? = null,
        val buildErrorLog: String? = null
    )

    // 画面を閉じても継続するアプリ共有スコープ＆状態
    private val updaterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var backgroundJob: Job? = null
    private val manualPollWakeup = AtomicBoolean(false)
    private var uiState = UpdaterUiState()
    private var stateListener: ((UpdaterUiState) -> Unit)? = null

    private fun updateState(transform: (UpdaterUiState) -> UpdaterUiState) {
        uiState = transform(uiState)
        stateListener?.invoke(uiState)
    }

    fun getCurrentVersionInfo(context: Context): Pair<String, Long> {
        return runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            }
            val name = info.versionName.orEmpty().ifBlank { "1.0" }
            val code = PackageInfoCompat.getLongVersionCode(info)
            name to code
        }.getOrDefault("1.0" to 1L)
    }

    fun getSavedGasTriggerUrl(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GAS_TRIGGER_URL, "")
            .orEmpty()
            .trim()
    }

    fun isToastAlertsEnabled(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TOAST_ALERTS_ENABLED, true)
    }

    fun setToastAlertsEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TOAST_ALERTS_ENABLED, enabled)
            .apply()
    }

    fun saveGasTriggerUrl(context: Context, url: String) {
        cachedAppContext = context.applicationContext
        gasSupportsStatusProxy = false
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GAS_TRIGGER_URL, url.trim())
            .remove(KEY_GAS_PROXY_CONFIRMED_URL)
            .apply()
    }

    private fun persistGasProxySupport(url: String, supported: Boolean) {
        gasSupportsStatusProxy = supported
        val ctx = cachedAppContext ?: return
        runCatching {
            val editor = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            if (supported && url.isNotBlank()) {
                editor.putString(KEY_GAS_PROXY_CONFIRMED_URL, url.trim())
            } else {
                editor.remove(KEY_GAS_PROXY_CONFIRMED_URL)
            }
            editor.apply()
        }
    }

    private fun ensureCacheLoaded(context: Context) {
        cachedAppContext = context.applicationContext
        if (cacheLoadedFromPrefs) return
        synchronized(this) {
            if (cacheLoadedFromPrefs) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedGasUrl = prefs.getString(KEY_GAS_TRIGGER_URL, "").orEmpty().trim()
            val confirmedProxyUrl = prefs.getString(KEY_GAS_PROXY_CONFIRMED_URL, "").orEmpty().trim()
            gasSupportsStatusProxy = savedGasUrl.isNotBlank() && savedGasUrl == confirmedProxyUrl
            cachedReleaseEtag = prefs.getString(KEY_CACHED_RELEASE_ETAG, null)?.takeIf { it.isNotBlank() }
            cachedRunsEtag = prefs.getString(KEY_CACHED_RUNS_ETAG, null)?.takeIf { it.isNotBlank() }
            prefs.getString(KEY_CACHED_RELEASE_JSON, null)?.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { parseReleaseInfoFromCacheJson(JSONObject(raw)) }.getOrNull()?.let {
                    cachedReleaseInfo = it
                }
            }
            prefs.getString(KEY_CACHED_RUNS_JSON, null)?.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { parseBuildRunFromCacheJson(JSONObject(raw)) }.getOrNull()?.let {
                    cachedRunsInfo = it
                }
            }
            cacheLoadedFromPrefs = true
        }
    }

    private fun persistReleaseCache(etag: String?, info: LunarReleaseInfo?) {
        if (!etag.isNullOrBlank()) {
            cachedReleaseEtag = etag
        }
        if (info != null) {
            cachedReleaseInfo = info
        }
        val ctx = cachedAppContext ?: return
        runCatching {
            val editor = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            if (!etag.isNullOrBlank()) {
                editor.putString(KEY_CACHED_RELEASE_ETAG, etag)
            }
            if (info != null) {
                val obj = JSONObject().apply {
                    put("tagName", info.tagName)
                    put("title", info.title)
                    put("releaseNotes", info.releaseNotes)
                    put("publishedAt", info.publishedAt)
                    put("releasePageUrl", info.releasePageUrl)
                    put("apkName", info.apkName ?: "")
                    put("apkDownloadUrl", info.apkDownloadUrl ?: "")
                    put("apkSizeBytes", info.apkSizeBytes)
                }
                editor.putString(KEY_CACHED_RELEASE_JSON, obj.toString())
            }
            editor.apply()
        }
    }

    private fun persistRunsCache(etag: String?, info: CloudBuildRunInfo?) {
        if (!etag.isNullOrBlank()) {
            cachedRunsEtag = etag
        }
        if (info != null) {
            cachedRunsInfo = info
        }
        val ctx = cachedAppContext ?: return
        runCatching {
            val editor = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            if (!etag.isNullOrBlank()) {
                editor.putString(KEY_CACHED_RUNS_ETAG, etag)
            }
            if (info != null) {
                val obj = JSONObject().apply {
                    put("status", info.status)
                    put("conclusion", info.conclusion)
                    put("htmlUrl", info.htmlUrl)
                }
                editor.putString(KEY_CACHED_RUNS_JSON, obj.toString())
            }
            editor.apply()
        }
    }

    private fun JSONObject.optNonNullString(key: String, fallback: String = ""): String {
        if (isNull(key)) return fallback
        return optString(key, fallback)
    }

    private fun parseReleaseInfoFromCacheJson(obj: JSONObject): LunarReleaseInfo? {
        val tagName = obj.optNonNullString("tagName").trim()
        if (tagName.isEmpty()) return null
        val apkName = obj.optNonNullString("apkName").trim().takeIf { it.isNotEmpty() }
        val apkDownloadUrl = obj.optNonNullString("apkDownloadUrl").trim().takeIf { it.isNotEmpty() }
        return LunarReleaseInfo(
            tagName = tagName,
            title = obj.optNonNullString("title").trim().ifEmpty { tagName },
            releaseNotes = obj.optNonNullString("releaseNotes").trim(),
            publishedAt = obj.optNonNullString("publishedAt").trim(),
            releasePageUrl = obj.optNonNullString("releasePageUrl", RELEASES_WEB_URL).trim().ifEmpty { RELEASES_WEB_URL },
            apkName = apkName,
            apkDownloadUrl = apkDownloadUrl,
            apkSizeBytes = obj.optLong("apkSizeBytes", 0L),
            remoteBuildCode = parseBuildCode(tagName, apkName)
        )
    }

    private fun parseBuildRunFromCacheJson(obj: JSONObject): CloudBuildRunInfo? {
        val status = obj.optNonNullString("status").trim()
        val conclusion = obj.optNonNullString("conclusion").trim()
        if (status.isEmpty() && conclusion.isEmpty()) return null
        return CloudBuildRunInfo(
            status = status,
            conclusion = conclusion,
            htmlUrl = obj.optNonNullString("htmlUrl", ACTIONS_WEB_URL).trim().ifEmpty { ACTIONS_WEB_URL }
        )
    }

    private fun appendQueryParams(rawUrl: String, params: List<Pair<String, String>>): String {
        var out = rawUrl.trim()
        for ((k, v) in params) {
            if (out.contains("$k=", ignoreCase = true)) continue
            out += if (out.contains("?")) "&$k=$v" else "?$k=$v"
        }
        return out
    }

    internal fun parseBuildCode(tagName: String?, apkName: String?): Long? {
        val fromTag = tagName?.let { BUILD_CODE_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull() }
        if (fromTag != null) {
            return fromTag
        }
        return apkName?.let { BUILD_CODE_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull() }
    }

    internal fun isRemoteNewer(localBuildCode: Long, remoteBuildCode: Long?): Boolean {
        return remoteBuildCode != null && remoteBuildCode > localBuildCode
    }

    suspend fun fetchLatestRelease(): Result<LunarReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = openHttp(
                LATEST_RELEASE_API,
                acceptHeader = "application/vnd.github+json",
                ifNoneMatch = cachedReleaseEtag
            )
            val code = conn.responseCode
            if (code == 304) {
                conn.disconnect()
                cachedReleaseInfo?.let { return@runCatching it }
            }
            if (code == 403 || code == 429) {
                conn.disconnect()
                // GitHub API の未認証レート制限(60回/時)に当たった場合は通常Webリダイレクトで取得
                return@runCatching fetchLatestReleaseViaWebRedirect()
            }
            val newEtag = conn.getHeaderField("ETag")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                throw IllegalStateException("Failed to fetch latest release info (HTTP $code)")
            }
            val obj = JSONObject(body)
            val tagName = obj.optString("tag_name", "").trim()
            val title = obj.optString("name", "").trim().ifEmpty { tagName }
            val notes = obj.optString("body", "").trim()
            val publishedAt = obj.optString("published_at", "").trim()
            val pageUrl = obj.optString("html_url", RELEASES_WEB_URL).trim().ifEmpty { RELEASES_WEB_URL }

            var apkName: String? = null
            var apkUrl: String? = null
            var apkSize = 0L
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (name.lowercase(Locale.US).endsWith(".apk")) {
                        apkName = name
                        apkUrl = asset.optString("browser_download_url", "").takeIf { it.isNotBlank() }
                        apkSize = asset.optLong("size", 0L)
                        break
                    }
                }
            }
            val info = LunarReleaseInfo(
                tagName = tagName,
                title = title,
                releaseNotes = notes,
                publishedAt = publishedAt,
                releasePageUrl = pageUrl,
                apkName = apkName,
                apkDownloadUrl = apkUrl,
                apkSizeBytes = apkSize,
                remoteBuildCode = parseBuildCode(tagName, apkName)
            )
            persistReleaseCache(newEtag, info)
            info
        }
    }

    private fun fetchLatestReleaseViaWebRedirect(): LunarReleaseInfo {
        val conn = (URL(RELEASES_LATEST_WEB_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "LunarTerminal-Android")
        }
        val code = conn.responseCode
        val location = conn.getHeaderField("Location").orEmpty()
        conn.disconnect()
        if (code !in 300..399 || !location.contains("/releases/tag/")) {
            throw IllegalStateException("Fallback fetch failed during GitHub API rate limit (HTTP $code)")
        }
        val tagName = location.substringAfter("/releases/tag/").substringBefore("?").trim()
        val buildCode = parseBuildCode(tagName, null)
        val apkName = "LunarTerminal-$tagName.apk"
        val apkUrl = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/download/$tagName/$apkName"
        val info = LunarReleaseInfo(
            tagName = tagName,
            title = if (buildCode != null) "LunarTerminal ${tagName.substringBefore("-b")} (build $buildCode)" else "LunarTerminal $tagName",
            releaseNotes = "Detected latest tag from GitHub releases page (API rate-limit fallback)",
            publishedAt = "",
            releasePageUrl = location,
            apkName = apkName,
            apkDownloadUrl = apkUrl,
            apkSizeBytes = 0L,
            remoteBuildCode = buildCode
        )
        persistReleaseCache(null, info)
        return info
    }

    suspend fun fetchLatestCloudBuildRun(): Result<CloudBuildRunInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = openHttp(
                LATEST_RUNS_API,
                acceptHeader = "application/vnd.github+json",
                ifNoneMatch = cachedRunsEtag
            )
            val code = conn.responseCode
            if (code == 304) {
                conn.disconnect()
                return@runCatching cachedRunsInfo
            }
            if (code == 403 || code == 429) {
                conn.disconnect()
                // GitHub API の未認証レート制限(60回/時)に当たった場合は Actions Web ページから取得
                val fallback = fetchLatestCloudBuildRunViaWebHtml()
                if (fallback != null) {
                    persistRunsCache(null, fallback)
                    return@runCatching fallback
                }
                throw IllegalStateException("GitHub API rate-limited and HTML fallback unavailable (HTTP $code)")
            }
            val newEtag = conn.getHeaderField("ETag")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                val fallback = runCatching { fetchLatestCloudBuildRunViaWebHtml() }.getOrNull()
                if (fallback != null) {
                    persistRunsCache(null, fallback)
                    return@runCatching fallback
                }
                throw IllegalStateException("Failed to fetch build status (HTTP $code)")
            }
            val runs = JSONObject(body).optJSONArray("workflow_runs")
            val info = if (runs == null || runs.length() == 0) {
                null
            } else {
                val latest = runs.optJSONObject(0) ?: return@runCatching null
                CloudBuildRunInfo(
                    status = latest.optString("status", ""),
                    conclusion = latest.optString("conclusion", ""),
                    htmlUrl = latest.optString("html_url", ACTIONS_WEB_URL).ifBlank { ACTIONS_WEB_URL }
                )
            }
            persistRunsCache(newEtag, info)
            info
        }
    }

    private fun fetchLatestCloudBuildRunViaWebHtml(): CloudBuildRunInfo? {
        val conn = openHttp(
            ACTIONS_BUILD_WORKFLOW_WEB_URL,
            acceptHeader = "text/html,application/xhtml+xml",
            readTimeoutMs = 20_000
        )
        return try {
            val code = conn.responseCode
            if (code !in 200..299) return null
            val html = conn.inputStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            parseLatestCloudBuildRunFromActionsHtml(html)
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseLatestCloudBuildRunFromActionsHtml(html: String): CloudBuildRunInfo? {
        if (html.isBlank()) return null

        fun normalizeRunStatus(raw: String): String {
            val clean = raw.trim().removePrefix("WORKFLOW_RUN_STATUS_").lowercase(Locale.US)
            return if (clean == "null" || clean == "none") "" else clean
        }

        fun normalizeRunConclusion(raw: String): String {
            val clean = raw.trim().removePrefix("WORKFLOW_RUN_CONCLUSION_").lowercase(Locale.US)
            return if (clean == "null" || clean == "none") "" else clean
        }

        // 1. GitHub Actions SSR ページ内の react-app.embeddedData JSON から最新ワークフロー実行を取得
        val scriptRegex = Regex(
            """<script[^>]*data-target="react-app\.embeddedData"[^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        for (match in scriptRegex.findAll(html)) {
            val jsonStr = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (!jsonStr.contains("workflowRuns")) continue
            val parsed = runCatching { JSONObject(jsonStr) }.getOrNull() ?: continue
            val runs = parsed.optJSONObject("payload")
                ?.optJSONObject("allWorkflowRunsRoute")
                ?.optJSONArray("workflowRuns")
                ?: continue
            if (runs.length() == 0) continue
            val top = runs.optJSONObject(0) ?: continue
            val stateObj = top.optJSONObject("state")
            val status = normalizeRunStatus(stateObj?.optString("status", "").orEmpty())
            val conclusion = normalizeRunConclusion(stateObj?.optString("conclusion", "").orEmpty())
            val runUrl = top.optString("runUrl", ACTIONS_WEB_URL).trim().ifEmpty { ACTIONS_WEB_URL }
            if (status.isNotEmpty() || conclusion.isNotEmpty()) {
                return CloudBuildRunInfo(
                    status = status,
                    conclusion = conclusion,
                    htmlUrl = runUrl
                )
            }
        }

        // 2. フォールバック正規表現（マークアップ構造が変わった場合の保険）
        val statusMatch = Regex("\"status\"\\s*:\\s*\"WORKFLOW_RUN_STATUS_([A-Z_]+)\"").find(html)
        val conclusionMatch = Regex("\"conclusion\"\\s*:\\s*\"WORKFLOW_RUN_CONCLUSION_([A-Z_]+)\"").find(html)
        val urlMatch = Regex("\"runUrl\"\\s*:\\s*\"(https://github\\.com/[^\"]+/actions/runs/\\d+)\"").find(html)
        if (statusMatch != null) {
            val status = normalizeRunStatus(statusMatch.groupValues[1])
            val conclusion = normalizeRunConclusion(conclusionMatch?.groupValues?.getOrNull(1).orEmpty())
            val runUrl = urlMatch?.groupValues?.getOrNull(1)?.ifBlank { ACTIONS_WEB_URL } ?: ACTIONS_WEB_URL
            return CloudBuildRunInfo(
                status = status,
                conclusion = conclusion,
                htmlUrl = runUrl
            )
        }
        return null
    }

    private fun parseGasStatusSnapshot(obj: JSONObject): GasStatusSnapshot? {
        val runObj = obj.optJSONObject("latestRun")
        val latestRun = runObj?.let { parseBuildRunFromCacheJson(it) }
        val relObj = obj.optJSONObject("latestRelease")
        val latestRelease = relObj?.let { parseReleaseInfoFromCacheJson(it) }
        val errLog = obj.optNonNullString("buildErrorLog").trim().takeIf { it.isNotEmpty() }
        if (latestRun == null && latestRelease == null && errLog == null) {
            return null
        }
        return GasStatusSnapshot(
            latestRun = latestRun,
            latestRelease = latestRelease,
            buildErrorLog = errLog
        )
    }

    suspend fun fetchGasStatusSnapshot(
        rawUrl: String,
        includeErrorLog: Boolean = false
    ): GasStatusSnapshot? = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        if (clean.isEmpty() || !gasSupportsStatusProxy) {
            return@withContext null
        }
        val params = buildList {
            add("action" to "status")
            add("format" to "json")
            if (includeErrorLog) {
                add("includeErrorLog" to "1")
            }
        }
        val targetUrl = appendQueryParams(clean, params)
        runCatching {
            val conn = openHttpFollowingRedirects(targetUrl, acceptHeader = "application/json", readTimeoutMs = 30_000)
            try {
                val code = conn.responseCode
                if (code !in 200..299) return@runCatching null
                val body = conn.inputStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val parsed = JSONObject(body)
                if (!parsed.optString("kind", "").equals("status", ignoreCase = true)) {
                    // 未更新の旧GASスクリプトだった場合、プロキシ呼び出しを永続的に無効化
                    persistGasProxySupport(clean, false)
                    return@runCatching null
                }
                persistGasProxySupport(clean, true)
                if (!parsed.optBoolean("ok", false)) return@runCatching null
                val snapshot = parseGasStatusSnapshot(parsed) ?: return@runCatching null
                snapshot.latestRun?.let { persistRunsCache(null, it) }
                snapshot.latestRelease?.let { persistReleaseCache(null, it) }
                snapshot
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    suspend fun fetchLatestBuildErrorLog(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = openHttp(BUILD_ERROR_RELEASE_API, acceptHeader = "application/vnd.github+json")
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(body).optString("body", "").trim().takeIf { it.isNotBlank() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private const val COPY_WARN_CHAR_THRESHOLD = 20_000
    private const val COPY_SHORT_HEAD_CHARS = 4_000
    private const val COPY_SHORT_TAIL_CHARS = 4_000

    private fun buildShortenedLog(raw: String): String {
        val maxKeep = COPY_SHORT_HEAD_CHARS + COPY_SHORT_TAIL_CHARS
        if (raw.length <= maxKeep) {
            return raw
        }
        val omitted = raw.length - maxKeep
        return buildString {
            append(raw.take(COPY_SHORT_HEAD_CHARS))
            appendLine()
            appendLine("... (omitted ${omitted} characters) ...")
            append(raw.takeLast(COPY_SHORT_TAIL_CHARS))
        }
    }

    private fun formatBuildErrorForGemini(body: String): String = buildString {
        appendLine("Fix this issue")
        appendLine()
        appendLine("```")
        appendLine(body)
        appendLine("```")
    }

    private fun copyTextForGemini(context: Context, label: String, text: String, toastMessage: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val ok = runCatching {
            cm?.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
        if (ok) {
            Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "Text is too large to copy (try the shortened copy option)", Toast.LENGTH_LONG).show()
        }
    }

    private fun copyBuildErrorWithLengthGuard(context: Context, raw: String) {
        val fullFormatted = formatBuildErrorForGemini(raw)
        if (fullFormatted.length <= COPY_WARN_CHAR_THRESHOLD) {
            copyTextForGemini(
                context = context,
                label = "LunarBuildError",
                text = fullFormatted,
                toastMessage = "Copied full build error log (${fullFormatted.length} chars)"
            )
            return
        }
        val shortFormatted = formatBuildErrorForGemini(buildShortenedLog(raw))
        val msgView = TextView(context).apply {
            text = "This error log is ${fullFormatted.length} characters long.\n" +
                "Very long logs may lag or get truncated when pasted into chat.\n\n" +
                "How would you like to copy it?"
            textSize = 14f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
        }
        AppleMusicSettingsUi.showPopup(
            context = context,
            title = "Log Text Is Very Long",
            contentView = msgView,
            positiveLabel = "Copy All (${fullFormatted.length})",
            neutralLabel = "Short (${shortFormatted.length})",
            negativeLabel = "Cancel",
            onNeutral = { dlg ->
                dlg.dismiss()
                copyTextForGemini(
                    context = context,
                    label = "LunarBuildError",
                    text = shortFormatted,
                    toastMessage = "Copied shortened build error log (${shortFormatted.length} chars)"
                )
            },
            onPositive = {
                copyTextForGemini(
                    context = context,
                    label = "LunarBuildError",
                    text = fullFormatted,
                    toastMessage = "Copied full build error log (${fullFormatted.length} chars)"
                )
            }
        )
    }

    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        apkFileName: String,
        expectedSize: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheDir = File(context.applicationContext.cacheDir, APK_CACHE_DIR)
            cacheDir.mkdirs()
            cacheDir.listFiles()?.forEach { old ->
                if (old.isFile && old.name != apkFileName) {
                    old.delete()
                }
            }
            val safeName = apkFileName.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").ifBlank { "LunarTerminal-update.apk" }
            val destFile = File(cacheDir, safeName)
            val tmpFile = File(cacheDir, "$safeName.part")

            coroutineContext.ensureActive()
            val conn = openHttpFollowingRedirects(downloadUrl, acceptHeader = "application/octet-stream")
            activeDownloadConnection = conn
            try {
                coroutineContext.ensureActive()
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Download failed (HTTP $code)")
                }
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
                var received = 0L
                var lastReportMs = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buf)
                            if (read <= 0) {
                                break
                            }
                            output.write(buf, 0, read)
                            received += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 100L) {
                                lastReportMs = now
                                onProgress(received, total)
                            }
                        }
                        output.flush()
                    }
                }
                coroutineContext.ensureActive()
                onProgress(received, if (total > 0L) total else received)
                if (!tmpFile.isFile || tmpFile.length() <= 0L) {
                    throw IllegalStateException("Downloaded file was empty")
                }
                if (destFile.exists()) {
                    destFile.delete()
                }
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                }
                destFile
            } catch (e: CancellationException) {
                tmpFile.delete()
                throw e
            } catch (t: Throwable) {
                tmpFile.delete()
                throw t
            } finally {
                if (activeDownloadConnection === conn) {
                    activeDownloadConnection = null
                }
                conn.disconnect()
            }
        }
    }

    /**
     * .github/workflows/build-apk.yml の paths-ignore と同じルールで、
     * Android APK の再ビルドが不要なファイルかどうかを判定します。
     */
    internal fun isNonApkFilePath(rawPath: String): Boolean {
        val path = rawPath.trim().replace('\\', '/').removePrefix("./").removePrefix("/")
        if (path.isEmpty()) return true
        val lower = path.lowercase(Locale.US)
        if (
            lower == "readme.md" ||
            lower == ".gitignore" ||
            lower == ".github/workflows/deploy-modal.yml"
        ) {
            return true
        }
        val ignoredPrefixes = listOf(
            "docs/",
            "theme_packages/",
            "pc-generation-agent/",
            "tools/",
            "jacket-manager/",
            "public/"
        )
        if (ignoredPrefixes.any { lower.startsWith(it) }) return true
        if (
            lower.endsWith(".md") ||
            lower.endsWith(".png.json") ||
            lower == "_index.json" ||
            lower.endsWith("/_index.json") ||
            lower.contains(".sqlite3")
        ) {
            return true
        }
        return false
    }

    /**
     * 同期されたファイル一覧のうち、1件でも Android APK の再ビルド対象が含まれるかを返します。
     */
    internal fun requiresApkBuild(changedFiles: List<String>): Boolean {
        if (changedFiles.isEmpty()) return false
        return changedFiles.any { !isNonApkFilePath(it) }
    }

    suspend fun triggerDriveToGitHubSync(rawUrl: String): GasBuildTriggerResult = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        if (clean.isEmpty()) {
            return@withContext GasBuildTriggerResult(false, "Cloud Sync URL is not configured")
        }
        val targetUrl = appendQueryParams(
            clean,
            listOf("format" to "json", "includeStatus" to "1")
        )
        val maxAttempts = 2
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            val attemptRes = runCatching {
                val conn = openHttpFollowingRedirects(targetUrl, acceptHeader = "application/json", readTimeoutMs = 90_000)
                try {
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    if (code !in 200..299) {
                        return@runCatching GasBuildTriggerResult(false, "Cloud sync error (HTTP $code)")
                    }
                    val parsed = runCatching { JSONObject(body) }.getOrNull()
                    if (parsed != null) {
                        val ok = parsed.optBoolean("ok", true)
                        val msg = parsed.optString("message", "").ifBlank {
                            parsed.optString("error", "Completed")
                        }
                        val changedFilesArr = parsed.optJSONArray("changedFiles")
                        val changedFilesList = buildList {
                            if (changedFilesArr != null) {
                                for (i in 0 until changedFilesArr.length()) {
                                    val path = changedFilesArr.optString(i, "").trim()
                                    if (path.isNotEmpty()) add(path)
                                }
                            }
                        }
                        val count = changedFilesList.size
                        val supportsProxy = parsed.optBoolean("supportsStatusProxy", false)
                        if (ok) {
                            persistGasProxySupport(clean, supportsProxy)
                        }
                        val snapshot = parsed.optJSONObject("statusSnapshot")
                            ?.takeIf { it.optBoolean("ok", false) }
                            ?.let { parseGasStatusSnapshot(it) }
                        snapshot?.latestRun?.let { persistRunsCache(null, it) }
                        snapshot?.latestRelease?.let { persistReleaseCache(null, it) }
                        GasBuildTriggerResult(
                            ok = ok,
                            message = msg,
                            changedCount = count,
                            changedFiles = changedFilesList,
                            supportsStatusProxy = supportsProxy,
                            statusSnapshot = snapshot
                        )
                    } else {
                        persistGasProxySupport(clean, false)
                        GasBuildTriggerResult(true, "Sent change check request")
                    }
                } finally {
                    conn.disconnect()
                }
            }
            if (attemptRes.isSuccess) {
                return@withContext attemptRes.getOrThrow()
            }
            val err = attemptRes.exceptionOrNull()
            if (err is CancellationException) throw err
            lastError = err
            if (attempt < maxAttempts) {
                // アプリ切り替え直後の一時的なソケット切断・ネットワーク切替対策で1回だけ自動リトライ
                delay(1_800L)
            }
        }
        GasBuildTriggerResult(false, "Network error: ${lastError?.message ?: "Please check your connection"}")
    }

    private val stagingInstallActive = AtomicBoolean(false)

    /**
     * 自己上書きインストール直前に LunarTerminal の常駐フォアグラウンドサービスを停止し、
     * 画像・音楽キャッシュを解放する（特に RAM 4GB タブレット／One UI での詰まり・遅延対策）。
     */
    private fun prepareForSelfUpdate(appContext: Context) {
        runCatching { MusicPlayerController.stop() }
        runCatching { MusicPlayerController.onLowMemory() }
        val services = arrayOf(
            MusicPlaybackService::class.java,
            TerminalBridgeService::class.java,
            MusicSyncForegroundService::class.java,
            LlmForegroundService::class.java,
            GenerationService::class.java
        )
        for (svc in services) {
            runCatching { appContext.stopService(Intent(appContext, svc)) }
        }
        Handler(Looper.getMainLooper()).post {
            runCatching { Glide.get(appContext).clearMemory() }
        }
    }

    private fun launchLegacyViewInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.updater.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(
                context,
                "Enable \"Allow from this source\" and return to continue",
                Toast.LENGTH_LONG
            ).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(settingsIntent) }
            return false
        }
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            Toast.makeText(context, "APKファイルが見つかりません", Toast.LENGTH_SHORT).show()
            return false
        }
        if (!stagingInstallActive.compareAndSet(false, true)) {
            Toast.makeText(context, "インストールを準備中です…", Toast.LENGTH_SHORT).show()
            return true
        }

        val appContext = context.applicationContext
        prepareForSelfUpdate(appContext)
        // 過去に途中で止まった未完了セッションを掃除してから、進捗バーが表示される標準インストーラーを起動
        runCatching {
            val installer = appContext.packageManager.packageInstaller
            installer.mySessions.forEach { old ->
                runCatching { installer.abandonSession(old.sessionId) }
            }
        }
        try {
            launchLegacyViewInstaller(context, apkFile)
        } finally {
            stagingInstallActive.set(false)
        }
        return true
    }

    internal fun postInstallConfirmNotification(context: Context, confirmIntent: Intent) {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    "LunarTerminal Updates",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }
            val pi = PendingIntent.getActivity(
                appContext,
                NOTIF_ID_READY + 1,
                confirmIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(appContext, NOTIF_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("LunarTerminal の更新準備が完了しました")
                .setContentText("タップしてインストールを続行してください")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_READY + 1, notif)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 更新結果をシステム通知＋（トグルON時）画面下部Toastポップアップで確実に知らせる。
     * Androidの集中モード(DND)や通知オフ設定中でも、ToastがONなら画面下部に表示される。
     */
    private fun notifyUpdateOutcome(
        appContext: Context,
        title: String,
        message: String,
        isError: Boolean = false
    ) {
        postUpdateNotification(appContext, title, message)
        if (isToastAlertsEnabled(appContext)) {
            val prefix = if (isError) "⚠️ " else ""
            val text = if (message.isNotBlank()) "$prefix$title\n$message" else "$prefix$title"
            mainHandler.post {
                runCatching {
                    Toast.makeText(appContext.applicationContext, text, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun postUpdateNotification(appContext: Context, title: String, message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    "LunarTerminal Updates",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifies when a new APK version is ready"
                }
                nm.createNotificationChannel(ch)
            }
            val openIntent = Intent(appContext, HomeCarouselActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_UPDATE_CENTER, true)
            }
            val pi = PendingIntent.getActivity(
                appContext,
                NOTIF_ID_READY,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(appContext, NOTIF_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_READY, notif)
        }
    }

    /**
     * バックグラウンドで統合チェック＋時間制限付きAPK完成監視を実行する。
     * ダイアログを閉じてもホーム画面へ戻っても継続し、新しいAPKができたら通知する。
     */
    private fun triggerManualBuildStatusCheck(appContext: Context) {
        if (uiState.downloading || uiState.busy || uiState.manualChecking) return
        if (uiState.polling) {
            manualPollWakeup.set(true)
            updateState {
                it.copy(
                    manualChecking = true,
                    progressLabel = "Checking GitHub Actions now…"
                )
            }
            return
        }
        startUnifiedCheckInBackground(appContext, includeDriveSync = false)
    }

    private fun startUnifiedCheckInBackground(appContext: Context, includeDriveSync: Boolean) {
        ensureCacheLoaded(appContext)
        backgroundJob?.cancel()
        val (_, localCode) = getCurrentVersionInfo(appContext)
        val savedGasUrl = getSavedGasTriggerUrl(appContext)

        backgroundJob = updaterScope.launch {
            try {
            updateState {
                it.copy(
                    busy = true,
                    polling = false,
                    downloading = false,
                    progressIndeterminate = false,
                    progress = 10,
                    primaryLabel = if (includeDriveSync) "Checking in background…" else "Loading latest info…",
                    buildErrorLog = null
                )
            }

            var pushedCount = 0
            var initialGasSnapshot: GasStatusSnapshot? = null

            // --- Step 1: Googleドライブの変更チェック＆送信 ---
            if (includeDriveSync) {
                val savedUrl = savedGasUrl
                if (savedUrl.isBlank()) {
                    updateState {
                        it.copy(
                            progress = 35,
                            step1State = StepState.WAITING,
                            step1Detail = "Skipped (Cloud Sync URL not configured)"
                        )
                    }
                    notifyUpdateOutcome(
                        appContext,
                        "Cloud Sync URL 未設定",
                        "更新画面下部の「Cloud Sync Settings」から GAS URL を設定してください。",
                        isError = true
                    )
                } else {
                    updateState {
                        it.copy(
                            heroTitle = "Checking Drive Changes",
                            heroSubtitle = "You can return to the home screen; checking continues in the background.",
                            progress = 24,
                            progressLabel = "Step 1 / 3  •  Checking Google Drive…",
                            step1State = StepState.RUNNING,
                            step1Detail = "Scanning Drive for updated files…",
                            step2State = StepState.WAITING,
                            step2Detail = "Queued next",
                            step3State = StepState.WAITING,
                            step3Detail = "Queued next"
                        )
                    }
                    val gasRes = triggerDriveToGitHubSync(savedUrl)
                    if (gasRes.ok) {
                        pushedCount = gasRes.changedCount
                        val pushedFiles = gasRes.changedFiles
                        val needsApkRebuild = requiresApkBuild(pushedFiles)
                        if (pushedCount > 0 && !needsApkRebuild) {
                            val hasModalWorker = pushedFiles.any {
                                it.replace('\\', '/').equals("tools/modal_sd_worker.py", ignoreCase = true)
                            }
                            val fileNamesSummary = pushedFiles
                                .take(2)
                                .joinToString(", ") { it.substringAfterLast('/') } +
                                if (pushedFiles.size > 2) " +${pushedFiles.size - 2}" else ""
                            updateState {
                                it.copy(
                                    busy = false,
                                    polling = false,
                                    progress = 100,
                                    heroTitle = if (hasModalWorker) "Modal Worker Synced" else "Non-APK Changes Synced",
                                    heroSubtitle = if (hasModalWorker) {
                                        "Synced $fileNamesSummary. Modal deploys automatically — no APK rebuild or polling needed."
                                    } else {
                                        "Synced $fileNamesSummary ($pushedCount files). No Android app rebuild is needed."
                                    },
                                    progressLabel = "Sync complete (no APK build needed)",
                                    primaryLabel = "Check for Updates",
                                    primaryAccent = true,
                                    step1State = StepState.DONE,
                                    step1Detail = "Synced $pushedCount non-APK file(s): $fileNamesSummary",
                                    step2State = StepState.DONE,
                                    step2Detail = "Skipped (no Android app changes)",
                                    step3State = StepState.DONE,
                                    step3Detail = "Skipped polling (app APK unchanged)"
                                )
                            }
                            notifyUpdateOutcome(
                                appContext,
                                if (hasModalWorker) "Modal ワーカー同期完了（再ビルド不要）" else "同期完了（アプリ再ビルド不要）",
                                if (hasModalWorker) {
                                    "$fileNamesSummary を反映しました。Modal のみ自動デプロイされ、アプリの再ビルド・5秒ポーリングはスキップしました。"
                                } else {
                                    "${pushedCount} 件の変更（$fileNamesSummary）を反映しました。アプリの再ビルド・待機は不要です。"
                                }
                            )
                            return@launch
                        }
                        if (pushedCount == 0 && gasRes.statusSnapshot != null) {
                            initialGasSnapshot = gasRes.statusSnapshot
                        }
                        val summary = if (pushedCount > 0) {
                            "Pushed $pushedCount changes (auto-build started)"
                        } else {
                            "No pending changes on Drive"
                        }
                        updateState {
                            it.copy(
                                progress = 42,
                                step1State = StepState.DONE,
                                step1Detail = summary
                            )
                        }
                        if (pushedCount > 0) {
                            notifyUpdateOutcome(
                                appContext,
                                "Drive 同期完了",
                                "${pushedCount} 件の変更を反映し、クラウドビルドを開始しました。"
                            )
                        }
                    } else {
                        updateState {
                            it.copy(
                                progress = 42,
                                step1State = StepState.ERROR,
                                step1Detail = gasRes.message
                            )
                        }
                        notifyUpdateOutcome(
                            appContext,
                            "Drive 同期エラー",
                            gasRes.message,
                            isError = true
                        )
                    }
                    if (pushedCount > 0) {
                        updateState { it.copy(progressLabel = "Waiting for build to start…") }
                        delay(2500L)
                    }
                }
            } else {
                val hasGas = getSavedGasTriggerUrl(appContext).isNotBlank()
                updateState {
                    it.copy(
                        progress = 30,
                        step1State = StepState.WAITING,
                        step1Detail = if (hasGas) {
                            "Tap \"Check for Updates\" to also sync Drive changes"
                        } else {
                            "Configure \"Cloud Sync Settings\" below to enable auto-sync"
                        }
                    )
                }
            }

            // --- Step 2: クラウドビルド状況確認 ---
            updateState {
                it.copy(
                    heroTitle = "Checking Build Status",
                    heroSubtitle = "Checking whether a new cloud build is in progress.",
                    progress = 62,
                    progressLabel = "Step 2 / 3  •  Checking cloud build…",
                    step2State = StepState.RUNNING,
                    step2Detail = "Fetching cloud build status…"
                )
            }

            if (initialGasSnapshot == null && savedGasUrl.isNotBlank() && gasSupportsStatusProxy) {
                initialGasSnapshot = fetchGasStatusSnapshot(savedGasUrl)
            }

            var buildActive = false
            val runRes: Result<CloudBuildRunInfo?> = initialGasSnapshot?.latestRun?.let { Result.success(it) }
                ?: fetchLatestCloudBuildRun()
            runRes.onSuccess { runInfo ->
                when {
                    runInfo == null -> {
                        updateState { it.copy(step2State = StepState.DONE, step2Detail = "No build history") }
                    }
                    runInfo.isActive -> {
                        buildActive = true
                        val statusEn = if (runInfo.status.equals("queued", ignoreCase = true)) "queued" else "building"
                        updateState {
                            it.copy(
                                step1Detail = if (includeDriveSync && pushedCount == 0 && it.step1State == StepState.DONE) {
                                    "Already synced to GitHub (build in progress)"
                                } else {
                                    it.step1Detail
                                },
                                step2State = StepState.BUILDING,
                                step2Detail = "Cloud build is currently $statusEn (usually 1–2 min)"
                            )
                        }
                    }
                    runInfo.conclusion.equals("success", ignoreCase = true) -> {
                        updateState { it.copy(step2State = StepState.DONE, step2Detail = "Latest build completed successfully") }
                    }
                    else -> {
                        val errLog = if (runInfo.conclusion.equals("failure", ignoreCase = true)) {
                            initialGasSnapshot?.buildErrorLog ?: fetchLatestBuildErrorLog()
                        } else null
                        updateState {
                            it.copy(
                                step2State = StepState.ERROR,
                                step2Detail = "Last build result: ${runInfo.conclusion.ifBlank { runInfo.status }}",
                                buildErrorLog = errLog
                            )
                        }
                        if (includeDriveSync && pushedCount == 0) {
                            notifyUpdateOutcome(
                                appContext,
                                "前回のビルドが失敗しています",
                                "結果: ${runInfo.conclusion.ifBlank { runInfo.status }}（更新画面でログをコピーできます）",
                                isError = true
                            )
                        }
                    }
                }
            }.onFailure { err ->
                updateState { it.copy(step2State = StepState.WAITING, step2Detail = "Could not fetch build status") }
                if (includeDriveSync) {
                    notifyUpdateOutcome(
                        appContext,
                        "ビルド状況を取得できませんでした",
                        err.message ?: "ネットワーク接続を確認してください。",
                        isError = true
                    )
                }
            }

            // --- Step 3: 最新リリース確認 ---
            val hasPendingNewerBuild = buildActive || pushedCount > 0
            if (!hasPendingNewerBuild) {
                updateState {
                    it.copy(
                        heroTitle = "Checking Latest Version",
                        heroSubtitle = "Checking if an installable update is available.",
                        progress = 85,
                        progressLabel = "Step 3 / 3  •  Checking latest release…",
                        step3State = StepState.RUNNING,
                        step3Detail = "Checking published releases…"
                    )
                }
            } else {
                updateState {
                    it.copy(
                        step3State = StepState.WAITING,
                        step3Detail = "Waiting for Step 2 build to finish"
                    )
                }
            }

            val relRes: Result<LunarReleaseInfo> = initialGasSnapshot?.latestRelease?.let { Result.success(it) }
                ?: fetchLatestRelease()
            val initialRel = relRes.getOrNull()
            if (initialRel == null) {
                val errMsg = relRes.exceptionOrNull()?.message ?: "Network error"
                updateState {
                    it.copy(
                        busy = false,
                        polling = false,
                        progress = 0,
                        heroTitle = "Update Check Failed",
                        heroSubtitle = "Please check your network connection and try again.",
                        progressLabel = "An error occurred",
                        primaryLabel = "Check for Updates",
                        primaryAccent = true,
                        step3State = StepState.ERROR,
                        step3Detail = errMsg
                    )
                }
                notifyUpdateOutcome(
                    appContext,
                    "更新確認に失敗しました",
                    errMsg,
                    isError = true
                )
                return@launch
            }

            val alreadyNewer = isRemoteNewer(localCode, initialRel.remoteBuildCode)
            if (alreadyNewer && !hasPendingNewerBuild) {
                applyReadyReleaseState(initialRel)
                notifyUpdateOutcome(
                    appContext,
                    "LunarTerminal 更新あり",
                    "${initialRel.title} をインストールできます。タップして更新画面を開きます。"
                )
                return@launch
            }

            // ビルド実行中 or いま変更をプッシュした場合は、すでに旧ビルドが公開済みでも新しいビルドの完成を自動監視する
            val shouldAutoPoll = includeDriveSync && hasPendingNewerBuild
            if (!shouldAutoPoll) {
                if (buildActive) {
                    updateState {
                        it.copy(
                            busy = false,
                            polling = false,
                            latestRelease = initialRel,
                            progress = 72,
                            heroTitle = "Building New Version",
                            heroSubtitle = if (alreadyNewer) {
                                "A newer build is running (current published: ${initialRel.title}). Tap \"Wait in Background\" to monitor."
                            } else {
                                "Tap \"Wait in Background\" to monitor until ready and notify you."
                            },
                            progressLabel = "Cloud build running…",
                            primaryLabel = "Wait in Background",
                            primaryAccent = true,
                            step2State = StepState.BUILDING,
                            step2Detail = "Cloud build is currently running",
                            step3State = StepState.WAITING,
                            step3Detail = if (alreadyNewer) {
                                "Waiting for newer build (published: ${initialRel.title})"
                            } else {
                                "Waiting for Step 2 build to finish"
                            }
                        )
                    }
                } else {
                    updateState {
                        it.copy(
                            busy = false,
                            polling = false,
                            latestRelease = initialRel,
                            progress = 100,
                            heroTitle = "LunarTerminal Is Up to Date",
                            heroSubtitle = "You are running the latest version (${initialRel.title}).",
                            progressLabel = "All checks completed",
                            primaryLabel = "Check for Updates",
                            primaryAccent = true,
                            step3State = StepState.DONE,
                            step3Detail = "Latest published release: ${initialRel.title}"
                        )
                    }
                    notifyUpdateOutcome(
                        appContext,
                        "LunarTerminal は最新です",
                        "現在インストール済みバージョンが最新 (${initialRel.title}) です。"
                    )
                }
                return@launch
            }

            // --- 自動ポーリング（最大6分間・新しいAPKの完成を確認） ---
            // すでに端末より新しい公開版(例:111)が存在している状態からさらに新ビルド(例:114)が走った場合は、
            // 公開済みの111ではなく、111よりさらに新しいビルドの完成を待つ
            val pollBaselineBuildCode = maxOf(localCode, initialRel.remoteBuildCode ?: localCode)
            val pollBaselineTag = initialRel.tagName
            val pollStartedMs = System.currentTimeMillis()
            val deadlineMs = pollStartedMs + MAX_POLL_DURATION_MS
            updateState {
                it.copy(
                    busy = false,
                    polling = true,
                    latestRelease = initialRel,
                    progress = 72,
                    heroTitle = if (alreadyNewer) "Building Newer Version" else "Building New Version",
                    heroSubtitle = if (alreadyNewer) {
                        "A newer build is running in the cloud (current: ${initialRel.title}). You will be notified once ready."
                    } else {
                        "You can leave this screen. You will be notified once the build is ready."
                    },
                    progressLabel = "Monitoring in background… (6:00 left)",
                    primaryLabel = "Check Now",
                    primaryAccent = true,
                    step2State = StepState.BUILDING,
                    step2Detail = "Building in the cloud… waiting automatically",
                    step3State = StepState.WAITING,
                    step3Detail = if (alreadyNewer) {
                        "Waiting for newer APK (current: ${initialRel.title})"
                    } else {
                        "Waiting for Step 2 build to finish"
                    }
                )
            }

            manualPollWakeup.set(false)
            while (System.currentTimeMillis() < deadlineMs) {
                // ビルド序盤(最初の60秒)は30秒おき、以降は5秒おきに確認（TinyASRキャッシュ有効時の高速ビルドに最適化）
                val elapsedMs = System.currentTimeMillis() - pollStartedMs
                val nextIntervalMs = if (elapsedMs < POLL_INITIAL_WARMUP_MS) {
                    POLL_INITIAL_INTERVAL_MS
                } else {
                    POLL_INTERVAL_MS
                }
                val stepDeadline = (System.currentTimeMillis() + nextIntervalMs).coerceAtMost(deadlineMs)
                var lastShownSec = -1L
                var wokenManually = false
                while (System.currentTimeMillis() < stepDeadline) {
                    if (manualPollWakeup.compareAndSet(true, false)) {
                        wokenManually = true
                        break
                    }
                    val remSec = ((deadlineMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                    if (remSec != lastShownSec) {
                        lastShownSec = remSec
                        val elapsedRatio = ((System.currentTimeMillis() - pollStartedMs).toFloat() / MAX_POLL_DURATION_MS.toFloat())
                            .coerceIn(0f, 1f)
                        val barPct = (72 + (elapsedRatio * 24f).toInt()).coerceIn(72, 96)
                        val mm = remSec / 60L
                        val ss = remSec % 60L
                        updateState {
                            it.copy(
                                manualChecking = false,
                                progress = barPct,
                                progressLabel = String.format(Locale.US, "Monitoring every %ds… (%d:%02d left)", nextIntervalMs / 1000L, mm, ss)
                            )
                        }
                    }
                    delay(200L)
                }

                if (wokenManually) {
                    updateState {
                        it.copy(
                            manualChecking = true,
                            progressLabel = "Checking GitHub Actions now…"
                        )
                    }
                }

                val pollGasSnapshot = if (savedGasUrl.isNotBlank() && gasSupportsStatusProxy) {
                    fetchGasStatusSnapshot(savedGasUrl)
                } else null

                val latestRel = pollGasSnapshot?.latestRelease ?: fetchLatestRelease().getOrNull()
                val foundNewerThanBaseline = latestRel != null && (
                    isRemoteNewer(pollBaselineBuildCode, latestRel.remoteBuildCode) ||
                        (latestRel.remoteBuildCode == null && latestRel.tagName.isNotBlank() && latestRel.tagName != pollBaselineTag)
                    )
                if (foundNewerThanBaseline && latestRel != null) {
                    updateState { it.copy(manualChecking = false) }
                    applyReadyReleaseState(latestRel)
                    notifyUpdateOutcome(
                        appContext,
                        "新しい LunarTerminal の準備完了",
                        "${latestRel.title} をインストールできます。タップして更新画面を開きます。"
                    )
                    return@launch
                }

                val runCheck = pollGasSnapshot?.latestRun ?: fetchLatestCloudBuildRun().getOrNull()
                if (runCheck != null && !runCheck.isActive &&
                    (runCheck.conclusion.equals("failure", ignoreCase = true) ||
                        runCheck.conclusion.equals("cancelled", ignoreCase = true))
                ) {
                    if (runCheck.conclusion.equals("failure", ignoreCase = true) && pollGasSnapshot?.buildErrorLog.isNullOrBlank()) {
                        delay(3_000L)
                    }
                    val errLog = if (runCheck.conclusion.equals("failure", ignoreCase = true)) {
                        pollGasSnapshot?.buildErrorLog
                            ?: (if (savedGasUrl.isNotBlank() && gasSupportsStatusProxy) {
                                fetchGasStatusSnapshot(savedGasUrl, includeErrorLog = true)?.buildErrorLog
                            } else null)
                            ?: fetchLatestBuildErrorLog()
                    } else null
                    updateState {
                        it.copy(
                            busy = false,
                            polling = false,
                            manualChecking = false,
                            progress = 0,
                            heroTitle = "Build Failed",
                            heroSubtitle = if (!errLog.isNullOrBlank()) {
                                "Tap the red card below to copy the error log and paste it into chat."
                            } else {
                                "An error occurred in GitHub Actions. Tap \"Build Status\" below to inspect."
                            },
                            progressLabel = "Build stopped (${runCheck.conclusion})",
                            primaryLabel = "Check for Updates",
                            primaryAccent = true,
                            step2State = StepState.ERROR,
                            step2Detail = "Cloud build ended with: ${runCheck.conclusion}",
                            step3State = StepState.WAITING,
                            step3Detail = "No new APK was produced",
                            buildErrorLog = errLog
                        )
                    }
                    notifyUpdateOutcome(
                        appContext,
                        "LunarTerminal ビルド失敗",
                        "タップしてエラーログを確認・コピーできます。",
                        isError = true
                    )
                    return@launch
                }
                if (uiState.manualChecking) {
                    updateState { it.copy(manualChecking = false) }
                }
            }

            // 6分の制限時間に到達
            updateState {
                it.copy(
                    busy = false,
                    polling = false,
                    manualChecking = false,
                    progress = 95,
                    heroTitle = "Background Wait Timed Out",
                    heroSubtitle = "The build may still be running. Please wait a moment and try again.",
                    progressLabel = "Background wait reached 6-minute limit",
                    primaryLabel = "Check for Updates",
                    primaryAccent = true,
                    step2State = StepState.WAITING,
                    step2Detail = "Background monitoring stopped (you can check again)",
                    step3State = StepState.WAITING,
                    step3Detail = "No new APK has been published yet"
                )
            }
            notifyUpdateOutcome(
                appContext,
                "更新のバックグラウンド監視が終了",
                "6分の制限時間に達しました。ビルド継続中の可能性があるため、少し置いて再確認してください。",
                isError = true
            )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                updateState {
                    it.copy(
                        busy = false,
                        polling = false,
                        manualChecking = false,
                        progress = 0,
                        heroTitle = "Update Check Failed",
                        heroSubtitle = msg,
                        progressLabel = "Unexpected error",
                        primaryLabel = "Check for Updates",
                        primaryAccent = true,
                        step1State = if (it.step1State == StepState.RUNNING) StepState.ERROR else it.step1State,
                        step2State = if (it.step2State == StepState.RUNNING) StepState.ERROR else it.step2State,
                        step3State = if (it.step3State == StepState.RUNNING) StepState.ERROR else it.step3State
                    )
                }
                notifyUpdateOutcome(
                    appContext,
                    "更新確認中に予期しないエラー",
                    msg,
                    isError = true
                )
            }
        }
    }

    private fun applyReadyReleaseState(rel: LunarReleaseInfo) {
        updateState {
            it.copy(
                busy = false,
                polling = false,
                manualChecking = false,
                latestRelease = rel,
                progress = 100,
                heroTitle = "Update Available",
                heroSubtitle = "${rel.title} is available. Tap below to update.",
                progressLabel = "Ready to update",
                primaryLabel = "Check Again",
                primaryAccent = false,
                step2State = StepState.DONE,
                step2Detail = "Latest build completed",
                step3State = StepState.DONE,
                step3Detail = "New version found: ${rel.title}"
            )
        }
    }

    private fun cancelBackgroundWait() {
        backgroundJob?.cancel()
        backgroundJob = null
        updateState {
            it.copy(
                busy = false,
                polling = false,
                manualChecking = false,
                downloading = false,
                progressIndeterminate = false,
                progressLabel = "Background wait cancelled",
                primaryLabel = "Check for Updates",
                primaryAccent = true,
                step2State = if (it.step2State == StepState.BUILDING || it.step2State == StepState.RUNNING) StepState.WAITING else it.step2State,
                step3State = if (it.step3State == StepState.RUNNING) StepState.WAITING else it.step3State
            )
        }
    }

    private fun cancelDownload() {
        val conn = activeDownloadConnection
        activeDownloadConnection = null
        backgroundJob?.cancel()
        backgroundJob = null
        if (conn != null) {
            updaterScope.launch(Dispatchers.IO) {
                runCatching { conn.disconnect() }
            }
        }
        updateState {
            it.copy(
                busy = false,
                polling = false,
                downloading = false,
                progressIndeterminate = false,
                progress = 0,
                heroTitle = "Download Cancelled",
                heroSubtitle = "Tap \"Update Now\" whenever you are ready to try again.",
                progressLabel = "Download cancelled",
                primaryLabel = "Check for Updates",
                primaryAccent = true,
                step3State = StepState.WAITING,
                step3Detail = "Download cancelled"
            )
        }
    }

    /**
     * Apple Music 風の繊細で滑らかな回転スピナー View（絵文字を使わず Canvas で描画）
     */
    private class AppleSpinnerView(context: Context, private val strokeColor: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = strokeColor
        }
        private val arcRect = RectF()
        private var spinAnim: ObjectAnimator? = null

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val stroke = (width * 0.13f).coerceAtLeast(3f)
            paint.strokeWidth = stroke
            val inset = stroke * 0.8f
            arcRect.set(inset, inset, width - inset, height - inset)
            canvas.drawArc(arcRect, -90f, 265f, false, paint)
        }

        fun setSpinning(active: Boolean) {
            if (active) {
                visibility = VISIBLE
                if (spinAnim == null) {
                    spinAnim = ObjectAnimator.ofFloat(this, "rotation", 0f, 360f).apply {
                        duration = 850L
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = LinearInterpolator()
                        start()
                    }
                } else if (spinAnim?.isRunning != true) {
                    spinAnim?.start()
                }
            } else {
                spinAnim?.cancel()
                visibility = GONE
            }
        }

        override fun onDetachedFromWindow() {
            spinAnim?.cancel()
            spinAnim = null
            super.onDetachedFromWindow()
        }
    }

    fun showUpdateCenterDialog(context: Context) {
        val appContext = context.applicationContext
        val dp = context.resources.displayMetrics.density
        var progressAnim: ObjectAnimator? = null

        val (localName, localCode) = getCurrentVersionInfo(context)

        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_BG
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // ナビゲーションバー
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
        }
        navBar.addView(TextView(context).apply {
            text = "‹ Back"
            textSize = 16.5f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((6 * dp).toInt(), (6 * dp).toInt(), (14 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(navBar)

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (36 * dp).toInt())
        }

        fun makeStyledProgressBar(fillColor: Int = COLOR_ACCENT): ProgressBar {
            val track = GradientDrawable().apply {
                cornerRadius = 999f * dp
                setColor(COLOR_TRACK)
            }
            val fillShape = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(fillColor, COLOR_ACCENT_SOFT)
            ).apply {
                cornerRadius = 999f * dp
            }
            val progressClip = ClipDrawable(fillShape, Gravity.START, ClipDrawable.HORIZONTAL)
            val layer = LayerDrawable(arrayOf(track, progressClip)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            return ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                progressDrawable = layer
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (7 * dp).toInt()
                ).apply {
                    topMargin = (14 * dp).toInt()
                }
            }
        }

        fun animateProgress(bar: ProgressBar, target: Int, durationMs: Long = 320L) {
            progressAnim?.cancel()
            val clamped = target.coerceIn(0, 100)
            if (bar.progress == clamped) {
                return
            }
            progressAnim = ObjectAnimator.ofInt(bar, "progress", bar.progress, clamped).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator()
                start()
            }
        }

        fun makePillButton(label: String, bgColor: Int, textColor: Int = Color.WHITE): TextView =
            TextView(context).apply {
                text = label
                textSize = 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                background = GradientDrawable().apply {
                    cornerRadius = 999f * dp
                    setColor(bgColor)
                }
                setPadding((18 * dp).toInt(), (14 * dp).toInt(), (18 * dp).toInt(), (14 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (14 * dp).toInt()
                }
            }

        // === 1. Apple Music 風 ヒーローカード ===
        val heroCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(COLOR_CARD_HERO_TOP, COLOR_CARD_HERO_MID, COLOR_CARD)
            ).apply {
                cornerRadius = 26f * dp
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding((22 * dp).toInt(), (26 * dp).toInt(), (22 * dp).toInt(), (22 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (16 * dp).toInt()
            }
        }

        val emblem = TextView(context).apply {
            text = "✦"
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(COLOR_ACCENT, COLOR_ACCENT_SOFT)
            ).apply {
                cornerRadius = 20f * dp
            }
            layoutParams = LinearLayout.LayoutParams((68 * dp).toInt(), (68 * dp).toInt())
        }
        heroCard.addView(emblem)

        heroCard.addView(TextView(context).apply {
            text = "LunarTerminal"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding(0, (14 * dp).toInt(), 0, 0)
        })

        heroCard.addView(TextView(context).apply {
            text = "Current v$localName  •  build $localCode"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_SECONDARY)
            background = GradientDrawable().apply {
                cornerRadius = 999f * dp
                setColor(0x18FFFFFF)
            }
            setPadding((12 * dp).toInt(), (5 * dp).toInt(), (12 * dp).toInt(), (5 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        })

        val tvHeroTitle = TextView(context).apply {
            textSize = 17.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(0, (18 * dp).toInt(), 0, 0)
        }
        heroCard.addView(tvHeroTitle)

        val tvHeroSubtitle = TextView(context).apply {
            textSize = 13.5f
            gravity = Gravity.CENTER
            setLineSpacing(4f * dp, 1f)
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt(), 0)
        }
        heroCard.addView(tvHeroSubtitle)

        val progressBar = makeStyledProgressBar(COLOR_ACCENT)
        heroCard.addView(progressBar)

        val tvProgressLabel = TextView(context).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }
        heroCard.addView(tvProgressLabel)

        val btnPrimary = makePillButton("Check for Updates", COLOR_ACCENT, Color.WHITE)
        heroCard.addView(btnPrimary)

        val btnManualPoll = makePillButton("↻ Check Build Status", COLOR_ELEVATED, COLOR_TEXT_PRIMARY).apply {
            (background as? GradientDrawable)?.setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = (10 * dp).toInt()
        }
        heroCard.addView(btnManualPoll)

        val btnInstall = makePillButton("↓ Update Now", COLOR_SUCCESS, Color.BLACK).apply {
            visibility = View.GONE
        }
        heroCard.addView(btnInstall)

        val tvCancelWait = TextView(context).apply {
            text = "Stop Background Wait"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_MUTED)
            setPadding((10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt(), (2 * dp).toInt())
            visibility = View.GONE
            setOnClickListener { cancelBackgroundWait() }
        }
        heroCard.addView(tvCancelWait)

        body.addView(heroCard)

        // === 2. 今なにをしているかが見えるステップカード ===
        val stepsCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 22f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding((18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (16 * dp).toInt()
            }
        }

        stepsCard.addView(TextView(context).apply {
            text = "Check Steps"
            textSize = 14f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(0, 0, 0, (12 * dp).toInt())
        })

        data class StepRowHolder(
            val badgeContainer: FrameLayout,
            val badgeLabel: TextView,
            val spinner: AppleSpinnerView,
            val detail: TextView
        )

        fun addStepRow(stepNumber: String, titleText: String, isLast: Boolean): StepRowHolder {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, if (isLast) 0 else (12 * dp).toInt())
            }
            val badgeSize = (30 * dp).toInt()
            val badgeContainer = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(COLOR_ELEVATED)
                }
                layoutParams = LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
                    marginEnd = (12 * dp).toInt()
                }
            }
            val badgeLabel = TextView(context).apply {
                text = stepNumber
                textSize = 12.5f
                gravity = Gravity.CENTER
                setTextColor(COLOR_TEXT_MUTED)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val spinner = AppleSpinnerView(context, COLOR_ACCENT).apply {
                val pad = (6 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(
                    badgeSize - pad * 2,
                    badgeSize - pad * 2,
                    Gravity.CENTER
                )
                visibility = View.GONE
            }
            badgeContainer.addView(badgeLabel)
            badgeContainer.addView(spinner)

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(context).apply {
                text = titleText
                textSize = 14.5f
                setTextColor(COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            }
            val tvDetail = TextView(context).apply {
                textSize = 12.5f
                setLineSpacing(2f * dp, 1f)
                setTextColor(COLOR_TEXT_MUTED)
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
            textCol.addView(tvTitle)
            textCol.addView(tvDetail)
            row.addView(badgeContainer)
            row.addView(textCol)
            stepsCard.addView(row)
            return StepRowHolder(badgeContainer, badgeLabel, spinner, tvDetail)
        }

        val step1 = addStepRow("1", "Check Drive Changes", false)
        val step2 = addStepRow("2", "Cloud Build Status", false)
        val step3 = addStepRow("3", "Latest Version Check", true)

        fun renderStep(holder: StepRowHolder, indexLabel: String, state: StepState, detailText: String) {
            holder.detail.text = detailText
            val bg = holder.badgeContainer.background as? GradientDrawable
            when (state) {
                StepState.WAITING -> {
                    holder.spinner.setSpinning(false)
                    holder.badgeLabel.visibility = View.VISIBLE
                    holder.badgeLabel.text = indexLabel
                    holder.badgeLabel.setTextColor(COLOR_TEXT_MUTED)
                    bg?.setColor(COLOR_ELEVATED)
                    holder.detail.setTextColor(COLOR_TEXT_MUTED)
                }
                StepState.RUNNING, StepState.BUILDING -> {
                    holder.badgeLabel.visibility = View.GONE
                    holder.spinner.setSpinning(true)
                    bg?.setColor(COLOR_ACCENT_TINT)
                    holder.detail.setTextColor(COLOR_ACCENT_SOFT)
                }
                StepState.DONE -> {
                    holder.spinner.setSpinning(false)
                    holder.badgeLabel.visibility = View.VISIBLE
                    holder.badgeLabel.text = "✓"
                    holder.badgeLabel.setTextColor(Color.BLACK)
                    bg?.setColor(COLOR_SUCCESS)
                    holder.detail.setTextColor(COLOR_TEXT_SECONDARY)
                }
                StepState.ERROR -> {
                    holder.spinner.setSpinning(false)
                    holder.badgeLabel.visibility = View.VISIBLE
                    holder.badgeLabel.text = "!"
                    holder.badgeLabel.setTextColor(Color.WHITE)
                    bg?.setColor(COLOR_DANGER)
                    holder.detail.setTextColor(COLOR_DANGER)
                }
            }
        }

        body.addView(stepsCard)

        // === 2.5 ビルドエラー回収カード（失敗時のみ表示） ===
        val buildErrorCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(0xFF231216.toInt())
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x66FF453A)
            }
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }
        buildErrorCard.addView(TextView(context).apply {
            text = "Build Error Details (Auto-collected)"
            textSize = 13.5f
            setTextColor(COLOR_DANGER)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        val tvBuildErrorExcerpt = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFFFD6D6.toInt())
            setLineSpacing(2f * dp, 1f)
            maxLines = 10
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, (8 * dp).toInt(), 0, (12 * dp).toInt())
        }
        buildErrorCard.addView(tvBuildErrorExcerpt)
        val btnCopyBuildError = makePillButton("Copy Error Log for Gemini", COLOR_DANGER, Color.WHITE).apply {
            setOnClickListener {
                val raw = uiState.buildErrorLog.orEmpty()
                copyBuildErrorWithLengthGuard(context, raw)
            }
        }
        buildErrorCard.addView(btnCopyBuildError)
        body.addView(buildErrorCard)

        // === 2.6 直前のクラッシュログカード（保存がある場合のみ表示） ===
        val crashCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x55FF9F0A)
            }
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }
        crashCard.addView(TextView(context).apply {
            text = "Saved Crash Log"
            textSize = 13.5f
            setTextColor(0xFFFF9F0A.toInt())
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        val tvCrashPreview = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_TEXT_SECONDARY)
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, (6 * dp).toInt(), 0, (10 * dp).toInt())
        }
        crashCard.addView(tvCrashPreview)
        val crashBtnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (4 * dp).toInt()
            }
        }
        val btnCopyCrash = makePillButton("Copy Crash Log", COLOR_ELEVATED, COLOR_TEXT_PRIMARY).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * dp).toInt()
            }
            setOnClickListener {
                LunarCrashReporter.copyCrashForGemini(context)
            }
        }
        val btnClearCrash = makePillButton("Clear", COLOR_BG, COLOR_TEXT_MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding((18 * dp).toInt(), (14 * dp).toInt(), (18 * dp).toInt(), (14 * dp).toInt())
            setOnClickListener {
                LunarCrashReporter.clearCrash(context)
                crashCard.visibility = View.GONE
                Toast.makeText(context, "Crash log cleared", Toast.LENGTH_SHORT).show()
            }
        }
        crashBtnRow.addView(btnCopyCrash)
        crashBtnRow.addView(btnClearCrash)
        crashCard.addView(crashBtnRow)
        body.addView(crashCard)

        // === 3. リリース詳細メモ ===
        val releaseNoteCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }
        val tvReleaseNoteTitle = TextView(context).apply {
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        }
        val tvReleaseNoteBody = TextView(context).apply {
            textSize = 12.5f
            setLineSpacing(3f * dp, 1f)
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        releaseNoteCard.addView(tvReleaseNoteTitle)
        releaseNoteCard.addView(tvReleaseNoteBody)
        body.addView(releaseNoteCard)

        // === 3.5 集中モード対策: 画面下部ポップアップ通知 (Toast) トグル ===
        val toastToggleCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (12 * dp).toInt()
            }
        }
        val toastLabelCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (12 * dp).toInt()
            }
        }
        toastLabelCol.addView(TextView(context).apply {
            text = "画面下部ポップアップ通知 (Toast)"
            textSize = 13f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        toastLabelCol.addView(TextView(context).apply {
            text = "集中モードや通知オフ中でも、成功・失敗を画面下部に表示します"
            textSize = 11.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, (2 * dp).toInt(), 0, 0)
        })
        val swToastAlerts = Switch(context).apply {
            isChecked = isToastAlertsEnabled(context)
            setOnCheckedChangeListener { _, checked ->
                setToastAlertsEnabled(context, checked)
                val msg = if (checked) {
                    "画面下部ポップアップ通知を ON にしました"
                } else {
                    "画面下部ポップアップ通知を OFF にしました"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
        toastToggleCard.addView(toastLabelCol)
        toastToggleCard.addView(swToastAlerts)
        toastToggleCard.setOnClickListener { swToastAlerts.isChecked = !swToastAlerts.isChecked }
        body.addView(toastToggleCard)

        // === 4. ひかえめな管理リンク ===
        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        fun addFooterLink(label: String, onClick: () -> Unit): TextView {
            val tv = TextView(context).apply {
                text = label
                textSize = 12.5f
                setTextColor(COLOR_TEXT_MUTED)
                setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
                setOnClickListener { onClick() }
            }
            footerRow.addView(tv)
            return tv
        }

        val tvGasSetting = addFooterLink("Cloud Sync Settings") {
            val input = EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                hint = "https://script.google.com/macros/s/.../exec?key=..."
                setText(getSavedGasTriggerUrl(context))
            }
            AlertDialog.Builder(context)
                .setTitle("Cloud Sync URL")
                .setMessage("Paste the Apps Script URL used to sync Drive changes automatically.")
                .setView(input)
                .setPositiveButton("Save") { _, _ ->
                    saveGasTriggerUrl(context, input.text.toString())
                    Toast.makeText(context, "Cloud Sync URL saved", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        footerRow.addView(TextView(context).apply {
            text = "•"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_MUTED)
        })
        addFooterLink("Build Status") {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ACTIONS_WEB_URL))) }
        }
        footerRow.addView(TextView(context).apply {
            text = "•"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_MUTED)
        })
        addFooterLink("Releases") {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_WEB_URL))) }
        }
        body.addView(footerRow)

        fun render(state: UpdaterUiState) {
            tvHeroTitle.text = state.heroTitle
            tvHeroSubtitle.text = state.heroSubtitle
            tvProgressLabel.text = state.progressLabel
            progressBar.isIndeterminate = state.progressIndeterminate
            if (!state.progressIndeterminate) {
                animateProgress(progressBar, state.progress)
            }

            btnPrimary.text = state.primaryLabel
            btnPrimary.isEnabled = !state.busy && !state.downloading
            btnPrimary.alpha = if (btnPrimary.isEnabled) 1f else 0.55f
            (btnPrimary.background as? GradientDrawable)?.setColor(
                if (state.primaryAccent) COLOR_ACCENT else COLOR_ELEVATED
            )

            btnManualPoll.visibility = if (!state.downloading) View.VISIBLE else View.GONE
            btnManualPoll.text = when {
                state.manualChecking -> "Checking Build Status…"
                state.polling -> "↻ Check Build Status Now"
                else -> "↻ Check Build Status"
            }
            btnManualPoll.isEnabled = !state.busy && !state.downloading && !state.manualChecking
            btnManualPoll.alpha = if (btnManualPoll.isEnabled) 1f else 0.55f

            tvCancelWait.visibility = if (state.polling) View.VISIBLE else View.GONE
            tvGasSetting.isEnabled = !state.busy && !state.downloading

            renderStep(step1, "1", state.step1State, state.step1Detail)
            renderStep(step2, "2", state.step2State, state.step2Detail)
            renderStep(step3, "3", state.step3State, state.step3Detail)

            val errText = state.buildErrorLog
            if (!errText.isNullOrBlank()) {
                buildErrorCard.visibility = View.VISIBLE
                tvBuildErrorExcerpt.text = errText
            } else {
                buildErrorCard.visibility = View.GONE
            }

            val savedCrash = LunarCrashReporter.readLastCrash(context)
            if (!savedCrash.isNullOrBlank()) {
                crashCard.visibility = View.VISIBLE
                tvCrashPreview.text = savedCrash.lineSequence().take(6).joinToString("\n")
            } else {
                crashCard.visibility = View.GONE
            }

            val rel = state.latestRelease
            if (rel != null) {
                val sizeMb = if (rel.apkSizeBytes > 0L) {
                    String.format(Locale.US, "%.1f MB", rel.apkSizeBytes / (1024.0 * 1024.0))
                } else {
                    ""
                }
                val detailLines = buildList {
                    if (!rel.apkName.isNullOrBlank()) {
                        add("${rel.apkName}${if (sizeMb.isNotEmpty()) " ($sizeMb)" else ""}")
                    }
                    if (rel.releaseNotes.isNotBlank()) {
                        add(rel.releaseNotes.take(220))
                    }
                }
                if (detailLines.isNotEmpty()) {
                    tvReleaseNoteTitle.text = "Latest Release: ${rel.title}"
                    tvReleaseNoteBody.text = detailLines.joinToString("\n")
                    releaseNoteCard.visibility = View.VISIBLE
                }

                val newer = isRemoteNewer(localCode, rel.remoteBuildCode)
                if (!rel.apkDownloadUrl.isNullOrBlank() && !state.busy) {
                    btnInstall.visibility = View.VISIBLE
                    btnInstall.isEnabled = true
                    btnInstall.alpha = 1f
                    if (state.downloading) {
                        btnInstall.text = "✕ Cancel Download"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_DANGER)
                        btnInstall.setTextColor(Color.WHITE)
                    } else if (state.downloadedApkFile != null && state.downloadedApkFile.isFile &&
                        state.downloadedApkFile.name == (rel.apkName ?: "LunarTerminal-${rel.tagName}.apk")
                    ) {
                        btnInstall.text = "Open Installer (${rel.tagName})"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_SUCCESS)
                        btnInstall.setTextColor(Color.BLACK)
                    } else if (newer) {
                        btnInstall.text = "↓ Update Now (${rel.tagName})"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_SUCCESS)
                        btnInstall.setTextColor(Color.BLACK)
                    } else {
                        btnInstall.text = "Reinstall Latest (${rel.tagName})"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_ELEVATED)
                        btnInstall.setTextColor(COLOR_TEXT_SECONDARY)
                    }
                } else {
                    btnInstall.visibility = View.GONE
                }
            } else {
                releaseNoteCard.visibility = View.GONE
                btnInstall.visibility = View.GONE
            }
        }

        btnPrimary.setOnClickListener {
            startUnifiedCheckInBackground(appContext, includeDriveSync = true)
        }

        btnManualPoll.setOnClickListener {
            triggerManualBuildStatusCheck(appContext)
        }

        btnInstall.setOnClickListener {
            if (uiState.downloading) {
                cancelDownload()
                return@setOnClickListener
            }
            val rel = uiState.latestRelease ?: return@setOnClickListener
            val apkUrl = rel.apkDownloadUrl ?: return@setOnClickListener
            val apkName = rel.apkName ?: "LunarTerminal-${rel.tagName}.apk"
            val cached = uiState.downloadedApkFile
            if (cached != null && cached.isFile && cached.name == apkName) {
                launchApkInstaller(context, cached)
                return@setOnClickListener
            }

            backgroundJob?.cancel()
            backgroundJob = updaterScope.launch {
                updateState {
                    it.copy(
                        busy = false,
                        polling = false,
                        downloading = true,
                        progressIndeterminate = false,
                        progress = 0,
                        heroTitle = "Downloading Update",
                        heroSubtitle = "The installer will open automatically when finished.",
                        progressLabel = "0%  •  Connecting…",
                        primaryLabel = "Downloading…",
                        step3State = StepState.RUNNING,
                        step3Detail = "Downloading latest APK…"
                    )
                }

                val dl = downloadApk(appContext, apkUrl, apkName, rel.apkSizeBytes) { got, total ->
                    updaterScope.launch {
                        if (!uiState.downloading) {
                            return@launch
                        }
                        if (total > 0L) {
                            val pct = ((got * 100L) / total).toInt().coerceIn(0, 100)
                            val gotMb = String.format(Locale.US, "%.1f", got / (1024.0 * 1024.0))
                            val totMb = String.format(Locale.US, "%.1f", total / (1024.0 * 1024.0))
                            updateState {
                                it.copy(
                                    progressIndeterminate = false,
                                    progress = pct,
                                    progressLabel = "$pct%  •  $gotMb / $totMb MB"
                                )
                            }
                        } else {
                            updateState {
                                it.copy(
                                    progressIndeterminate = true,
                                    progressLabel = "Downloading…"
                                )
                            }
                        }
                    }
                }

                dl.onSuccess { file ->
                    if (!uiState.downloading) {
                        return@onSuccess
                    }
                    updateState {
                        it.copy(
                            downloading = false,
                            downloadedApkFile = file,
                            progressIndeterminate = false,
                            progress = 100,
                            heroTitle = "Download Complete",
                            heroSubtitle = "Opening installer. Follow the on-screen prompts to update.",
                            progressLabel = "100%  •  Ready to install",
                            primaryLabel = "Check Again",
                            step3State = StepState.DONE,
                            step3Detail = "Download complete"
                        )
                    }
                    launchApkInstaller(appContext, file)
                }.onFailure { err ->
                    if (err is CancellationException || !uiState.downloading) {
                        return@onFailure
                    }
                    updateState {
                        it.copy(
                            downloading = false,
                            progressIndeterminate = false,
                            progress = 0,
                            heroTitle = "Download Failed",
                            heroSubtitle = err.message ?: "Please try again.",
                            progressLabel = "Download interrupted",
                            primaryLabel = "Check for Updates",
                            primaryAccent = true,
                            step3State = StepState.ERROR,
                            step3Detail = "Download failed"
                        )
                    }
                }
            }
        }

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(scroll)

        stateListener = { s -> render(s) }
        render(uiState)

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            progressAnim?.cancel()
            // バックグラウンド処理は止めず、UIリスナーだけ外す
            stateListener = null
        }
        dialog.show()

        // すでにバックグラウンドで実行/監視中でなければ、現在状況だけ軽く読み込む
        if (backgroundJob?.isActive != true) {
            startUnifiedCheckInBackground(appContext, includeDriveSync = false)
        }
    }

    private fun openHttp(
        urlStr: String,
        acceptHeader: String,
        readTimeoutMs: Int = 20_000,
        ifNoneMatch: String? = null
    ): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", acceptHeader)
            setRequestProperty("User-Agent", "LunarTerminal-Android")
            if (!ifNoneMatch.isNullOrBlank()) {
                setRequestProperty("If-None-Match", ifNoneMatch)
            }
        }
    }

    private fun openHttpFollowingRedirects(
        startUrl: String,
        acceptHeader: String,
        readTimeoutMs: Int = 60_000
    ): HttpURLConnection {
        var current = startUrl
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", "LunarTerminal-Android")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw IllegalStateException("Empty redirect location (HTTP $code)")
                }
                current = URL(URL(current), loc).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }
}
