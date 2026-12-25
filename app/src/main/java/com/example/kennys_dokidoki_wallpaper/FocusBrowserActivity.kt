package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.view.WindowManager
import androidx.core.content.ContextCompat
import android.app.AlarmManager
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.os.Message
import android.os.SystemClock
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import java.io.File
import androidx.activity.result.contract.ActivityResultContracts
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import java.io.ByteArrayInputStream
import android.webkit.ServiceWorkerController
import android.webkit.ServiceWorkerClient
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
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
import android.widget.ImageView
import android.graphics.Shader
import android.graphics.RenderEffect
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    val detail: String = "",
    val referer: String = "",
    val origin: String = ""
)

/**
 * Lunar Browserのブックマーク／デトックス用ホワイトリストと
 * デトックス期間を端末へ永続化するストア。
 */
data class FocusAllowedApp(
    val packageName: String,
    val label: String
)

object FocusDetoxStore {
    private const val PREFS_NAME = "lunar_focus_detox_prefs"
    private const val KEY_DETOX_ACTIVE = "detox_active"
    private const val KEY_DETOX_END_MS = "detox_end_ms"
    private const val KEY_DETOX_END_ELAPSED_MS = "detox_end_elapsed_ms"
    private const val KEY_DETOX_BOOT_COUNT = "detox_boot_count"
    private const val KEY_CURRENT_URL = "current_url"
    private const val KEY_HOME_URL = "home_url"
    private const val KEY_WHITELIST_JSON = "whitelist_json"
    private const val KEY_APP_WHITELIST_JSON = "app_whitelist_json"
    private const val KEY_URL_TIMESTAMPS_JSON = "sync_url_timestamps_json"
    private const val KEY_DELETED_URLS_JSON = "sync_deleted_urls_json"
    private const val KEY_APP_TIMESTAMPS_JSON = "sync_app_timestamps_json"
    private const val KEY_DELETED_APPS_JSON = "sync_deleted_apps_json"
    private const val KEY_HOME_URL_UPDATED_MS = "sync_home_url_updated_ms"
    private const val KEY_SYNC_DIRTY = "sync_dirty_flag"
    private const val KEY_LAST_SYNC_MS = "sync_last_success_ms"
    private const val KEY_RECORD_PRESET = "video_record_quality_preset"
    private const val KEY_RECORD_SAVE_TREE_URI = "video_record_save_tree_uri"
    private const val KEY_RECORD_SAVE_FOLDER_LABEL = "video_record_save_folder_label"
    private const val KEY_NOTIFY_ON_FINISH = "detox_notify_on_finish"
    private const val KEY_DETOX_NOTIFIED = "detox_finish_notified"
    private const val KEY_COOLDOWN_TYPE = "detox_cooldown_audio_type"
    private const val KEY_COOLDOWN_REF = "detox_cooldown_audio_ref"
    private const val KEY_COOLDOWN_TITLE = "detox_cooldown_audio_title"
    private const val KEY_COOLDOWN_ARTIST = "detox_cooldown_audio_artist"
    const val DEFAULT_CLAIR_DE_LUNE_DRIVE_ID = "1nOoDE3itxksKNosnfZ4ccBxIy7LVezdh"
    const val ACTION_DETOX_EXPIRED = "com.example.kennys_dokidoki_wallpaper.ACTION_DETOX_EXPIRED"
    private const val NOTIF_CHANNEL_ID = "lunar_browser_detox_channel"
    private const val NOTIF_ID_DETOX_DONE = 26501

    @Volatile
    private var cachedDetoxActive: Boolean? = null

    @Volatile
    var isFocusBrowserForeground: Boolean = false

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun currentBootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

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
            val durMs = detoxMinutes.toLong() * 60_000L
            val calculated = System.currentTimeMillis() + durMs
            val endElapsed = SystemClock.elapsedRealtime() + durMs
            editor.putBoolean(KEY_DETOX_ACTIVE, true)
                .putLong(KEY_DETOX_END_MS, calculated)
                .putLong(KEY_DETOX_END_ELAPSED_MS, endElapsed)
                .putInt(KEY_DETOX_BOOT_COUNT, currentBootCount(context))
            cachedDetoxActive = true
            calculated
        } else {
            editor.putBoolean(KEY_DETOX_ACTIVE, false)
                .putLong(KEY_DETOX_END_MS, 0L)
                .putLong(KEY_DETOX_END_ELAPSED_MS, 0L)
            cachedDetoxActive = false
            0L
        }
        editor.apply()
        return endMs
    }

    fun isNotifyOnFinishEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NOTIFY_ON_FINISH, true)

    fun setNotifyOnFinishEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NOTIFY_ON_FINISH, enabled).apply()
    }

    fun getCooldownAudioType(context: Context): String =
        prefs(context).getString(KEY_COOLDOWN_TYPE, "auto").orEmpty().ifBlank { "auto" }

    fun getCooldownAudioRef(context: Context): String =
        prefs(context).getString(KEY_COOLDOWN_REF, "").orEmpty()

    fun getCooldownAudioTitle(context: Context): String =
        prefs(context).getString(KEY_COOLDOWN_TITLE, "").orEmpty()

    fun getCooldownAudioArtist(context: Context): String =
        prefs(context).getString(KEY_COOLDOWN_ARTIST, "").orEmpty()

    fun setCooldownAudio(context: Context, type: String, ref: String, title: String, artist: String) {
        prefs(context).edit()
            .putString(KEY_COOLDOWN_TYPE, type)
            .putString(KEY_COOLDOWN_REF, ref)
            .putString(KEY_COOLDOWN_TITLE, title)
            .putString(KEY_COOLDOWN_ARTIST, artist)
            .apply()
    }

    fun resetCooldownAudio(context: Context) {
        prefs(context).edit()
            .putString(KEY_COOLDOWN_TYPE, "auto")
            .putString(KEY_COOLDOWN_REF, "")
            .putString(KEY_COOLDOWN_TITLE, "")
            .putString(KEY_COOLDOWN_ARTIST, "")
            .apply()
    }

    private fun finishAlarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context.applicationContext, FocusDetoxBootReceiver::class.java).apply {
            action = ACTION_DETOX_EXPIRED
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(context.applicationContext, 26502, intent, flags)
    }

    fun scheduleFinishAlarm(context: Context, triggerAtWallMs: Long) {
        runCatching {
            val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = finishAlarmPendingIntent(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtWallMs, pi)
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAtWallMs, pi)
            }
        }
    }

    fun cancelFinishAlarm(context: Context) {
        runCatching {
            val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.cancel(finishAlarmPendingIntent(context))
        }
    }

    fun notifyDetoxFinishedIfEnabled(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_DETOX_NOTIFIED, false)) return
        p.edit().putBoolean(KEY_DETOX_NOTIFIED, true).apply()
        if (!isNotifyOnFinishEnabled(context)) return
        runCatching {
            val appCtx = context.applicationContext
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    "Lunar Browser デトックス通知",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }
            val openPi = PendingIntent.getActivity(
                appCtx,
                26503,
                FocusBrowserActivity.createLaunchIntent(appCtx),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            )
            val notif = NotificationCompat.Builder(appCtx, NOTIF_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Lunar Browser")
                .setContentText("デトックスが終わりました")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .build()
            nm.notify(NOTIF_ID_DETOX_DONE, notif)
        }
    }

    fun startDetoxSeconds(context: Context, totalSeconds: Long): Long {
        if (totalSeconds <= 0L) {
            stopDetox(context)
            return 0L
        }
        val clampedSec = totalSeconds.coerceIn(1L, 24L * 3600L)
        val durMs = clampedSec * 1000L
        val endMs = System.currentTimeMillis() + durMs
        val endElapsed = SystemClock.elapsedRealtime() + durMs
        prefs(context).edit()
            .putBoolean(KEY_DETOX_ACTIVE, true)
            .putBoolean(KEY_DETOX_NOTIFIED, false)
            .putLong(KEY_DETOX_END_MS, endMs)
            .putLong(KEY_DETOX_END_ELAPSED_MS, endElapsed)
            .putInt(KEY_DETOX_BOOT_COUNT, currentBootCount(context))
            .apply()
        cachedDetoxActive = true
        scheduleFinishAlarm(context, endMs)
        return endMs
    }

    fun startDetoxOnly(context: Context, detoxMinutes: Int): Long {
        if (detoxMinutes <= 0) {
            stopDetox(context)
            return 0L
        }
        return startDetoxSeconds(context, detoxMinutes.toLong() * 60L)
    }

    fun stopDetox(context: Context) {
        cachedDetoxActive = false
        cancelFinishAlarm(context)
        prefs(context).edit()
            .putBoolean(KEY_DETOX_ACTIVE, false)
            .putBoolean(KEY_DETOX_NOTIFIED, true)
            .putLong(KEY_DETOX_END_MS, 0L)
            .putLong(KEY_DETOX_END_ELAPSED_MS, 0L)
            .apply()
    }

    /** AccessibilityService の高頻度イベント用・超軽量キャッシュ判定 */
    fun isDetoxActiveFast(context: Context): Boolean {
        val cached = cachedDetoxActive
        if (cached != null) return cached
        return isDetoxActive(context)
    }

    /** 同一ブート内は経過時間(elapsedRealtime)で判定し、システム時刻改ざんによる解除を防止 */
    fun remainingMs(context: Context): Long {
        val p = prefs(context)
        if (!p.getBoolean(KEY_DETOX_ACTIVE, false)) {
            cachedDetoxActive = false
            return 0L
        }
        val savedBoot = p.getInt(KEY_DETOX_BOOT_COUNT, -2)
        val curBoot = currentBootCount(context)
        val endElapsed = p.getLong(KEY_DETOX_END_ELAPSED_MS, 0L)
        val endWall = p.getLong(KEY_DETOX_END_MS, 0L)

        val rem = if (savedBoot >= 0 && curBoot == savedBoot && endElapsed > 0L) {
            endElapsed - SystemClock.elapsedRealtime()
        } else {
            // 再起動後は壁時計から残りを算出し、新ブートの elapsedRealtime に再固定する
            val wallRem = endWall - System.currentTimeMillis()
            if (wallRem > 0L && curBoot >= 0) {
                p.edit()
                    .putLong(KEY_DETOX_END_ELAPSED_MS, SystemClock.elapsedRealtime() + wallRem)
                    .putInt(KEY_DETOX_BOOT_COUNT, curBoot)
                    .apply()
            }
            wallRem
        }

        if (rem <= 0L) {
            notifyDetoxFinishedIfEnabled(context)
            stopDetox(context)
            return 0L
        }
        cachedDetoxActive = true
        return rem
    }

    fun isDetoxActive(context: Context): Boolean {
        return remainingMs(context) > 0L
    }

    fun getEndTimeMs(context: Context): Long {
        val rem = remainingMs(context)
        if (rem <= 0L) return 0L
        return System.currentTimeMillis() + rem
    }

    fun getCurrentUrl(context: Context): String {
        return prefs(context).getString(KEY_CURRENT_URL, "").orEmpty()
    }

    fun setCurrentUrl(context: Context, url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) return
        prefs(context).edit().putString(KEY_CURRENT_URL, clean).apply()
    }

    fun getRecordPreset(context: Context): String {
        val raw = prefs(context).getString(KEY_RECORD_PRESET, FocusVideoRecordService.PRESET_BALANCED).orEmpty()
        return when (raw) {
            FocusVideoRecordService.PRESET_HIGH,
            FocusVideoRecordService.PRESET_ASMR -> raw
            else -> FocusVideoRecordService.PRESET_BALANCED
        }
    }

    fun setRecordPreset(context: Context, preset: String) {
        prefs(context).edit().putString(KEY_RECORD_PRESET, preset).apply()
    }

    fun getRecordPresetLabel(preset: String): String = when (preset) {
        FocusVideoRecordService.PRESET_HIGH -> "高画質 HEVC (最大1080p)"
        FocusVideoRecordService.PRESET_ASMR -> "ASMR極小 HEVC (低動き圧縮＋高音質192k)"
        else -> "省容量バランス HEVC (最大720p・おすすめ)"
    }

    fun getRecordSaveTreeUri(context: Context): String {
        return prefs(context).getString(KEY_RECORD_SAVE_TREE_URI, "").orEmpty().trim()
    }

    fun getRecordSaveFolderLabel(context: Context): String {
        val uri = getRecordSaveTreeUri(context)
        if (uri.isEmpty()) return "Downloads（標準）"
        return prefs(context).getString(KEY_RECORD_SAVE_FOLDER_LABEL, "").orEmpty().trim()
            .ifBlank { "選択済みフォルダ" }
    }

    fun setRecordSaveFolder(context: Context, treeUri: String, label: String) {
        prefs(context).edit()
            .putString(KEY_RECORD_SAVE_TREE_URI, treeUri.trim())
            .putString(KEY_RECORD_SAVE_FOLDER_LABEL, label.trim())
            .apply()
    }

    fun clearRecordSaveFolder(context: Context) {
        prefs(context).edit()
            .remove(KEY_RECORD_SAVE_TREE_URI)
            .remove(KEY_RECORD_SAVE_FOLDER_LABEL)
            .apply()
    }

    fun getHomeUrl(context: Context): String {
        return prefs(context).getString(KEY_HOME_URL, "").orEmpty().trim()
    }

    fun getHomeUrlUpdatedMs(context: Context): Long {
        return prefs(context).getLong(KEY_HOME_URL_UPDATED_MS, 0L)
    }

    fun setHomeUrl(context: Context, url: String, syncToCloud: Boolean = true) {
        val clean = url.trim()
        val now = System.currentTimeMillis()
        prefs(context).edit()
            .putString(KEY_HOME_URL, clean)
            .putLong(KEY_HOME_URL_UPDATED_MS, now)
            .putBoolean(KEY_SYNC_DIRTY, true)
            .apply()
        if (syncToCloud) {
            FocusBrowserCloudSync.schedulePush(context)
        }
    }

    internal fun getTimestampMap(context: Context, key: String): MutableMap<String, Long> {
        val raw = prefs(context).getString(key, "{}").orEmpty()
        val out = LinkedHashMap<String, Long>()
        runCatching {
            val obj = JSONObject(raw)
            val it = obj.keys()
            while (it.hasNext()) {
                val rawKey = it.next()
                val k = rawKey.trim().lowercase(Locale.US)
                val v = obj.optLong(rawKey, 0L)
                if (k.isNotEmpty() && v > 0L) {
                    out[k] = v
                }
            }
        }
        return out
    }

    private fun saveTimestampMap(editor: android.content.SharedPreferences.Editor, key: String, map: Map<String, Long>) {
        val obj = JSONObject()
        for ((k, v) in map) {
            if (k.isNotBlank() && v > 0L) {
                obj.put(k.trim().lowercase(Locale.US), v)
            }
        }
        editor.putString(key, obj.toString())
    }

    internal fun isSyncDirty(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SYNC_DIRTY, false)

    internal fun setSyncDirty(context: Context, dirty: Boolean) {
        prefs(context).edit().putBoolean(KEY_SYNC_DIRTY, dirty).apply()
    }

    internal fun getLastSyncMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_SYNC_MS, 0L)

    internal fun setLastSyncMs(context: Context, ts: Long) {
        prefs(context).edit().putLong(KEY_LAST_SYNC_MS, ts).apply()
    }

    internal fun getUrlTimestamps(context: Context): MutableMap<String, Long> =
        getTimestampMap(context, KEY_URL_TIMESTAMPS_JSON)

    internal fun getDeletedUrls(context: Context): MutableMap<String, Long> =
        getTimestampMap(context, KEY_DELETED_URLS_JSON)

    internal fun getAppTimestamps(context: Context): MutableMap<String, Long> =
        getTimestampMap(context, KEY_APP_TIMESTAMPS_JSON)

    internal fun getDeletedApps(context: Context): MutableMap<String, Long> =
        getTimestampMap(context, KEY_DELETED_APPS_JSON)

    internal fun applyMergedCloudState(
        context: Context,
        homeUrl: String,
        homeUrlUpdatedMs: Long,
        whitelist: List<FocusWhitelistEntry>,
        urlTimestamps: Map<String, Long>,
        deletedUrls: Map<String, Long>,
        allowedApps: List<FocusAllowedApp>,
        appTimestamps: Map<String, Long>,
        deletedApps: Map<String, Long>
    ) {
        val appArr = JSONArray()
        allowedApps.distinctBy { it.packageName.lowercase(Locale.US) }
            .sortedBy { it.label.lowercase(Locale.US) }
            .forEach { a ->
                appArr.put(
                    JSONObject()
                        .put("packageName", a.packageName)
                        .put("label", a.label)
                )
            }
        val editor = prefs(context).edit()
            .putString(KEY_HOME_URL, homeUrl.trim())
            .putLong(KEY_HOME_URL_UPDATED_MS, homeUrlUpdatedMs)
            .putString(KEY_WHITELIST_JSON, serializeWhitelist(whitelist))
            .putString(KEY_APP_WHITELIST_JSON, appArr.toString())
        saveTimestampMap(editor, KEY_URL_TIMESTAMPS_JSON, urlTimestamps)
        saveTimestampMap(editor, KEY_DELETED_URLS_JSON, deletedUrls)
        saveTimestampMap(editor, KEY_APP_TIMESTAMPS_JSON, appTimestamps)
        saveTimestampMap(editor, KEY_DELETED_APPS_JSON, deletedApps)
        editor.apply()
    }

    fun getWhitelist(context: Context): List<FocusWhitelistEntry> {
        val raw = prefs(context).getString(KEY_WHITELIST_JSON, "[]").orEmpty()
        val out = mutableListOf<FocusWhitelistEntry>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (url.isEmpty()) continue
                val title = obj.optString("title").trim().ifEmpty { url }
                val mode = FocusWhitelistEntry.normalizeMode(obj.optString("matchMode"))
                out.add(FocusWhitelistEntry(title = title, url = url, matchMode = mode))
            }
        }
        return out
    }

    private fun serializeWhitelist(entries: List<FocusWhitelistEntry>): String {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("title", e.title)
                    put("url", e.url)
                    put("matchMode", FocusWhitelistEntry.normalizeMode(e.matchMode))
                }
            )
        }
        return arr.toString()
    }

    private fun mergeWhitelistJsonInternal(context: Context, incomingJson: String): String {
        val existing = getWhitelist(context).toMutableList()
        val existingUrls = existing.map { it.url.lowercase(Locale.US) }.toMutableSet()
        runCatching {
            val arr = JSONArray(incomingJson)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (url.isEmpty()) continue
                val title = obj.optString("title").trim().ifEmpty { url }
                val mode = FocusWhitelistEntry.normalizeMode(obj.optString("matchMode"))
                if (existingUrls.add(url.lowercase(Locale.US))) {
                    existing.add(FocusWhitelistEntry(title = title, url = url, matchMode = mode))
                }
            }
        }
        return serializeWhitelist(existing)
    }

    fun addWhitelistEntry(context: Context, entry: FocusWhitelistEntry, syncToCloud: Boolean = true) {
        val list = getWhitelist(context).toMutableList()
        val idx = list.indexOfFirst { it.url.equals(entry.url, ignoreCase = true) }
        if (idx >= 0) {
            list[idx] = entry
        } else {
            list.add(entry)
        }
        val key = entry.url.trim().lowercase(Locale.US)
        val now = System.currentTimeMillis()
        val tsMap = getUrlTimestamps(context)
        val delMap = getDeletedUrls(context)
        tsMap[key] = now
        delMap.remove(key)
        val editor = prefs(context).edit()
            .putString(KEY_WHITELIST_JSON, serializeWhitelist(list))
            .putBoolean(KEY_SYNC_DIRTY, true)
        saveTimestampMap(editor, KEY_URL_TIMESTAMPS_JSON, tsMap)
        saveTimestampMap(editor, KEY_DELETED_URLS_JSON, delMap)
        editor.apply()
        if (syncToCloud) {
            FocusBrowserCloudSync.schedulePush(context)
        }
    }

    fun removeWhitelistEntry(context: Context, url: String, syncToCloud: Boolean = true) {
        val list = getWhitelist(context).filterNot { it.url.equals(url, ignoreCase = true) }
        val key = url.trim().lowercase(Locale.US)
        val now = System.currentTimeMillis()
        val tsMap = getUrlTimestamps(context)
        val delMap = getDeletedUrls(context)
        tsMap.remove(key)
        if (key.isNotEmpty()) {
            delMap[key] = now
        }
        val editor = prefs(context).edit()
            .putString(KEY_WHITELIST_JSON, serializeWhitelist(list))
            .putBoolean(KEY_SYNC_DIRTY, true)
        saveTimestampMap(editor, KEY_URL_TIMESTAMPS_JSON, tsMap)
        saveTimestampMap(editor, KEY_DELETED_URLS_JSON, delMap)
        editor.apply()
        if (syncToCloud) {
            FocusBrowserCloudSync.schedulePush(context)
        }
    }

    fun getAllowedApps(context: Context): List<FocusAllowedApp> {
        val raw = prefs(context).getString(KEY_APP_WHITELIST_JSON, "[]").orEmpty()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val pkg = o.optString("packageName").trim()
                    if (pkg.isEmpty()) continue
                    val label = o.optString("label").trim().ifEmpty { pkg }
                    add(FocusAllowedApp(pkg, label))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveAllowedApps(context: Context, apps: List<FocusAllowedApp>) {
        val arr = JSONArray()
        apps.distinctBy { it.packageName.lowercase(Locale.US) }
            .sortedBy { it.label.lowercase(Locale.US) }
            .forEach { a ->
                arr.put(
                    JSONObject()
                        .put("packageName", a.packageName)
                        .put("label", a.label)
                )
            }
        prefs(context).edit().putString(KEY_APP_WHITELIST_JSON, arr.toString()).apply()
    }

    fun toggleAllowedApp(context: Context, app: FocusAllowedApp, syncToCloud: Boolean = true): Boolean {
        val list = getAllowedApps(context).toMutableList()
        val idx = list.indexOfFirst { it.packageName.equals(app.packageName, ignoreCase = true) }
        val added = if (idx >= 0) {
            list.removeAt(idx)
            false
        } else {
            list.add(app)
            true
        }
        saveAllowedApps(context, list)
        val key = app.packageName.trim().lowercase(Locale.US)
        val now = System.currentTimeMillis()
        val tsMap = getAppTimestamps(context)
        val delMap = getDeletedApps(context)
        if (added) {
            tsMap[key] = now
            delMap.remove(key)
        } else {
            tsMap.remove(key)
            if (key.isNotEmpty()) delMap[key] = now
        }
        val editor = prefs(context).edit().putBoolean(KEY_SYNC_DIRTY, true)
        saveTimestampMap(editor, KEY_APP_TIMESTAMPS_JSON, tsMap)
        saveTimestampMap(editor, KEY_DELETED_APPS_JSON, delMap)
        editor.apply()
        if (syncToCloud) {
            FocusBrowserCloudSync.schedulePush(context)
        }
        return added
    }

    fun removeAllowedApp(context: Context, packageName: String, syncToCloud: Boolean = true) {
        val list = getAllowedApps(context).filterNot { it.packageName.equals(packageName, ignoreCase = true) }
        saveAllowedApps(context, list)
        val key = packageName.trim().lowercase(Locale.US)
        val now = System.currentTimeMillis()
        val tsMap = getAppTimestamps(context)
        val delMap = getDeletedApps(context)
        tsMap.remove(key)
        if (key.isNotEmpty()) delMap[key] = now
        val editor = prefs(context).edit().putBoolean(KEY_SYNC_DIRTY, true)
        saveTimestampMap(editor, KEY_APP_TIMESTAMPS_JSON, tsMap)
        saveTimestampMap(editor, KEY_DELETED_APPS_JSON, delMap)
        editor.apply()
        if (syncToCloud) {
            FocusBrowserCloudSync.schedulePush(context)
        }
    }

    fun isAppAllowed(context: Context, packageName: String): Boolean {
        val target = packageName.trim()
        if (target.isEmpty()) return false
        return getAllowedApps(context).any { it.packageName.equals(target, ignoreCase = true) }
    }

    fun toStatusJson(context: Context): JSONObject {
        val active = isDetoxActive(context)
        val endMs = if (active) getEndTimeMs(context) else 0L
        val remMs = if (active) remainingMs(context) else 0L
        return JSONObject().apply {
            put("active", active)
            put("endTimeMs", endMs)
            put("remainingMs", remMs)
            put("currentUrl", getCurrentUrl(context))
            put("whitelistCount", getWhitelist(context).size)
        }
    }

    fun isUrlAllowed(context: Context, candidateUrl: String?): Boolean {
        val raw = candidateUrl?.trim().orEmpty()
        if (raw.isEmpty()) return false
        if (raw.startsWith("about:blank") || raw.startsWith("data:") || raw.startsWith("blob:")) {
            return true
        }
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "http" && scheme != "https") return false

        val whitelist = getWhitelist(context)
        if (whitelist.isEmpty()) {
            val current = getCurrentUrl(context)
            if (current.isEmpty()) return true
            return matchesEntry(
                uri,
                FocusWhitelistEntry(title = current, url = current, matchMode = FocusWhitelistEntry.MATCH_DOMAIN)
            )
        }
        return whitelist.any { matchesEntry(uri, it) }
    }

    private fun matchesEntry(candidate: Uri, entry: FocusWhitelistEntry): Boolean {
        val base = runCatching { Uri.parse(entry.url) }.getOrNull() ?: return false
        val candHost = normalizeHost(candidate.host)
        val baseHost = normalizeHost(base.host)
        if (candHost.isEmpty() || baseHost.isEmpty()) return false

        return when (FocusWhitelistEntry.normalizeMode(entry.matchMode)) {
            FocusWhitelistEntry.MATCH_EXACT -> {
                candHost == baseHost &&
                    normalizePath(candidate.path) == normalizePath(base.path) &&
                    (base.query.isNullOrEmpty() || candidate.query == base.query)
            }
            FocusWhitelistEntry.MATCH_PREFIX -> {
                val basePath = normalizePath(base.path)
                val candPath = normalizePath(candidate.path)
                (candHost == baseHost || candHost.endsWith(".$baseHost")) &&
                    (basePath == "/" || candPath == basePath || candPath.startsWith("$basePath/"))
            }
            else -> {
                candHost == baseHost || candHost.endsWith(".$baseHost")
            }
        }
    }

    private fun normalizeHost(host: String?): String {
        val lower = host?.trim()?.lowercase(Locale.US).orEmpty()
        return if (lower.startsWith("www.")) lower.removePrefix("www.") else lower
    }

    private fun normalizePath(path: String?): String {
        val p = path?.trim().orEmpty()
        if (p.isEmpty() || p == "/") return "/"
        return p.trimEnd('/')
    }

    private const val CUSTOM_UI_FILE = "focus_browser_ui.html"

    @Volatile
    var customUiVersion: Long = 0L
        private set

    fun saveCustomUiHtml(context: Context, html: String) {
        val file = File(context.applicationContext.filesDir, CUSTOM_UI_FILE)
        runCatching {
            if (html.isBlank()) {
                if (file.exists()) file.delete()
            } else {
                file.writeText(html, Charsets.UTF_8)
            }
            customUiVersion = System.currentTimeMillis()
        }
    }

    fun getCustomUiHtml(context: Context): String? {
        val file = File(context.applicationContext.filesDir, CUSTOM_UI_FILE)
        if (!file.exists() || file.length() <= 0L) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun formatRemaining(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}

/**
 * Lunar Browser本体（Apple Music スタイル UI）。
 *
 * - 左上ハンバーガー（☰）からスライドインするサイドバーに
 *   デトックス設定（時・分・秒スワイプホイール）、パワーコマンド、ホワイトリスト管理を集約。
 * - 通常時は自由なアドレスバーブラウジング＋埋め込み動画/音声強制抽出・PC版切替・JS実行・リンク抽出。
 * - デトックス開始時はホワイトリスト限定（ドメイン派生URL自動許可）＋端末ロックへシームレス切替。
 */
/**
 * 端末再起動後にもデトックス期間が残っていれば即座にタイマーを再固定し、
 * ロック解除状態ならブラウザを前面へ復帰させるレシーバー。
 */
class FocusDetoxBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == FocusDetoxStore.ACTION_DETOX_EXPIRED) {
            runCatching {
                // remainingMs() が 0 以下なら自動で「デトックスが終わりました」通知を発火して終了する
                if (FocusDetoxStore.remainingMs(context) <= 0L) {
                    FocusDetoxStore.notifyDetoxFinishedIfEnabled(context)
                }
            }
            return
        }
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        runCatching {
            if (FocusDetoxStore.isDetoxActive(context)) {
                FocusDetoxStore.scheduleFinishAlarm(context, FocusDetoxStore.getEndTimeMs(context))
                context.startActivity(FocusBrowserActivity.createLaunchIntent(context))
            }
        }
    }
}

/**
 * Lunar Browser のホワイトリスト URL・ホワイトリストアプリ・ホーム URL を
 * Google Drive (My digital record/user data/focus_browser_sync.json) 経由で
 * 複数端末（スマホ・タブレット等）間で自動双方向同期するモジュール。
 *
 * - 項目ごとの更新タイムスタンプ＋削除トゥームストーンで LWW マージするため、
 *   別端末で追加したお気に入り URL やアプリを消さずに統合し、削除も正しく反映される。
 * - デトックス実行中は設定改ざん防止のためクラウドからの上書き取得をスキップする。
 */
object FocusBrowserCloudSync {
    private const val REMOTE_FILE_NAME = "focus_browser_sync.json"
    private const val PUSH_DEBOUNCE_MS = 2_500L
    private const val PULL_MIN_INTERVAL_MS = 15_000L
    private const val TOMBSTONE_TTL_MS = 90L * 24L * 60L * 60L * 1000L

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var pushJob: Job? = null

    @Volatile
    private var lastAttemptMs: Long = 0L

    data class SyncResult(
        val ok: Boolean,
        val changedLocal: Boolean = false,
        val urlCount: Int = 0,
        val appCount: Int = 0,
        val message: String = ""
    )

    private data class Snapshot(
        val homeUrl: String,
        val homeUrlUpdatedMs: Long,
        val whitelist: Map<String, Pair<FocusWhitelistEntry, Long>>,
        val deletedUrls: Map<String, Long>,
        val allowedApps: Map<String, Pair<FocusAllowedApp, Long>>,
        val deletedApps: Map<String, Long>
    )

    fun schedulePush(context: Context) {
        val app = context.applicationContext
        pushJob?.cancel()
        pushJob = bgScope.launch {
            delay(PUSH_DEBOUNCE_MS)
            runCatching { syncInternal(app, forcePush = true) }
        }
    }

    fun pullAndMergeAsync(
        context: Context,
        force: Boolean = false,
        onComplete: ((SyncResult) -> Unit)? = null
    ) {
        val app = context.applicationContext
        bgScope.launch {
            val result = runCatching {
                val now = System.currentTimeMillis()
                if (!force && !FocusDetoxStore.isSyncDirty(app) && (now - lastAttemptMs) < PULL_MIN_INTERVAL_MS) {
                    return@runCatching SyncResult(
                        ok = true,
                        changedLocal = false,
                        urlCount = FocusDetoxStore.getWhitelist(app).size,
                        appCount = FocusDetoxStore.getAllowedApps(app).size,
                        message = "skipped"
                    )
                }
                syncInternal(app, forcePush = force)
            }.getOrElse { e ->
                SyncResult(
                    ok = false,
                    message = e.message.orEmpty().ifBlank { "同期エラー" }
                )
            }
            if (onComplete != null) {
                mainHandler.post { onComplete(result) }
            }
        }
    }

    private suspend fun syncInternal(app: Context, forcePush: Boolean): SyncResult = withContext(Dispatchers.IO) {
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return@withContext SyncResult(ok = false, message = "Google Drive連携が未設定です")
        }
        if (FocusDetoxStore.isDetoxActive(app)) {
            return@withContext SyncResult(ok = false, message = "デトックス中は同期を保留します")
        }

        syncMutex.withLock {
            lastAttemptMs = System.currentTimeMillis()
            val local = loadLocalSnapshot(app)
            var remote: Snapshot? = null
            var remoteExists = false
            var uploaded = false
            var abortedReason: String? = null

            var merged: Snapshot = local
            var changedLocal = false

            DriveSessionCache.withValidSession(app, url, token) { session ->
                val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY].orEmpty()
                if (diaryMediaFolderId.isBlank()) {
                    abortedReason = "Drive同期フォルダを特定できませんでした"
                    return@withValidSession
                }
                val remoteInfo = GoogleDriveClient.findUserDataJsonDirect(
                    accessToken = session.accessToken,
                    diaryMediaFolderId = diaryMediaFolderId,
                    fileName = REMOTE_FILE_NAME
                )
                if (remoteInfo != null) {
                    remoteExists = true
                    val rawText = runCatching {
                        GoogleDriveClient.downloadFileTextDirect(session.accessToken, remoteInfo.fileId)
                    }.getOrNull()
                    if (rawText == null) {
                        abortedReason = "Driveデータのダウンロードに失敗したため上書きを中止しました"
                        return@withValidSession
                    }
                    val parsedRemote = parseRemoteSnapshot(rawText)
                    if (parsedRemote == null) {
                        abortedReason = "Driveデータの解析に失敗したため上書きを中止しました"
                        return@withValidSession
                    }
                    remote = parsedRemote
                }

                merged = if (remote != null) {
                    mergeSnapshots(local, remote!!)
                } else {
                    pruneTombstones(local)
                }

                changedLocal = !snapshotsEquivalent(local, merged)
                if (changedLocal) {
                    saveLocalSnapshot(app, merged)
                }

                val hasAnyData = merged.whitelist.isNotEmpty() ||
                    merged.allowedApps.isNotEmpty() ||
                    merged.homeUrl.isNotEmpty() ||
                    merged.deletedUrls.isNotEmpty() ||
                    merged.deletedApps.isNotEmpty()

                val remoteDiffers = remote != null && !snapshotsEquivalent(remote!!, merged)
                val shouldUpload = if (!remoteExists) {
                    hasAnyData
                } else {
                    // 既存のDriveファイルがある場合は、必ずマージ後に差分があるときだけ書き戻す
                    // （空端末からの上書きや無意味な再アップロードを完全に防ぐ）
                    remoteDiffers
                }

                if (shouldUpload) {
                    val jsonText = serializeSnapshot(merged).toString(2)
                    GoogleDriveClient.upsertUserDataJsonDirect(
                        accessToken = session.accessToken,
                        diaryMediaFolderId = diaryMediaFolderId,
                        fileName = REMOTE_FILE_NAME,
                        jsonText = jsonText
                    )
                    uploaded = true
                }

                FocusDetoxStore.setSyncDirty(app, false)
                FocusDetoxStore.setLastSyncMs(app, System.currentTimeMillis())
            }

            if (abortedReason != null) {
                return@withContext SyncResult(
                    ok = false,
                    changedLocal = false,
                    urlCount = local.whitelist.size,
                    appCount = local.allowedApps.size,
                    message = abortedReason!!
                )
            }

            val msg = when {
                changedLocal && uploaded -> "Driveと双方向同期しました"
                changedLocal -> "Driveから最新リストを取得しました"
                uploaded -> "Driveへ保存しました"
                else -> "最新の状態です"
            }
            SyncResult(
                ok = true,
                changedLocal = changedLocal,
                urlCount = merged.whitelist.size,
                appCount = merged.allowedApps.size,
                message = msg
            )
        }
    }

    private fun loadLocalSnapshot(app: Context): Snapshot {
        val homeUrl = FocusDetoxStore.getHomeUrl(app)
        val homeTsRaw = FocusDetoxStore.getHomeUrlUpdatedMs(app)
        val homeTs = if (homeTsRaw > 0L) homeTsRaw else if (homeUrl.isNotEmpty()) 1L else 0L

        val urlTsMap = FocusDetoxStore.getUrlTimestamps(app)
        val delUrlMap = FocusDetoxStore.getDeletedUrls(app)
        val wlMap = LinkedHashMap<String, Pair<FocusWhitelistEntry, Long>>()
        FocusDetoxStore.getWhitelist(app).forEach { entry ->
            val key = entry.url.trim().lowercase(Locale.US)
            if (key.isNotEmpty()) {
                val ts = (urlTsMap[key] ?: 1L).coerceAtLeast(1L)
                wlMap[key] = entry to ts
            }
        }

        val appTsMap = FocusDetoxStore.getAppTimestamps(app)
        val delAppMap = FocusDetoxStore.getDeletedApps(app)
        val appsMap = LinkedHashMap<String, Pair<FocusAllowedApp, Long>>()
        FocusDetoxStore.getAllowedApps(app).forEach { allowed ->
            val key = allowed.packageName.trim().lowercase(Locale.US)
            if (key.isNotEmpty()) {
                val ts = (appTsMap[key] ?: 1L).coerceAtLeast(1L)
                appsMap[key] = allowed to ts
            }
        }

        return Snapshot(
            homeUrl = homeUrl,
            homeUrlUpdatedMs = homeTs,
            whitelist = wlMap,
            deletedUrls = delUrlMap,
            allowedApps = appsMap,
            deletedApps = delAppMap
        )
    }

    private fun saveLocalSnapshot(app: Context, snapshot: Snapshot) {
        val wlEntries = snapshot.whitelist.values.map { it.first }
        val urlTs = LinkedHashMap<String, Long>()
        snapshot.whitelist.forEach { (k, pair) -> urlTs[k] = pair.second }

        val appEntries = snapshot.allowedApps.values.map { it.first }
        val appTs = LinkedHashMap<String, Long>()
        snapshot.allowedApps.forEach { (k, pair) -> appTs[k] = pair.second }

        FocusDetoxStore.applyMergedCloudState(
            context = app,
            homeUrl = snapshot.homeUrl,
            homeUrlUpdatedMs = snapshot.homeUrlUpdatedMs,
            whitelist = wlEntries,
            urlTimestamps = urlTs,
            deletedUrls = snapshot.deletedUrls,
            allowedApps = appEntries,
            appTimestamps = appTs,
            deletedApps = snapshot.deletedApps
        )
    }

    private fun parseRemoteSnapshot(rawText: String?): Snapshot? {
        if (rawText.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(rawText)
            val fallbackTs = root.optLong("updated_at_ms", 1L).coerceAtLeast(1L)
            val homeUrl = root.optString("home_url", "").trim()
            val homeTsRaw = root.optLong("home_url_updated_at_ms", 0L)
            val homeTs = if (homeTsRaw > 0L) homeTsRaw else if (homeUrl.isNotEmpty()) fallbackTs else 0L

            val wlMap = LinkedHashMap<String, Pair<FocusWhitelistEntry, Long>>()
            val wlArr = root.optJSONArray("whitelist")
            if (wlArr != null) {
                for (i in 0 until wlArr.length()) {
                    val o = wlArr.optJSONObject(i) ?: continue
                    val u = o.optString("url", "").trim()
                    if (u.isEmpty()) continue
                    val title = o.optString("title", "").trim().ifEmpty { u }
                    val mode = FocusWhitelistEntry.normalizeMode(o.optString("matchMode"))
                    val ts = o.optLong("updated_at_ms", fallbackTs).coerceAtLeast(1L)
                    wlMap[u.lowercase(Locale.US)] = FocusWhitelistEntry(title, u, mode) to ts
                }
            }

            val delUrls = LinkedHashMap<String, Long>()
            val delUrlsObj = root.optJSONObject("deleted_urls")
            if (delUrlsObj != null) {
                val it = delUrlsObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = delUrlsObj.optLong(k, 0L)
                    val norm = k.trim().lowercase(Locale.US)
                    if (norm.isNotEmpty() && v > 0L) delUrls[norm] = v
                }
            }

            val appsMap = LinkedHashMap<String, Pair<FocusAllowedApp, Long>>()
            val appsArr = root.optJSONArray("allowed_apps")
            if (appsArr != null) {
                for (i in 0 until appsArr.length()) {
                    val o = appsArr.optJSONObject(i) ?: continue
                    val pkg = o.optString("packageName", "").trim()
                    if (pkg.isEmpty()) continue
                    val label = o.optString("label", "").trim().ifEmpty { pkg }
                    val ts = o.optLong("updated_at_ms", fallbackTs).coerceAtLeast(1L)
                    appsMap[pkg.lowercase(Locale.US)] = FocusAllowedApp(pkg, label) to ts
                }
            }

            val delApps = LinkedHashMap<String, Long>()
            val delAppsObj = root.optJSONObject("deleted_apps")
            if (delAppsObj != null) {
                val it = delAppsObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = delAppsObj.optLong(k, 0L)
                    val norm = k.trim().lowercase(Locale.US)
                    if (norm.isNotEmpty() && v > 0L) delApps[norm] = v
                }
            }

            Snapshot(
                homeUrl = homeUrl,
                homeUrlUpdatedMs = homeTs,
                whitelist = wlMap,
                deletedUrls = delUrls,
                allowedApps = appsMap,
                deletedApps = delApps
            )
        }.getOrNull()
    }

    private fun serializeSnapshot(s: Snapshot): JSONObject {
        val now = System.currentTimeMillis()
        val wlArr = JSONArray()
        s.whitelist.values.forEach { (e, ts) ->
            wlArr.put(
                JSONObject().apply {
                    put("title", e.title)
                    put("url", e.url)
                    put("matchMode", FocusWhitelistEntry.normalizeMode(e.matchMode))
                    put("updated_at_ms", ts)
                }
            )
        }
        val delUrlsObj = JSONObject()
        s.deletedUrls.forEach { (k, v) -> delUrlsObj.put(k, v) }

        val appsArr = JSONArray()
        s.allowedApps.values
            .sortedBy { it.first.label.lowercase(Locale.US) }
            .forEach { (a, ts) ->
                appsArr.put(
                    JSONObject().apply {
                        put("packageName", a.packageName)
                        put("label", a.label)
                        put("updated_at_ms", ts)
                    }
                )
            }
        val delAppsObj = JSONObject()
        s.deletedApps.forEach { (k, v) -> delAppsObj.put(k, v) }

        return JSONObject().apply {
            put("schema_version", 1)
            put("updated_at_ms", now)
            put("updated_by", Build.MODEL.orEmpty().trim().ifBlank { "Android" })
            put("home_url", s.homeUrl)
            put("home_url_updated_at_ms", s.homeUrlUpdatedMs)
            put("whitelist", wlArr)
            put("deleted_urls", delUrlsObj)
            put("allowed_apps", appsArr)
            put("deleted_apps", delAppsObj)
        }
    }

    private fun pruneTombstones(s: Snapshot): Snapshot {
        val cutoff = System.currentTimeMillis() - TOMBSTONE_TTL_MS
        return s.copy(
            deletedUrls = s.deletedUrls.filterValues { it >= cutoff },
            deletedApps = s.deletedApps.filterValues { it >= cutoff }
        )
    }

    private fun mergeSnapshots(local: Snapshot, remote: Snapshot): Snapshot {
        val cutoff = System.currentTimeMillis() - TOMBSTONE_TTL_MS

        // Home URL: newer timestamp wins; non-empty wins if other side never set it (ts == 0)
        val (mergedHome, mergedHomeTs) = when {
            remote.homeUrlUpdatedMs > local.homeUrlUpdatedMs -> remote.homeUrl to remote.homeUrlUpdatedMs
            local.homeUrlUpdatedMs > remote.homeUrlUpdatedMs -> local.homeUrl to local.homeUrlUpdatedMs
            local.homeUrl.isNotEmpty() -> local.homeUrl to local.homeUrlUpdatedMs
            else -> remote.homeUrl to remote.homeUrlUpdatedMs
        }

        // URL whitelist + tombstones
        val allUrlKeys = LinkedHashSet<String>().apply {
            addAll(local.whitelist.keys)
            addAll(remote.whitelist.keys)
            addAll(local.deletedUrls.keys)
            addAll(remote.deletedUrls.keys)
        }
        val mergedWl = LinkedHashMap<String, Pair<FocusWhitelistEntry, Long>>()
        val mergedDelUrls = LinkedHashMap<String, Long>()
        for (k in allUrlKeys) {
            val lItem = local.whitelist[k]
            val rItem = remote.whitelist[k]
            val bestItem = when {
                lItem == null -> rItem
                rItem == null -> lItem
                rItem.second > lItem.second -> rItem
                else -> lItem
            }
            val bestDel = maxOf(local.deletedUrls[k] ?: 0L, remote.deletedUrls[k] ?: 0L)
            val itemTs = bestItem?.second ?: 0L
            if (bestItem != null && itemTs >= bestDel) {
                mergedWl[k] = bestItem
            } else if (bestDel >= cutoff && bestDel > 0L) {
                mergedDelUrls[k] = bestDel
            }
        }

        // Allowed apps + tombstones
        val allAppKeys = LinkedHashSet<String>().apply {
            addAll(local.allowedApps.keys)
            addAll(remote.allowedApps.keys)
            addAll(local.deletedApps.keys)
            addAll(remote.deletedApps.keys)
        }
        val mergedApps = LinkedHashMap<String, Pair<FocusAllowedApp, Long>>()
        val mergedDelApps = LinkedHashMap<String, Long>()
        for (k in allAppKeys) {
            val lItem = local.allowedApps[k]
            val rItem = remote.allowedApps[k]
            val bestItem = when {
                lItem == null -> rItem
                rItem == null -> lItem
                rItem.second > lItem.second -> rItem
                else -> lItem
            }
            val bestDel = maxOf(local.deletedApps[k] ?: 0L, remote.deletedApps[k] ?: 0L)
            val itemTs = bestItem?.second ?: 0L
            if (bestItem != null && itemTs >= bestDel) {
                mergedApps[k] = bestItem
            } else if (bestDel >= cutoff && bestDel > 0L) {
                mergedDelApps[k] = bestDel
            }
        }

        return Snapshot(
            homeUrl = mergedHome,
            homeUrlUpdatedMs = mergedHomeTs,
            whitelist = mergedWl,
            deletedUrls = mergedDelUrls,
            allowedApps = mergedApps,
            deletedApps = mergedDelApps
        )
    }

    private fun snapshotsEquivalent(a: Snapshot, b: Snapshot): Boolean {
        if (a.homeUrl != b.homeUrl) return false
        if (a.whitelist.size != b.whitelist.size) return false
        for ((k, av) in a.whitelist) {
            val bv = b.whitelist[k] ?: return false
            if (av.first.title != bv.first.title ||
                av.first.url != bv.first.url ||
                FocusWhitelistEntry.normalizeMode(av.first.matchMode) != FocusWhitelistEntry.normalizeMode(bv.first.matchMode)
            ) {
                return false
            }
        }
        if (a.allowedApps.size != b.allowedApps.size) return false
        for ((k, av) in a.allowedApps) {
            val bv = b.allowedApps[k] ?: return false
            if (av.first.label != bv.first.label) return false
        }
        if (a.deletedUrls != b.deletedUrls) return false
        if (a.deletedApps != b.deletedApps) return false
        return true
    }
}

data class AdBlockLogItem(
    val host: String,
    val url: String,
    val reason: String,
    val timestampMs: Long
)

data class SessionNetLogItem(
    val timestampMs: Long,
    val pageHost: String,
    val reqHost: String,
    val url: String,
    val status: String,
    val reason: String
)

data class RedirectLogItem(
    val timestampMs: Long,
    val eventType: String,
    val fromUrl: String,
    val toUrl: String,
    val hasGesture: Boolean,
    val blocked: Boolean
)

data class AdBlockSiteRule(
    val css: List<String>,
    val js: String
)

/**
 * Lunar Shield: 4層アドブロックエンジン（ネットワーク遮断・汎用CSS・サイト特化JS/CSS・要素ピッカー）
 * Googleドライブの `scripts/adblock_rules.json` と端末内のカスタム設定を統合して動作する。
 */
object FocusAdBlockEngine {
    private const val PREFS_NAME = "lunar_adblock_prefs"
    private const val RULES_FILE = "adblock_rules.json"
    private const val KEY_GLOBAL_ENABLED = "ab_global_enabled"
    private const val KEY_COSMETIC_ENABLED = "ab_cosmetic_enabled"
    private const val KEY_BLOCK_AUTO_REDIRECT = "ab_block_auto_redirect"
    private const val KEY_TOTAL_BLOCKED = "ab_total_blocked"
    private const val KEY_DISABLED_SITES = "ab_disabled_sites_json"
    private const val KEY_CUSTOM_DOMAINS = "ab_custom_domains_json"
    private const val KEY_CUSTOM_SITE_CSS = "ab_custom_site_css_json"
    private const val KEY_CUSTOM_SITE_JS = "ab_custom_site_js_json"

    private val lock = Any()
    @Volatile
    private var initialized = false

    @Volatile
    var globalEnabled: Boolean = true
        private set

    @Volatile
    var cosmeticEnabled: Boolean = true
        private set

    @Volatile
    var blockAutoRedirect: Boolean = true
        private set

    @Volatile
    var remoteRulesVersion: String = "builtin"
        private set

    @Volatile
    private var domainSet: Set<String> = emptySet()

    @Volatile
    private var keywordList: List<String> = emptyList()

    @Volatile
    private var cosmeticList: List<String> = emptyList()

    @Volatile
    private var remoteSiteRules: Map<String, AdBlockSiteRule> = emptyMap()

    @Volatile
    private var disabledSiteSet: Set<String> = emptySet()

    @Volatile
    private var customDomainSet: Set<String> = emptySet()

    @Volatile
    private var customSiteCssMap: Map<String, List<String>> = emptyMap()

    @Volatile
    private var customSiteJsMap: Map<String, String> = emptyMap()

    @Volatile
    var currentPageHost: String = ""

    private val pageBlockedCount = AtomicInteger(0)
    private val logLock = Any()
    private val recentLog = CopyOnWriteArrayList<AdBlockLogItem>()
    private val sessionNetLog = CopyOnWriteArrayList<SessionNetLogItem>()
    private val redirectLog = CopyOnWriteArrayList<RedirectLogItem>()

    private val BUILTIN_DOMAINS = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "adservice.google.co.jp", "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com", "googletagservices.com", "google-analytics.com",
        "googletagmanager.com", "fundingchoicesmessages.google.com",
        "adnxs.com", "adsrvr.org", "advertising.com", "amazon-adsystem.com",
        "criteo.com", "criteo.net", "outbrain.com", "taboola.com", "teads.tv",
        "rubiconproject.com", "pubmatic.com", "openx.net", "casalemedia.com",
        "smartadserver.com", "indexww.com", "sharethrough.com", "triplelift.com",
        "popads.net", "popcash.net", "propellerads.com", "exoclick.com",
        "juicyads.com", "trafficjunky.net", "adsterra.com", "clickadu.com",
        "yads.c.yimg.jp", "yads.yahoo.co.jp", "microad.jp", "microad.net",
        "geniee.jp", "gsspcln.jp", "gssprt.jp", "i-mobile.co.jp",
        "nend.net", "fluct.jp", "adingo.jp", "ad-stir.com", "zucks.net",
        "zucks.co.jp", "a8.net", "valuecommerce.com", "accesstrade.net",
        "ad.dmm.com", "ad.gunosy.com", "ad.smartnews.com", "logly.co.jp",
        "popin.cc", "taxel.jp", "uzou.jp", "fout.jp", "amoad.com",
        "im-apps.net", "ladsp.com", "socdm.com", "impact-ad.jp",
        "connect.facebook.net", "pixel.facebook.com", "ads-twitter.com",
        "analytics.tiktok.com", "ads.tiktok.com", "bat.bing.com"
    )

    private val BUILTIN_KEYWORDS = listOf(
        "/pagead/", "/adserver/", "/adservice/", "doubleclick.net/gampad",
        "googlesyndication.com/pagead", "/popunder", "/interstitial_ad",
        "adsbygoogle.js", "/api/stats/ads", "youtube.com/pagead/"
    )

    private val BUILTIN_COSMETIC = listOf(
        "ins.adsbygoogle", "[id^='div-gpt-ad']", "[id^='google_ads_iframe']",
        "iframe[src*='doubleclick.net']", "iframe[src*='googlesyndication.com']",
        "iframe[src*='ad-stir.com']", "iframe[src*='i-mobile.co.jp']",
        "iframe[src*='microad.']", "iframe[src*='nend.net']", "iframe[src*='zucks.net']",
        ".adsbygoogle", ".google-auto-placed", ".ad-overlay", ".ad-sticky",
        ".fixed-ad", ".bottom-ad", ".sp-overlay-ad", "#gn_interstitial_outer_area",
        "#imobile_adspotdiv", ".nend_wrapper", ".fluct_ad_container",
        ".logly-lift-ad", ".OUTBRAIN", "[data-ad-slot]", "[data-google-query-id]"
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun normalizeHost(raw: String?): String {
        val trimmed = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (trimmed.isEmpty()) return ""
        val parsed = if (trimmed.contains("://")) {
            runCatching { Uri.parse(trimmed).host }.getOrNull().orEmpty()
        } else {
            trimmed.substringBefore('/').substringBefore(':')
        }
        return parsed.lowercase(Locale.US).removePrefix("www.")
    }

    fun ensureLoaded(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            reloadLocked(context.applicationContext)
            initialized = true
        }
    }

    fun saveRemoteRulesJson(context: Context, jsonText: String) {
        val app = context.applicationContext
        if (jsonText.isBlank()) return
        runCatching {
            JSONObject(jsonText) // validate JSON
            File(app.filesDir, RULES_FILE).writeText(jsonText, Charsets.UTF_8)
        }
        synchronized(lock) {
            reloadLocked(app)
            initialized = true
        }
    }

    private fun reloadLocked(app: Context) {
        val p = prefs(app)
        globalEnabled = p.getBoolean(KEY_GLOBAL_ENABLED, true)
        cosmeticEnabled = p.getBoolean(KEY_COSMETIC_ENABLED, true)
        blockAutoRedirect = p.getBoolean(KEY_BLOCK_AUTO_REDIRECT, true)
        disabledSiteSet = readStringSet(p.getString(KEY_DISABLED_SITES, "[]"))
        customDomainSet = readStringSet(p.getString(KEY_CUSTOM_DOMAINS, "[]"))
        customSiteCssMap = readSiteCssMap(p.getString(KEY_CUSTOM_SITE_CSS, "{}"))
        customSiteJsMap = readSiteJsMap(p.getString(KEY_CUSTOM_SITE_JS, "{}"))

        val mergedDomains = HashSet<String>(BUILTIN_DOMAINS)
        val mergedKeywords = ArrayList<String>(BUILTIN_KEYWORDS)
        val mergedCosmetic = LinkedHashSet<String>(BUILTIN_COSMETIC)
        val parsedSites = HashMap<String, AdBlockSiteRule>()
        var ver = "builtin"

        val remoteFile = File(app.filesDir, RULES_FILE)
        if (remoteFile.exists()) {
            runCatching {
                val root = JSONObject(remoteFile.readText(Charsets.UTF_8))
                ver = root.optString("version", "drive")
                root.optJSONArray("domains")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val d = normalizeHost(arr.optString(i))
                        if (d.isNotEmpty()) mergedDomains.add(d)
                    }
                }
                root.optJSONArray("urlKeywords")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val k = arr.optString(i).trim().lowercase(Locale.US)
                        if (k.isNotEmpty() && k !in mergedKeywords) mergedKeywords.add(k)
                    }
                }
                root.optJSONArray("cosmeticCss")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim()
                        if (s.isNotEmpty()) mergedCosmetic.add(s)
                    }
                }
                root.optJSONObject("siteRules")?.let { obj ->
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val hostKey = normalizeHost(keys.next())
                        if (hostKey.isEmpty()) continue
                        val entry = obj.optJSONObject(hostKey) ?: continue
                        val css = buildList {
                            entry.optJSONArray("css")?.let { cArr ->
                                for (i in 0 until cArr.length()) {
                                    val s = cArr.optString(i).trim()
                                    if (s.isNotEmpty()) add(s)
                                }
                            }
                        }
                        val js = entry.optString("js", "")
                        parsedSites[hostKey] = AdBlockSiteRule(css, js)
                    }
                }
            }
        }
        mergedDomains.addAll(customDomainSet)
        domainSet = mergedDomains
        keywordList = mergedKeywords
        cosmeticList = mergedCosmetic.toList()
        remoteSiteRules = parsedSites
        remoteRulesVersion = ver
    }

    private fun readStringSet(raw: String?): Set<String> = runCatching {
        val arr = JSONArray(raw ?: "[]")
        buildSet {
            for (i in 0 until arr.length()) {
                val s = normalizeHost(arr.optString(i))
                if (s.isNotEmpty()) add(s)
            }
        }
    }.getOrDefault(emptySet())

    private fun readSiteCssMap(raw: String?): Map<String, List<String>> = runCatching {
        val obj = JSONObject(raw ?: "{}")
        buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = normalizeHost(keys.next())
                if (k.isEmpty()) continue
                val arr = obj.optJSONArray(k) ?: continue
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val sel = arr.optString(i).trim()
                        if (sel.isNotEmpty()) add(sel)
                    }
                }
                if (list.isNotEmpty()) put(k, list)
            }
        }
    }.getOrDefault(emptyMap())

    private fun readSiteJsMap(raw: String?): Map<String, String> = runCatching {
        val obj = JSONObject(raw ?: "{}")
        buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = normalizeHost(keys.next())
                val v = obj.optString(k, "")
                if (k.isNotEmpty() && v.isNotBlank()) put(k, v)
            }
        }
    }.getOrDefault(emptyMap())

    fun resetPageStats(pageUrl: String?) {
        currentPageHost = normalizeHost(pageUrl)
        pageBlockedCount.set(0)
        synchronized(logLock) { recentLog.clear() }
    }

    fun getPageBlockedCount(): Int = pageBlockedCount.get()

    fun getTotalBlockedCount(context: Context): Long =
        prefs(context).getLong(KEY_TOTAL_BLOCKED, 0L)

    fun isSiteDisabled(host: String): Boolean {
        val h = normalizeHost(host)
        return h.isNotEmpty() && h in disabledSiteSet
    }

    fun isActiveForHost(host: String): Boolean =
        globalEnabled && !isSiteDisabled(host)

    fun setGlobalEnabled(context: Context, enabled: Boolean) {
        synchronized(lock) {
            globalEnabled = enabled
            prefs(context).edit().putBoolean(KEY_GLOBAL_ENABLED, enabled).apply()
        }
    }

    fun setCosmeticEnabled(context: Context, enabled: Boolean) {
        synchronized(lock) {
            cosmeticEnabled = enabled
            prefs(context).edit().putBoolean(KEY_COSMETIC_ENABLED, enabled).apply()
        }
    }

    fun setBlockAutoRedirect(context: Context, enabled: Boolean) {
        synchronized(lock) {
            blockAutoRedirect = enabled
            prefs(context).edit().putBoolean(KEY_BLOCK_AUTO_REDIRECT, enabled).apply()
        }
    }

    fun clearDiagnosticLogs() {
        synchronized(logLock) {
            sessionNetLog.clear()
            redirectLog.clear()
        }
    }

    fun recordRedirectEvent(
        eventType: String,
        fromUrl: String,
        toUrl: String,
        hasGesture: Boolean,
        blocked: Boolean
    ) {
        synchronized(logLock) {
            redirectLog.add(
                0,
                RedirectLogItem(
                    timestampMs = System.currentTimeMillis(),
                    eventType = eventType,
                    fromUrl = fromUrl,
                    toUrl = toUrl,
                    hasGesture = hasGesture,
                    blocked = blocked
                )
            )
            while (redirectLog.size > 60) {
                redirectLog.removeAt(redirectLog.size - 1)
            }
        }
    }

    fun shouldBlockNavigation(
        context: Context,
        fromUrl: String,
        toUrl: String,
        hasGesture: Boolean,
        isPopup: Boolean
    ): Boolean {
        ensureLoaded(context)
        val fromHost = normalizeHost(fromUrl)
        val toHost = normalizeHost(toUrl)
        if (toHost.isEmpty()) return false
        val active = isActiveForHost(fromHost)
        val crossDomain = fromHost.isNotEmpty() &&
            toHost != fromHost &&
            !toHost.endsWith(".$fromHost") &&
            !fromHost.endsWith(".$toHost")

        val isKnownAdHost = matchBlockedDomain(toHost) != null ||
            keywordList.any { toUrl.lowercase(Locale.US).contains(it) }

        val shouldBlock = active && (
            isKnownAdHost ||
                (blockAutoRedirect && crossDomain && (!hasGesture || isPopup))
            )

        if (crossDomain || isPopup || isKnownAdHost || !hasGesture) {
            val ev = when {
                isPopup && shouldBlock -> "POPUP_BLOCKED"
                isPopup -> "POPUP_ALLOWED"
                shouldBlock -> "AUTO_REDIRECT_BLOCKED"
                else -> "NAV_OVERRIDE"
            }
            recordRedirectEvent(ev, fromUrl, toUrl, hasGesture, shouldBlock)
        }
        return shouldBlock
    }

    private fun recordSessionNet(pageHost: String, reqHost: String, url: String, status: String, reason: String) {
        synchronized(logLock) {
            sessionNetLog.add(
                0,
                SessionNetLogItem(
                    timestampMs = System.currentTimeMillis(),
                    pageHost = pageHost,
                    reqHost = reqHost,
                    url = url,
                    status = status,
                    reason = reason
                )
            )
            while (sessionNetLog.size > 250) {
                sessionNetLog.removeAt(sessionNetLog.size - 1)
            }
        }
    }

    fun toggleSiteDisabled(context: Context, host: String): Boolean {
        val h = normalizeHost(host)
        if (h.isEmpty()) return false
        synchronized(lock) {
            val next = disabledSiteSet.toMutableSet()
            val nowDisabled = if (h in next) {
                next.remove(h)
                false
            } else {
                next.add(h)
                true
            }
            disabledSiteSet = next
            val arr = JSONArray()
            next.sorted().forEach { arr.put(it) }
            prefs(context).edit().putString(KEY_DISABLED_SITES, arr.toString()).apply()
            return nowDisabled
        }
    }

    fun addCustomBlockedDomain(context: Context, domain: String): Boolean {
        val d = normalizeHost(domain)
        if (d.isEmpty()) return false
        synchronized(lock) {
            val next = customDomainSet.toMutableSet()
            next.add(d)
            customDomainSet = next
            val arr = JSONArray()
            next.sorted().forEach { arr.put(it) }
            prefs(context).edit().putString(KEY_CUSTOM_DOMAINS, arr.toString()).apply()
            val all = domainSet.toMutableSet()
            all.add(d)
            domainSet = all
            return true
        }
    }

    fun removeCustomBlockedDomain(context: Context, domain: String) {
        val d = normalizeHost(domain)
        if (d.isEmpty()) return
        synchronized(lock) {
            val next = customDomainSet.toMutableSet()
            next.remove(d)
            customDomainSet = next
            val arr = JSONArray()
            next.sorted().forEach { arr.put(it) }
            prefs(context).edit().putString(KEY_CUSTOM_DOMAINS, arr.toString()).apply()
            reloadLocked(context.applicationContext)
        }
    }

    fun addSiteCssSelector(context: Context, host: String, selector: String): Boolean {
        val h = normalizeHost(host)
        val sel = selector.trim()
        if (h.isEmpty() || sel.isEmpty()) return false
        synchronized(lock) {
            val next = customSiteCssMap.toMutableMap()
            val cur = next[h].orEmpty().toMutableList()
            if (sel !in cur) cur.add(sel)
            next[h] = cur
            customSiteCssMap = next
            saveSiteCssMapLocked(context, next)
            return true
        }
    }

    fun removeSiteCssSelector(context: Context, host: String, selector: String) {
        val h = normalizeHost(host)
        val sel = selector.trim()
        if (h.isEmpty() || sel.isEmpty()) return
        synchronized(lock) {
            val next = customSiteCssMap.toMutableMap()
            val cur = next[h].orEmpty().filterNot { it == sel }
            if (cur.isEmpty()) next.remove(h) else next[h] = cur
            customSiteCssMap = next
            saveSiteCssMapLocked(context, next)
        }
    }

    private fun saveSiteCssMapLocked(context: Context, map: Map<String, List<String>>) {
        val obj = JSONObject()
        map.forEach { (k, list) ->
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            obj.put(k, arr)
        }
        prefs(context).edit().putString(KEY_CUSTOM_SITE_CSS, obj.toString()).apply()
    }

    fun setSiteCustomJs(context: Context, host: String, js: String) {
        val h = normalizeHost(host)
        if (h.isEmpty()) return
        synchronized(lock) {
            val next = customSiteJsMap.toMutableMap()
            if (js.isBlank()) next.remove(h) else next[h] = js
            customSiteJsMap = next
            val obj = JSONObject()
            next.forEach { (k, v) -> obj.put(k, v) }
            prefs(context).edit().putString(KEY_CUSTOM_SITE_JS, obj.toString()).apply()
        }
    }

    private fun matchBlockedDomain(reqHost: String): String? {
        if (reqHost.isEmpty()) return null
        val set = domainSet
        var cursor = reqHost
        while (cursor.isNotEmpty()) {
            if (cursor in set) return cursor
            val dot = cursor.indexOf('.')
            if (dot < 0) break
            cursor = cursor.substring(dot + 1)
        }
        return null
    }

    fun shouldBlockRequest(
        context: Context,
        requestUrl: String,
        isForMainFrame: Boolean
    ): WebResourceResponse? {
        ensureLoaded(context)
        if (!globalEnabled || isForMainFrame) return null
        val pageHost = currentPageHost
        if (pageHost.isNotEmpty() && isSiteDisabled(pageHost)) return null

        val lowerUrl = requestUrl.lowercase(Locale.US)
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) return null

        val reqHost = runCatching { Uri.parse(requestUrl).host?.lowercase(Locale.US).orEmpty() }.getOrDefault("")
        val matchedDomain = matchBlockedDomain(reqHost)
        val reason = when {
            matchedDomain != null -> "ドメイン: $matchedDomain"
            else -> {
                val kw = keywordList.firstOrNull { lowerUrl.contains(it) }
                if (kw != null) "URLルール: $kw" else null
            }
        }
        if (reason == null) {
            val isStaticAsset = lowerUrl.endsWith(".png") || lowerUrl.endsWith(".jpg") ||
                lowerUrl.endsWith(".jpeg") || lowerUrl.endsWith(".webp") ||
                lowerUrl.endsWith(".woff2") || lowerUrl.endsWith(".woff") || lowerUrl.endsWith(".svg")
            if (!isStaticAsset) {
                recordSessionNet(pageHost, reqHost.ifEmpty { "unknown" }, requestUrl, "ALLOW", "")
            }
            return null
        }

        recordSessionNet(pageHost, reqHost.ifEmpty { "unknown" }, requestUrl, "BLOCK", reason)
        pageBlockedCount.incrementAndGet()
        val p = prefs(context)
        p.edit().putLong(KEY_TOTAL_BLOCKED, p.getLong(KEY_TOTAL_BLOCKED, 0L) + 1L).apply()
        synchronized(logLock) {
            recentLog.add(0, AdBlockLogItem(reqHost.ifEmpty { "unknown" }, requestUrl, reason, System.currentTimeMillis()))
            while (recentLog.size > 60) {
                recentLog.removeAt(recentLog.size - 1)
            }
        }
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            200,
            "Blocked by Lunar Shield",
            mapOf("X-Lunar-Shield" to "blocked"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun matchingRemoteSiteRules(host: String): List<AdBlockSiteRule> {
        val h = normalizeHost(host)
        if (h.isEmpty()) return emptyList()
        val out = ArrayList<AdBlockSiteRule>()
        remoteSiteRules.forEach { (ruleHost, rule) ->
            if (h == ruleHost || h.endsWith(".$ruleHost")) {
                out.add(rule)
            }
        }
        return out
    }

    fun buildInjectionJsForHost(context: Context, pageUrl: String?): String? {
        ensureLoaded(context)
        val host = normalizeHost(pageUrl)
        if (!isActiveForHost(host)) return null

        val selectors = LinkedHashSet<String>()
        if (cosmeticEnabled) {
            selectors.addAll(cosmeticList)
        }
        val siteScripts = ArrayList<String>()
        matchingRemoteSiteRules(host).forEach { r ->
            if (cosmeticEnabled) selectors.addAll(r.css)
            if (r.js.isNotBlank()) siteScripts.add(r.js)
        }
        customSiteCssMap[host]?.let { selectors.addAll(it) }
        customSiteJsMap[host]?.takeIf { it.isNotBlank() }?.let { siteScripts.add(it) }

        val cssText = if (selectors.isNotEmpty()) {
            selectors.joinToString(",") + "{display:none!important;visibility:hidden!important;height:0!important;min-height:0!important;max-height:0!important;overflow:hidden!important;pointer-events:none!important;}"
        } else {
            ""
        }

        val sb = StringBuilder()
        sb.append("(function(){try{")
        if (cssText.isNotEmpty()) {
            val quotedCss = JSONObject.quote(cssText)
            sb.append(
                """
                var sid='__lunar_shield_css';
                var st=document.getElementById(sid);
                if(!st){st=document.createElement('style');st.id=sid;(document.head||document.documentElement).appendChild(st);}
                st.textContent=$quotedCss;
                """.trimIndent()
            )
        }
        siteScripts.forEach { script ->
            sb.append("\ntry{\n").append(script).append("\n}catch(_e){}\n")
        }
        sb.append("}catch(_err){}})();")
        return sb.toString()
    }

    fun buildElementPickerJs(host: String): String {
        val quotedHost = JSONObject.quote(normalizeHost(host))
        return """
            (function(){
              if(window.__lunarPickerCleanup){window.__lunarPickerCleanup();return;}
              var HOST=$quotedHost;
              var curEl=null;
              var hl=document.createElement('div');
              hl.id='__lunar_picker_hl';
              hl.style.cssText='position:fixed;pointer-events:none;z-index:2147483645;border:3px solid #fa2d48;background:rgba(250,45,72,0.20);border-radius:6px;transition:all 0.1s ease;display:none;box-sizing:border-box;';
              document.documentElement.appendChild(hl);

              var bar=document.createElement('div');
              bar.id='__lunar_picker_bar';
              bar.style.cssText='position:fixed;left:10px;right:10px;bottom:14px;z-index:2147483647;background:rgba(16,18,24,0.96);color:#fff;border:1px solid rgba(250,45,72,0.6);border-radius:16px;padding:12px;font-family:-apple-system,sans-serif;box-shadow:0 14px 36px rgba(0,0,0,0.65);';
              bar.innerHTML=''
                + '<div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:8px;">'
                + '<span style="font-size:12px;font-weight:800;color:#ff6b82;">🎯 要素ピッカー（消したい広告をタップ）</span>'
                + '<button id="__lp_exit" style="background:rgba(255,255,255,0.14);color:#fff;border:none;border-radius:8px;padding:4px 10px;font-size:12px;font-weight:700;">✕ 終了</button>'
                + '</div>'
                + '<div id="__lp_sel" style="font-size:11px;font-family:monospace;color:#b8c0d4;background:rgba(255,255,255,0.06);padding:6px 8px;border-radius:8px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-bottom:9px;">広告やバナーをタップしてください</div>'
                + '<div style="display:flex;gap:8px;">'
                + '<button id="__lp_parent" style="flex:1;background:rgba(255,255,255,0.12);color:#fff;border:none;border-radius:10px;padding:10px;font-size:12.5px;font-weight:700;">⬆ 親要素へ</button>'
                + '<button id="__lp_block" style="flex:2;background:#fa2d48;color:#fff;border:none;border-radius:10px;padding:10px;font-size:12.5px;font-weight:800;">🗑️ この要素を永久ブロック</button>'
                + '</div>';
              document.documentElement.appendChild(bar);

              function escIdent(s){return String(s).replace(/([ #;?%&,.+*~\':"!^$\[\]()=>|\/@])/g,'\\$1');}
              function makeSelector(el){
                if(!el||el.nodeType!==1)return '';
                if(el.id&&!/^[0-9]/.test(el.id)&&el.id.length<48)return '#'+escIdent(el.id);
                var parts=[];
                var node=el;
                for(var depth=0;depth<4&&node&&node.nodeType===1&&node!==document.body&&node!==document.documentElement;depth++){
                  var tag=node.tagName.toLowerCase();
                  if(node.id&&!/^[0-9]/.test(node.id)&&node.id.length<48){parts.unshift('#'+escIdent(node.id));break;}
                  var cls=Array.from(node.classList||[]).filter(function(c){return c&&c.length<36&&!/^active$|^show$|^open$/.test(c);}).slice(0,2);
                  if(cls.length>0){
                    parts.unshift(tag+'.'+cls.map(escIdent).join('.'));
                  }else{
                    var idx=1,sib=node;
                    while((sib=sib.previousElementSibling))if(sib.tagName===node.tagName)idx++;
                    parts.unshift(tag+':nth-of-type('+idx+')');
                  }
                  node=node.parentElement;
                }
                return parts.join(' > ');
              }

              function selectEl(el){
                if(!el||el===document.body||el===document.documentElement||bar.contains(el)||el===hl)return;
                curEl=el;
                var r=el.getBoundingClientRect();
                hl.style.display='block';
                hl.style.left=r.left+'px';
                hl.style.top=r.top+'px';
                hl.style.width=Math.max(r.width,12)+'px';
                hl.style.height=Math.max(r.height,12)+'px';
                document.getElementById('__lp_sel').textContent=makeSelector(el)||el.tagName.toLowerCase();
              }

              function onTap(e){
                if(bar.contains(e.target))return;
                e.preventDefault();
                e.stopPropagation();
                selectEl(e.target);
              }
              document.addEventListener('click',onTap,true);

              document.getElementById('__lp_parent').onclick=function(e){
                e.stopPropagation();
                if(curEl&&curEl.parentElement)selectEl(curEl.parentElement);
              };
              document.getElementById('__lp_block').onclick=function(e){
                e.stopPropagation();
                if(!curEl)return;
                var sel=makeSelector(curEl);
                if(!sel)return;
                curEl.style.setProperty('display','none','important');
                hl.style.display='none';
                curEl=null;
                document.getElementById('__lp_sel').textContent='✅ ブロック保存済み: '+sel;
                if(window.LunarPageShield&&window.LunarPageShield.addPickerSelector){
                  window.LunarPageShield.addPickerSelector(HOST,sel);
                }
              };
              function cleanup(){
                document.removeEventListener('click',onTap,true);
                hl.remove();
                bar.remove();
                delete window.__lunarPickerCleanup;
              }
              document.getElementById('__lp_exit').onclick=function(e){e.stopPropagation();cleanup();};
              window.__lunarPickerCleanup=cleanup;
            })();
        """.trimIndent()
    }

    fun buildStatusJson(context: Context, pageUrl: String?): JSONObject {
        ensureLoaded(context)
        val host = normalizeHost(pageUrl).ifEmpty { currentPageHost }
        val logArr = JSONArray()
        recentLog.take(40).forEach { item ->
            logArr.put(
                JSONObject()
                    .put("host", item.host)
                    .put("url", item.url)
                    .put("reason", item.reason)
                    .put("ts", item.timestampMs)
            )
        }
        val siteCssArr = JSONArray()
        customSiteCssMap[host].orEmpty().forEach { siteCssArr.put(it) }
        val remoteSiteCssArr = JSONArray()
        matchingRemoteSiteRules(host).forEach { r -> r.css.forEach { remoteSiteCssArr.put(it) } }
        val customDomainsArr = JSONArray()
        customDomainSet.sorted().forEach { customDomainsArr.put(it) }
        val disabledSitesArr = JSONArray()
        disabledSiteSet.sorted().forEach { disabledSitesArr.put(it) }

        return JSONObject()
            .put("globalEnabled", globalEnabled)
            .put("cosmeticEnabled", cosmeticEnabled)
            .put("host", host)
            .put("siteDisabled", isSiteDisabled(host))
            .put("activeForSite", isActiveForHost(host))
            .put("pageBlocked", pageBlockedCount.get())
            .put("totalBlocked", getTotalBlockedCount(context))
            .put("domainRuleCount", domainSet.size)
            .put("cosmeticRuleCount", cosmeticList.size)
            .put("rulesVersion", remoteRulesVersion)
            .put("recentLog", logArr)
            .put("siteCustomCss", siteCssArr)
            .put("siteRemoteCss", remoteSiteCssArr)
            .put("siteCustomJs", customSiteJsMap[host].orEmpty())
            .put("customDomains", customDomainsArr)
            .put("disabledSites", disabledSitesArr)
            .put("blockAutoRedirect", blockAutoRedirect)
            .put("sessionLogCount", sessionNetLog.size)
            .put("redirectLogCount", redirectLog.size)
    }

    fun buildDiagnosticReportText(context: Context, currentUrl: String, domSnapshotRaw: String): String {
        ensureLoaded(context)
        val curHost = normalizeHost(currentUrl).ifEmpty { currentPageHost }
        val sb = StringBuilder()
        sb.appendLine("=== Lunar Shield 広告・リダイレクト解析レポート ===")
        sb.appendLine("現在URL: ${currentUrl.ifBlank { "(不明)" }}")
        sb.appendLine("対象ホスト: ${curHost.ifBlank { "(不明)" }}")
        sb.appendLine("Shield状態: global=$globalEnabled, cosmetic=$cosmeticEnabled, autoRedirectBlock=$blockAutoRedirect, siteDisabled=${isSiteDisabled(curHost)}")
        sb.appendLine("ページ遮断数: ${pageBlockedCount.get()} / 累計遮断数: ${getTotalBlockedCount(context)}")
        sb.appendLine()

        sb.appendLine("--- 1. リダイレクト・ポップアップ遷移ログ (${redirectLog.size}件) ---")
        if (redirectLog.isEmpty()) {
            sb.appendLine("(記録なし)")
        } else {
            redirectLog.take(30).forEach { r ->
                val flag = if (r.blocked) "BLOCKED" else "ALLOWED"
                sb.appendLine("[${r.eventType}|$flag|gesture=${r.hasGesture}] ${r.fromUrl.take(90)} -> ${r.toUrl.take(160)}")
            }
        }
        sb.appendLine()

        val allowedItems = sessionNetLog.filter { it.status == "ALLOW" }
        val allowedHosts = LinkedHashMap<String, Int>()
        allowedItems.forEach { it ->
            allowedHosts[it.reqHost] = (allowedHosts[it.reqHost] ?: 0) + 1
        }
        sb.appendLine("--- 2. 通過した外部・スクリプト通信ホスト一覧 (${allowedHosts.size}ホスト / 直近${allowedItems.size}件) ---")
        allowedHosts.entries.sortedByDescending { it.value }.take(40).forEach { (h, cnt) ->
            sb.appendLine("  - $h (${cnt}回)")
        }
        sb.appendLine()

        sb.appendLine("--- 3. 通過した怪しい通信URL（JS・サードパーティ優先 最大50件） ---")
        allowedItems
            .filter { item ->
                val u = item.url.lowercase(Locale.US)
                val sameHost = item.reqHost == curHost || item.reqHost.endsWith(".$curHost")
                !sameHost || u.contains(".js") || u.contains("ad") || u.contains("redirect") || u.contains("click")
            }
            .distinctBy { it.url }
            .take(50)
            .forEach { item ->
                sb.appendLine("  [ALLOW] (${item.reqHost}) ${item.url.take(180)}")
            }
        sb.appendLine()

        val blockedItems = sessionNetLog.filter { it.status == "BLOCK" }
        sb.appendLine("--- 4. すでにブロック済みの通信 (直近${blockedItems.size}件中 最大25件) ---")
        blockedItems.distinctBy { it.reqHost + it.reason }.take(25).forEach { item ->
            sb.appendLine("  [BLOCK] ${item.reqHost} (${item.reason}) ${item.url.take(120)}")
        }
        sb.appendLine()

        sb.appendLine("--- 5. ページ内 DOM / Script / iframe / 固定オーバーレイ解析 ---")
        if (domSnapshotRaw.isBlank() || domSnapshotRaw == "null") {
            sb.appendLine("(取得なし)")
        } else {
            runCatching {
                val unwrapped = if (domSnapshotRaw.startsWith("\"")) {
                    JSONObject("{\"v\":$domSnapshotRaw}").getString("v")
                } else {
                    domSnapshotRaw
                }
                val dom = JSONObject(unwrapped)
                dom.optJSONArray("metaRefresh")?.let { arr ->
                    if (arr.length() > 0) {
                        sb.appendLine("Meta Refresh:")
                        for (i in 0 until arr.length()) sb.appendLine("  - ${arr.optString(i)}")
                    }
                }
                dom.optJSONArray("scripts")?.let { arr ->
                    sb.appendLine("外部Script (${arr.length()}件):")
                    for (i in 0 until minOf(arr.length(), 40)) sb.appendLine("  - ${arr.optString(i).take(180)}")
                }
                dom.optJSONArray("suspiciousInline")?.let { arr ->
                    if (arr.length() > 0) {
                        sb.appendLine("怪しいインラインJS (${arr.length()}件):")
                        for (i in 0 until minOf(arr.length(), 12)) sb.appendLine("  - ${arr.optString(i).take(220)}")
                    }
                }
                dom.optJSONArray("iframes")?.let { arr ->
                    if (arr.length() > 0) {
                        sb.appendLine("iframe (${arr.length()}件):")
                        for (i in 0 until minOf(arr.length(), 20)) sb.appendLine("  - ${arr.optString(i).take(180)}")
                    }
                }
                dom.optJSONArray("overlays")?.let { arr ->
                    if (arr.length() > 0) {
                        sb.appendLine("画面固定/高z-indexオーバーレイ (${arr.length()}件):")
                        for (i in 0 until minOf(arr.length(), 20)) sb.appendLine("  - ${arr.optString(i).take(180)}")
                    }
                }
            }.onFailure {
                sb.appendLine(domSnapshotRaw.take(1500))
            }
        }
        return sb.toString()
    }
}

class FocusBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_START_URL = "extra_start_url"
        private const val DEFAULT_HOME_URL = "https://www.google.com"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        fun createLaunchIntent(context: Context, url: String? = null): Intent {
            return Intent(context, FocusBrowserActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (!url.isNullOrBlank()) {
                    putExtra(EXTRA_START_URL, url)
                }
            }
        }
    }

    private lateinit var rootFrame: FrameLayout
    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var hamburgerBtn: TextView
    private lateinit var addressInput: EditText
    private lateinit var lockedTitleView: TextView
    private lateinit var timerPillView: TextView
    private lateinit var closeBtn: TextView
    private lateinit var backBtn: TextView
    private lateinit var forwardBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var adblockTopBtn: TextView
    private lateinit var mediaBadgeBtn: TextView
    private lateinit var allowedAppsTopBtn: TextView
    private lateinit var whitelistTopBtn: TextView
    private lateinit var blockBanner: LinearLayout
    private lateinit var blockMessageView: TextView

    // Slide-in Left Sidebar Drawer
    private lateinit var drawerScrim: View
    private lateinit var drawerPanel: LinearLayout
    private lateinit var drawerModeBadge: TextView
    private lateinit var drawerDetoxCountdown: TextView
    private lateinit var drawerHourPicker: NumberPicker
    private lateinit var drawerMinPicker: NumberPicker
    private lateinit var drawerSecPicker: NumberPicker
    private lateinit var drawerDetoxStartBtn: TextView
    private lateinit var drawerDetoxStopBtn: TextView
    private lateinit var drawerMediaCountLabel: TextView
    private lateinit var drawerDesktopStatusLabel: TextView
    private lateinit var drawerWhitelistCountLabel: TextView

    private var drawerOpen = false
    private lateinit var overlayWebView: WebView
    private var overlayOpen = false
    private var loadedCustomUiVersion = -1L
    private var pendingOverlayMode: String = "drawer"
    private val appIconDataUrlCache = ConcurrentHashMap<String, String>()
    private var drawerWidthPx = 0

    private var mobileUserAgent: String = ""
    private var desktopMode: Boolean = false
    private lateinit var fullscreenContainer: FrameLayout
    private var customFullscreenView: View? = null
    private var customFullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var pendingFileChooserCallback: ValueCallback<Array<Uri>>? = null

    // Musical Cooldown Unlock state
    private var cooldownPlayer: MediaPlayer? = null
    private var cooldownPlaying: Boolean = false
    private var cooldownDurationMs: Long = 0L
    private var cooldownFullScreenView: FrameLayout? = null
    private var nativeCooldownProgressBar: ProgressBar? = null
    private var nativeCooldownElapsedView: TextView? = null
    private var nativeCooldownRemainView: TextView? = null
    private var nativeCooldownDetoxRemainView: TextView? = null
    private val cooldownTicker = object : Runnable {
        override fun run() {
            val mp = cooldownPlayer
            if (mp != null && cooldownPlaying) {
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
                val dur = cooldownDurationMs.coerceAtLeast(1000L)
                notifyCooldownProgress(pos, dur, true)
                handler.postDelayed(this, 250L)
            }
        }
    }
    private val audioPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val displayName = queryUriDisplayName(uri)
                ?.substringBeforeLast('.')
                ?.ifBlank { null }
                ?: "端末の音楽ファイル"
            FocusDetoxStore.setCooldownAudio(
                this,
                type = "uri",
                ref = uri.toString(),
                title = displayName,
                artist = "端末内の音声ファイル"
            )
            Toast.makeText(this, "解除用の曲を設定しました: $displayName", Toast.LENGTH_SHORT).show()
            pushStateToOverlay()
        }
    }
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = pendingFileChooserCallback
        pendingFileChooserCallback = null
        if (cb != null) {
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            cb.onReceiveValue(uris)
        }
    }
    private data class PendingVideoRecordCrop(
        val leftPx: Int,
        val topPx: Int,
        val widthPx: Int,
        val heightPx: Int,
        val autoStopSilence: Boolean,
        val lockVolume: Boolean,
        val title: String,
        val immediateStart: Boolean = false,
        val disableLeadingTrim: Boolean = true
    )

    private var pendingRecordCrop: PendingVideoRecordCrop? = null
    private var recordCleanCssInjected: Boolean = false
    private var browserTopBar: View? = null
    private var recordFullscreenMode: Boolean = false
    private var pendingAutoPlayTap: Boolean = false
    private var cleanRecordPlayerActive: Boolean = false
    private var pendingCleanPlayerPlayback: Boolean = false
    private var cleanRecordContainer: FrameLayout? = null
    private var cleanRecordVideoView: android.widget.VideoView? = null
    private var cleanRecordMediaPlayer: android.media.MediaPlayer? = null

    private fun isRecordingSessionActive(): Boolean =
        FocusVideoRecordService.isRecording ||
            FocusVideoRecordService.isFinalizing ||
            recordingFocusActive ||
            recordFullscreenMode ||
            cleanRecordPlayerActive ||
            pendingRecordCrop != null
    private var recordingFocusActive: Boolean = false
    private var recordingServiceStartPendingUntilMs: Long = 0L
    @Volatile
    private var lastBlockedPopupDuringRecordMs: Long = 0L
    private enum class RecordingDockLayoutMode {
        FULL_TOP,
        FULL_BOTTOM,
        SLIM_TOP,
        SLIM_BOTTOM,
        SIDE_RIGHT,
        SIDE_LEFT,
        OVERLAY_AUTO_HIDE
    }

    private var recordingCropTopPx: Int = 0
    private var recordingCropBottomPx: Int = 0
    private var recordingTopReservePx: Int = 0
    private var recordingDockStrictlyOutsideCrop: Boolean = false
    private var recordingDockLayoutMode: RecordingDockLayoutMode = RecordingDockLayoutMode.OVERLAY_AUTO_HIDE
    private var recordingDockVerticalProgress: Boolean = false
    private var recordingDockThumbSizeDp: Int = 12
    private var targetRecordingOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var recordingTouchShieldView: View? = null
    private var recordingFocusDock: LinearLayout? = null
    private var recordingDockStatusView: TextView? = null
    private var recordingDockMetaView: TextView? = null
    private var recordingDockElapsedLabel: TextView? = null
    private var recordingDockTotalLabel: TextView? = null
    private var recordingDockProgressTrack: FrameLayout? = null
    private var recordingDockProgressFill: View? = null
    private var recordingDockProgressThumb: View? = null
    private var recordingDockSilenceBtn: TextView? = null
    private var recordingDockHideBtn: TextView? = null
    private var recordingDockVisible: Boolean = false

    private val recordAudioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        launchScreenCaptureIntent()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val crop = pendingRecordCrop
        pendingRecordCrop = null
        if (result.resultCode != RESULT_OK || result.data == null || crop == null) {
            exitRecordingFocusMode()
            Toast.makeText(this, "動画領域の録画をキャンセルしました", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        startFocusVideoRecordService(result.resultCode, result.data!!, crop)
    }

    private val recordFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, flags)
        }
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
        val prettyLabel = docId.substringAfter(':', docId).trim('/').ifBlank { "選択済みフォルダ" }
        FocusDetoxStore.setRecordSaveFolder(this, uri.toString(), prettyLabel)
        Toast.makeText(this, "録画の保存先を設定しました: $prettyLabel", Toast.LENGTH_SHORT).show()
    }

    private var pendingDeleteAfterConsentCount: Int = 0
    private val deleteVideoIntentSenderLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val count = pendingDeleteAfterConsentCount
        pendingDeleteAfterConsentCount = 0
        if (result.resultCode == RESULT_OK) {
            Toast.makeText(
                this,
                if (count > 1) "${count}件の動画を削除しました" else "動画を削除しました",
                Toast.LENGTH_SHORT
            ).show()
            refreshSavedVideoStatus(force = true) { updated ->
                if (updated.matches.isNotEmpty()) {
                    showSavedVideoDetailsDialog(updated)
                }
            }
        } else {
            Toast.makeText(this, "動画の削除をキャンセルしました", Toast.LENGTH_SHORT).show()
        }
    }

    private val sniffedMediaUrls = ConcurrentHashMap<String, DetectedMediaItem>()

    private enum class SavedCheckStatus {
        UNKNOWN,
        CHECKING,
        NOT_SAVED,
        SAVED_PARTIAL,
        SAVED_UNVERIFIED,
        SAVED_FULL
    }

    private data class SavedVideoMatch(
        val displayName: String,
        val locationLabel: String,
        val durationMs: Long,
        val sizeBytes: Long,
        val uriStr: String
    )

    private data class SavedCheckResult(
        val status: SavedCheckStatus,
        val matches: List<SavedVideoMatch>,
        val pageDurationMs: Long,
        val checkedAtMs: Long,
        val pageTitle: String
    )

    @Volatile
    private var embeddedVideoDurationMs: Long = 0L

    @Volatile
    private var lastSavedCheckKey: String = ""

    @Volatile
    private var lastSavedCheckResult: SavedCheckResult? = null

    @Volatile
    private var savedCheckInFlight: Boolean = false

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updateDetoxUi()
            updateMediaBadge()
            syncRecordingFocusModeUi()
            if (overlayOpen && ::overlayWebView.isInitialized) {
                val st = JSONObject.quote(buildBridgeStateJson())
                overlayWebView.evaluateJavascript("window.onBrowserTick && window.onBrowserTick($st);", null)
            }
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FocusAdBlockEngine.ensureLoaded(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                        val u = request.url?.toString().orEmpty()
                        if (u.isNotEmpty()) {
                            FocusAdBlockEngine.shouldBlockRequest(this@FocusBrowserActivity, u, false)?.let {
                                handler.post { updateAdBlockBadge() }
                                return it
                            }
                            inspectNetworkMediaRequest(u, request.requestHeaders, isServiceWorker = true)
                        }
                        return null
                    }
                })
            }
        }

        window?.apply {
            statusBarColor = AppleMusicSettingsUi.COLOR_BG_ALT
            navigationBarColor = AppleMusicSettingsUi.COLOR_BG_ALT
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (FocusVideoRecordService.isRecording) {
                    if (recordingFocusActive) setRecordingDockVisible(true)
                    Toast.makeText(
                        this@FocusBrowserActivity,
                        "録画フォーカスモード中です。「停止して保存」から終了してください",
                        Toast.LENGTH_SHORT
                    ).show()
                    return
                }
                if (cooldownFullScreenView != null) {
                    cancelCooldownPlayback(silent = true)
                    return
                }
                if (customFullscreenView != null) {
                    exitFullscreenVideo()
                    return
                }
                if (overlayOpen) {
                    if (::overlayWebView.isInitialized) {
                        overlayWebView.evaluateJavascript("window.onBrowserBackPressed && window.onBrowserBackPressed();", null)
                    } else {
                        closeOverlayUi()
                    }
                    return
                }
                if (drawerOpen) {
                    closeDrawer()
                    return
                }
                if (::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                    return
                }
                if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                    Toast.makeText(
                        this@FocusBrowserActivity,
                        "デトックス中のためブラウザを終了できません",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    finish()
                }
            }
        })

        setContentView(buildUi())

        val savedHomeUrl = FocusDetoxStore.getHomeUrl(this)
        val detoxNow = FocusDetoxStore.isDetoxActive(this)
        val usableHomeUrl = if (savedHomeUrl.isNotEmpty() && (!detoxNow || FocusDetoxStore.isUrlAllowed(this, savedHomeUrl))) {
            savedHomeUrl
        } else {
            ""
        }
        val initialUrl = intent?.getStringExtra(EXTRA_START_URL)?.trim().orEmpty()
            .ifEmpty { usableHomeUrl }
            .ifEmpty { FocusDetoxStore.getCurrentUrl(this) }
            .ifEmpty { FocusDetoxStore.getWhitelist(this).firstOrNull()?.url.orEmpty() }
            .ifEmpty { DEFAULT_HOME_URL }

        updateDetoxUi()
        updateMediaBadge()
        updateDrawerDynamicViews()

        if (initialUrl.isNotEmpty()) {
            navigateToUrl(initialUrl)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = intent.getStringExtra(EXTRA_START_URL)?.trim().orEmpty()
        updateDetoxUi()
        if (url.isNotEmpty()) {
            navigateToUrl(url)
        }
    }

    override fun onResume() {
        super.onResume()
        FocusDetoxStore.isFocusBrowserForeground = true
        if (recordFullscreenMode || customFullscreenView != null || cleanRecordPlayerActive) {
            applyTrueImmersiveFullscreen(true)
        }
        updateDetoxUi()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        triggerCloudSync(force = false, showToast = false)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && (recordFullscreenMode || customFullscreenView != null || cleanRecordPlayerActive)) {
            applyTrueImmersiveFullscreen(true)
        }
    }

    private fun applyTrueImmersiveFullscreen(enable: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode = if (enable) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                }
                window.attributes = lp
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(!enable)
                val ctrl = window.insetsController
                if (enable) {
                    ctrl?.systemBarsBehavior =
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl?.hide(
                        android.view.WindowInsets.Type.statusBars() or
                            android.view.WindowInsets.Type.navigationBars()
                    )
                } else {
                    ctrl?.show(
                        android.view.WindowInsets.Type.statusBars() or
                            android.view.WindowInsets.Type.navigationBars()
                    )
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = if (enable) {
                    (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
                } else {
                    View.SYSTEM_UI_FLAG_VISIBLE
                }
            }
        }
    }

    private fun triggerCloudSync(
        force: Boolean,
        showToast: Boolean,
        onDone: ((FocusBrowserCloudSync.SyncResult) -> Unit)? = null
    ) {
        if (showToast) {
            Toast.makeText(this, "☁️ Driveと同期中...", Toast.LENGTH_SHORT).show()
        }
        FocusBrowserCloudSync.pullAndMergeAsync(this, force = force) { res ->
            if (isFinishing || isDestroyed) return@pullAndMergeAsync
            if (res.changedLocal) {
                updateDetoxUi()
                updateDrawerDynamicViews()
                pushStateToOverlay()
            }
            if (showToast) {
                val msg = if (res.ok) {
                    "☁️ ${res.message}（URL ${res.urlCount}件・アプリ ${res.appCount}件）"
                } else {
                    "☁️ 同期できませんでした: ${res.message}"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            onDone?.invoke(res)
        }
    }

    override fun onPause() {
        FocusDetoxStore.isFocusBrowserForeground = false
        cancelCooldownPlayback(silent = true)
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        cancelCooldownPlayback(silent = true)
        handler.removeCallbacks(ticker)
        if (::overlayWebView.isInitialized) {
            runCatching {
                overlayWebView.stopLoading()
                overlayWebView.destroy()
            }
        }
        if (::webView.isInitialized) {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
        super.onDestroy()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun pillBg(
        fill: Int,
        radiusDp: Float = 12f,
        strokeColor: Int? = null
    ): GradientDrawable = AppleMusicSettingsUi.roundedBg(this, fill, radiusDp, strokeColor, 1f)

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun buildUi(): View {
        val screenWidth = resources.displayMetrics.widthPixels
        drawerWidthPx = minOf(dp(312), (screenWidth * 0.86f).toInt())

        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(AppleMusicSettingsUi.COLOR_BG)
        }

        val mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppleMusicSettingsUi.COLOR_BG)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(this).apply {
            browserTopBar = this
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppleMusicSettingsUi.COLOR_BG_ALT)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        // Handle status bar insets cleanly for both topBar and drawerPanel
        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(12), sysBars.top + dp(8), dp(12), dp(8))
            if (::drawerPanel.isInitialized) {
                drawerPanel.setPadding(0, sysBars.top, 0, sysBars.bottom)
            }
            insets
        }

        // ── Row 1: Far-left Hamburger (☰) | Address Bar / Locked Title | Detox Pill | Close / DEV ──
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        hamburgerBtn = TextView(this).apply {
            text = "☰"
            textSize = 18f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 12f, AppleMusicSettingsUi.COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(38)).apply {
                marginEnd = dp(8)
            }
            contentDescription = "サイドバーを開く"
            setOnClickListener { toggleDrawer() }
        }
        row1.addView(hamburgerBtn)

        val addressContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                marginEnd = dp(8)
            }
        }

        addressInput = EditText(this).apply {
            hint = "URL または検索ワード"
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            setHintTextColor(AppleMusicSettingsUi.COLOR_TEXT_TERTIARY)
            textSize = 13.5f
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 12f, AppleMusicSettingsUi.COLOR_BORDER)
            setPadding(dp(12), 0, dp(12), 0)
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnEditorActionListener { v, actionId, event ->
                val isEnter = actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (isEnter) {
                    hideKeyboard(v)
                    navigateFromAddressBar(text?.toString().orEmpty())
                    true
                } else {
                    false
                }
            }
        }
        addressContainer.addView(addressInput)

        lockedTitleView = TextView(this).apply {
            text = "🔒 Lunar Browser"
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            textSize = 13.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 12f, 0x55FA2D48)
            setPadding(dp(12), 0, dp(12), 0)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { showWhitelistPickerDialog() }
        }
        addressContainer.addView(lockedTitleView)
        row1.addView(addressContainer)

        timerPillView = TextView(this).apply {
            text = "🔒 00:00"
            setTextColor(AppleMusicSettingsUi.COLOR_ACCENT)
            textSize = 11.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = pillBg(AppleMusicSettingsUi.COLOR_ACCENT_SOFT, 18f, 0x66FA2D48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(34)
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                val customHtml = FocusDetoxStore.getCustomUiHtml(this@FocusBrowserActivity)
                if (!customHtml.isNullOrBlank()) {
                    openOverlayUi(customHtml, "emergency_confirm")
                } else {
                    showEmergencyUnlockConfirmDialog()
                }
            }
        }
        row1.addView(timerPillView)

        closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            textSize = 14f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 12f, AppleMusicSettingsUi.COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { finish() }
        }
        row1.addView(closeBtn)
        topBar.addView(row1)

        // ── Row 2: Slim Apple Music Navigation Bar ──
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        fun navPill(
            label: String,
            fill: Int = AppleMusicSettingsUi.COLOR_CARD,
            textColor: Int = AppleMusicSettingsUi.COLOR_TEXT_PRIMARY,
            stroke: Int? = AppleMusicSettingsUi.COLOR_BORDER,
            onClick: () -> Unit
        ): TextView = TextView(this).apply {
            text = label
            setTextColor(textColor)
            textSize = 13f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = pillBg(fill, 10f, stroke)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { onClick() }
        }

        backBtn = navPill("‹") { if (webView.canGoBack()) webView.goBack() }
        forwardBtn = navPill("›") { if (webView.canGoForward()) webView.goForward() }
        reloadBtn = navPill("↻") { webView.reload() }

        row2.addView(backBtn, LinearLayout.LayoutParams(dp(38), dp(32)).apply { marginEnd = dp(6) })
        row2.addView(forwardBtn, LinearLayout.LayoutParams(dp(38), dp(32)).apply { marginEnd = dp(6) })
        row2.addView(reloadBtn, LinearLayout.LayoutParams(dp(38), dp(32)))

        row2.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        adblockTopBtn = navPill(
            label = "🛡️ 0",
            fill = AppleMusicSettingsUi.COLOR_CARD,
            textColor = AppleMusicSettingsUi.COLOR_GREEN
        ) {
            val customHtml = FocusDetoxStore.getCustomUiHtml(this)
            if (!customHtml.isNullOrBlank()) {
                openOverlayUi(customHtml, "adblock")
            } else {
                val curHost = FocusAdBlockEngine.normalizeHost(webView.url)
                val nowDisabled = FocusAdBlockEngine.toggleSiteDisabled(this, curHost)
                updateAdBlockBadge()
                Toast.makeText(
                    this,
                    if (nowDisabled) "このサイトの広告ブロックをOFFにしました" else "このサイトの広告ブロックをONにしました",
                    Toast.LENGTH_SHORT
                ).show()
                webView.reload()
            }
        }
        row2.addView(adblockTopBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            marginEnd = dp(6)
        })

        mediaBadgeBtn = navPill(
            label = "🎬 0",
            fill = AppleMusicSettingsUi.COLOR_CARD,
            textColor = AppleMusicSettingsUi.COLOR_TEXT_SECONDARY
        ) {
            if (FocusVideoRecordService.isRecording) {
                FocusVideoRecordService.requestStop(this, "録画を停止して保存しました")
                updateMediaBadge()
            } else {
                runMediaExtractorCommand()
            }
        }
        row2.addView(mediaBadgeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            marginEnd = dp(6)
        })

        allowedAppsTopBtn = navPill(
            label = "📱 アプリ",
            fill = AppleMusicSettingsUi.COLOR_CARD,
            textColor = AppleMusicSettingsUi.COLOR_TEXT_PRIMARY
        ) {
            val customHtml = FocusDetoxStore.getCustomUiHtml(this)
            if (!customHtml.isNullOrBlank()) {
                openOverlayUi(customHtml, "apps")
            } else {
                showAllowedAppsDialog()
            }
        }
        row2.addView(allowedAppsTopBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            marginEnd = dp(6)
        })

        whitelistTopBtn = navPill(
            label = "★ 一覧",
            fill = AppleMusicSettingsUi.COLOR_CARD,
            textColor = AppleMusicSettingsUi.COLOR_TEXT_PRIMARY
        ) {
            if (!FocusDetoxStore.isDetoxActive(this)) {
                showWhitelistPickerDialog()
            } else {
                Toast.makeText(this, "デトックス中はURLリストを操作できません", Toast.LENGTH_SHORT).show()
            }
        }
        row2.addView(whitelistTopBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)))

        topBar.addView(row2)
        mainColumn.addView(topBar)

        // Subtle divider + crimson progress bar
        mainColumn.addView(View(this).apply {
            setBackgroundColor(AppleMusicSettingsUi.COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            progressTintList = ColorStateList.valueOf(AppleMusicSettingsUi.COLOR_ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(AppleMusicSettingsUi.COLOR_BG_ALT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        mainColumn.addView(progressBar)

        // Detox Blocked Banner (Apple Music style)
        blockBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(AppleMusicSettingsUi.COLOR_DESTRUCTIVE_BG)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
        }
        blockMessageView = TextView(this).apply {
            text = "デトックス中のため許可リスト外のURLをブロックしました"
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val bannerAction = TextView(this).apply {
            text = "許可一覧"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = pillBg(AppleMusicSettingsUi.COLOR_ACCENT, 10f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                blockBanner.visibility = View.GONE
                showWhitelistPickerDialog()
            }
        }
        blockBanner.addView(blockMessageView)
        blockBanner.addView(bannerAction)
        mainColumn.addView(blockBanner)

        // WebView
        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(AppleMusicSettingsUi.COLOR_BG)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
            mobileUserAgent = settings.userAgentString.orEmpty()

            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                enqueueDownload(url, userAgent, contentDisposition, mimeType)
            }

            addJavascriptInterface(PageShieldJsBridge(), "LunarPageShield")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val target = request?.url?.toString().orEmpty()
                    if (target.isEmpty()) return false
                    val currentLoadedUrl = view?.url.orEmpty()
                    val hasGesture = request?.hasGesture() == true
                    if (FocusAdBlockEngine.shouldBlockNavigation(
                            this@FocusBrowserActivity,
                            fromUrl = currentLoadedUrl,
                            toUrl = target,
                            hasGesture = hasGesture,
                            isPopup = false
                        )
                    ) {
                        handler.post {
                            updateAdBlockBadge()
                            if (!isRecordingSessionActive()) {
                                Toast.makeText(
                                    this@FocusBrowserActivity,
                                    "🛡️ 勝手なリダイレクトを阻止しました",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        return true
                    }

                    val detoxActive = FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)
                    if (!detoxActive) {
                        val scheme = request?.url?.scheme?.lowercase(Locale.US).orEmpty()
                        if (scheme == "http" || scheme == "https") {
                            blockBanner.visibility = View.GONE
                            return false
                        }
                        return true
                    }

                    // Detox mode: auto-allow derived redirect URLs from whitelisted origin
                    val isRedirect = request?.isRedirect == true
                    val currentLoaded = view?.url.orEmpty()
                    if (!FocusDetoxStore.isUrlAllowed(this@FocusBrowserActivity, target)) {
                        val isDerivedRedirect = isRedirect &&
                            currentLoaded.isNotEmpty() &&
                            FocusDetoxStore.isUrlAllowed(this@FocusBrowserActivity, currentLoaded)
                        if (isDerivedRedirect) {
                            val targetHost = runCatching { Uri.parse(target).host }.getOrNull().orEmpty()
                            if (targetHost.isNotEmpty()) {
                                FocusDetoxStore.addWhitelistEntry(
                                    this@FocusBrowserActivity,
                                    FocusWhitelistEntry(
                                        title = targetHost,
                                        url = target,
                                        matchMode = FocusWhitelistEntry.MATCH_DOMAIN
                                    )
                                )
                                blockBanner.visibility = View.GONE
                                return false
                            }
                        }
                        blockMessageView.text = "デトックス中ブロック: ${target.take(64)}"
                        blockBanner.visibility = View.VISIBLE
                        return true
                    }
                    blockBanner.visibility = View.GONE
                    return false
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString().orEmpty()
                    if (reqUrl.isNotEmpty()) {
                        val isMain = request?.isForMainFrame == true
                        FocusAdBlockEngine.shouldBlockRequest(this@FocusBrowserActivity, reqUrl, isMain)?.let { blocked ->
                            handler.post { updateAdBlockBadge() }
                            return blocked
                        }
                        inspectNetworkMediaRequest(reqUrl, request?.requestHeaders, isServiceWorker = false)
                        if (!isMain && request?.method.equals("GET", ignoreCase = true)) {
                            val secDest = request?.requestHeaders?.entries
                                ?.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
                                ?.value.orEmpty()
                            val acceptHeader = request?.requestHeaders?.entries
                                ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
                                ?.value.orEmpty()
                            val cleanPath = reqUrl.substringBefore('?').substringBefore('#').lowercase(Locale.US)
                            val isStaticAsset = cleanPath.endsWith(".js") || cleanPath.endsWith(".css") ||
                                cleanPath.endsWith(".png") || cleanPath.endsWith(".jpg") || cleanPath.endsWith(".jpeg") ||
                                cleanPath.endsWith(".gif") || cleanPath.endsWith(".webp") || cleanPath.endsWith(".svg") ||
                                cleanPath.endsWith(".ico") || cleanPath.endsWith(".woff") || cleanPath.endsWith(".woff2") ||
                                cleanPath.endsWith(".ttf") || cleanPath.endsWith(".mp4") || cleanPath.endsWith(".m3u8") ||
                                cleanPath.endsWith(".ts") || cleanPath.endsWith(".mpd") || cleanPath.endsWith(".json") ||
                                cleanPath.endsWith(".xml") || cleanPath.endsWith(".wasm")
                            val looksLikeIframeDoc = secDest.equals("iframe", ignoreCase = true) ||
                                (!isStaticAsset && acceptHeader.contains("text/html", ignoreCase = true))
                            if (looksLikeIframeDoc) {
                                tryInjectIframeRecorderHelper(reqUrl, request?.requestHeaders)?.let { injected ->
                                    return injected
                                }
                            }
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    FocusAdBlockEngine.resetPageStats(url)
                    updateAdBlockBadge()
                    sniffedMediaUrls.clear()
                    embeddedVideoDurationMs = 0L
                    lastSavedCheckKey = ""
                    lastSavedCheckResult = null
                    updateMediaBadge()
                    if (!url.isNullOrBlank()) {
                        FocusDetoxStore.setCurrentUrl(this@FocusBrowserActivity, url)
                        if (!addressInput.hasFocus()) {
                            addressInput.setText(url)
                        }
                    }
                    updateNavButtons()
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    injectAdBlockIntoPage(view, url)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    bindParentIframeBridgeAndProbeDuration(view)
                    handler.postDelayed({ refreshSavedVideoStatus(force = false) }, 650L)
                    injectAdBlockIntoPage(view, url)
                    updateAdBlockBadge()
                    if (!url.isNullOrBlank()) {
                        FocusDetoxStore.setCurrentUrl(this@FocusBrowserActivity, url)
                        if (!addressInput.hasFocus()) {
                            addressInput.setText(url)
                        }
                        if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                            lockedTitleView.text = "🔒 " + (view?.title?.takeIf { it.isNotBlank() } ?: url)
                        }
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
                    if (!title.isNullOrBlank() && FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                        lockedTitleView.text = "🔒 $title"
                    }
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val tempWebView = WebView(this@FocusBrowserActivity)
                    tempWebView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            v: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val popupUrl = request?.url?.toString().orEmpty()
                            val fromUrl = if (::webView.isInitialized) webView.url.orEmpty() else ""
                            if (popupUrl.isNotEmpty()) {
                                if (FocusAdBlockEngine.shouldBlockNavigation(
                                        this@FocusBrowserActivity,
                                        fromUrl = fromUrl,
                                        toUrl = popupUrl,
                                        hasGesture = request?.hasGesture() == true,
                                        isPopup = true
                                    )
                                ) {
                                    if (isRecordingSessionActive()) {
                                        lastBlockedPopupDuringRecordMs = SystemClock.uptimeMillis()
                                    } else {
                                        Toast.makeText(
                                            this@FocusBrowserActivity,
                                            "🛡️ 広告ポップアップを阻止しました",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                } else {
                                    navigateToUrl(popupUrl)
                                }
                            }
                            runCatching { v?.destroy() }
                            return true
                        }
                    }
                    transport.webView = tempWebView
                    resultMsg.sendToTarget()
                    return true
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    if (customFullscreenView != null) {
                        exitFullscreenVideo()
                    }
                    customFullscreenView = view
                    customFullscreenCallback = callback
                    fullscreenContainer.removeAllViews()
                    fullscreenContainer.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    fullscreenContainer.visibility = View.VISIBLE
                    applyTrueImmersiveFullscreen(true)
                }

                override fun onHideCustomView() {
                    exitFullscreenVideo()
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    pendingFileChooserCallback?.onReceiveValue(null)
                    pendingFileChooserCallback = filePathCallback
                    val chooserIntent = runCatching { fileChooserParams?.createIntent() }.getOrNull()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                    return runCatching {
                        fileChooserLauncher.launch(chooserIntent)
                        true
                    }.getOrElse {
                        pendingFileChooserCallback?.onReceiveValue(null)
                        pendingFileChooserCallback = null
                        false
                    }
                }
            }
        }
        mainColumn.addView(webView)
        rootFrame.addView(mainColumn)

        // ── Slide-In Left Sidebar Drawer & Dimmed Scrim ──
        drawerScrim = View(this).apply {
            setBackgroundColor(0x9E000000.toInt())
            alpha = 0f
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { closeDrawer() }
        }
        rootFrame.addView(drawerScrim)

        drawerPanel = buildSidebarDrawer()
        rootFrame.addView(drawerPanel)

        overlayWebView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            elevation = dp(24).toFloat()
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(BrowserJsBridge(), "BrowserBridge")
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(overlayWebView)

        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootFrame.addView(fullscreenContainer)

        return rootFrame
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildSidebarDrawer(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppleMusicSettingsUi.COLOR_SURFACE)
            elevation = dp(18).toFloat()
            visibility = View.GONE
            translationX = -drawerWidthPx.toFloat()
            layoutParams = FrameLayout.LayoutParams(
                drawerWidthPx,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START
            )
            // Prevent clicks inside panel from falling through to scrim/WebView
            isClickable = true
            isFocusable = true
        }

        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        // Sidebar Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(16), dp(12))
        }
        val headerTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerTop.addView(TextView(this).apply {
            text = "Lunar Browser"
            textSize = 21f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        headerTop.addView(TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 14f, AppleMusicSettingsUi.COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener { closeDrawer() }
        })
        header.addView(headerTop)

        drawerModeBadge = TextView(this).apply {
            text = "フリーブラウズ"
            textSize = 11.5f
            setTextColor(AppleMusicSettingsUi.COLOR_BLUE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = pillBg(0x245AC8FA, 10f, 0x445AC8FA)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        header.addView(drawerModeBadge)
        contentCol.addView(header)

        contentCol.addView(View(this).apply {
            setBackgroundColor(AppleMusicSettingsUi.COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })

        // Scrollable Sidebar Body
        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(24))
        }

        // ═══════════════════════════════════════════════════════════════
        // Section 1: デトックスタイマー (Swipeable H / M / S Wheels)
        // ═══════════════════════════════════════════════════════════════
        body.addView(AppleMusicSettingsUi.sectionHeader(this, "デトックスタイマー", topMarginDp = 6))

        val detoxCard = AppleMusicSettingsUi.cardGroup(this).apply {
            setPadding(dp(12), dp(12), dp(12), dp(14))
        }

        drawerDetoxCountdown = TextView(this).apply {
            text = "残り 00:00"
            textSize = 22f
            setTextColor(AppleMusicSettingsUi.COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        detoxCard.addView(drawerDetoxCountdown)

        val wheelHint = TextView(this).apply {
            text = "上下にスワイプして 時・分・秒 を設定"
            textSize = 11.5f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        detoxCard.addView(wheelHint)

        // 3-column Swipeable Wheel Picker (Hours / Minutes / Seconds)
        val wheelBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pillBg(AppleMusicSettingsUi.COLOR_BG_ALT, 14f, AppleMusicSettingsUi.COLOR_BORDER)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val styledContext = AppleMusicSettingsUi.wrapContext(this)

        fun buildWheelColumn(unitLabel: String, maxVal: Int, initialVal: Int): Pair<LinearLayout, NumberPicker> {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(this).apply {
                text = unitLabel
                textSize = 11f
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                gravity = Gravity.CENTER
            })
            val picker = NumberPicker(styledContext).apply {
                minValue = 0
                maxValue = maxVal
                value = initialVal
                wrapSelectorWheel = true
                descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
                setFormatter { v -> String.format(Locale.US, "%02d", v) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    textColor = AppleMusicSettingsUi.COLOR_TEXT_PRIMARY
                    textSize = dp(20).toFloat()
                    selectionDividerHeight = dp(1)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(124)
                )
                // Prevent outer ScrollView from hijacking vertical swipe gestures on the wheel
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    false
                }
                setOnValueChangedListener { _, _, _ -> updateDetoxStartButtonLabel() }
            }
            col.addView(picker)
            return col to picker
        }

        fun wheelColon(): TextView = TextView(this).apply {
            text = ":"
            textSize = 20f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_TERTIARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            setPadding(dp(2), dp(14), dp(2), 0)
        }

        val (hourCol, hourPicker) = buildWheelColumn("時間", 23, 0)
        val (minCol, minPicker) = buildWheelColumn("分", 59, 30)
        val (secCol, secPicker) = buildWheelColumn("秒", 59, 0)
        drawerHourPicker = hourPicker
        drawerMinPicker = minPicker
        drawerSecPicker = secPicker

        wheelBox.addView(hourCol)
        wheelBox.addView(wheelColon())
        wheelBox.addView(minCol)
        wheelBox.addView(wheelColon())
        wheelBox.addView(secCol)
        detoxCard.addView(wheelBox)

        // Quick preset pills
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }
        val presets = listOf(
            Triple("30秒", Triple(0, 0, 30), false),
            Triple("15分", Triple(0, 15, 0), false),
            Triple("30分", Triple(0, 30, 0), false),
            Triple("1時間", Triple(1, 0, 0), false)
        )
        presets.forEachIndexed { idx, (label, hms, _) ->
            val pill = TextView(this).apply {
                text = label
                textSize = 11.5f
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                gravity = Gravity.CENTER
                background = pillBg(AppleMusicSettingsUi.COLOR_CARD_ELEVATED, 10f, AppleMusicSettingsUi.COLOR_BORDER)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < presets.lastIndex) marginEnd = dp(5)
                }
                setOnClickListener {
                    drawerHourPicker.value = hms.first
                    drawerMinPicker.value = hms.second
                    drawerSecPicker.value = hms.third
                    updateDetoxStartButtonLabel()
                }
            }
            presetRow.addView(pill)
        }
        detoxCard.addView(presetRow)

        drawerDetoxStartBtn = AppleMusicSettingsUi.primaryButton(this, "デトックス開始 (00:30:00)") {
            startDetoxFromWheels()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        detoxCard.addView(drawerDetoxStartBtn)

        drawerDetoxStopBtn = AppleMusicSettingsUi.destructiveButton(this, "🎵 緊急解除（音楽クールダウン）") {
            closeDrawer()
            showEmergencyUnlockConfirmDialog()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        detoxCard.addView(drawerDetoxStopBtn)

        val (notifyToggleRow, _) = AppleMusicSettingsUi.toggleRow(
            context = this,
            title = "🔔 終了時に通知する",
            subtitle = "「デトックスが終わりました」を通知",
            initialChecked = FocusDetoxStore.isNotifyOnFinishEnabled(this)
        ) { checked ->
            FocusDetoxStore.setNotifyOnFinishEnabled(this, checked)
        }
        notifyToggleRow.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
        detoxCard.addView(notifyToggleRow)

        body.addView(detoxCard)

        // ═══════════════════════════════════════════════════════════════
        // Section 2: パワーコマンド
        // ═══════════════════════════════════════════════════════════════
        body.addView(AppleMusicSettingsUi.sectionHeader(this, "パワーコマンド", topMarginDp = 16))

        val toolsCard = AppleMusicSettingsUi.cardGroup(this)

        val (mediaRow, mediaTrail) = buildDrawerActionRow(
            title = "🎬 埋め込み動画・音声抽出",
            subtitle = "ページの動画・音声・HLSを強制抽出",
            initialTrailing = "スキャン"
        ) {
            closeDrawer()
            runMediaExtractorCommand()
        }
        drawerMediaCountLabel = mediaTrail
        AppleMusicSettingsUi.addCardRow(this, toolsCard, mediaRow, showDivider = true)

        val (desktopRow, desktopTrail) = buildDrawerActionRow(
            title = "🖥️ PC版サイト表示",
            subtitle = "デスクトップUAでページを再読み込み",
            initialTrailing = "OFF"
        ) {
            closeDrawer()
            toggleDesktopMode()
        }
        drawerDesktopStatusLabel = desktopTrail
        AppleMusicSettingsUi.addCardRow(this, toolsCard, desktopRow, showDivider = true)

        val (jsRow, _) = buildDrawerActionRow(
            title = "🧩 JavaScript コマンド実行",
            subtitle = "表示中のページで任意JSを実行"
        ) {
            closeDrawer()
            showRunJsDialog()
        }
        AppleMusicSettingsUi.addCardRow(this, toolsCard, jsRow, showDivider = true)

        val (linksRow, _) = buildDrawerActionRow(
            title = "🔗 ページ内リンク抽出",
            subtitle = "全リンクを一覧化して開く・コピー"
        ) {
            closeDrawer()
            runExtractLinksCommand()
        }
        AppleMusicSettingsUi.addCardRow(this, toolsCard, linksRow, showDivider = false)

        body.addView(toolsCard)

        // ═══════════════════════════════════════════════════════════════
        // Section 3: ホワイトリスト・ブックマーク
        // ═══════════════════════════════════════════════════════════════
        body.addView(AppleMusicSettingsUi.sectionHeader(this, "ホワイトリスト・一覧", topMarginDp = 16))

        val wlCard = AppleMusicSettingsUi.cardGroup(this)

        val (wlListRow, wlCountTrail) = buildDrawerActionRow(
            title = "★ 許可URL一覧を開く",
            subtitle = "登録済みサイトへジャンプ",
            initialTrailing = "0件"
        ) {
            closeDrawer()
            showWhitelistPickerDialog()
        }
        drawerWhitelistCountLabel = wlCountTrail
        AppleMusicSettingsUi.addCardRow(this, wlCard, wlListRow, showDivider = true)

        val (wlAddCurrentRow, _) = buildDrawerActionRow(
            title = "＋ 今のページを追加",
            subtitle = "派生URLも自動的に許可（ドメイン一致）"
        ) {
            bookmarkCurrentPage()
            updateDrawerDynamicViews()
        }
        AppleMusicSettingsUi.addCardRow(this, wlCard, wlAddCurrentRow, showDivider = true)

        val (wlAddManualRow, _) = buildDrawerActionRow(
            title = "＋ URLを手入力で追加",
            subtitle = "例: google.com などを直接登録"
        ) {
            closeDrawer()
            showManualAddWhitelistDialog()
        }
        AppleMusicSettingsUi.addCardRow(this, wlCard, wlAddManualRow, showDivider = true)

        val (wlDelRow, _) = buildDrawerActionRow(
            title = "🗑️ 登録URLを削除",
            accentColor = AppleMusicSettingsUi.COLOR_DESTRUCTIVE
        ) {
            closeDrawer()
            val list = FocusDetoxStore.getWhitelist(this)
            if (list.isEmpty()) {
                Toast.makeText(this, "削除できる登録URLがありません", Toast.LENGTH_SHORT).show()
            } else {
                showDeleteWhitelistDialog(list)
            }
        }
        AppleMusicSettingsUi.addCardRow(this, wlCard, wlDelRow, showDivider = false)

        body.addView(wlCard)

        scrollView.addView(body)
        contentCol.addView(scrollView)
        inner.addView(contentCol)

        // Right 1dp Apple Music border
        inner.addView(View(this).apply {
            setBackgroundColor(AppleMusicSettingsUi.COLOR_BORDER)
            layoutParams = LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT)
        })

        panel.addView(inner)
        return panel
    }

    private fun buildDrawerActionRow(
        title: String,
        subtitle: String? = null,
        initialTrailing: String? = null,
        accentColor: Int? = null,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(12), dp(12))
            setOnClickListener { onClick() }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(accentColor ?: AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        })
        if (!subtitle.isNullOrBlank()) {
            textCol.addView(TextView(this).apply {
                text = subtitle
                textSize = 11.5f
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(textCol)

        val trailing = TextView(this).apply {
            text = initialTrailing.orEmpty()
            textSize = 12f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            visibility = if (initialTrailing.isNullOrBlank()) View.GONE else View.VISIBLE
            setPadding(dp(6), 0, dp(4), 0)
        }
        row.addView(trailing)

        row.addView(TextView(this).apply {
            text = "›"
            textSize = 18f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_TERTIARY)
            setPadding(dp(2), 0, 0, 0)
        })

        return row to trailing
    }

    private fun toggleDrawer() {
        if (FocusDetoxStore.isDetoxActive(this)) {
            return
        }
        if (overlayOpen) {
            closeOverlayUi()
            return
        }
        val customHtml = FocusDetoxStore.getCustomUiHtml(this)
        if (!customHtml.isNullOrBlank()) {
            openOverlayUi(customHtml)
            return
        }
        if (drawerOpen) closeDrawer() else openDrawer()
    }

    private fun openOverlayUi(customHtml: String, mode: String = "drawer") {
        hideKeyboard(addressInput)
        val ver = FocusDetoxStore.customUiVersion
        pendingOverlayMode = mode
        overlayOpen = true
        overlayWebView.visibility = View.VISIBLE
        if (loadedCustomUiVersion != ver) {
            loadedCustomUiVersion = ver
            overlayWebView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    val st = JSONObject.quote(buildBridgeStateJson())
                    val m = JSONObject.quote(pendingOverlayMode)
                    view?.evaluateJavascript("window.onBrowserOverlayOpen && window.onBrowserOverlayOpen($st, $m);", null)
                }
            }
            overlayWebView.loadDataWithBaseURL("https://lunar.local/", customHtml, "text/html", "UTF-8", null)
        } else {
            val st = JSONObject.quote(buildBridgeStateJson())
            val m = JSONObject.quote(mode)
            overlayWebView.evaluateJavascript("window.onBrowserOverlayOpen && window.onBrowserOverlayOpen($st, $m);", null)
        }
    }

    private fun closeOverlayUi() {
        cancelCooldownPlayback(silent = true)
        overlayOpen = false
        if (::overlayWebView.isInitialized) {
            overlayWebView.visibility = View.GONE
        }
    }

    private fun pushStateToOverlay() {
        if (overlayOpen && ::overlayWebView.isInitialized) {
            val st = JSONObject.quote(buildBridgeStateJson())
            overlayWebView.evaluateJavascript("window.onBrowserOverlayState && window.onBrowserOverlayState($st);", null)
        }
    }

    private fun buildBridgeStateJson(): String {
        val detoxActive = FocusDetoxStore.isDetoxActive(this)
        val remMs = if (detoxActive) FocusDetoxStore.remainingMs(this) else 0L
        val wlArr = JSONArray()
        FocusDetoxStore.getWhitelist(this).forEach { e ->
            wlArr.put(
                JSONObject()
                    .put("title", e.title)
                    .put("url", e.url)
                    .put("matchMode", e.matchMode)
            )
        }
        val mediaArr = JSONArray()
        sniffedMediaUrls.values.forEach { m ->
            mediaArr.put(
                JSONObject()
                    .put("url", m.url)
                    .put("kind", m.kind)
                    .put("source", m.source)
                    .put("detail", m.detail)
            )
        }
        return JSONObject()
            .put("currentUrl", if (::webView.isInitialized) webView.url.orEmpty() else "")
            .put("currentTitle", if (::webView.isInitialized) webView.title.orEmpty() else "")
            .put("homeUrl", FocusDetoxStore.getHomeUrl(this))
            .put("desktopMode", desktopMode)
            .put("detoxActive", detoxActive)
            .put("notifyOnFinish", FocusDetoxStore.isNotifyOnFinishEnabled(this))
            .put("remainingMs", remMs)
            .put("remainingText", FocusDetoxStore.formatRemaining(remMs))
            .put("whitelist", wlArr)
            .put("sniffedMedia", mediaArr)
            .put("cooldown", buildCooldownConfigObject(includeArt = false))
            .put("allowedAppsCount", FocusDetoxStore.getAllowedApps(this).size)
            .put("adblock", FocusAdBlockEngine.buildStatusJson(this, if (::webView.isInitialized) webView.url else ""))
            .toString()
    }

    private inner class BrowserJsBridge {
        @JavascriptInterface
        fun getStateJson(): String = buildBridgeStateJson()

        @JavascriptInterface
        fun closeOverlay() {
            handler.post { closeOverlayUi() }
        }

        @JavascriptInterface
        fun navigate(url: String) {
            handler.post { navigateFromAddressBar(url) }
        }

        @JavascriptInterface
        fun goBack() {
            handler.post { if (::webView.isInitialized && webView.canGoBack()) webView.goBack() }
        }

        @JavascriptInterface
        fun goForward() {
            handler.post { if (::webView.isInitialized && webView.canGoForward()) webView.goForward() }
        }

        @JavascriptInterface
        fun reload() {
            handler.post { if (::webView.isInitialized) webView.reload() }
        }

        @JavascriptInterface
        fun closeBrowser() {
            handler.post {
                if (!FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) finish()
            }
        }

        @JavascriptInterface
        fun setDesktopMode(enabled: Boolean) {
            handler.post {
                if (desktopMode != enabled) toggleDesktopMode()
            }
        }

        @JavascriptInterface
        fun evalInPage(jsCode: String, callbackName: String) {
            handler.post {
                if (!::webView.isInitialized) return@post
                webView.evaluateJavascript(jsCode) { result ->
                    if (callbackName.isNotBlank() && ::overlayWebView.isInitialized) {
                        val quoted = JSONObject.quote(result ?: "null")
                        overlayWebView.evaluateJavascript(
                            "window[${JSONObject.quote(callbackName)}] && window[${JSONObject.quote(callbackName)}]($quoted);",
                            null
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun download(url: String, fileName: String) {
            handler.post {
                val ua = if (::webView.isInitialized) webView.settings.userAgentString else null
                enqueueDownload(url, ua, null, null)
            }
        }

        @JavascriptInterface
        fun copyText(label: String, text: String) {
            handler.post { this@FocusBrowserActivity.copyText(label, text) }
        }

        @JavascriptInterface
        fun toast(message: String) {
            handler.post { Toast.makeText(this@FocusBrowserActivity, message, Toast.LENGTH_SHORT).show() }
        }

        @JavascriptInterface
        fun startDetoxSeconds(totalSeconds: Long) {
            handler.post { executeDetoxStart(totalSeconds) }
        }

        @JavascriptInterface
        fun stopDetox() {
            handler.post {
                Toast.makeText(
                    this@FocusBrowserActivity,
                    "緊急解除は音楽クールダウンを最後まで聴くと実行されます",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        @JavascriptInterface
        fun getCooldownConfigJson(): String = buildCooldownConfigObject(includeArt = true).toString()

        @JavascriptInterface
        fun getLibraryTracksJson(): String = buildLibraryTracksJson()

        @JavascriptInterface
        fun selectLibraryCooldownTrack(trackId: String) {
            handler.post {
                MusicLibraryStore.ensureLoaded(this@FocusBrowserActivity)
                val track = MusicLibraryStore.snapshot.value.tracks.firstOrNull {
                    it.id == trackId || it.driveFileId == trackId
                }
                if (track != null) {
                    FocusDetoxStore.setCooldownAudio(
                        this@FocusBrowserActivity,
                        type = "library",
                        ref = track.id,
                        title = track.title,
                        artist = track.artist
                    )
                    Toast.makeText(
                        this@FocusBrowserActivity,
                        "解除用の曲を設定しました: ${track.title}",
                        Toast.LENGTH_SHORT
                    ).show()
                    pushStateToOverlay()
                }
            }
        }

        @JavascriptInterface
        fun pickDeviceCooldownAudio() {
            handler.post {
                runCatching { audioPickerLauncher.launch(arrayOf("audio/*")) }
                    .onFailure {
                        Toast.makeText(this@FocusBrowserActivity, "音声ファイル選択を開けませんでした", Toast.LENGTH_SHORT).show()
                    }
            }
        }

        @JavascriptInterface
        fun resetCooldownToDefault() {
            handler.post {
                FocusDetoxStore.resetCooldownAudio(this@FocusBrowserActivity)
                Toast.makeText(
                    this@FocusBrowserActivity,
                    "解除用の曲をデフォルト（Clair de lune）に戻しました",
                    Toast.LENGTH_SHORT
                ).show()
                pushStateToOverlay()
            }
        }

        @JavascriptInterface
        fun startCooldownUnlock() {
            handler.post {
                val res = startCooldownPlaybackInternal()
                if (::overlayWebView.isInitialized) {
                    val quoted = JSONObject.quote(res.toString())
                    overlayWebView.evaluateJavascript("window.onCooldownStarted && window.onCooldownStarted($quoted);", null)
                }
            }
        }

        @JavascriptInterface
        fun cancelCooldownUnlock() {
            handler.post { cancelCooldownPlayback(silent = false) }
        }

        @JavascriptInterface
        fun setNotifyOnFinish(enabled: Boolean) {
            handler.post {
                FocusDetoxStore.setNotifyOnFinishEnabled(this@FocusBrowserActivity, enabled)
            }
        }

        @JavascriptInterface
        fun setHomeUrl(url: String) {
            handler.post {
                val raw = url.trim()
                val normalized = when {
                    raw.isEmpty() -> ""
                    raw.startsWith("http://", ignoreCase = true) ||
                        raw.startsWith("https://", ignoreCase = true) -> raw
                    else -> "https://$raw"
                }
                FocusDetoxStore.setHomeUrl(this@FocusBrowserActivity, normalized)
                val msg = if (normalized.isEmpty()) "ホームURLをデフォルトに戻しました" else "ホームURLを設定しました"
                Toast.makeText(this@FocusBrowserActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun goHome() {
            handler.post {
                val target = FocusDetoxStore.getHomeUrl(this@FocusBrowserActivity).ifEmpty { DEFAULT_HOME_URL }
                navigateToUrl(target)
            }
        }

        @JavascriptInterface
        fun storageGet(key: String, defaultValue: String): String {
            val kv = applicationContext.getSharedPreferences("lunar_script_kv_prefs", Context.MODE_PRIVATE)
            return kv.getString(key.trim(), defaultValue) ?: defaultValue
        }

        @JavascriptInterface
        fun storageSet(key: String, value: String) {
            val k = key.trim()
            if (k.isEmpty()) return
            val kv = applicationContext.getSharedPreferences("lunar_script_kv_prefs", Context.MODE_PRIVATE)
            kv.edit().putString(k, value).apply()
        }

        @JavascriptInterface
        fun bookmarkCurrentPage() {
            handler.post {
                this@FocusBrowserActivity.bookmarkCurrentPage()
                updateDrawerDynamicViews()
            }
        }

        @JavascriptInterface
        fun addWhitelist(title: String, url: String, matchMode: String) {
            handler.post {
                if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                    Toast.makeText(this@FocusBrowserActivity, "デトックス中は許可URLを追加できません", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val clean = url.trim()
                if (clean.isEmpty()) return@post
                val host = runCatching { Uri.parse(clean).host }.getOrNull().orEmpty()
                val t = title.trim().ifEmpty { host.ifEmpty { clean } }
                FocusDetoxStore.addWhitelistEntry(
                    this@FocusBrowserActivity,
                    FocusWhitelistEntry(t, clean, FocusWhitelistEntry.normalizeMode(matchMode))
                )
                updateDrawerDynamicViews()
                Toast.makeText(this@FocusBrowserActivity, "★ 追加しました: $t", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun syncWhitelistNow() {
            handler.post {
                triggerCloudSync(force = true, showToast = true)
            }
        }

        @JavascriptInterface
        fun removeWhitelist(url: String) {
            handler.post {
                if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                    Toast.makeText(this@FocusBrowserActivity, "デトックス中は許可URLを削除できません", Toast.LENGTH_SHORT).show()
                    return@post
                }
                FocusDetoxStore.removeWhitelistEntry(this@FocusBrowserActivity, url)
                updateDrawerDynamicViews()
                Toast.makeText(this@FocusBrowserActivity, "登録URLを削除しました", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun getAllowedAppsJson(): String = buildAllowedAppsJson()

        @JavascriptInterface
        fun getInstalledAppsJson(): String = buildInstalledAppsJson()

        @JavascriptInterface
        fun getAppIconDataUrl(pkg: String): String = loadAppIconDataUrl(pkg)

        @JavascriptInterface
        fun toggleAllowedApp(pkg: String, label: String): Boolean {
            if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity)) {
                handler.post {
                    Toast.makeText(this@FocusBrowserActivity, "デトックス中は許可アプリを変更できません", Toast.LENGTH_SHORT).show()
                }
                return false
            }
            val added = FocusDetoxStore.toggleAllowedApp(
                this@FocusBrowserActivity,
                FocusAllowedApp(pkg.trim(), label.trim().ifEmpty { pkg.trim() })
            )
            handler.post {
                updateDetoxUi()
                pushStateToOverlay()
            }
            return added
        }

        @JavascriptInterface
        fun launchAllowedApp(pkg: String) {
            handler.post {
                val cleanPkg = pkg.trim()
                if (cleanPkg.isEmpty()) return@post
                if (FocusDetoxStore.isDetoxActive(this@FocusBrowserActivity) &&
                    !FocusDetoxStore.isAppAllowed(this@FocusBrowserActivity, cleanPkg)
                ) {
                    Toast.makeText(this@FocusBrowserActivity, "許可リスト外のアプリは起動できません", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val label = FocusDetoxStore.getAllowedApps(this@FocusBrowserActivity)
                    .firstOrNull { it.packageName.equals(cleanPkg, ignoreCase = true) }
                    ?.label ?: cleanPkg
                closeOverlayUi()
                this@FocusBrowserActivity.launchAllowedApp(cleanPkg, label)
            }
        }

        @JavascriptInterface
        fun getAdBlockStatusJson(): String {
            val curUrl = if (::webView.isInitialized) webView.url else ""
            return FocusAdBlockEngine.buildStatusJson(this@FocusBrowserActivity, curUrl).toString()
        }

        @JavascriptInterface
        fun setAdBlockGlobalEnabled(enabled: Boolean) {
            handler.post {
                FocusAdBlockEngine.setGlobalEnabled(this@FocusBrowserActivity, enabled)
                updateAdBlockBadge()
                pushStateToOverlay()
                if (::webView.isInitialized) webView.reload()
            }
        }

        @JavascriptInterface
        fun setAdBlockCosmeticEnabled(enabled: Boolean) {
            handler.post {
                FocusAdBlockEngine.setCosmeticEnabled(this@FocusBrowserActivity, enabled)
                pushStateToOverlay()
                if (::webView.isInitialized) webView.reload()
            }
        }

        @JavascriptInterface
        fun toggleAdBlockSite(host: String) {
            handler.post {
                val nowDisabled = FocusAdBlockEngine.toggleSiteDisabled(this@FocusBrowserActivity, host)
                updateAdBlockBadge()
                pushStateToOverlay()
                Toast.makeText(
                    this@FocusBrowserActivity,
                    if (nowDisabled) "このサイトの広告ブロックをOFFにしました" else "このサイトの広告ブロックをONにしました",
                    Toast.LENGTH_SHORT
                ).show()
                if (::webView.isInitialized) webView.reload()
            }
        }

        @JavascriptInterface
        fun addAdBlockDomain(domain: String) {
            handler.post {
                if (FocusAdBlockEngine.addCustomBlockedDomain(this@FocusBrowserActivity, domain)) {
                    pushStateToOverlay()
                    Toast.makeText(this@FocusBrowserActivity, "ブロックドメインを追加しました: $domain", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun removeAdBlockDomain(domain: String) {
            handler.post {
                FocusAdBlockEngine.removeCustomBlockedDomain(this@FocusBrowserActivity, domain)
                pushStateToOverlay()
                Toast.makeText(this@FocusBrowserActivity, "ドメインを削除しました: $domain", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun addAdBlockSiteCss(host: String, selector: String) {
            handler.post {
                if (FocusAdBlockEngine.addSiteCssSelector(this@FocusBrowserActivity, host, selector)) {
                    if (::webView.isInitialized) injectAdBlockIntoPage(webView, webView.url)
                    pushStateToOverlay()
                    Toast.makeText(this@FocusBrowserActivity, "CSSブロックを追加しました", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun removeAdBlockSiteCss(host: String, selector: String) {
            handler.post {
                FocusAdBlockEngine.removeSiteCssSelector(this@FocusBrowserActivity, host, selector)
                pushStateToOverlay()
                if (::webView.isInitialized) webView.reload()
            }
        }

        @JavascriptInterface
        fun saveAdBlockSiteJs(host: String, jsCode: String) {
            handler.post {
                FocusAdBlockEngine.setSiteCustomJs(this@FocusBrowserActivity, host, jsCode)
                if (::webView.isInitialized) injectAdBlockIntoPage(webView, webView.url)
                pushStateToOverlay()
                Toast.makeText(this@FocusBrowserActivity, "サイト専用JSを保存・適用しました", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun setAdBlockAutoRedirect(enabled: Boolean) {
            handler.post {
                FocusAdBlockEngine.setBlockAutoRedirect(this@FocusBrowserActivity, enabled)
                pushStateToOverlay()
                Toast.makeText(
                    this@FocusBrowserActivity,
                    if (enabled) "勝手なリダイレクト阻止をONにしました" else "勝手なリダイレクト阻止をOFFにしました",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        @JavascriptInterface
        fun clearAdBlockDiagnosticLogs() {
            handler.post {
                FocusAdBlockEngine.clearDiagnosticLogs()
                pushStateToOverlay()
                Toast.makeText(this@FocusBrowserActivity, "解析ログをリセットしました", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun copyAdBlockDiagnosticReport() {
            handler.post {
                val curUrl = if (::webView.isInitialized) webView.url.orEmpty() else ""
                val domJs = """
                    (function(){
                      try{
                        var meta=Array.from(document.querySelectorAll('meta[http-equiv]'))
                          .filter(function(m){return /refresh/i.test(m.getAttribute('http-equiv')||'');})
                          .map(function(m){return m.getAttribute('content')||'';});
                        var scripts=Array.from(document.querySelectorAll('script[src]')).map(function(s){return s.src;});
                        var inline=Array.from(document.querySelectorAll('script:not([src])'))
                          .map(function(s){return (s.textContent||'').replace(/\s+/g,' ').trim();})
                          .filter(function(t){return t.length>10&&/(location\.|window\.open|setTimeout|atob\(|eval\(|popunder|adserver)/i.test(t);})
                          .slice(0,12).map(function(t){return t.slice(0,220);});
                        var iframes=Array.from(document.querySelectorAll('iframe')).map(function(f){return (f.src||'(no-src)')+' #'+(f.id||'')+' .'+(f.className||'');});
                        var overlays=[];
                        var all=document.querySelectorAll('div,section,aside,a,iframe');
                        for(var i=0;i<all.length&&overlays.length<20;i++){
                          var el=all[i];
                          var st=getComputedStyle(el);
                          var z=parseInt(st.zIndex,10)||0;
                          if((st.position==='fixed'||st.position==='sticky')&&z>=50&&st.display!=='none'){
                            var r=el.getBoundingClientRect();
                            if(r.width>40&&r.height>20){
                              overlays.push(el.tagName.toLowerCase()+(el.id?'#'+el.id:'')+(el.className?'.'+String(el.className).trim().split(/\s+/).slice(0,2).join('.'):'')+' z='+z+' '+Math.round(r.width)+'x'+Math.round(r.height));
                            }
                          }
                        }
                        return JSON.stringify({metaRefresh:meta,scripts:scripts,suspiciousInline:inline,iframes:iframes,overlays:overlays});
                      }catch(e){return '{}';}
                    })();
                """.trimIndent()
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(domJs) { domRaw ->
                        val report = FocusAdBlockEngine.buildDiagnosticReportText(
                            this@FocusBrowserActivity,
                            curUrl,
                            domRaw.orEmpty()
                        )
                        copyText("Lunar Shield 解析レポート", report)
                    }
                } else {
                    val report = FocusAdBlockEngine.buildDiagnosticReportText(
                        this@FocusBrowserActivity,
                        curUrl,
                        ""
                    )
                    copyText("Lunar Shield 解析レポート", report)
                }
            }
        }

        @JavascriptInterface
        fun startElementPicker() {
            handler.post {
                closeOverlayUi()
                if (::webView.isInitialized) {
                    val pickerJs = FocusAdBlockEngine.buildElementPickerJs(webView.url.orEmpty())
                    webView.evaluateJavascript(pickerJs, null)
                }
            }
        }
    }

    private inner class PageShieldJsBridge {
        @JavascriptInterface
        fun addPickerSelector(host: String, selector: String) {
            handler.post {
                if (FocusAdBlockEngine.addSiteCssSelector(this@FocusBrowserActivity, host, selector)) {
                    if (::webView.isInitialized) injectAdBlockIntoPage(webView, webView.url)
                    Toast.makeText(this@FocusBrowserActivity, "🛡️ 要素を永久ブロックしました", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun startVideoAreaRecord(
            leftCss: Double,
            topCss: Double,
            widthCss: Double,
            heightCss: Double,
            dpr: Double,
            autoStopSilence: Boolean,
            lockVolume: Boolean
        ) {
            handler.post {
                if (!::webView.isInitialized) return@post
                val loc = IntArray(2)
                webView.getLocationOnScreen(loc)
                val dm = resources.displayMetrics
                val scale = if (dpr > 0.5) dpr else dm.density.toDouble()
                val leftPx = (loc[0] + leftCss * scale).toInt().coerceAtLeast(0)
                val topPx = (loc[1] + topCss * scale).toInt().coerceAtLeast(0)
                val widthPx = (widthCss * scale).toInt().coerceAtLeast(64)
                val heightPx = (heightCss * scale).toInt().coerceAtLeast(64)
                val title = webView.title?.takeIf { it.isNotBlank() }
                    ?: FocusAdBlockEngine.normalizeHost(webView.url).ifBlank { "LunarVideo" }
                pendingRecordCrop = PendingVideoRecordCrop(
                    leftPx = leftPx,
                    topPx = topPx,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    autoStopSilence = autoStopSilence,
                    lockVolume = lockVolume,
                    title = title
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    ContextCompat.checkSelfPermission(
                        this@FocusBrowserActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    recordAudioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    launchScreenCaptureIntent()
                }
            }
        }

        @JavascriptInterface
        fun startAutoFullscreenVideoRecord(aspectRatio: Double, isIframe: Boolean) {
            handler.post {
                if (!::webView.isInitialized) return@post
                val safeAspect = if (aspectRatio.isFinite() && aspectRatio in 0.3..3.5) aspectRatio else (16.0 / 9.0)
                recordFullscreenMode = true
                pendingAutoPlayTap = true

                // Hide browser chrome & enter true device immersive fullscreen (edge-to-edge incl. cutout)
                browserTopBar?.visibility = View.GONE
                if (::progressBar.isInitialized) progressBar.visibility = View.GONE
                applyTrueImmersiveFullscreen(true)

                // Auto-rotate to match video aspect ratio (landscape video -> landscape fullscreen!)
                val wantLandscape = safeAspect >= 1.05
                val wantPortrait = safeAspect <= 0.85
                val desiredOrient = when {
                    wantLandscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    wantPortrait -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else -> ActivityInfo.SCREEN_ORIENTATION_LOCKED
                }
                targetRecordingOrientation = desiredOrient
                requestedOrientation = desiredOrient

                // スマホ縦→横回転は端末によって完了まで0.5〜1.2秒かかるため、実際に向きが確定するまで待ってからクロップ算出する
                applyRecordingTopSafeInset(0)
                var waitAttempts = 0
                val finalizeAfterRotation = object : Runnable {
                    override fun run() {
                        if (isFinishing || isDestroyed || !::webView.isInitialized) return
                        applyTrueImmersiveFullscreen(true)
                        val targetHostView: View = if (customFullscreenView != null && fullscreenContainer.visibility == View.VISIBLE) {
                            fullscreenContainer
                        } else {
                            webView
                        }
                        val vw = targetHostView.width.coerceAtLeast(128)
                        val vh = targetHostView.height.coerceAtLeast(128)
                        val orientReady = when {
                            wantLandscape -> vw > vh
                            wantPortrait -> vh > vw
                            else -> true
                        }
                        if (!orientReady && waitAttempts < 14) {
                            waitAttempts++
                            if (waitAttempts == 3) {
                                requestedOrientation = desiredOrient
                            }
                            handler.postDelayed(this, 100L)
                            return
                        }
                        // 向き確定後、レイアウトが安定するよう180msだけ待って最終クロップ座標を確定
                        handler.postDelayed({
                            if (isFinishing || isDestroyed || !::webView.isInitialized) return@postDelayed
                            applyTrueImmersiveFullscreen(true)
                            val hostView: View = if (customFullscreenView != null && fullscreenContainer.visibility == View.VISIBLE) {
                                fullscreenContainer
                            } else {
                                webView
                            }
                            val loc = IntArray(2)
                            hostView.getLocationOnScreen(loc)
                            val fw = hostView.width.coerceAtLeast(128)
                            val fh = hostView.height.coerceAtLeast(128)
                            val viewAspect = fw.toDouble() / fh.toDouble()

                            val cropW: Int
                            val cropH: Int
                            if (viewAspect > safeAspect) {
                                cropH = fh
                                cropW = (fh * safeAspect).toInt().coerceIn(64, fw)
                            } else {
                                cropW = fw
                                cropH = (fw / safeAspect).toInt().coerceIn(64, fh)
                            }
                            val cropLeft = (loc[0] + (fw - cropW) / 2).coerceAtLeast(0)
                            val cropTop = (loc[1] + (fh - cropH) / 2).coerceAtLeast(0)
                            val title = webView.title?.takeIf { it.isNotBlank() }
                                ?: FocusAdBlockEngine.normalizeHost(webView.url).ifBlank { "LunarVideo" }

                            pendingRecordCrop = PendingVideoRecordCrop(
                                leftPx = cropLeft,
                                topPx = cropTop,
                                widthPx = cropW,
                                heightPx = cropH,
                                autoStopSilence = isIframe,
                                lockVolume = false,
                                title = title,
                                immediateStart = !isIframe,
                                disableLeadingTrim = true
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                                ContextCompat.checkSelfPermission(
                                    this@FocusBrowserActivity,
                                    Manifest.permission.RECORD_AUDIO
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                recordAudioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                launchScreenCaptureIntent()
                            }
                        }, 180L)
                    }
                }
                handler.postDelayed(finalizeAfterRotation, 280L)
            }
        }

        @JavascriptInterface
        fun onEmbeddedVideoDuration(durationSec: Double) {
            if (!durationSec.isFinite() || durationSec <= 1.0) return
            val durMs = (durationSec * 1000.0).toLong()
            handler.post {
                val curUrl = if (::webView.isInitialized) webView.url else null
                rememberPageDurationForUrl(curUrl, durMs)
                if (durMs > embeddedVideoDurationMs) {
                    embeddedVideoDurationMs = durMs
                    val prev = lastSavedCheckResult
                    if (prev != null && prev.status != SavedCheckStatus.CHECKING) {
                        val updatedStatus = classifySavedStatus(prev.matches, durMs)
                        lastSavedCheckResult = prev.copy(status = updatedStatus, pageDurationMs = durMs)
                        updateMediaBadge()
                    }
                    if (recordingFocusActive && (FocusVideoRecordService.isRecording || FocusVideoRecordService.isFinalizing)) {
                        syncRecordingFocusModeUi()
                    }
                }
            }
        }

        @JavascriptInterface
        fun onIframePlaybackStarted() {
            handler.post {
                if (FocusVideoRecordService.isRecording && FocusVideoRecordService.isWaitingForPlayback) {
                    FocusVideoRecordService.notifyPlaybackDetected(this@FocusBrowserActivity)
                }
            }
        }

        @JavascriptInterface
        fun onCleanIframeReady() {
            handler.post {
                if (FocusVideoRecordService.isRecording && FocusVideoRecordService.isWaitingForPlayback) {
                    FocusVideoRecordService.notifyCleanReady(this@FocusBrowserActivity)
                }
            }
        }

        @JavascriptInterface
        fun onRecordedVideoEnded() {
            handler.post {
                if (FocusVideoRecordService.isRecording) {
                    FocusVideoRecordService.requestStop(
                        this@FocusBrowserActivity,
                        "動画の再生終了を検知して自動保存しました",
                        completedNaturally = true
                    )
                }
            }
        }
    }

    private fun launchScreenCaptureIntent() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startFocusVideoRecordService(
        resultCode: Int,
        resultData: Intent,
        crop: PendingVideoRecordCrop
    ) {
        val dm = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        val screenW = dm.widthPixels.coerceAtLeast(320)
        val screenH = dm.heightPixels.coerceAtLeast(320)
        val intent = Intent(this, FocusVideoRecordService::class.java).apply {
            action = FocusVideoRecordService.ACTION_START
            putExtra(FocusVideoRecordService.EXTRA_RESULT_CODE, resultCode)
            putExtra(FocusVideoRecordService.EXTRA_RESULT_DATA, resultData)
            putExtra(FocusVideoRecordService.EXTRA_CROP_LEFT, crop.leftPx)
            putExtra(FocusVideoRecordService.EXTRA_CROP_TOP, crop.topPx)
            putExtra(FocusVideoRecordService.EXTRA_CROP_WIDTH, crop.widthPx)
            putExtra(FocusVideoRecordService.EXTRA_CROP_HEIGHT, crop.heightPx)
            putExtra(FocusVideoRecordService.EXTRA_SCREEN_WIDTH, screenW)
            putExtra(FocusVideoRecordService.EXTRA_SCREEN_HEIGHT, screenH)
            putExtra(FocusVideoRecordService.EXTRA_SCREEN_DPI, dm.densityDpi)
            putExtra(FocusVideoRecordService.EXTRA_AUTO_STOP_SILENCE, crop.autoStopSilence)
            putExtra(FocusVideoRecordService.EXTRA_LOCK_VOLUME, crop.lockVolume)
            putExtra(FocusVideoRecordService.EXTRA_TITLE, crop.title)
            putExtra(FocusVideoRecordService.EXTRA_QUALITY_PRESET, FocusDetoxStore.getRecordPreset(this@FocusBrowserActivity))
            putExtra(FocusVideoRecordService.EXTRA_SAVE_TREE_URI, FocusDetoxStore.getRecordSaveTreeUri(this@FocusBrowserActivity))
            putExtra(FocusVideoRecordService.EXTRA_SAVE_FOLDER_LABEL, FocusDetoxStore.getRecordSaveFolderLabel(this@FocusBrowserActivity))
            putExtra(FocusVideoRecordService.EXTRA_IMMEDIATE_START, crop.immediateStart)
            putExtra(FocusVideoRecordService.EXTRA_DISABLE_LEADING_TRIM, crop.disableLeadingTrim)
        }
        val recordingPageUrlSnapshot = if (::webView.isInitialized) webView.url else null
        FocusVideoRecordService.onRecordingSaved = { savedFileName, completedNaturally ->
            rememberRecordingCompletion(savedFileName, recordingPageUrlSnapshot, completedNaturally)
            if (embeddedVideoDurationMs > 1_000L) {
                rememberPageDurationForUrl(recordingPageUrlSnapshot, embeddedVideoDurationMs)
            }
            handler.post {
                refreshSavedVideoStatus(force = true)
            }
        }
        FocusVideoRecordService.onRecordingGateOpening = {
            handler.post {
                recordingTouchShieldView?.visibility = View.VISIBLE
                if (recordingDockStrictlyOutsideCrop) {
                    setRecordingDockVisible(true)
                } else {
                    setRecordingDockVisible(false)
                }
            }
        }
        recordingServiceStartPendingUntilMs = SystemClock.uptimeMillis() + 3500L
        ContextCompat.startForegroundService(this, intent)
        enterRecordingFocusMode(crop, screenW, screenH)
        updateMediaBadge()
        if (pendingCleanPlayerPlayback) {
            pendingCleanPlayerPlayback = false
            handler.postDelayed({
                if (cleanRecordPlayerActive && FocusVideoRecordService.isRecording) {
                    runCatching {
                        cleanRecordMediaPlayer?.seekTo(0)
                        cleanRecordMediaPlayer?.start()
                    }.onFailure {
                        runCatching {
                            cleanRecordVideoView?.seekTo(0)
                            cleanRecordVideoView?.start()
                        }
                    }
                }
            }, 420L)
        } else if (pendingAutoPlayTap) {
            pendingAutoPlayTap = false
            // 方法2：iframe内に仕込んだ制御スクリプトへ録画開始合図（最高画質選択＋再生後UI消去）を送出
            if (::webView.isInitialized) {
                val notifyIframeJs = "(function(){try{document.querySelectorAll('iframe').forEach(function(f){try{f.contentWindow&&f.contentWindow.postMessage({type:'__LUNAR_IFRAME_REC_START__'},'*');}catch(_){}});}catch(_){}})();"
                webView.evaluateJavascript(notifyIframeJs, null)
                handler.postDelayed({
                    if (FocusVideoRecordService.isRecording && FocusVideoRecordService.isWaitingForPlayback && ::webView.isInitialized) {
                        webView.evaluateJavascript(notifyIframeJs, null)
                    }
                }, 450L)
            }
            scheduleAutoPlayCenterTaps()
        }
    }

    private fun dispatchWebViewCenterTap() {
        if (!::webView.isInitialized) return
        val cx = webView.width / 2f
        val cy = webView.height / 2f
        if (cx <= 10f || cy <= 10f) return
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cx, cy, 0)
        val up = MotionEvent.obtain(now, now + 55L, MotionEvent.ACTION_UP, cx, cy, 0)
        webView.dispatchTouchEvent(down)
        webView.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun dispatchWebViewKey(keyCode: Int) {
        if (!::webView.isInitialized) return
        runCatching {
            val now = SystemClock.uptimeMillis()
            webView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            webView.dispatchKeyEvent(KeyEvent(now, now + 30L, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    private fun scheduleAutoPlayCenterTaps() {
        // 1回目のタップで再生開始した動画を2回目タップで誤停止（一時停止トグル）させないよう、
        // 2回目・3回目の追撃タップは「直前のタップで広告ポップアップが横取りされたことが確認できた場合」のみ実行する
        var tap1AtMs = 0L
        var tap2AtMs = 0L

        handler.postDelayed({
            if (!FocusVideoRecordService.isRecording || !FocusVideoRecordService.isWaitingForPlayback) return@postDelayed
            if (FocusVideoRecordService.hasConfirmedPlayback()) return@postDelayed
            tap1AtMs = SystemClock.uptimeMillis()
            dispatchWebViewCenterTap()
        }, 900L)

        handler.postDelayed({
            if (!FocusVideoRecordService.isRecording || !FocusVideoRecordService.isWaitingForPlayback) return@postDelayed
            if (FocusVideoRecordService.hasConfirmedPlayback()) return@postDelayed
            if (tap1AtMs == 0L || lastBlockedPopupDuringRecordMs < tap1AtMs) return@postDelayed
            tap2AtMs = SystemClock.uptimeMillis()
            dispatchWebViewCenterTap()
        }, 2100L)

        handler.postDelayed({
            if (!FocusVideoRecordService.isRecording || !FocusVideoRecordService.isWaitingForPlayback) return@postDelayed
            if (FocusVideoRecordService.hasConfirmedPlayback()) return@postDelayed
            if (tap2AtMs == 0L || lastBlockedPopupDuringRecordMs < tap2AtMs) return@postDelayed
            dispatchWebViewCenterTap()
        }, 3300L)
    }

    private enum class SvgIcon(val paths: List<String>, val isRecDot: Boolean = false, val isStopSquare: Boolean = false) {
        REC_DOT(emptyList(), isRecDot = true),
        STOP_SQUARE(emptyList(), isStopSquare = true),
        CLOCK_WAIT(listOf("M12 2a10 10 0 1 0 0 20a10 10 0 1 0 0 -20Z", "M12 6v6l4 2")),
        LOCK(listOf("M7 11V7a5 5 0 0 1 10 0v4", "M5 11h14a2 2 0 0 1 2 2v7a2 2 0 0 1 -2 2H5a2 2 0 0 1 -2 -2v-7a2 2 0 0 1 2 -2Z")),
        BELL(listOf("M18 8A6 6 0 0 0 6 8c0 7 -3 9 -3 9h18s-3 -2 -3 -9", "M13.73 21a2 2 0 0 1 -3.46 0")),
        BELL_OFF(listOf("M13.73 21a2 2 0 0 1 -3.46 0", "M18.63 13A17.89 17.89 0 0 1 18 8", "M6.26 6.26A5.86 5.86 0 0 0 6 8c0 7 -3 9 -3 9h14", "M18 8a6 6 0 0 0 -9.33 -5", "M2 2l20 20")),
        EYE_OFF(listOf("M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0 -11 -8 -11 -8a18.45 18.45 0 0 1 5.06 -5.94", "M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1 -2.16 3.19", "M14.12 14.12a3 3 0 1 1 -4.24 -4.24", "M2 2l20 20")),
        SAVE_DISK(listOf("M19 21H5a2 2 0 0 1 -2 -2V5a2 2 0 0 1 2 -2h11l5 5v11a2 2 0 0 1 -2 2Z", "M17 21v-8H7v8", "M7 3v5h8")),
        CHECK_CIRCLE(listOf("M22 11.08V12a10 10 0 1 1 -5.93 -9.14", "M22 4L12 14.01l-3 -3")),
        ALERT_TRIANGLE(listOf("M10.29 3.86L1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71 -3L13.71 3.86a2 2 0 0 0 -3.42 0Z", "M12 9v4", "M12 17h0.01")),
        CIRCLE_EMPTY(listOf("M12 2a10 10 0 1 0 0 20a10 10 0 1 0 0 -20Z")),
        SEARCH(listOf("M11 3a8 8 0 1 0 0 16a8 8 0 1 0 0 -16Z", "M21 21l-4.35 -4.35")),
        FILM(listOf("M4 4h16a2 2 0 0 1 2 2v12a2 2 0 0 1 -2 2H4a2 2 0 0 1 -2 -2V6a2 2 0 0 1 2 -2Z", "M7 4v16", "M17 4v16", "M2 12h20", "M2 8h5", "M2 16h5", "M17 8h5", "M17 16h5")),
        SLIDERS(listOf("M4 21v-7", "M4 10V3", "M12 21v-9", "M12 8V3", "M20 21v-5", "M20 12V3", "M1 14h6", "M9 8h6", "M17 16h6")),
        FOLDER(listOf("M22 19a2 2 0 0 1 -2 2H4a2 2 0 0 1 -2 -2V5a2 2 0 0 1 2 -2h5l2 3h9a2 2 0 0 1 2 2Z")),
        CROSSHAIR(listOf("M12 2a10 10 0 1 0 0 20a10 10 0 1 0 0 -20Z", "M22 12h-4", "M6 12H2", "M12 6V2", "M12 22v-4")),
        DOWNLOAD(listOf("M21 15v4a2 2 0 0 1 -2 2H5a2 2 0 0 1 -2 -2v-4", "M7 10l5 5l5 -5", "M12 15V3")),
        ROTATE_CCW(listOf("M1 4v6h6", "M3.51 15a9 9 0 1 0 2.13 -9.36L1 10")),
        TRASH(listOf("M3 6h18", "M19 6v14a2 2 0 0 1 -2 2H7a2 2 0 0 1 -2 -2V6", "M8 6V4a2 2 0 0 1 2 -2h4a2 2 0 0 1 2 2v2", "M10 11v6", "M14 11v6")),
        PLAY(listOf("M6 4l14 8l-14 8Z"))
    }

    private class LunarSvgIconDrawable(
        private val icon: SvgIcon,
        private val tintColor: Int,
        private val sizePx: Int,
        private val strokeWidthPx: Float
    ) : android.graphics.drawable.Drawable() {
        private val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = tintColor
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = tintColor
            style = android.graphics.Paint.Style.FILL
        }
        private val parsedPaths: List<android.graphics.Path> = icon.paths.mapNotNull { d ->
            runCatching { androidx.core.graphics.PathParser.createPathFromPathData(d) }.getOrNull()
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().coerceAtLeast(1).toFloat()
            val h = b.height().coerceAtLeast(1).toFloat()
            val scale = kotlin.math.min(w, h) / 24f
            canvas.save()
            canvas.translate(b.left + (w - 24f * scale) / 2f, b.top + (h - 24f * scale) / 2f)
            canvas.scale(scale, scale)
            when {
                icon.isRecDot -> {
                    val prevAlpha = strokePaint.alpha
                    strokePaint.strokeWidth = 1.8f
                    strokePaint.alpha = (prevAlpha * 0.45f).toInt().coerceIn(40, 255)
                    canvas.drawCircle(12f, 12f, 9f, strokePaint)
                    strokePaint.alpha = prevAlpha
                    canvas.drawCircle(12f, 12f, 5.2f, fillPaint)
                }
                icon.isStopSquare -> {
                    canvas.drawRoundRect(5.5f, 5.5f, 18.5f, 18.5f, 2.8f, 2.8f, fillPaint)
                }
                else -> {
                    strokePaint.strokeWidth = (strokeWidthPx / scale).coerceIn(1.5f, 2.6f)
                    parsedPaths.forEach { p -> canvas.drawPath(p, strokePaint) }
                }
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun createSvgDrawable(icon: SvgIcon, color: Int, sizeDp: Int = 16, strokeWidthDp: Float = 1.9f): android.graphics.drawable.Drawable {
        val sz = dp(sizeDp)
        val sw = strokeWidthDp * resources.displayMetrics.density
        return LunarSvgIconDrawable(icon, color, sz, sw).apply {
            setBounds(0, 0, sz, sz)
        }
    }

    private fun setTextViewLeadingSvg(tv: TextView?, icon: SvgIcon?, color: Int, sizeDp: Int = 14, gapDp: Int = 6) {
        if (tv == null) return
        if (icon == null) {
            tv.setCompoundDrawables(null, null, null, null)
            tv.compoundDrawablePadding = 0
            return
        }
        val d = createSvgDrawable(icon, color, sizeDp = sizeDp)
        tv.setCompoundDrawables(d, null, null, null)
        tv.compoundDrawablePadding = dp(gapDp)
    }

    private fun enterRecordingFocusMode(crop: PendingVideoRecordCrop, screenW: Int, screenH: Int) {
        recordingFocusActive = true
        recordingCropTopPx = crop.topPx
        recordingCropBottomPx = (crop.topPx + crop.heightPx).coerceAtMost(screenH)
        requestedOrientation = if (targetRecordingOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            targetRecordingOrientation
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LOCKED
        }
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (recordFullscreenMode || customFullscreenView != null || cleanRecordPlayerActive) {
            applyTrueImmersiveFullscreen(true)
            handler.postDelayed({
                if (recordFullscreenMode || customFullscreenView != null || cleanRecordPlayerActive) {
                    applyTrueImmersiveFullscreen(true)
                }
            }, 250L)
        }

        if (!::rootFrame.isInitialized) return
        recordingTouchShieldView?.let { rootFrame.removeView(it) }
        recordingFocusDock?.let { rootFrame.removeView(it) }

        // Transparent touch shield: inactive while waiting for Play tap, active once clean recording begins.
        // Tapping toggles the control dock manually.
        val shield = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            isFocusable = false
            visibility = View.GONE
            setOnClickListener {
                setRecordingDockVisible(!recordingDockVisible)
            }
        }
        recordingTouchShieldView = shield
        rootFrame.addView(
            shield,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 端末や動画のアスペクト比に依存せず、録画クロップ枠の外側にある4辺の実測余白から最適UIを自動選択する
        val rootLoc = IntArray(2)
        rootFrame.getLocationOnScreen(rootLoc)
        val rootW = rootFrame.width.takeIf { it > 0 } ?: screenW
        val rootH = rootFrame.height.takeIf { it > 0 } ?: screenH
        val relLeft = (crop.leftPx - rootLoc[0]).coerceIn(0, rootW)
        val relTop = (crop.topPx - rootLoc[1]).coerceIn(0, rootH)
        val relRight = (crop.leftPx + crop.widthPx - rootLoc[0]).coerceIn(relLeft, rootW)
        val relBottom = (crop.topPx + crop.heightPx - rootLoc[1]).coerceIn(relTop, rootH)

        val spaceTop = relTop
        val spaceBottom = (rootH - relBottom).coerceAtLeast(0)
        val spaceLeft = relLeft
        val spaceRight = (rootW - relRight).coerceAtLeast(0)

        val fullMinPx = dp(104)
        val slimMinPx = dp(20)
        val sideMinPx = dp(46)

        val layoutMode = when {
            spaceTop >= fullMinPx || spaceBottom >= fullMinPx -> {
                if (spaceTop >= spaceBottom) RecordingDockLayoutMode.FULL_TOP else RecordingDockLayoutMode.FULL_BOTTOM
            }
            spaceTop >= slimMinPx || spaceBottom >= slimMinPx -> {
                if (spaceTop >= spaceBottom) RecordingDockLayoutMode.SLIM_TOP else RecordingDockLayoutMode.SLIM_BOTTOM
            }
            spaceRight >= sideMinPx || spaceLeft >= sideMinPx -> {
                if (spaceRight >= spaceLeft) RecordingDockLayoutMode.SIDE_RIGHT else RecordingDockLayoutMode.SIDE_LEFT
            }
            else -> RecordingDockLayoutMode.OVERLAY_AUTO_HIDE
        }
        recordingDockLayoutMode = layoutMode
        recordingDockStrictlyOutsideCrop = (layoutMode != RecordingDockLayoutMode.OVERLAY_AUTO_HIDE)
        recordingDockVerticalProgress = (layoutMode == RecordingDockLayoutMode.SIDE_RIGHT || layoutMode == RecordingDockLayoutMode.SIDE_LEFT)

        recordingDockStatusView = null
        recordingDockMetaView = null
        recordingDockElapsedLabel = null
        recordingDockTotalLabel = null
        recordingDockProgressTrack = null
        recordingDockProgressFill = null
        recordingDockProgressThumb = null
        recordingDockSilenceBtn = null
        recordingDockHideBtn = null

        val dock: LinearLayout
        val dockLp: FrameLayout.LayoutParams

        when (layoutMode) {
            RecordingDockLayoutMode.SLIM_TOP, RecordingDockLayoutMode.SLIM_BOTTOM -> {
                val isTop = (layoutMode == RecordingDockLayoutMode.SLIM_TOP)
                val availPx = if (isTop) spaceTop else spaceBottom
                val safetyGapPx = dp(2).coerceAtLeast(2)
                val barHeightPx = (availPx - safetyGapPx).coerceIn(dp(18), dp(34))
                val tight = barHeightPx < dp(25)
                recordingDockThumbSizeDp = if (tight) 7 else 9

                dock = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(0xEB101218.toInt())
                    setPadding(dp(8), 0, dp(8), 0)
                    elevation = dp(16).toFloat()
                    isClickable = true
                }

                val statusTv = TextView(this).apply {
                    text = "待機中"
                    textSize = if (tight) 9.5f else 10.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFFFFD166.toInt())
                    gravity = Gravity.CENTER_VERTICAL
                    maxLines = 1
                    includeFontPadding = false
                    setTextViewLeadingSvg(this, SvgIcon.CLOCK_WAIT, 0xFFFFD166.toInt(), sizeDp = if (tight) 10 else 12, gapDp = 4)
                }
                recordingDockStatusView = statusTv
                dock.addView(statusTv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) })

                val elapsedLbl = TextView(this).apply {
                    text = "00:00"
                    textSize = if (tight) 9.5f else 10f
                    typeface = Typeface.MONOSPACE
                    setTextColor(0xFFFF8FA0.toInt())
                    includeFontPadding = false
                }
                recordingDockElapsedLabel = elapsedLbl
                dock.addView(elapsedLbl, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) })

                val trackFrame = FrameLayout(this).apply {
                    clipChildren = false
                    clipToPadding = false
                }
                val trackH = dp(if (tight) 3 else 4)
                val trackBg = View(this).apply {
                    background = GradientDrawable().apply {
                        setColor(0xFF2B3040.toInt())
                        cornerRadius = dp(3).toFloat()
                    }
                }
                trackFrame.addView(trackBg, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    trackH,
                    Gravity.CENTER_VERTICAL
                ))
                val fillView = View(this).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(0xFFFA2D48.toInt(), 0xFFFF758F.toInt())
                    ).apply {
                        cornerRadius = dp(3).toFloat()
                    }
                }
                recordingDockProgressFill = fillView
                trackFrame.addView(fillView, FrameLayout.LayoutParams(
                    0,
                    trackH,
                    Gravity.CENTER_VERTICAL or Gravity.START
                ))
                val thumbPx = dp(recordingDockThumbSizeDp)
                val thumbView = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.WHITE)
                        setStroke(dp(1), 0xFFFA2D48.toInt())
                    }
                }
                recordingDockProgressThumb = thumbView
                trackFrame.addView(thumbView, FrameLayout.LayoutParams(
                    thumbPx,
                    thumbPx,
                    Gravity.CENTER_VERTICAL or Gravity.START
                ))
                recordingDockProgressTrack = trackFrame
                dock.addView(trackFrame, LinearLayout.LayoutParams(0, dp(if (tight) 12 else 14), 1f))

                val totalLbl = TextView(this).apply {
                    text = "--:--"
                    textSize = if (tight) 9.5f else 10f
                    typeface = Typeface.MONOSPACE
                    setTextColor(0xFF9CA3AF.toInt())
                    includeFontPadding = false
                }
                recordingDockTotalLabel = totalLbl
                dock.addView(totalLbl, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(6)
                    marginEnd = dp(8)
                })

                val btnPadV = dp(if (tight) 1 else 2)
                val silenceBtn = TextView(this).apply {
                    val initOn = FocusVideoRecordService.autoStopSilenceLive
                    text = if (initOn) "無音ON" else "無音OFF"
                    textSize = if (tight) 9f else 9.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFFE2E8F0.toInt())
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    minHeight = 0
                    minimumHeight = 0
                    background = pillBg(0xFF232734.toInt(), 6f, 0xFF3A4154.toInt())
                    setPadding(dp(6), btnPadV, dp(6), btnPadV)
                    setTextViewLeadingSvg(this, if (initOn) SvgIcon.BELL_OFF else SvgIcon.BELL, 0xFFE2E8F0.toInt(), sizeDp = if (tight) 9 else 10, gapDp = 3)
                    setOnClickListener {
                        val next = !FocusVideoRecordService.autoStopSilenceLive
                        FocusVideoRecordService.autoStopSilenceLive = next
                        text = if (next) "無音ON" else "無音OFF"
                        setTextViewLeadingSvg(this, if (next) SvgIcon.BELL_OFF else SvgIcon.BELL, 0xFFE2E8F0.toInt(), sizeDp = if (tight) 9 else 10, gapDp = 3)
                    }
                }
                recordingDockSilenceBtn = silenceBtn
                dock.addView(silenceBtn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(5) })

                val stopBtn = TextView(this).apply {
                    text = "停止"
                    textSize = if (tight) 9.5f else 10f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    minHeight = 0
                    minimumHeight = 0
                    background = pillBg(0xFFFA2D48.toInt(), 6f, 0xFFFF6B82.toInt())
                    setPadding(dp(8), btnPadV, dp(8), btnPadV)
                    setTextViewLeadingSvg(this, SvgIcon.STOP_SQUARE, Color.WHITE, sizeDp = if (tight) 9 else 10, gapDp = 3)
                    setOnClickListener {
                        FocusVideoRecordService.requestStop(this@FocusBrowserActivity, "録画を停止して保存しました")
                        updateMediaBadge()
                    }
                }
                dock.addView(stopBtn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ))

                dockLp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    barHeightPx
                ).apply {
                    gravity = if (isTop) Gravity.TOP else Gravity.BOTTOM
                }
            }

            RecordingDockLayoutMode.SIDE_RIGHT, RecordingDockLayoutMode.SIDE_LEFT -> {
                val isRight = (layoutMode == RecordingDockLayoutMode.SIDE_RIGHT)
                val availPx = if (isRight) spaceRight else spaceLeft
                val safetyGapPx = dp(3).coerceAtLeast(3)
                val barWidthPx = (availPx - safetyGapPx).coerceIn(dp(42), dp(74))
                val narrow = barWidthPx < dp(56)
                recordingDockThumbSizeDp = 9

                dock = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = GradientDrawable().apply {
                        setColor(0xEB101218.toInt())
                        cornerRadius = dp(10).toFloat()
                        setStroke(dp(1), 0x55FA2D48)
                    }
                    setPadding(dp(3), dp(8), dp(3), dp(8))
                    elevation = dp(16).toFloat()
                    isClickable = true
                }

                val statusTv = TextView(this).apply {
                    text = "待機"
                    textSize = if (narrow) 9f else 10f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFFFFD166.toInt())
                    gravity = Gravity.CENTER
                    maxLines = 1
                    includeFontPadding = false
                    setTextViewLeadingSvg(this, SvgIcon.CLOCK_WAIT, 0xFFFFD166.toInt(), sizeDp = 10, gapDp = 2)
                }
                recordingDockStatusView = statusTv
                dock.addView(statusTv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) })

                val elapsedLbl = TextView(this).apply {
                    text = "00:00"
                    textSize = if (narrow) 8.5f else 9.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(0xFFFF8FA0.toInt())
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                recordingDockElapsedLabel = elapsedLbl
                dock.addView(elapsedLbl, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(2) })

                val totalLbl = TextView(this).apply {
                    text = "--:--"
                    textSize = if (narrow) 8f else 8.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(0xFF9CA3AF.toInt())
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                recordingDockTotalLabel = totalLbl
                dock.addView(totalLbl, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) })

                val trackFrame = FrameLayout(this).apply {
                    clipChildren = false
                    clipToPadding = false
                }
                val trackBg = View(this).apply {
                    background = GradientDrawable().apply {
                        setColor(0xFF2B3040.toInt())
                        cornerRadius = dp(3).toFloat()
                    }
                }
                trackFrame.addView(trackBg, FrameLayout.LayoutParams(
                    dp(4),
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER_HORIZONTAL
                ))
                val fillView = View(this).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(0xFFFA2D48.toInt(), 0xFFFF758F.toInt())
                    ).apply {
                        cornerRadius = dp(3).toFloat()
                    }
                }
                recordingDockProgressFill = fillView
                trackFrame.addView(fillView, FrameLayout.LayoutParams(
                    dp(4),
                    0,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ))
                val thumbPx = dp(recordingDockThumbSizeDp)
                val thumbView = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.WHITE)
                        setStroke(dp(1), 0xFFFA2D48.toInt())
                    }
                }
                recordingDockProgressThumb = thumbView
                trackFrame.addView(thumbView, FrameLayout.LayoutParams(
                    thumbPx,
                    thumbPx,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ))
                recordingDockProgressTrack = trackFrame
                dock.addView(trackFrame, LinearLayout.LayoutParams(dp(14), 0, 1f).apply {
                    bottomMargin = dp(8)
                })

                val silenceBtn = TextView(this).apply {
                    val initOn = FocusVideoRecordService.autoStopSilenceLive
                    text = if (initOn) "無音" else "OFF"
                    textSize = 8.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFFE2E8F0.toInt())
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    background = pillBg(0xFF232734.toInt(), 8f, 0xFF3A4154.toInt())
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                    setOnClickListener {
                        val next = !FocusVideoRecordService.autoStopSilenceLive
                        FocusVideoRecordService.autoStopSilenceLive = next
                        text = if (next) "無音" else "OFF"
                    }
                }
                recordingDockSilenceBtn = silenceBtn
                dock.addView(silenceBtn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) })

                val stopBtn = TextView(this).apply {
                    text = "停止"
                    textSize = 9.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    background = pillBg(0xFFFA2D48.toInt(), 8f, 0xFFFF6B82.toInt())
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    setOnClickListener {
                        FocusVideoRecordService.requestStop(this@FocusBrowserActivity, "録画を停止して保存しました")
                        updateMediaBadge()
                    }
                }
                dock.addView(stopBtn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ))

                dockLp = FrameLayout.LayoutParams(
                    barWidthPx,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply {
                    gravity = if (isRight) Gravity.END else Gravity.START
                    topMargin = dp(18)
                    bottomMargin = dp(10)
                }
            }

            else -> {
                val placeAtTop = (layoutMode != RecordingDockLayoutMode.FULL_BOTTOM)
                recordingDockThumbSizeDp = 12

                dock = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(0xF012141B.toInt())
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), 0x77FA2D48)
                    }
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    elevation = dp(16).toFloat()
                    isClickable = true
                }

                // Row 1: ステータス表示（左）＋ 進捗％＆残り時間（右）
                val headerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val statusTv = TextView(this).apply {
                    text = "再生待機中 — 動画を再生してください"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFFFFD166.toInt())
                    gravity = Gravity.CENTER_VERTICAL
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextViewLeadingSvg(this, SvgIcon.CLOCK_WAIT, 0xFFFFD166.toInt(), sizeDp = 14, gapDp = 6)
                }
                recordingDockStatusView = statusTv
                headerRow.addView(statusTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                })

                val metaTv = TextView(this).apply {
                    text = "ロック中"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFFE2E8F0.toInt())
                    gravity = Gravity.CENTER_VERTICAL
                    maxLines = 1
                    setTextViewLeadingSvg(this, SvgIcon.LOCK, 0xFFE2E8F0.toInt(), sizeDp = 12, gapDp = 4)
                }
                recordingDockMetaView = metaTv
                headerRow.addView(metaTv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                dock.addView(headerRow, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(5) })

                // Row 2: 視覚的シークバー（経過時間 [====●------] 総尺）
                val seekRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val elapsedLbl = TextView(this).apply {
                    text = "00:00"
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(0xFFFF8FA0.toInt())
                }
                recordingDockElapsedLabel = elapsedLbl
                seekRow.addView(elapsedLbl, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) })

                val trackFrame = FrameLayout(this).apply {
                    clipChildren = false
                    clipToPadding = false
                }
                val trackBg = View(this).apply {
                    background = GradientDrawable().apply {
                        setColor(0xFF2B3040.toInt())
                        cornerRadius = dp(4).toFloat()
                    }
                }
                trackFrame.addView(trackBg, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(6),
                    Gravity.CENTER_VERTICAL
                ))

                val fillView = View(this).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(0xFFFA2D48.toInt(), 0xFFFF758F.toInt())
                    ).apply {
                        cornerRadius = dp(4).toFloat()
                    }
                }
                recordingDockProgressFill = fillView
                trackFrame.addView(fillView, FrameLayout.LayoutParams(
                    0,
                    dp(6),
                    Gravity.CENTER_VERTICAL or Gravity.START
                ))

                val thumbView = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.WHITE)
                        setStroke(dp(2), 0xFFFA2D48.toInt())
                    }
                    elevation = dp(2).toFloat()
                }
                recordingDockProgressThumb = thumbView
                trackFrame.addView(thumbView, FrameLayout.LayoutParams(
                    dp(12),
                    dp(12),
                    Gravity.CENTER_VERTICAL or Gravity.START
                ))
                recordingDockProgressTrack = trackFrame
                seekRow.addView(trackFrame, LinearLayout.LayoutParams(0, dp(16), 1f))

                val totalLbl = TextView(this).apply {
                    text = "--:--"
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(0xFF9CA3AF.toInt())
                }
                recordingDockTotalLabel = totalLbl
                seekRow.addView(totalLbl, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) })

                dock.addView(seekRow, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) })

                // Row 3: 操作ボタン行（無音停止 / UIを隠す / 停止して保存）
                val btnRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val silenceBtn = TextView(this).apply {
                    val initOn = FocusVideoRecordService.autoStopSilenceLive
                    text = if (initOn) "無音停止: ON" else "無音停止: OFF"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = pillBg(0xFF232734.toInt(), 10f, 0xFF3A4154.toInt())
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setTextViewLeadingSvg(this, if (initOn) SvgIcon.BELL_OFF else SvgIcon.BELL, 0xFFE2E8F0.toInt(), sizeDp = 13, gapDp = 5)
                    setOnClickListener {
                        val next = !FocusVideoRecordService.autoStopSilenceLive
                        FocusVideoRecordService.autoStopSilenceLive = next
                        text = if (next) "無音停止: ON" else "無音停止: OFF"
                        setTextViewLeadingSvg(this, if (next) SvgIcon.BELL_OFF else SvgIcon.BELL, 0xFFE2E8F0.toInt(), sizeDp = 13, gapDp = 5)
                    }
                }
                recordingDockSilenceBtn = silenceBtn
                btnRow.addView(silenceBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f).apply {
                    marginEnd = dp(6)
                })

                val hideBtn = TextView(this).apply {
                    text = "UIを隠す"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(0xFFE2E8F0.toInt())
                    gravity = Gravity.CENTER
                    background = pillBg(0xFF1F2430.toInt(), 10f, 0xFF3A4154.toInt())
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setTextViewLeadingSvg(this, SvgIcon.EYE_OFF, 0xFFCBD5E1.toInt(), sizeDp = 13, gapDp = 5)
                    setOnClickListener {
                        setRecordingDockVisible(false)
                    }
                }
                recordingDockHideBtn = hideBtn
                btnRow.addView(hideBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f).apply {
                    marginEnd = dp(6)
                })

                val stopBtn = TextView(this).apply {
                    text = "停止して保存"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = pillBg(0xFFFA2D48.toInt(), 10f, 0xFFFF6B82.toInt())
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setTextViewLeadingSvg(this, SvgIcon.STOP_SQUARE, Color.WHITE, sizeDp = 13, gapDp = 5)
                    setOnClickListener {
                        FocusVideoRecordService.requestStop(this@FocusBrowserActivity, "録画を停止して保存しました")
                        updateMediaBadge()
                    }
                }
                btnRow.addView(stopBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f))
                dock.addView(btnRow)

                dockLp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = if (placeAtTop) Gravity.TOP else Gravity.BOTTOM
                    marginStart = dp(12)
                    marginEnd = dp(12)
                    if (placeAtTop) {
                        topMargin = dp(4)
                    } else {
                        bottomMargin = dp(4)
                    }
                }
            }
        }

        recordingFocusDock = dock
        rootFrame.addView(dock, dockLp)
        if (crop.immediateStart) {
            shield.visibility = View.VISIBLE
            setRecordingDockVisible(recordingDockStrictlyOutsideCrop)
        } else {
            setRecordingDockVisible(true)
        }
    }

    private fun computeRecordingTopReservePx(): Int {
        val dm = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        val screenH = dm.heightPixels.coerceAtLeast(320)
        return dp(112).coerceAtMost((screenH * 0.22f).toInt().coerceAtLeast(dp(84)))
    }

    private fun applyRecordingTopSafeInset(topPx: Int) {
        recordingTopReservePx = topPx.coerceAtLeast(0)
        if (::rootFrame.isInitialized) {
            rootFrame.setBackgroundColor(
                if (recordingTopReservePx > 0) Color.BLACK else AppleMusicSettingsUi.COLOR_BG
            )
        }
        if (::webView.isInitialized) {
            (webView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                if (lp.topMargin != recordingTopReservePx) {
                    lp.topMargin = recordingTopReservePx
                    webView.layoutParams = lp
                    webView.requestLayout()
                }
            }
        }
        if (::fullscreenContainer.isInitialized) {
            (fullscreenContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                if (lp.topMargin != recordingTopReservePx) {
                    lp.topMargin = recordingTopReservePx
                    fullscreenContainer.layoutParams = lp
                    fullscreenContainer.requestLayout()
                }
            }
        }
        cleanRecordContainer?.let { c ->
            (c.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                if (lp.topMargin != recordingTopReservePx) {
                    lp.topMargin = recordingTopReservePx
                    c.layoutParams = lp
                    c.requestLayout()
                }
            }
        }
    }

    private fun formatRecordClock(totalSeconds: Long): String {
        val s = totalSeconds.coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        } else {
            String.format(Locale.US, "%02d:%02d", m, sec)
        }
    }

    private fun updateRecordingSeekBarUi(elapsedSec: Long, totalDurationMs: Long) {
        val track = recordingDockProgressTrack ?: return
        val fill = recordingDockProgressFill ?: return
        val thumb = recordingDockProgressThumb ?: return

        val hasTotal = totalDurationMs > 1_000L
        val totalSec = if (hasTotal) (totalDurationMs / 1000L).coerceAtLeast(1L) else 0L
        val ratio = if (hasTotal) {
            (elapsedSec.toFloat() / totalSec.toFloat()).coerceIn(0f, 1f)
        } else {
            // 総尺未取得時も録画が進んでいることが視覚的に分かるよう60秒周期でスムーズに進行表示
            val cycle = ((elapsedSec % 60L).toFloat() / 60f)
            (0.08f + cycle * 0.92f).coerceIn(0.08f, 1f)
        }

        recordingDockElapsedLabel?.text = formatRecordClock(elapsedSec)
        recordingDockTotalLabel?.text = if (hasTotal) formatRecordClock(totalSec) else "--:--"

        val applyGeometry = {
            val thumbSize = dp(recordingDockThumbSizeDp)
            if (recordingDockVerticalProgress) {
                val th = track.height
                if (th > 0) {
                    val fillH = (th * ratio).toInt().coerceIn(0, th)
                    val fillLp = fill.layoutParams
                    if (fillLp.height != fillH) {
                        fillLp.height = fillH
                        fill.layoutParams = fillLp
                    }
                    val thumbY = (fillH - thumbSize / 2).coerceIn(0, (th - thumbSize).coerceAtLeast(0))
                    val thumbLp = thumb.layoutParams as? FrameLayout.LayoutParams
                    if (thumbLp != null && thumbLp.topMargin != thumbY) {
                        thumbLp.topMargin = thumbY
                        thumb.layoutParams = thumbLp
                    }
                }
            } else {
                val tw = track.width
                if (tw > 0) {
                    val fillW = (tw * ratio).toInt().coerceIn(0, tw)
                    val fillLp = fill.layoutParams
                    if (fillLp.width != fillW) {
                        fillLp.width = fillW
                        fill.layoutParams = fillLp
                    }
                    val thumbX = (fillW - thumbSize / 2).coerceIn(0, (tw - thumbSize).coerceAtLeast(0))
                    val thumbLp = thumb.layoutParams as? FrameLayout.LayoutParams
                    if (thumbLp != null && thumbLp.marginStart != thumbX) {
                        thumbLp.marginStart = thumbX
                        thumb.layoutParams = thumbLp
                    }
                }
            }
        }
        val ready = if (recordingDockVerticalProgress) track.height > 0 else track.width > 0
        if (ready) {
            applyGeometry()
        } else {
            track.post { applyGeometry() }
        }
    }

    private fun setRecordingDockVisible(visible: Boolean) {
        recordingDockVisible = visible
        val activeRec = FocusVideoRecordService.isRecording && !FocusVideoRecordService.isWaitingForPlayback
        if (recordingDockStrictlyOutsideCrop) {
            // 上部専用エリア（クロップ枠の完全外側）に収まっているため、録画を止めずに即座に表示・非表示を切り替える
            if (FocusVideoRecordService.uiOverlaySuppressingCapture) {
                FocusVideoRecordService.setUiOverlayVisible(false)
            }
            recordingFocusDock?.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible && (FocusVideoRecordService.isRecording || FocusVideoRecordService.isFinalizing)) {
                syncRecordingFocusModeUi()
            }
            return
        }
        // 万が一手動領域選択などでドックがクロップ領域と重なる場合のみ、安全装置としてフレーム取り込みを一時停止
        if (visible) {
            if (activeRec) {
                FocusVideoRecordService.setUiOverlayVisible(true)
                handler.postDelayed({
                    if (recordingDockVisible) {
                        recordingFocusDock?.visibility = View.VISIBLE
                        syncRecordingFocusModeUi()
                    }
                }, 70L)
            } else {
                recordingFocusDock?.visibility = View.VISIBLE
            }
        } else {
            recordingFocusDock?.visibility = View.GONE
            if (FocusVideoRecordService.uiOverlaySuppressingCapture) {
                handler.postDelayed({
                    if (!recordingDockVisible) {
                        FocusVideoRecordService.setUiOverlayVisible(false)
                    }
                }, 180L)
            }
        }
    }

    private fun syncRecordingFocusModeUi() {
        if (FocusVideoRecordService.isRecording) {
            recordingServiceStartPendingUntilMs = 0L
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (recordFullscreenMode || cleanRecordPlayerActive) {
                applyTrueImmersiveFullscreen(true)
            }
            if (recordingFocusActive) {
                val isSlim = (recordingDockLayoutMode == RecordingDockLayoutMode.SLIM_TOP || recordingDockLayoutMode == RecordingDockLayoutMode.SLIM_BOTTOM)
                val isSide = (recordingDockLayoutMode == RecordingDockLayoutMode.SIDE_RIGHT || recordingDockLayoutMode == RecordingDockLayoutMode.SIDE_LEFT)
                val iconSz = if (isSlim || isSide) 10 else 14
                val iconGap = if (isSlim || isSide) 3 else 6
                if (FocusVideoRecordService.isWaitingForPlayback) {
                    // Let user tap Play on the video while waiting
                    recordingTouchShieldView?.visibility = View.GONE
                    recordingDockStatusView?.text = when {
                        isSide -> "待機"
                        isSlim -> "待機中"
                        else -> "再生待機中 — 動画を再生すると自動開始"
                    }
                    recordingDockStatusView?.setTextColor(0xFFFFD166.toInt())
                    setTextViewLeadingSvg(recordingDockStatusView, SvgIcon.CLOCK_WAIT, 0xFFFFD166.toInt(), sizeDp = iconSz, gapDp = iconGap)
                    recordingDockMetaView?.text = "回転ロック中"
                    recordingDockMetaView?.setTextColor(0xFFFFD166.toInt())
                    setTextViewLeadingSvg(recordingDockMetaView, SvgIcon.LOCK, 0xFFFFD166.toInt(), sizeDp = 12, gapDp = 4)
                    updateRecordingSeekBarUi(0L, embeddedVideoDurationMs)
                    if (!recordingDockVisible) setRecordingDockVisible(true)
                } else {
                    // クリーン録画開始時：余白内に収まるUIは表示維持、動画に重なるUIのみ自動で隠す
                    val shield = recordingTouchShieldView
                    if (shield != null && shield.visibility != View.VISIBLE) {
                        shield.visibility = View.VISIBLE
                        if (!recordingDockStrictlyOutsideCrop) {
                            setRecordingDockVisible(false)
                        } else if (!recordingDockVisible) {
                            setRecordingDockVisible(true)
                        }
                    }
                    val sec = FocusVideoRecordService.elapsedSeconds().toLong()
                    val res = FocusVideoRecordService.outputResolutionLabel
                    val totalMs = embeddedVideoDurationMs
                    val isUiPaused = FocusVideoRecordService.uiOverlaySuppressingCapture
                    if (isUiPaused) {
                        recordingDockStatusView?.text = "一時停止中（UI表示中） ${formatRecordClock(sec)}"
                        recordingDockStatusView?.setTextColor(0xFFFFD166.toInt())
                        setTextViewLeadingSvg(recordingDockStatusView, SvgIcon.CLOCK_WAIT, 0xFFFFD166.toInt(), sizeDp = 14, gapDp = 6)
                        recordingDockMetaView?.text = "閉じて録画再開"
                        recordingDockMetaView?.setTextColor(0xFFFFD166.toInt())
                        setTextViewLeadingSvg(recordingDockMetaView, SvgIcon.EYE_OFF, 0xFFFFD166.toInt(), sizeDp = 12, gapDp = 4)
                        recordingDockHideBtn?.text = "閉じて再開"
                    } else {
                        if (isSide) {
                            recordingDockStatusView?.text = "録画"
                        } else if (isSlim) {
                            recordingDockStatusView?.text = "録画中"
                        } else if (totalMs > 1_000L) {
                            val totalSec = (totalMs / 1000L).coerceAtLeast(1L)
                            val pct = ((sec.toDouble() / totalSec.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                            val remainSec = (totalSec - sec).coerceAtLeast(0L)
                            recordingDockStatusView?.text = "録画中 ${formatRecordClock(sec)} / ${formatRecordClock(totalSec)}"
                            recordingDockMetaView?.text = "${pct}% ・ 残り ${formatRecordClock(remainSec)}"
                            recordingDockMetaView?.setTextColor(0xFFE2E8F0.toInt())
                            setTextViewLeadingSvg(recordingDockMetaView, null, 0)
                        } else {
                            recordingDockStatusView?.text = "録画中 ${formatRecordClock(sec)}"
                            recordingDockMetaView?.text = "$res ・ ロック中"
                            recordingDockMetaView?.setTextColor(0xFFCBD5E1.toInt())
                            setTextViewLeadingSvg(recordingDockMetaView, SvgIcon.LOCK, 0xFFCBD5E1.toInt(), sizeDp = 12, gapDp = 4)
                        }
                        recordingDockStatusView?.setTextColor(0xFFFF6B82.toInt())
                        setTextViewLeadingSvg(recordingDockStatusView, SvgIcon.REC_DOT, 0xFFFA2D48.toInt(), sizeDp = if (isSlim || isSide) 10 else 15, gapDp = iconGap)
                        recordingDockHideBtn?.text = "UIを隠す"
                    }
                    updateRecordingSeekBarUi(sec, totalMs)
                }
                val silenceOn = FocusVideoRecordService.autoStopSilenceLive
                if (isSide) {
                    recordingDockSilenceBtn?.text = if (silenceOn) "無音" else "OFF"
                    setTextViewLeadingSvg(recordingDockSilenceBtn, null, 0)
                } else if (isSlim) {
                    recordingDockSilenceBtn?.text = if (silenceOn) "無音ON" else "無音OFF"
                    setTextViewLeadingSvg(
                        recordingDockSilenceBtn,
                        if (silenceOn) SvgIcon.BELL_OFF else SvgIcon.BELL,
                        0xFFE2E8F0.toInt(),
                        sizeDp = 10,
                        gapDp = 3
                    )
                } else {
                    recordingDockSilenceBtn?.text = if (silenceOn) "無音停止: ON" else "無音停止: OFF"
                    setTextViewLeadingSvg(
                        recordingDockSilenceBtn,
                        if (silenceOn) SvgIcon.BELL_OFF else SvgIcon.BELL,
                        0xFFE2E8F0.toInt(),
                        sizeDp = 13,
                        gapDp = 5
                    )
                }
            }
        } else if (FocusVideoRecordService.isFinalizing) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (recordingFocusActive) {
                val isCompact = (recordingDockLayoutMode == RecordingDockLayoutMode.SLIM_TOP ||
                    recordingDockLayoutMode == RecordingDockLayoutMode.SLIM_BOTTOM ||
                    recordingDockLayoutMode == RecordingDockLayoutMode.SIDE_RIGHT ||
                    recordingDockLayoutMode == RecordingDockLayoutMode.SIDE_LEFT)
                val stage = if (isCompact) "保存中..." else FocusVideoRecordService.finalizingStageLabel.ifBlank { "保存処理中..." }
                recordingDockStatusView?.text = stage
                recordingDockStatusView?.setTextColor(0xFF4ADE80.toInt())
                setTextViewLeadingSvg(recordingDockStatusView, SvgIcon.SAVE_DISK, 0xFF4ADE80.toInt(), sizeDp = 14, gapDp = 6)
                recordingDockMetaView?.text = "アプリを閉じずにお待ちください"
                recordingDockMetaView?.setTextColor(0xFF86EFAC.toInt())
                setTextViewLeadingSvg(recordingDockMetaView, null, 0)
                if (!recordingDockVisible) setRecordingDockVisible(true)
            }
        } else {
            val stillStarting = SystemClock.uptimeMillis() < recordingServiceStartPendingUntilMs
            if (recordingFocusActive && !stillStarting) {
                exitRecordingFocusMode()
            } else if (!recordingFocusActive) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun exitRecordingFocusMode() {
        FocusVideoRecordService.onRecordingGateOpening = null
        teardownCleanRecordPlayer()
        applyRecordingTopSafeInset(0)
        handler.postDelayed({ refreshSavedVideoStatus(force = true) }, 1200L)
        recordingFocusActive = false
        recordingServiceStartPendingUntilMs = 0L
        recordingDockVisible = false
        recordingDockStrictlyOutsideCrop = false
        recordingDockLayoutMode = RecordingDockLayoutMode.OVERLAY_AUTO_HIDE
        recordingDockVerticalProgress = false
        recordingDockThumbSizeDp = 12
        targetRecordingOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (::rootFrame.isInitialized) {
            recordingTouchShieldView?.let { rootFrame.removeView(it) }
            recordingFocusDock?.let { rootFrame.removeView(it) }
        }
        recordingTouchShieldView = null
        recordingFocusDock = null
        recordingDockStatusView = null
        recordingDockMetaView = null
        recordingDockElapsedLabel = null
        recordingDockTotalLabel = null
        recordingDockProgressTrack = null
        recordingDockProgressFill = null
        recordingDockProgressThumb = null
        recordingDockSilenceBtn = null
        recordingDockHideBtn = null
        if (customFullscreenView != null) {
            exitFullscreenVideo()
        }
        if (recordFullscreenMode) {
            recordFullscreenMode = false
            browserTopBar?.visibility = View.VISIBLE
            applyTrueImmersiveFullscreen(false)
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "(function(){try{if(document.fullscreenElement||document.webkitFullscreenElement){(document.exitFullscreen||document.webkitExitFullscreen).call(document);}}catch(_){}})();",
                    null
                )
            }
        }
        pendingAutoPlayTap = false
        if (::webView.isInitialized && recordCleanCssInjected) {
            recordCleanCssInjected = false
            webView.evaluateJavascript(
                "(function(){var s=document.getElementById('__lunar_rec_clean_css');if(s)s.remove();document.querySelectorAll('[data-lunar-rec-target]').forEach(function(el){el.removeAttribute('data-lunar-rec-target');});document.querySelectorAll('video[data-lunar-had-controls]').forEach(function(v){v.controls=true;v.removeAttribute('data-lunar-had-controls');});document.querySelectorAll('iframe').forEach(function(f){try{f.contentWindow&&f.contentWindow.postMessage({type:'__LUNAR_IFRAME_REC_STOP__'},'*');}catch(_){}});})();",
                null
            )
        }
    }

    private fun showRecordFolderSettingsDialog() {
        val hasCustom = FocusDetoxStore.getRecordSaveTreeUri(this).isNotEmpty()
        val currentLabel = FocusDetoxStore.getRecordSaveFolderLabel(this)
        val group = AppleMusicSettingsUi.cardGroup(this)
        var dlgRef: androidx.appcompat.app.AppCompatDialog? = null

        val pickRow = AppleMusicSettingsUi.actionRow(
            context = this,
            title = "保存先フォルダを選ぶ",
            subtitle = "現在の保存先: $currentLabel",
            trailingValue = "選択",
            accentColor = AppleMusicSettingsUi.COLOR_ACCENT,
            showChevron = true,
            icon = createSvgDrawable(SvgIcon.FOLDER, AppleMusicSettingsUi.COLOR_ACCENT, sizeDp = 18)
        ) {
            dlgRef?.dismiss()
            runCatching {
                recordFolderPickerLauncher.launch(null)
            }.onFailure {
                Toast.makeText(this, "フォルダ選択画面を開けませんでした", Toast.LENGTH_SHORT).show()
            }
        }
        AppleMusicSettingsUi.addCardRow(this, group, pickRow, showDivider = hasCustom)

        if (hasCustom) {
            val resetRow = AppleMusicSettingsUi.actionRow(
                context = this,
                title = "標準の保存先（Downloads）に戻す",
                subtitle = "カスタムフォルダ指定を解除します",
                trailingValue = "リセット",
                accentColor = AppleMusicSettingsUi.COLOR_TEXT_SECONDARY,
                showChevron = false,
                icon = createSvgDrawable(SvgIcon.ROTATE_CCW, AppleMusicSettingsUi.COLOR_TEXT_SECONDARY, sizeDp = 18)
            ) {
                FocusDetoxStore.clearRecordSaveFolder(this)
                Toast.makeText(this, "保存先を標準（Downloads）に戻しました", Toast.LENGTH_SHORT).show()
                dlgRef?.dismiss()
            }
            AppleMusicSettingsUi.addCardRow(this, group, resetRow, showDivider = false)
        }

        dlgRef = AppleMusicSettingsUi.showPopup(
            context = this,
            title = "録画データの保存先フォルダ",
            subtitle = "エンコード・無音カット後の完成MP4のみ保存し、一時ファイルは自動削除します",
            contentView = group,
            positiveLabel = "閉じる",
            negativeLabel = null,
            titleIcon = createSvgDrawable(SvgIcon.FOLDER, AppleMusicSettingsUi.COLOR_BLUE, sizeDp = 20)
        )
    }

    private fun showRecordPresetPickerDialog() {
        val current = FocusDetoxStore.getRecordPreset(this)
        val options = listOf(
            Triple(
                FocusVideoRecordService.PRESET_BALANCED,
                "省容量バランス HEVC（おすすめ）",
                "最大720p / 30fps / 音声128k（1時間 約550〜800MB）"
            ),
            Triple(
                FocusVideoRecordService.PRESET_ASMR,
                "ASMR・動きが少ない動画特化 HEVC",
                "最大720p / 20fps / 高音質192k（1時間 約200〜400MB）"
            ),
            Triple(
                FocusVideoRecordService.PRESET_HIGH,
                "高画質 HEVC",
                "最大1080p / 30fps / 音声160k（1時間 約1.2〜1.6GB）"
            )
        )
        val group = AppleMusicSettingsUi.cardGroup(this)
        var dlgRef: androidx.appcompat.app.AppCompatDialog? = null
        options.forEachIndexed { idx, (key, title, sub) ->
            val selected = key == current
            val row = AppleMusicSettingsUi.actionRow(
                context = this,
                title = title,
                subtitle = sub,
                trailingValue = if (selected) "使用中" else "選択",
                accentColor = if (selected) AppleMusicSettingsUi.COLOR_GREEN else AppleMusicSettingsUi.COLOR_TEXT_PRIMARY,
                showChevron = false,
                icon = if (selected) createSvgDrawable(SvgIcon.CHECK_CIRCLE, AppleMusicSettingsUi.COLOR_GREEN, sizeDp = 18) else createSvgDrawable(SvgIcon.SLIDERS, AppleMusicSettingsUi.COLOR_TEXT_SECONDARY, sizeDp = 18)
            ) {
                FocusDetoxStore.setRecordPreset(this, key)
                Toast.makeText(this, "録画品質を「$title」に変更しました", Toast.LENGTH_SHORT).show()
                dlgRef?.dismiss()
            }
            AppleMusicSettingsUi.addCardRow(this, group, row, showDivider = idx < options.lastIndex)
        }
        dlgRef = AppleMusicSettingsUi.showPopup(
            context = this,
            title = "録画品質プリセット",
            subtitle = "全モードでHEVC自動圧縮＋末尾・先頭の無音／黒画面を無劣化カットします",
            contentView = group,
            positiveLabel = "閉じる",
            negativeLabel = null,
            titleIcon = createSvgDrawable(SvgIcon.SLIDERS, AppleMusicSettingsUi.COLOR_GREEN, sizeDp = 20)
        )
    }

    private fun pickBestCleanPlayableStream(): DetectedMediaItem? {
        val candidates = sniffedMediaUrls.values.filter { item ->
            val u = item.url.lowercase(Locale.US)
            val isPlayableKind = item.kind == "HLS動画 (m3u8)" ||
                item.kind == "MP4動画" ||
                item.kind == "WebM動画" ||
                item.kind == "MOV動画"
            val looksLikeAdOrPreview = u.contains("doubleclick") ||
                u.contains("googlesyndication") ||
                u.contains("/ads/") ||
                u.contains("preview") ||
                u.contains("thumb") ||
                u.contains("sprite")
            isPlayableKind && !looksLikeAdOrPreview
        }
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it.kind == "HLS動画 (m3u8)" && it.url.lowercase(Locale.US).contains("master") }
            ?: candidates.firstOrNull { it.kind == "HLS動画 (m3u8)" }
            ?: candidates.firstOrNull { it.kind == "MP4動画" }
            ?: candidates.firstOrNull()
    }

    private fun teardownCleanRecordPlayer() {
        cleanRecordPlayerActive = false
        pendingCleanPlayerPlayback = false
        runCatching { cleanRecordMediaPlayer?.stop() }
        cleanRecordMediaPlayer = null
        runCatching { cleanRecordVideoView?.stopPlayback() }
        cleanRecordVideoView = null
        if (::rootFrame.isInitialized) {
            cleanRecordContainer?.let { rootFrame.removeView(it) }
        }
        cleanRecordContainer = null
    }

    private fun startCleanPlayerVideoRecord(stream: DetectedMediaItem) {
        if (!::rootFrame.isInitialized || !::webView.isInitialized) {
            startWebViewAutoVideoRecord()
            return
        }
        teardownCleanRecordPlayer()
        // Pause background WebView videos so audio never doubles
        webView.evaluateJavascript(
            "(function(){try{document.querySelectorAll('video,audio').forEach(function(m){m.pause();});}catch(_){}})();",
            null
        )

        cleanRecordPlayerActive = true
        recordFullscreenMode = true
        pendingCleanPlayerPlayback = true
        browserTopBar?.visibility = View.GONE
        if (::progressBar.isInitialized) progressBar.visibility = View.GONE
        applyTrueImmersiveFullscreen(true)

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val vv = android.widget.VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        container.addView(vv)
        rootFrame.addView(container)
        cleanRecordContainer = container
        cleanRecordVideoView = vv

        var handled = false
        val fallbackToWebView = {
            if (!handled) {
                handled = true
                teardownCleanRecordPlayer()
                startWebViewAutoVideoRecord()
            }
        }

        // Timeout guard: if stream doesn't prepare within 6.5s (e.g. token/CORS protected), fallback seamlessly
        handler.postDelayed({
            if (!handled && cleanRecordPlayerActive && pendingRecordCrop == null && !FocusVideoRecordService.isRecording) {
                fallbackToWebView()
            }
        }, 6500L)

        vv.setOnErrorListener { _, _, _ ->
            handler.post { fallbackToWebView() }
            true
        }

        vv.setOnCompletionListener {
            handler.post {
                if (FocusVideoRecordService.isRecording) {
                    FocusVideoRecordService.requestStop(
                        this@FocusBrowserActivity,
                        "専用プレーヤーの再生終了を検知して自動保存しました",
                        completedNaturally = true
                    )
                }
            }
        }

        vv.setOnPreparedListener { mp ->
            if (handled || !cleanRecordPlayerActive) return@setOnPreparedListener
            handled = true
            cleanRecordMediaPlayer = mp
            val vwRaw = mp.videoWidth
            val vhRaw = mp.videoHeight
            val safeAspect = if (vwRaw > 0 && vhRaw > 0) {
                (vwRaw.toDouble() / vhRaw.toDouble()).coerceIn(0.3, 3.5)
            } else {
                16.0 / 9.0
            }
            val mpDur = runCatching { mp.duration.toLong() }.getOrDefault(0L)
            if (mpDur > 1_000L) {
                embeddedVideoDurationMs = mpDur
            }
            // Hold at 0.00s until MediaProjection permission is granted
            runCatching { mp.seekTo(0) }

            requestedOrientation = when {
                safeAspect >= 1.15 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                safeAspect <= 0.88 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                else -> ActivityInfo.SCREEN_ORIENTATION_LOCKED
            }
            applyTrueImmersiveFullscreen(true)

            handler.postDelayed({
                if (isFinishing || isDestroyed || !cleanRecordPlayerActive) return@postDelayed
                applyTrueImmersiveFullscreen(true)
                applyRecordingTopSafeInset(0)
                handler.postDelayed({
                    if (isFinishing || isDestroyed || !cleanRecordPlayerActive) return@postDelayed
                    applyTrueImmersiveFullscreen(true)
                    val loc = IntArray(2)
                    container.getLocationOnScreen(loc)
                    val cw = container.width.coerceAtLeast(128)
                    val ch = container.height.coerceAtLeast(128)
                    val containerAspect = cw.toDouble() / ch.toDouble()
                    val cropW: Int
                    val cropH: Int
                    if (containerAspect > safeAspect) {
                        cropH = ch
                        cropW = (ch * safeAspect).toInt().coerceIn(64, cw)
                    } else {
                        cropW = cw
                        cropH = (cw / safeAspect).toInt().coerceIn(64, ch)
                    }
                    val cropLeft = (loc[0] + (cw - cropW) / 2).coerceAtLeast(0)
                    val cropTop = (loc[1] + (ch - cropH) / 2).coerceAtLeast(0)
                val title = webView.title?.takeIf { it.isNotBlank() }
                    ?: FocusAdBlockEngine.normalizeHost(webView.url).ifBlank { "LunarVideo" }

                pendingRecordCrop = PendingVideoRecordCrop(
                    leftPx = cropLeft,
                    topPx = cropTop,
                    widthPx = cropW,
                    heightPx = cropH,
                    autoStopSilence = false,
                    lockVolume = false,
                    title = title,
                    immediateStart = true,
                    disableLeadingTrim = true
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    ContextCompat.checkSelfPermission(
                        this@FocusBrowserActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                        recordAudioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        launchScreenCaptureIntent()
                    }
                }, 260L)
            }, 300L)
        }

        val headers = LinkedHashMap<String, String>()
        val ua = runCatching { webView.settings.userAgentString }.getOrNull().orEmpty()
        if (ua.isNotBlank()) headers["User-Agent"] = ua
        val ref = stream.referer.ifBlank { webView.url.orEmpty() }
        if (ref.isNotBlank()) headers["Referer"] = ref
        if (stream.origin.isNotBlank()) headers["Origin"] = stream.origin
        val cookies = runCatching { CookieManager.getInstance().getCookie(stream.url) }.getOrNull().orEmpty()
        if (cookies.isNotBlank()) headers["Cookie"] = cookies

        runCatching {
            vv.setVideoURI(Uri.parse(stream.url), headers)
        }.onFailure {
            fallbackToWebView()
        }
    }

    private fun buildInjectedIframeAgentScriptTag(): String {
        val js = """
            (function(){
              if (window.__lunarIframeAgentLoaded) return;
              window.__lunarIframeAgentLoaded = true;
              var active = false;
              var timerId = null;

              function parseResNum(label) {
                if (!label) return 0;
                var s = String(label).toLowerCase();
                if (s.indexOf('auto') >= 0 || s.indexOf('自動') >= 0) return -1;
                var m = s.match(/(\d{3,4})\s*p?/);
                return m ? parseInt(m[1], 10) : 0;
              }

              function selectMaxQuality() {
                var applied = false;
                try {
                  if (typeof window.jwplayer === 'function') {
                    var p = window.jwplayer();
                    if (p && typeof p.getQualityLevels === 'function') {
                      var levels = p.getQualityLevels() || [];
                      var bestIdx = -1, bestScore = 0;
                      for (var i = 0; i < levels.length; i++) {
                        var lv = levels[i] || {};
                        var sc = Math.max(Number(lv.height || 0), parseResNum(lv.label || ''));
                        if (sc > bestScore) { bestScore = sc; bestIdx = i; }
                      }
                      if (bestIdx >= 0 && typeof p.setCurrentQuality === 'function') {
                        if (typeof p.getCurrentQuality !== 'function' || p.getCurrentQuality() !== bestIdx) {
                          p.setCurrentQuality(bestIdx);
                          applied = true;
                        }
                      }
                      if (!window.__lunarJwQHook && typeof p.on === 'function') {
                        window.__lunarJwQHook = true;
                        p.on('levels', function(){ if (active) setTimeout(selectMaxQuality, 80); });
                        p.on('play', function(){ if (active) setTimeout(selectMaxQuality, 150); });
                      }
                    }
                  }
                } catch(_) {}

                try {
                  if (window.hls && window.hls.levels && window.hls.levels.length > 1) {
                    var hBest = -1, hMax = 0;
                    for (var k = 0; k < window.hls.levels.length; k++) {
                      var hh = Number(window.hls.levels[k].height || 0);
                      if (hh > hMax) { hMax = hh; hBest = k; }
                    }
                    if (hBest >= 0 && window.hls.currentLevel !== hBest) {
                      window.hls.currentLevel = hBest;
                      applied = true;
                    }
                  }
                } catch(_) {}

                try {
                  if (window.player && typeof window.player.quality !== 'undefined' && window.player.config && window.player.config.quality && window.player.config.quality.options) {
                    var opts = window.player.config.quality.options.filter(function(q){ return Number(q) > 0; });
                    if (opts.length > 0) {
                      var maxQ = Math.max.apply(null, opts);
                      if (window.player.quality !== maxQ) { window.player.quality = maxQ; applied = true; }
                    }
                  }
                } catch(_) {}

                if (!applied && !window.__lunarDomQDone) {
                  try {
                    var qEls = Array.from(document.querySelectorAll('[data-quality],[class*="quality"] button,[class*="quality"] li,[class*="jw-settings-content-item"],[role="menuitemradio"],[role="menuitem"]'));
                    var bestEl = null, bestP = 0;
                    for (var j = 0; j < qEls.length; j++) {
                      var el = qEls[j];
                      var txt = (el.getAttribute('data-quality') || el.textContent || '').trim();
                      var pVal = parseResNum(txt);
                      if (pVal >= 360 && pVal <= 2160 && pVal > bestP) { bestP = pVal; bestEl = el; }
                    }
                    if (bestEl && bestP >= 720) {
                      window.__lunarDomQDone = true;
                      bestEl.click();
                      applied = true;
                    }
                  } catch(_) {}
                }
                return applied;
              }

              function applyCleanUiHide() {
                var st = document.getElementById('__lunar_in_iframe_clean_css');
                if (!st) {
                  st = document.createElement('style');
                  st.id = '__lunar_in_iframe_clean_css';
                  (document.head || document.documentElement).appendChild(st);
                }
                st.textContent =
                  'video{position:fixed !important;top:0 !important;left:0 !important;width:100vw !important;height:100vh !important;object-fit:contain !important;background:#000 !important;z-index:2147483600 !important;} ' +
                  'video::-webkit-media-controls,video::-webkit-media-controls-enclosure{display:none !important;opacity:0 !important;} ' +
                  '.jw-controls,.jw-controls-backdrop,.jw-display,.jw-title,.jw-captions,.jw-settings-menu,.jw-rightclick,.jw-dock,.jw-logo,.jw-marquee,.jw-tooltip,.jw-nextup-container,.jw-preview,' +
                  '.vjs-control-bar,.vjs-big-play-button,.vjs-loading-spinner,.vjs-poster,.vjs-modal-dialog,' +
                  '.plyr__controls,.plyr__control--overlaid,.plyr__poster,' +
                  '[class*="control-bar"],[class*="player-controls"],[class*="jw-control"],[class*="abyss-control"],[class*="watermark"],[class*="overlay-ad"],[class*="vast"]{opacity:0 !important;pointer-events:none !important;}';

                var v = document.querySelector('video');
                if (!v) return;
                try { v.controls = false; } catch(_) {}
                var all = document.body ? document.body.querySelectorAll('*') : [];
                for (var i = 0; i < all.length; i++) {
                  var el = all[i];
                  if (el === v || el.contains(v) || v.contains(el)) continue;
                  var tag = el.tagName;
                  if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' || tag === 'SOURCE' || tag === 'TRACK') continue;
                  el.setAttribute('data-lunar-hidden', '1');
                  el.style.setProperty('opacity', '0', 'important');
                  el.style.setProperty('visibility', 'hidden', 'important');
                  el.style.setProperty('pointer-events', 'none', 'important');
                }
              }

              function restoreCleanUi() {
                active = false;
                if (timerId) { clearInterval(timerId); timerId = null; }
                var st = document.getElementById('__lunar_in_iframe_clean_css');
                if (st) st.remove();
                document.querySelectorAll('[data-lunar-hidden="1"]').forEach(function(el) {
                  el.removeAttribute('data-lunar-hidden');
                  el.style.removeProperty('opacity');
                  el.style.removeProperty('visibility');
                  el.style.removeProperty('pointer-events');
                });
              }

              function tryTriggerPlay() {
                var v = document.querySelector('video');
                if (v && !v.paused) {
                  postToHost({ type: '__LUNAR_IFRAME_PLAYING__' });
                  return;
                }
                try { if (typeof window.jwplayer === 'function' && window.jwplayer().play) window.jwplayer().play(true); } catch(_) {}
                try {
                  if (v && v.paused) {
                    v.muted = false;
                    var pr = v.play();
                    if (pr && pr.catch) pr.catch(function(){});
                  }
                } catch(_) {}
                // v.play()で既に再生開始した場合にトグルボタンで誤停止させないよう、まだ停止中のときだけ再生ボタンを押す
                setTimeout(function() {
                  try {
                    var v2 = document.querySelector('video');
                    if (v2 && !v2.paused) {
                      postToHost({ type: '__LUNAR_IFRAME_PLAYING__' });
                      return;
                    }
                    var btns = document.querySelectorAll('.jw-display-icon-container,.jw-icon-display,.vjs-big-play-button,.plyr__control--overlaid');
                    for (var i = 0; i < btns.length; i++) {
                      var r = btns[i].getBoundingClientRect();
                      if (r.width >= 16 && r.height >= 16) {
                        btns[i].click();
                        break;
                      }
                    }
                  } catch(_) {}
                }, 160);
              }

              function postToHost(msg) {
                try {
                  if (window.top && window.top !== window) window.top.postMessage(msg, '*');
                } catch(_) {}
                try {
                  if (window.parent && window.parent !== window && window.parent !== window.top) {
                    window.parent.postMessage(msg, '*');
                  }
                } catch(_) {}
              }

              function parseTimeTextSec(txt) {
                if (!txt) return 0;
                var m = String(txt).match(/\b(\d{1,2}):(\d{2})(?::(\d{2}))?\b/);
                if (!m) return 0;
                if (typeof m[3] !== 'undefined' && m[3] !== '') {
                  return parseInt(m[1], 10) * 3600 + parseInt(m[2], 10) * 60 + parseInt(m[3], 10);
                }
                return parseInt(m[1], 10) * 60 + parseInt(m[2], 10);
              }

              var hookedDurationSec = 0;
              var hookedAspect = 0;
              var lastReportedDur = 0;
              var lastReportedAspect = 0;

              function considerDuration(val) {
                var n = Number(val || 0);
                if (isFinite(n) && n > 1 && n < 86400) {
                  if (n > hookedDurationSec) hookedDurationSec = n;
                }
              }

              // MediaSource.duration セッターをフック（AbyssPlayer等のMSEプレイヤーでも総尺を確実に捕捉）
              try {
                if (window.MediaSource && window.MediaSource.prototype) {
                  var msDesc = Object.getOwnPropertyDescriptor(window.MediaSource.prototype, 'duration');
                  if (msDesc && typeof msDesc.set === 'function') {
                    Object.defineProperty(window.MediaSource.prototype, 'duration', {
                      configurable: true,
                      get: function() { return msDesc.get.call(this); },
                      set: function(v) {
                        considerDuration(v);
                        return msDesc.set.call(this, v);
                      }
                    });
                  }
                }
              } catch(_) {}

              // Shadow DOM内も含めてvideo要素を探索
              function collectAllVideos(root, out) {
                if (!root) return;
                try {
                  var vs = root.querySelectorAll ? root.querySelectorAll('video') : [];
                  for (var i = 0; i < vs.length; i++) out.push(vs[i]);
                  var all = root.querySelectorAll ? root.querySelectorAll('*') : [];
                  for (var j = 0; j < all.length; j++) {
                    if (all[j].shadowRoot) collectAllVideos(all[j].shadowRoot, out);
                  }
                } catch(_) {}
              }

              // HTMLMediaElementイベントのキャプチャでclosed Shadow DOM外のvideoも捕捉
              try {
                ['loadedmetadata', 'durationchange', 'canplay'].forEach(function(evName) {
                  document.addEventListener(evName, function(ev) {
                    var t = ev && ev.target;
                    if (t && t.tagName === 'VIDEO') {
                      considerDuration(t.duration);
                      if (t.videoWidth > 0 && t.videoHeight > 0) {
                        hookedAspect = t.videoWidth / t.videoHeight;
                      }
                      reportIframeDuration(false);
                    }
                  }, true);
                });
              } catch(_) {}

              function reportIframeDuration(forceSend) {
                try {
                  var d = hookedDurationSec;
                  var vids = [];
                  collectAllVideos(document, vids);
                  for (var vi = 0; vi < vids.length; vi++) {
                    var v = vids[vi];
                    var vd = v.duration;
                    if (isFinite(vd) && vd > 1 && vd < 86400) d = Math.max(d, vd);
                    else if (v.seekable && v.seekable.length > 0) {
                      var se = v.seekable.end(v.seekable.length - 1);
                      if (isFinite(se) && se > 1 && se < 86400) d = Math.max(d, se);
                    }
                    if (v.videoWidth > 0 && v.videoHeight > 0) {
                      hookedAspect = v.videoWidth / v.videoHeight;
                    }
                  }
                  if (typeof window.jwplayer === 'function') {
                    var p = window.jwplayer();
                    if (p && typeof p.getDuration === 'function') {
                      var jd = Number(p.getDuration() || 0);
                      if (isFinite(jd) && jd > 1 && jd < 86400) d = Math.max(d, jd);
                    }
                  }
                  if (window.player) {
                    var pd = typeof window.player.duration === 'function'
                      ? Number(window.player.duration() || 0)
                      : Number(window.player.duration || 0);
                    if (isFinite(pd) && pd > 1 && pd < 86400) d = Math.max(d, pd);
                  }
                  if (window.videojs && typeof window.videojs.getAllPlayers === 'function') {
                    var vps = window.videojs.getAllPlayers() || [];
                    for (var pi = 0; pi < vps.length; pi++) {
                      var vjd = Number(vps[pi] && vps[pi].duration ? vps[pi].duration() : 0);
                      if (isFinite(vjd) && vjd > 1 && vjd < 86400) d = Math.max(d, vjd);
                    }
                  }
                  if (d <= 1) {
                    var sliders = document.querySelectorAll('[role="slider"][aria-valuemax],input[type="range"][max]');
                    for (var si = 0; si < sliders.length; si++) {
                      var smax = parseFloat(sliders[si].getAttribute('aria-valuemax') || sliders[si].getAttribute('max') || '0');
                      if (isFinite(smax) && smax >= 30 && smax < 86400 && smax !== 100) {
                        d = Math.max(d, smax);
                      }
                    }
                  }
                  if (d <= 1) {
                    var durEls = document.querySelectorAll('.jw-text-duration,.vjs-duration-display,.plyr__time--duration,[class*="duration"],[class*="total-time"],[class*="time"]');
                    for (var di = 0; di < durEls.length; di++) {
                      var txt = String(durEls[di].textContent || '');
                      var parts = txt.split('/');
                      var targetTxt = parts.length >= 2 ? parts[parts.length - 1] : txt;
                      var sec = parseTimeTextSec(targetTxt);
                      if (sec > 1 && sec < 86400) d = Math.max(d, sec);
                    }
                  }
                  if (d > 1 && (forceSend || Math.abs(d - lastReportedDur) >= 1)) {
                    lastReportedDur = d;
                    postToHost({ type: '__LUNAR_IFRAME_VIDEO_DURATION__', durationSec: d });
                  }
                  if (hookedAspect > 0.25 && (forceSend || Math.abs(hookedAspect - lastReportedAspect) >= 0.05)) {
                    lastReportedAspect = hookedAspect;
                    postToHost({ type: '__LUNAR_IFRAME_VIDEO_ASPECT__', aspectRatio: hookedAspect });
                  }
                } catch(_) {}
              }
              setInterval(function(){ reportIframeDuration(false); }, 1500);

              function startCleanRecordFlow() {
                if (active) return;
                active = true;
                window.__lunarDomQDone = false;
                var qualitySwitchedAt = 0;
                var readyNotified = false;
                var playAttempts = 0;

                if (selectMaxQuality()) qualitySwitchedAt = Date.now();
                timerId = setInterval(function() {
                  if (!active || readyNotified) {
                    if (timerId) { clearInterval(timerId); timerId = null; }
                    return;
                  }
                  if (selectMaxQuality()) qualitySwitchedAt = Date.now();
                  var v = document.querySelector('video');
                  if (v) {
                    if (!v.__lunarEndedHook) {
                      v.__lunarEndedHook = true;
                      v.addEventListener('ended', function() {
                        postToHost({ type: '__LUNAR_IFRAME_REC_ENDED__' });
                      }, { once: true });
                    }
                    if (v.paused && playAttempts < 3) {
                      playAttempts++;
                      tryTriggerPlay();
                    }
                    if (!v.paused && v.readyState >= 2) {
                      postToHost({ type: '__LUNAR_IFRAME_PLAYING__' });
                    }
                    var isPlaying = !v.paused && v.readyState >= 2 && v.videoWidth > 0 && v.currentTime > 0.05;
                    var settled = (qualitySwitchedAt === 0) || (Date.now() - qualitySwitchedAt >= 1200);
                    if (isPlaying && settled) {
                      readyNotified = true;
                      if (timerId) { clearInterval(timerId); timerId = null; }
                      applyCleanUiHide();
                      try { v.currentTime = 0; } catch(_) {}
                      try { var p2 = v.play(); if (p2 && p2.catch) p2.catch(function(){}); } catch(_) {}
                      setTimeout(function() {
                        if (!active) return;
                        applyCleanUiHide();
                        reportIframeDuration(true);
                        postToHost({ type: '__LUNAR_IFRAME_REC_READY__' });
                      }, 220);
                    }
                  }
                }, 350);
              }

              window.addEventListener('message', function(ev) {
                var d = ev && ev.data;
                if (!d || typeof d !== 'object') return;
                if (d.type === '__LUNAR_IFRAME_REC_START__') {
                  reportIframeDuration(true);
                  startCleanRecordFlow();
                } else if (d.type === '__LUNAR_IFRAME_PING_DURATION__') {
                  reportIframeDuration(true);
                } else if (d.type === '__LUNAR_IFRAME_REC_STOP__') {
                  restoreCleanUi();
                }
              });
            })();
        """.trimIndent()
        return "<script id='__lunar_iframe_agent'>$js</script>"
    }

    private fun tryInjectIframeRecorderHelper(
        reqUrl: String,
        reqHeaders: Map<String, String>?
    ): WebResourceResponse? {
        if (!reqUrl.startsWith("http://") && !reqUrl.startsWith("https://")) return null
        val lower = reqUrl.lowercase(Locale.US)
        val reqHost = FocusAdBlockEngine.normalizeHost(reqUrl)
        val mainHost = FocusAdBlockEngine.normalizeHost(FocusDetoxStore.getCurrentUrl(this))
        if (reqHost.isBlank() || reqHost == mainHost) return null
        val skipHosts = listOf(
            "google.com", "gstatic.com", "googleapis.com", "googlesyndication", "doubleclick",
            "recaptcha", "hcaptcha", "turnstile", "challenges.cloudflare",
            "facebook.com", "twitter.com", "x.com", "stripe.com", "paypal.com"
        )
        if (skipHosts.any { lower.contains(it) }) return null

        return runCatching {
            val conn = (java.net.URL(reqUrl).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 3500
                readTimeout = 4500
                setRequestProperty("Accept-Encoding", "gzip")
                val ua = reqHeaders?.entries?.firstOrNull { it.key.equals("User-Agent", true) }?.value
                    ?: mobileUserAgent
                if (ua.isNotBlank()) setRequestProperty("User-Agent", ua)
                val ref = reqHeaders?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value
                    ?: FocusDetoxStore.getCurrentUrl(this@FocusBrowserActivity)
                if (ref.isNotBlank()) setRequestProperty("Referer", ref)
                val accept = reqHeaders?.entries?.firstOrNull { it.key.equals("Accept", true) }?.value
                    ?: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                setRequestProperty("Accept", accept)
                reqHeaders?.entries?.firstOrNull { it.key.equals("Accept-Language", true) }?.value?.let {
                    setRequestProperty("Accept-Language", it)
                }
                val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull().orEmpty()
                if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
            }
            try {
                val code = conn.responseCode
                if (code != 200) return@runCatching null
                val rawCt = conn.contentType.orEmpty()
                if (!rawCt.lowercase(Locale.US).contains("text/html")) return@runCatching null

                // Set-Cookie を WebView の CookieManager へ同期してセッション維持
                val setCookies = conn.headerFields["Set-Cookie"] ?: conn.headerFields["set-cookie"]
                if (!setCookies.isNullOrEmpty()) {
                    val cm = CookieManager.getInstance()
                    setCookies.forEach { c -> runCatching { cm.setCookie(reqUrl, c) } }
                }

                val isGzip = conn.contentEncoding.orEmpty().equals("gzip", ignoreCase = true)
                val rawStream = if (isGzip) java.util.zip.GZIPInputStream(conn.inputStream) else conn.inputStream
                val bytes = rawStream.use { input ->
                    val bos = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        total += r
                        if (total > 2_000_000) return@runCatching null
                        bos.write(buf, 0, r)
                    }
                    bos.toByteArray()
                }
                val charsetMatch = Regex("""charset=([^;\s]+)""", RegexOption.IGNORE_CASE).find(rawCt)
                val charsetName = charsetMatch?.groupValues?.getOrNull(1)?.trim()?.trim('"', '\'') ?: "UTF-8"
                val charset = runCatching { java.nio.charset.Charset.forName(charsetName) }.getOrDefault(java.nio.charset.StandardCharsets.UTF_8)
                val html = String(bytes, charset)
                if (html.isBlank()) return@runCatching null

                val tag = buildInjectedIframeAgentScriptTag()
                val injectedHtml = when {
                    html.contains("</head>", ignoreCase = true) ->
                        html.replaceFirst(Regex("</head>", RegexOption.IGNORE_CASE), Regex.escapeReplacement("$tag</head>"))
                    html.contains("</body>", ignoreCase = true) ->
                        html.replaceFirst(Regex("</body>", RegexOption.IGNORE_CASE), Regex.escapeReplacement("$tag</body>"))
                    else -> html + tag
                }

                val outHeaders = LinkedHashMap<String, String>()
                conn.headerFields.forEach { (k, vals) ->
                    if (k.isNullOrBlank() || vals.isNullOrEmpty()) return@forEach
                    val kl = k.lowercase(Locale.US)
                    if (kl == "content-length" ||
                        kl == "content-encoding" ||
                        kl == "transfer-encoding" ||
                        kl == "content-security-policy" ||
                        kl == "content-security-policy-report-only" ||
                        kl == "set-cookie"
                    ) return@forEach
                    outHeaders[k] = vals.joinToString(", ")
                }
                val outBytes = injectedHtml.toByteArray(charset)
                WebResourceResponse(
                    "text/html",
                    charset.name(),
                    200,
                    "OK",
                    outHeaders,
                    ByteArrayInputStream(outBytes)
                )
            } finally {
                runCatching { conn.disconnect() }
            }
        }.getOrNull()
    }

    private fun bindParentIframeBridgeAndProbeDuration(targetView: WebView?) {
        val view = targetView ?: return
        val probeJs = """
            (function(){
              if (!window.__lunarIframeMsgBridgeBound) {
                window.__lunarIframeMsgBridgeBound = true;
                window.addEventListener('message', function(ev) {
                  var d = ev && ev.data;
                  if (!d || typeof d !== 'object') return;
                  if (d.type === '__LUNAR_IFRAME_PLAYING__') {
                    if (window.LunarPageShield && window.LunarPageShield.onIframePlaybackStarted) {
                      window.LunarPageShield.onIframePlaybackStarted();
                    }
                  } else if (d.type === '__LUNAR_IFRAME_REC_READY__') {
                    if (window.LunarPageShield && window.LunarPageShield.onCleanIframeReady) {
                      window.LunarPageShield.onCleanIframeReady();
                    }
                  } else if (d.type === '__LUNAR_IFRAME_VIDEO_DURATION__') {
                    if (window.LunarPageShield && window.LunarPageShield.onEmbeddedVideoDuration) {
                      window.LunarPageShield.onEmbeddedVideoDuration(Number(d.durationSec || 0));
                    }
                  } else if (d.type === '__LUNAR_IFRAME_VIDEO_ASPECT__') {
                    var ar = Number(d.aspectRatio || 0);
                    if (isFinite(ar) && ar >= 0.3 && ar <= 3.5) {
                      window.__lunarIframeVideoAspect = ar;
                    }
                  } else if (d.type === '__LUNAR_IFRAME_REC_ENDED__') {
                    if (window.LunarPageShield && window.LunarPageShield.onRecordedVideoEnded) {
                      window.LunarPageShield.onRecordedVideoEnded();
                    }
                  }
                });
              }
              function parseIsoDur(s) {
                if (!s) return 0;
                var m = String(s).match(/^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$/i);
                if (!m) return 0;
                return (parseInt(m[1]||'0',10)*3600) + (parseInt(m[2]||'0',10)*60) + parseFloat(m[3]||'0');
              }
              function parseColonDur(s) {
                if (!s) return 0;
                var m = String(s).match(/\b(\d{1,2}):(\d{2})(?::(\d{2}))?\b/);
                if (!m) return 0;
                if (typeof m[3] !== 'undefined' && m[3] !== '') {
                  return parseInt(m[1],10)*3600 + parseInt(m[2],10)*60 + parseInt(m[3],10);
                }
                return parseInt(m[1],10)*60 + parseInt(m[2],10);
              }
              var best = 0;
              try {
                document.querySelectorAll('video').forEach(function(v){
                  if (isFinite(v.duration) && v.duration > 1 && v.duration < 86400) best = Math.max(best, v.duration);
                });
                var meta = document.querySelector('meta[itemprop="duration"],meta[property="video:duration"]');
                if (meta) {
                  var c = meta.getAttribute('content') || '';
                  var md = /^\d+$/.test(c.trim()) ? parseInt(c.trim(),10) : parseIsoDur(c.trim());
                  if (md > 1 && md < 86400) best = Math.max(best, md);
                }
                document.querySelectorAll('script[type="application/ld+json"]').forEach(function(sc){
                  try {
                    var txt = sc.textContent || '';
                    var m = txt.match(/"duration"\s*:\s*"([^"]+)"/);
                    if (m) {
                      var jd = parseIsoDur(m[1]) || parseColonDur(m[1]);
                      if (jd > 1 && jd < 86400) best = Math.max(best, jd);
                    }
                  } catch(_) {}
                });
                if (best <= 1) {
                  var els = document.querySelectorAll('[class*="duration"],[class*="length"],[class*="runtime"],.video-time,.time');
                  for (var i = 0; i < els.length; i++) {
                    var cd = parseColonDur(els[i].textContent || '');
                    if (cd >= 30 && cd < 86400) best = Math.max(best, cd);
                  }
                }
                if (best > 1 && window.LunarPageShield && window.LunarPageShield.onEmbeddedVideoDuration) {
                  window.LunarPageShield.onEmbeddedVideoDuration(best);
                }
              } catch(_) {}
              try {
                document.querySelectorAll('iframe').forEach(function(f){
                  try { f.contentWindow && f.contentWindow.postMessage({ type: '__LUNAR_IFRAME_PING_DURATION__' }, '*'); } catch(_) {}
                });
              } catch(_) {}
            })();
        """.trimIndent()
        view.evaluateJavascript(probeJs, null)
    }

    private fun startOneTapAutoVideoRecord() {
        bindParentIframeBridgeAndProbeDuration(webView)
        if (!::webView.isInitialized) return
        val cleanStream = pickBestCleanPlayableStream()
        if (cleanStream != null) {
            startCleanPlayerVideoRecord(cleanStream)
            return
        }
        // iframe直開きはAbyssPlayer等の盗難防止ロックで黒画面になるため、
        // 元ページのiframeのまま（方法2: iframe内エージェント連携 / 失敗時は方法1へ自動フォールバック）で録画する
        startWebViewAutoVideoRecord()
    }

    private fun startWebViewAutoVideoRecord() {
        if (!::webView.isInitialized) return
        recordCleanCssInjected = true
        val autoJs = """
            (function(){
              var target = null;
              var isIframe = false;
              var vids = Array.from(document.querySelectorAll('video'));
              for (var i = 0; i < vids.length; i++) {
                var r = vids[i].getBoundingClientRect();
                if (r.width >= 140 && r.height >= 80) { target = vids[i]; break; }
              }
              if (!target) {
                var ifs = Array.from(document.querySelectorAll('iframe'));
                var bestArea = 0;
                for (var j = 0; j < ifs.length; j++) {
                  var ir = ifs[j].getBoundingClientRect();
                  var area = ir.width * ir.height;
                  if (ir.width >= 160 && ir.height >= 90 && area > bestArea) {
                    bestArea = area;
                    target = ifs[j];
                    isIframe = true;
                  }
                }
              }
              if (!target) {
                return 'NOT_FOUND';
              }

              var origRect = target.getBoundingClientRect();
              var boxAspect = (origRect.width > 0 && origRect.height > 0) ? (origRect.width / origRect.height) : (16 / 9);
              var aspect = boxAspect;
              if (!isIframe && target.videoWidth > 0 && target.videoHeight > 0) {
                aspect = target.videoWidth / target.videoHeight;
              } else if (isIframe) {
                // スマホ縦画面の狭いiframe枠はCSS高さ固定で縦長・正方形に見えやすいため、
                // iframe内<video>の実アスペクト比が未取得なら標準16:9（横向き）を優先する
                if (window.__lunarIframeVideoAspect && isFinite(window.__lunarIframeVideoAspect)) {
                  aspect = window.__lunarIframeVideoAspect;
                } else if (boxAspect < 1.2) {
                  aspect = 16 / 9;
                }
              } else if (window.innerHeight > window.innerWidth && boxAspect < 1.15) {
                aspect = 16 / 9;
              }

              // Expand target into Cinema Fullscreen & hide page/player chrome
              try {
                document.querySelectorAll('[data-lunar-rec-target]').forEach(function(el){ el.removeAttribute('data-lunar-rec-target'); });
                target.setAttribute('data-lunar-rec-target', '1');
                var st = document.getElementById('__lunar_rec_clean_css');
                if (!st) {
                  st = document.createElement('style');
                  st.id = '__lunar_rec_clean_css';
                  document.documentElement.appendChild(st);
                }
                st.textContent =
                  'html,body{overflow:hidden !important;background:#000 !important;} ' +
                  '[data-lunar-rec-target="1"]{position:fixed !important;top:0 !important;left:0 !important;right:0 !important;bottom:0 !important;width:100vw !important;height:100vh !important;max-width:none !important;max-height:none !important;min-width:100vw !important;min-height:100vh !important;margin:0 !important;padding:0 !important;border:0 !important;z-index:2147483640 !important;background:#000 !important;object-fit:contain !important;transform:none !important;} ' +
                  '.vjs-control-bar,.vjs-big-play-button,.plyr__controls,.jw-controls,.ytp-chrome-bottom,.ytp-chrome-top,.ytp-gradient-bottom,.ytp-gradient-top,[class*="control-bar"],[class*="player-controls"]{opacity:0 !important;pointer-events:none !important;} ' +
                  'video::-webkit-media-controls{display:none !important;}';

                if (!isIframe) {
                  if (target.controls) {
                    target.setAttribute('data-lunar-had-controls', '1');
                    target.controls = false;
                  }
                  var reportDur = function() {
                    try {
                      if (target.duration && isFinite(target.duration) && target.duration > 1 && window.LunarPageShield && window.LunarPageShield.onEmbeddedVideoDuration) {
                        window.LunarPageShield.onEmbeddedVideoDuration(Number(target.duration));
                      }
                    } catch(_) {}
                  };
                  reportDur();
                  target.addEventListener('loadedmetadata', reportDur);
                  target.addEventListener('durationchange', reportDur);
                  target.addEventListener('ended', function() {
                    if (window.LunarPageShield && window.LunarPageShield.onRecordedVideoEnded) {
                      window.LunarPageShield.onRecordedVideoEnded();
                    }
                  }, { once: true });
                  try { target.currentTime = 0; target.play(); } catch(_) {}
                }
                // 同一オリジン<video>のみHTML5フルスクリーンを併用（iframeは広告タップでフルスクリーンが強制解除されガクンと戻るのを防ぐためネイティブ側完全全画面で固定）
                if (!isIframe) {
                  try {
                    var fsReq = target.requestFullscreen || target.webkitRequestFullscreen || target.webkitEnterFullscreen;
                    if (fsReq) {
                      var fsPromise = fsReq.call(target);
                      if (fsPromise && fsPromise.catch) { fsPromise.catch(function(){}); }
                    }
                  } catch(_) {}
                }
              } catch(_) {}

              if (isIframe && !window.__lunarIframeMsgBridgeBound) {
                window.__lunarIframeMsgBridgeBound = true;
                window.addEventListener('message', function(ev) {
                  var d = ev && ev.data;
                  if (!d || typeof d !== 'object') return;
                  if (d.type === '__LUNAR_IFRAME_PLAYING__') {
                    if (window.LunarPageShield && window.LunarPageShield.onIframePlaybackStarted) {
                      window.LunarPageShield.onIframePlaybackStarted();
                    }
                  } else if (d.type === '__LUNAR_IFRAME_REC_READY__') {
                    if (window.LunarPageShield && window.LunarPageShield.onCleanIframeReady) {
                      window.LunarPageShield.onCleanIframeReady();
                    }
                  } else if (d.type === '__LUNAR_IFRAME_VIDEO_DURATION__') {
                    if (window.LunarPageShield && window.LunarPageShield.onEmbeddedVideoDuration) {
                      window.LunarPageShield.onEmbeddedVideoDuration(Number(d.durationSec || 0));
                    }
                  } else if (d.type === '__LUNAR_IFRAME_VIDEO_ASPECT__') {
                    var ar = Number(d.aspectRatio || 0);
                    if (isFinite(ar) && ar >= 0.3 && ar <= 3.5) {
                      window.__lunarIframeVideoAspect = ar;
                    }
                  } else if (d.type === '__LUNAR_IFRAME_REC_ENDED__') {
                    if (window.LunarPageShield && window.LunarPageShield.onRecordedVideoEnded) {
                      window.LunarPageShield.onRecordedVideoEnded();
                    }
                  }
                });
              }
              if (window.LunarPageShield && window.LunarPageShield.startAutoFullscreenVideoRecord) {
                window.LunarPageShield.startAutoFullscreenVideoRecord(aspect, isIframe);
              }
              return 'OK';
            })();
        """.trimIndent()
        webView.evaluateJavascript(autoJs) { raw ->
            if (raw != null && raw.contains("NOT_FOUND")) {
                Toast.makeText(this, "動画を自動検出できなかったため手動選択を開きます", Toast.LENGTH_SHORT).show()
                startVideoRecordPicker()
            }
        }
    }

    private fun startVideoRecordPicker() {
        if (!::webView.isInitialized) return
        val pickerJs = """
            (function(){
              if(window.__lunarRecPickerCleanup){window.__lunarRecPickerCleanup();return;}
              var curEl=null;
              var autoSilence=true;
              var lockVol=false;
              var hl=document.createElement('div');
              hl.id='__lunar_rec_hl';
              hl.style.cssText='position:fixed;pointer-events:none;z-index:2147483645;border:3px solid #fa2d48;background:rgba(250,45,72,0.16);border-radius:6px;transition:all 0.1s ease;display:none;box-sizing:border-box;';
              document.documentElement.appendChild(hl);

              var bar=document.createElement('div');
              bar.id='__lunar_rec_bar';
              bar.style.cssText='position:fixed;left:10px;right:10px;bottom:14px;z-index:2147483647;background:rgba(16,18,24,0.96);color:#fff;border:1px solid rgba(250,45,72,0.7);border-radius:16px;padding:12px;font-family:-apple-system,sans-serif;box-shadow:0 14px 36px rgba(0,0,0,0.65);';
              var svgRec='<svg width="14" height="14" viewBox="0 0 24 24" fill="none" style="vertical-align:-2px;margin-right:5px;"><circle cx="12" cy="12" r="9" stroke="currentColor" stroke-width="2" opacity="0.45"/><circle cx="12" cy="12" r="5" fill="currentColor"/></svg>';
              var svgClose='<svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" style="vertical-align:-2px;margin-right:4px;"><path d="M18 6L6 18M6 6l12 12"/></svg>';
              var svgUp='<svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" style="vertical-align:-2px;margin-right:4px;"><path d="M12 19V5M5 12l7-7 7 7"/></svg>';
              bar.innerHTML=''
                + '<div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:8px;">'
                + '<span style="font-size:12px;font-weight:800;color:#ff6b82;display:inline-flex;align-items:center;">'+svgRec+'録画する動画エリアをタップ</span>'
                + '<button id="__lr_exit" style="background:rgba(255,255,255,0.14);color:#fff;border:none;border-radius:8px;padding:4px 10px;font-size:12px;font-weight:700;display:inline-flex;align-items:center;">'+svgClose+'終了</button>'
                + '</div>'
                + '<div id="__lr_info" style="font-size:11.5px;font-family:monospace;color:#c8d0e0;background:rgba(255,255,255,0.06);padding:6px 8px;border-radius:8px;margin-bottom:8px;">動画または埋め込みプレーヤーをタップしてください</div>'
                + '<label style="display:flex;align-items:center;gap:8px;font-size:12px;color:#e5e7eb;margin-bottom:6px;">'
                + '<input id="__lr_silence" type="checkbox" checked style="width:16px;height:16px;accent-color:#fa2d48;" />'
                + '<span>再生終了（無音8秒）で自動停止＆保存</span>'
                + '</label>'
                + '<label style="display:flex;align-items:center;gap:8px;font-size:12px;color:#e5e7eb;margin-bottom:10px;">'
                + '<input id="__lr_lockvol" type="checkbox" style="width:16px;height:16px;accent-color:#fa2d48;" />'
                + '<span>録画中だけ音量を80%に固定（終了時復帰・イヤホン推奨）</span>'
                + '</label>'
                + '<div style="display:flex;gap:8px;">'
                + '<button id="__lr_parent" style="flex:1;background:rgba(255,255,255,0.12);color:#fff;border:none;border-radius:10px;padding:10px;font-size:12.5px;font-weight:700;display:inline-flex;align-items:center;justify-content:center;">'+svgUp+'親要素へ</button>'
                + '<button id="__lr_start" style="flex:2;background:#fa2d48;color:#fff;border:none;border-radius:10px;padding:10px;font-size:12.5px;font-weight:800;display:inline-flex;align-items:center;justify-content:center;">'+svgRec+'この動画領域を録画開始</button>'
                + '</div>';
              document.documentElement.appendChild(bar);

              function fmtAspect(w,h){
                if(!w||!h)return '';
                var r=w/h;
                if(Math.abs(r-16/9)<0.08)return '16:9';
                if(Math.abs(r-4/3)<0.08)return '4:3';
                if(Math.abs(r-9/16)<0.08)return '9:16';
                if(Math.abs(r-1)<0.08)return '1:1';
                return r.toFixed(2)+':1';
              }

              function selectEl(el){
                if(!el||el===document.body||el===document.documentElement||bar.contains(el)||el===hl)return;
                curEl=el;
                var r=el.getBoundingClientRect();
                hl.style.display='block';
                hl.style.left=r.left+'px';
                hl.style.top=r.top+'px';
                hl.style.width=r.width+'px';
                hl.style.height=r.height+'px';
                var tag=el.tagName.toLowerCase();
                var info=document.getElementById('__lr_info');
                if(info){
                  info.textContent='<'+tag+'> '+Math.round(r.width)+'x'+Math.round(r.height)+' ('+fmtAspect(r.width,r.height)+')';
                }
              }

              var autoCand=document.querySelector('video')||document.querySelector('iframe[src*="player"],iframe[src*="video"],iframe[src*="embed"],iframe');
              if(autoCand){
                var ar=autoCand.getBoundingClientRect();
                if(ar.width>=160&&ar.height>=90) selectEl(autoCand);
              }

              function onClick(e){
                if(bar.contains(e.target))return;
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                var t=e.target;
                var best=t.closest&&t.closest('video,iframe')||t;
                selectEl(best);
              }

              function cleanup(){
                document.removeEventListener('click',onClick,true);
                if(hl.parentNode)hl.parentNode.removeChild(hl);
                if(bar.parentNode)bar.parentNode.removeChild(bar);
                delete window.__lunarRecPickerCleanup;
              }
              window.__lunarRecPickerCleanup=cleanup;
              document.addEventListener('click',onClick,true);

              document.getElementById('__lr_exit').onclick=function(e){e.stopPropagation();cleanup();};
              document.getElementById('__lr_silence').onchange=function(e){autoSilence=!!e.target.checked;};
              document.getElementById('__lr_lockvol').onchange=function(e){lockVol=!!e.target.checked;};
              document.getElementById('__lr_parent').onclick=function(e){
                e.stopPropagation();
                if(curEl&&curEl.parentElement&&curEl.parentElement!==document.body){selectEl(curEl.parentElement);}
              };
              document.getElementById('__lr_start').onclick=function(e){
                e.stopPropagation();
                if(!curEl)return;
                var target=curEl;
                var r=target.getBoundingClientRect();
                if(r.width<64||r.height<64)return;
                try{
                  var v=(target.tagName&&target.tagName.toLowerCase()==='video')?target:(target.querySelector?target.querySelector('video'):null);
                  if(v){
                    v.addEventListener('ended',function(){
                      if(window.LunarPageShield&&window.LunarPageShield.onRecordedVideoEnded){
                        window.LunarPageShield.onRecordedVideoEnded();
                      }
                    },{once:true});
                  }
                }catch(_){}
                cleanup();
                var dpr=window.devicePixelRatio||1;
                setTimeout(function(){
                  if(window.LunarPageShield&&window.LunarPageShield.startVideoAreaRecord){
                    window.LunarPageShield.startVideoAreaRecord(r.left,r.top,r.width,r.height,dpr,autoSilence,lockVol);
                  }
                },120);
              };
            })();
        """.trimIndent()
        webView.evaluateJavascript(pickerJs, null)
    }

    private fun injectAdBlockIntoPage(view: WebView?, url: String?) {
        val target = view ?: return
        val js = FocusAdBlockEngine.buildInjectionJsForHost(this, url) ?: return
        target.evaluateJavascript(js, null)
    }

    private fun updateAdBlockBadge() {
        if (!::adblockTopBtn.isInitialized) return
        val host = if (::webView.isInitialized) FocusAdBlockEngine.normalizeHost(webView.url) else FocusAdBlockEngine.currentPageHost
        val active = FocusAdBlockEngine.isActiveForHost(host)
        val count = FocusAdBlockEngine.getPageBlockedCount()
        if (active) {
            adblockTopBtn.text = "🛡️ $count"
            adblockTopBtn.setTextColor(if (count > 0) AppleMusicSettingsUi.COLOR_GREEN else AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            adblockTopBtn.alpha = 1.0f
        } else {
            adblockTopBtn.text = "🛡️ OFF"
            adblockTopBtn.setTextColor(AppleMusicSettingsUi.COLOR_TEXT_TERTIARY)
            adblockTopBtn.alpha = 0.55f
        }
    }

    private fun drawableToPngDataUrl(drawable: Drawable?, sizePx: Int = 72): String {
        if (drawable == null) return ""
        return runCatching {
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, sizePx, sizePx)
            drawable.draw(canvas)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
            bmp.recycle()
            "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun loadAppIconDataUrl(pkg: String): String {
        val key = pkg.trim()
        if (key.isEmpty()) return ""
        return appIconDataUrlCache.getOrPut(key) {
            val icon = runCatching { packageManager.getApplicationIcon(key) }.getOrNull()
            drawableToPngDataUrl(icon, 72)
        }
    }

    private fun buildAllowedAppsJson(): String {
        val arr = JSONArray()
        FocusDetoxStore.getAllowedApps(this).forEach { app ->
            arr.put(
                JSONObject()
                    .put("packageName", app.packageName)
                    .put("label", app.label)
                    .put("iconDataUrl", loadAppIconDataUrl(app.packageName))
            )
        }
        return arr.toString()
    }

    private fun buildInstalledAppsJson(): String {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val allowedSet = FocusDetoxStore.getAllowedApps(this)
            .map { it.packageName.lowercase(Locale.US) }
            .toSet()
        val arr = JSONArray()
        runCatching {
            pm.queryIntentActivities(mainIntent, 0)
                .mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                    if (pkg.isEmpty() || pkg == packageName) return@mapNotNull null
                    val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault(pkg)
                    FocusAllowedApp(pkg, label.ifEmpty { pkg })
                }
                .distinctBy { it.packageName.lowercase(Locale.US) }
                .sortedBy { it.label.lowercase(Locale.US) }
                .forEach { app ->
                    arr.put(
                        JSONObject()
                            .put("packageName", app.packageName)
                            .put("label", app.label)
                            .put("allowed", app.packageName.lowercase(Locale.US) in allowedSet)
                    )
                }
        }
        return arr.toString()
    }

    private fun openDrawer() {
        if (FocusDetoxStore.isDetoxActive(this)) return
        if (drawerOpen) return
        hideKeyboard(addressInput)
        updateDrawerDynamicViews()
        updateDetoxUi()
        drawerOpen = true
        drawerScrim.visibility = View.VISIBLE
        drawerPanel.visibility = View.VISIBLE
        drawerScrim.animate().cancel()
        drawerPanel.animate().cancel()
        drawerScrim.animate().alpha(1f).setDuration(220L).start()
        drawerPanel.animate()
            .translationX(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        drawerScrim.animate().cancel()
        drawerPanel.animate().cancel()
        drawerScrim.animate().alpha(0f).setDuration(180L).withEndAction {
            if (!drawerOpen) drawerScrim.visibility = View.GONE
        }.start()
        drawerPanel.animate()
            .translationX(-drawerWidthPx.toFloat())
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!drawerOpen) drawerPanel.visibility = View.GONE
            }
            .start()
    }

    private fun updateDetoxStartButtonLabel() {
        if (!::drawerDetoxStartBtn.isInitialized) return
        val h = drawerHourPicker.value
        val m = drawerMinPicker.value
        val s = drawerSecPicker.value
        val formatted = String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        drawerDetoxStartBtn.text = if (FocusDetoxStore.isDetoxActive(this)) {
            "タイマーを再設定 ($formatted)"
        } else {
            "デトックス開始 ($formatted)"
        }
    }

    private fun startDetoxFromWheels() {
        val h = drawerHourPicker.value
        val m = drawerMinPicker.value
        val s = drawerSecPicker.value
        val totalSec = h * 3600L + m * 60L + s.toLong()
        if (totalSec <= 0L) {
            Toast.makeText(this, "1秒以上を設定してください", Toast.LENGTH_SHORT).show()
            return
        }
        showDetoxConfirmDialog(h, m, s, totalSec)
    }

    private fun showDetoxConfirmDialog(hours: Int, mins: Int, secs: Int, totalSec: Long) {
        val alreadyActive = FocusDetoxStore.isDetoxActive(this)
        val endTimeMs = System.currentTimeMillis() + totalSec * 1000L
        val endTimeText = SimpleDateFormat("M/d HH:mm:ss", Locale.JAPAN).format(Date(endTimeMs))

        val wlCount = FocusDetoxStore.getWhitelist(this).size
        val wlSummary = if (wlCount > 0) {
            "${wlCount}件（ドメイン派生URLも自動許可）"
        } else {
            "現在表示中のページを自動登録"
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 誤設定防止のための大きく分かりやすい「時・分・秒」3連ダブルチェックカード
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pillBg(AppleMusicSettingsUi.COLOR_BG_ALT, 16f, 0x66FA2D48)
            setPadding(dp(14), dp(16), dp(14), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        heroCard.addView(TextView(this).apply {
            text = "設定されたデトックス時間"
            textSize = 11.5f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
        })

        val boxesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        fun unitBox(value: Int, unit: String, highlighted: Boolean): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = pillBg(
                    if (highlighted) AppleMusicSettingsUi.COLOR_ACCENT_SOFT else AppleMusicSettingsUi.COLOR_CARD,
                    12f,
                    if (highlighted) 0x88FA2D48.toInt() else AppleMusicSettingsUi.COLOR_BORDER
                )
                setPadding(dp(8), dp(10), dp(8), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                addView(TextView(this@FocusBrowserActivity).apply {
                    text = String.format(Locale.US, "%02d", value)
                    textSize = 26f
                    setTextColor(
                        if (highlighted) AppleMusicSettingsUi.COLOR_ACCENT else AppleMusicSettingsUi.COLOR_TEXT_TERTIARY
                    )
                    setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                    gravity = Gravity.CENTER
                })
                addView(TextView(this@FocusBrowserActivity).apply {
                    text = unit
                    textSize = 11.5f
                    setTextColor(
                        if (highlighted) AppleMusicSettingsUi.COLOR_TEXT_PRIMARY else AppleMusicSettingsUi.COLOR_TEXT_SECONDARY
                    )
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    gravity = Gravity.CENTER
                })
            }

        boxesRow.addView(unitBox(hours, "時間", hours > 0))
        boxesRow.addView(unitBox(mins, "分", mins > 0))
        boxesRow.addView(unitBox(secs, "秒", secs > 0))
        heroCard.addView(boxesRow)

        val readableDuration = buildString {
            if (hours > 0) append("${hours}時間 ")
            if (mins > 0) append("${mins}分 ")
            if (secs > 0 || (hours == 0 && mins == 0)) append("${secs}秒")
        }.trim()

        heroCard.addView(TextView(this).apply {
            text = "合計：$readableDuration"
            textSize = 14f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        container.addView(heroCard)

        // 終了予定時刻とホワイトリスト件数の確認カード
        val infoGroup = AppleMusicSettingsUi.cardGroup(this)

        fun infoRow(label: String, value: String, valueColor: Int = AppleMusicSettingsUi.COLOR_TEXT_PRIMARY): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                addView(TextView(this@FocusBrowserActivity).apply {
                    text = label
                    textSize = 13f
                    setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(TextView(this@FocusBrowserActivity).apply {
                    text = value
                    textSize = 13.5f
                    setTextColor(valueColor)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                })
            }

        AppleMusicSettingsUi.addCardRow(
            this,
            infoGroup,
            infoRow("終了予定時刻", endTimeText, AppleMusicSettingsUi.COLOR_ACCENT),
            showDivider = true
        )
        AppleMusicSettingsUi.addCardRow(
            this,
            infoGroup,
            infoRow("許可URL", wlSummary),
            showDivider = false
        )
        container.addView(infoGroup)

        container.addView(TextView(this).apply {
            text = "開始すると終了予定時刻まで他のアプリはロックされ、許可URLのみ閲覧可能になります。"
            textSize = 12f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setPadding(dp(4), dp(10), dp(4), 0)
        })

        AppleMusicSettingsUi.showPopup(
            context = this,
            title = if (alreadyActive) "🔒 タイマーを再設定しますか？" else "🔒 本当に開始してよろしいでしょうか？",
            subtitle = "時間と終了予定時刻をダブルチェックしてください",
            contentView = container,
            positiveLabel = if (alreadyActive) "この時間で再設定" else "開始する",
            negativeLabel = "キャンセル",
            onPositive = {
                executeDetoxStart(totalSec)
            }
        )
    }

    private fun executeDetoxStart(totalSec: Long) {
        val currentUrl = webView.url?.trim().orEmpty()
        if (FocusDetoxStore.getWhitelist(this).isEmpty() && currentUrl.startsWith("http")) {
            val title = webView.title?.trim().orEmpty().ifEmpty { currentUrl }
            FocusDetoxStore.addWhitelistEntry(
                this,
                FocusWhitelistEntry(
                    title = title,
                    url = currentUrl,
                    matchMode = FocusWhitelistEntry.MATCH_DOMAIN
                )
            )
        }
        FocusDetoxStore.startDetoxSeconds(this, totalSec)
        updateDetoxUi()
        updateDrawerDynamicViews()
        closeDrawer()
        val label = FocusDetoxStore.formatRemaining(totalSec * 1000L)
        Toast.makeText(this, "デトックスモードを開始しました（$label）", Toast.LENGTH_SHORT).show()
    }

    private data class ResolvedCooldownAudio(
        val sourceType: String,
        val ref: String,
        val localPath: String?,
        val uriString: String?,
        val artPath: String?,
        val title: String,
        val artist: String,
        val durationMs: Long,
        val ready: Boolean,
        val missingReason: String = ""
    )

    private fun queryUriDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun resolveCooldownAudio(): ResolvedCooldownAudio {
        MusicLibraryStore.ensureLoaded(this)
        val tracks = MusicLibraryStore.snapshot.value.tracks
        val type = FocusDetoxStore.getCooldownAudioType(this)
        val ref = FocusDetoxStore.getCooldownAudioRef(this)

        if (type == "uri" && ref.isNotBlank()) {
            val savedTitle = FocusDetoxStore.getCooldownAudioTitle(this).ifBlank { "端末の音楽ファイル" }
            val savedArtist = FocusDetoxStore.getCooldownAudioArtist(this).ifBlank { "端末内の音声ファイル" }
            return ResolvedCooldownAudio(
                sourceType = "uri",
                ref = ref,
                localPath = null,
                uriString = ref,
                artPath = null,
                title = savedTitle,
                artist = savedArtist,
                durationMs = 0L,
                ready = true
            )
        }

        if (type == "library" && ref.isNotBlank()) {
            val match = tracks.firstOrNull { it.id == ref || it.driveFileId == ref }
            if (match != null && File(match.localPath).exists()) {
                return ResolvedCooldownAudio(
                    sourceType = "library",
                    ref = match.id,
                    localPath = match.localPath,
                    uriString = null,
                    artPath = match.artPath,
                    title = match.title,
                    artist = match.artist.ifBlank { "Unknown Artist" },
                    durationMs = match.durationMs,
                    ready = true
                )
            }
        }

        // Default: Clair de lune (Claude Debussy)
        val debussy = tracks.firstOrNull { it.driveFileId == FocusDetoxStore.DEFAULT_CLAIR_DE_LUNE_DRIVE_ID }
            ?: tracks.firstOrNull {
                it.title.contains("clair de lune", ignoreCase = true) || it.title.contains("月の光")
            }
            ?: tracks.firstOrNull { it.artist.contains("debussy", ignoreCase = true) }

        if (debussy != null && File(debussy.localPath).exists()) {
            return ResolvedCooldownAudio(
                sourceType = "auto",
                ref = debussy.id,
                localPath = debussy.localPath,
                uriString = null,
                artPath = debussy.artPath,
                title = debussy.title,
                artist = debussy.artist.ifBlank { "Claude Debussy" },
                durationMs = debussy.durationMs,
                ready = true
            )
        }

        return ResolvedCooldownAudio(
            sourceType = "auto",
            ref = "",
            localPath = null,
            uriString = null,
            artPath = null,
            title = "Clair de lune (月の光)",
            artist = "Claude Debussy",
            durationMs = 291774L,
            ready = false,
            missingReason = "「Clair de lune (月の光)」が端末に未同期です。LunarTune で音楽同期を行うか、「解除用の曲を選ぶ」から別の曲・端末内ファイルを選択してください。"
        )
    }

    private fun loadSmallArtDataUrl(artPath: String?): String {
        if (artPath.isNullOrBlank()) return ""
        val f = File(artPath)
        if (!f.exists() || !f.isFile) return ""
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, bounds)
            var sample = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxDim / sample > 240) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(f.absolutePath, opts) ?: return ""
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            bmp.recycle()
            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun buildCooldownConfigObject(includeArt: Boolean): JSONObject {
        val r = resolveCooldownAudio()
        return JSONObject()
            .put("sourceType", r.sourceType)
            .put("ref", r.ref)
            .put("title", r.title)
            .put("artist", r.artist)
            .put("durationMs", r.durationMs)
            .put("ready", r.ready)
            .put("missingReason", r.missingReason)
            .put("playing", cooldownPlaying)
            .put("artDataUrl", if (includeArt) loadSmallArtDataUrl(r.artPath) else "")
    }

    private fun buildLibraryTracksJson(): String {
        MusicLibraryStore.ensureLoaded(this)
        val arr = JSONArray()
        MusicLibraryStore.snapshot.value.tracks
            .filter { File(it.localPath).exists() }
            .forEach { t ->
                arr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("title", t.title)
                        .put("artist", t.artist)
                        .put("album", t.album)
                        .put("durationMs", t.durationMs)
                )
            }
        return arr.toString()
    }

    private fun startCooldownPlaybackInternal(): JSONObject {
        cancelCooldownPlayback(silent = true)
        val resolved = resolveCooldownAudio()
        if (!resolved.ready) {
            return JSONObject()
                .put("ok", false)
                .put("error", resolved.missingReason)
        }
        return runCatching {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            if (!resolved.localPath.isNullOrBlank()) {
                mp.setDataSource(resolved.localPath)
            } else if (!resolved.uriString.isNullOrBlank()) {
                mp.setDataSource(this, Uri.parse(resolved.uriString))
            } else {
                throw IllegalStateException("音源パスが取得できませんでした")
            }
            mp.prepare()
            val dur = mp.duration.toLong().coerceAtLeast(1000L)
            cooldownPlayer = mp
            cooldownDurationMs = dur
            cooldownPlaying = true
            mp.setOnCompletionListener {
                handler.post { completeCooldownDetoxUnlock() }
            }
            mp.setOnErrorListener { _, _, _ ->
                handler.post {
                    cancelCooldownPlayback(silent = false)
                    Toast.makeText(this, "音楽の再生中にエラーが発生しました", Toast.LENGTH_SHORT).show()
                }
                true
            }
            mp.start()
            handler.removeCallbacks(cooldownTicker)
            handler.post(cooldownTicker)
            JSONObject()
                .put("ok", true)
                .put("title", resolved.title)
                .put("artist", resolved.artist)
                .put("durationMs", dur)
                .put("artDataUrl", loadSmallArtDataUrl(resolved.artPath))
        }.getOrElse { e ->
            cancelCooldownPlayback(silent = true)
            JSONObject()
                .put("ok", false)
                .put("error", "音源を再生できませんでした: ${e.message ?: "unknown"}")
        }
    }

    private fun cancelCooldownPlayback(silent: Boolean) {
        handler.removeCallbacks(cooldownTicker)
        cooldownPlaying = false
        val mp = cooldownPlayer
        cooldownPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
            }
            runCatching { mp.release() }
        }
        dismissFullScreenCooldownView()
        if (!silent && ::overlayWebView.isInitialized && overlayOpen) {
            overlayWebView.evaluateJavascript("window.onCooldownCancelled && window.onCooldownCancelled();", null)
        }
    }

    private fun dismissFullScreenCooldownView() {
        val v = cooldownFullScreenView ?: return
        cooldownFullScreenView = null
        nativeCooldownProgressBar = null
        nativeCooldownElapsedView = null
        nativeCooldownRemainView = null
        nativeCooldownDetoxRemainView = null
        runCatching { rootFrame.removeView(v) }
    }

    private fun notifyCooldownProgress(posMs: Long, durMs: Long, playing: Boolean) {
        if (overlayOpen && ::overlayWebView.isInitialized) {
            overlayWebView.evaluateJavascript(
                "window.onCooldownProgress && window.onCooldownProgress($posMs, $durMs, $playing);",
                null
            )
        }
        nativeCooldownProgressBar?.let { pb ->
            pb.max = durMs.toInt().coerceAtLeast(1)
            pb.progress = posMs.toInt().coerceIn(0, pb.max)
        }
        nativeCooldownElapsedView?.text = formatTrackTime(posMs)
        nativeCooldownRemainView?.text = "-${formatTrackTime((durMs - posMs).coerceAtLeast(0L))}"
        nativeCooldownDetoxRemainView?.text = formatDetoxCountdownJapanese(FocusDetoxStore.remainingMs(this))
    }

    private fun formatTrackTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun formatDetoxCountdownJapanese(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "本来の終了まで  %d時間 %02d分 %02d秒", h, m, s)
    }

    private fun completeCooldownDetoxUnlock() {
        cancelCooldownPlayback(silent = true)
        FocusDetoxStore.stopDetox(this)
        blockBanner.visibility = View.GONE
        updateDetoxUi()
        updateDrawerDynamicViews()
        pushStateToOverlay()
        if (overlayOpen && ::overlayWebView.isInitialized) {
            overlayWebView.evaluateJavascript("window.onCooldownCompleted && window.onCooldownCompleted();", null)
        }
        Toast.makeText(this, "🎵 完奏しました！デトックスを解除しました", Toast.LENGTH_LONG).show()
    }

    private fun showEmergencyUnlockConfirmDialog() {
        if (!FocusDetoxStore.isDetoxActive(this)) return
        val resolved = resolveCooldownAudio()
        val infoBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(4))
        }
        infoBox.addView(TextView(this).apply {
            text = "緊急解除を行うには、設定された音楽を全画面の音楽プレーヤーで最後まで聴き終える必要があります。"
            textSize = 13.5f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            setLineSpacing(dp(2).toFloat(), 1f)
        })
        infoBox.addView(TextView(this).apply {
            text = "再生曲: ${resolved.title}\nアーティスト: ${resolved.artist}\n\n※ シークバーは操作できません。途中で画面を閉じると 00:00 にリセットされます。"
            textSize = 12f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        })
        AppleMusicSettingsUi.showPopup(
            context = this,
            title = "緊急停止の手順を開始しますか？",
            subtitle = "「はい」を押すと全画面音楽プレーヤーで再生を開始します",
            contentView = infoBox,
            positiveLabel = "はい（開始する）",
            negativeLabel = "いいえ（続ける）",
            destructive = true,
            onPositive = {
                closeOverlayUi()
                closeDrawer()
                showFullScreenCooldownPlayer()
            }
        )
    }

    private fun showFullScreenCooldownPlayer() {
        dismissFullScreenCooldownView()
        val resolved = resolveCooldownAudio()
        val res = startCooldownPlaybackInternal()
        if (!res.optBoolean("ok", false)) {
            Toast.makeText(this, res.optString("error", "音源を再生できませんでした"), Toast.LENGTH_LONG).show()
            return
        }
        val title = res.optString("title", resolved.title)
        val artist = res.optString("artist", resolved.artist)
        val durMs = res.optLong("durationMs", 1000L).coerceAtLeast(1000L)

        val artBitmap = runCatching {
            val path = resolved.artPath
            if (!path.isNullOrBlank() && File(path).exists()) BitmapFactory.decodeFile(path) else null
        }.getOrNull()

        val screen = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#08090E"))
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Blurred ambient cover background
        val bgGradient = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#18264A"),
                    Color.parseColor("#0D101D"),
                    Color.parseColor("#07080D")
                )
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        screen.addView(bgGradient)

        if (artBitmap != null) {
            val bgImg = ImageView(this).apply {
                setImageBitmap(artBitmap)
                scaleType = ImageView.ScaleType.CENTER_CROP
                alpha = 0.55f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRenderEffect(RenderEffect.createBlurEffect(64f, 64f, Shader.TileMode.CLAMP))
                }
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            screen.addView(bgImg)
        }

        val vignette = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(120, 8, 9, 14),
                    Color.argb(75, 8, 9, 14),
                    Color.argb(215, 8, 9, 14)
                )
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        screen.addView(vignette)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(dp(24), dp(48), dp(24), dp(34))
        }

        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(24), sysBars.top + dp(16), dp(24), sysBars.bottom + dp(22))
            insets
        }

        // Top bar: badge + close button
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val badge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(Color.argb(40, 255, 255, 255), 99f, Color.argb(55, 255, 255, 255))
            setPadding(dp(12), dp(7), dp(14), dp(7))
        }
        badge.addView(View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppleMusicSettingsUi.COLOR_ACCENT)
            }
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
        })
        badge.addView(TextView(this).apply {
            text = "緊急解除クールダウン"
            textSize = 12f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(Color.WHITE)
        })
        topBar.addView(badge)
        topBar.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        topBar.addView(TextView(this).apply {
            text = "✕"
            textSize = 15f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = pillBg(Color.argb(40, 255, 255, 255), 99f, Color.argb(55, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener { cancelCooldownPlayback(silent = true) }
        })
        content.addView(topBar)

        val detoxRemainTv = TextView(this).apply {
            text = formatDetoxCountdownJapanese(FocusDetoxStore.remainingMs(this@FocusBrowserActivity))
            textSize = 12.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.argb(230, 255, 255, 255))
            gravity = Gravity.CENTER
            background = pillBg(Color.argb(34, 255, 255, 255), 99f, Color.argb(50, 255, 255, 255))
            setPadding(dp(14), dp(7), dp(14), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(14)
            }
        }
        nativeCooldownDetoxRemainView = detoxRemainTv
        content.addView(detoxRemainTv)

        // Center square album artwork
        val artStage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val artSize = (resources.displayMetrics.widthPixels * 0.74f).toInt().coerceIn(dp(200), dp(320))
        val artCard = FrameLayout(this).apply {
            background = pillBg(Color.parseColor("#182544"), 24f, Color.argb(60, 255, 255, 255))
            clipToOutline = true
            elevation = dp(18).toFloat()
            layoutParams = FrameLayout.LayoutParams(artSize, artSize, Gravity.CENTER)
        }
        if (artBitmap != null) {
            artCard.addView(ImageView(this).apply {
                setImageBitmap(artBitmap)
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            })
        } else {
            artCard.addView(TextView(this).apply {
                text = "🌙"
                textSize = 76f
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            })
        }
        artStage.addView(artCard)
        content.addView(artStage)

        // Lower controls (no play/pause/skip, locked non-draggable seek bar)
        val lower = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        lower.addView(TextView(this).apply {
            text = title
            textSize = 22f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(Color.WHITE)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        lower.addView(TextView(this).apply {
            text = artist
            textSize = 15f
            setTextColor(Color.argb(190, 255, 255, 255))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, dp(16))
        })

        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = durMs.toInt().coerceAtLeast(1)
            progress = 0
            progressTintList = ColorStateList.valueOf(AppleMusicSettingsUi.COLOR_ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(Color.argb(70, 255, 255, 255))
            isClickable = false
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
        }
        nativeCooldownProgressBar = pb
        lower.addView(pb)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val elapsedTv = TextView(this).apply {
            text = "00:00"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            setTextColor(Color.argb(200, 255, 255, 255))
        }
        nativeCooldownElapsedView = elapsedTv
        val lockCenterTv = TextView(this).apply {
            text = "🔒 シーク不可・完奏で解除"
            textSize = 11f
            setTextColor(Color.argb(175, 255, 255, 255))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val remainTv = TextView(this).apply {
            text = "-${formatTrackTime(durMs)}"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            setTextColor(Color.argb(200, 255, 255, 255))
        }
        nativeCooldownRemainView = remainTv
        timeRow.addView(elapsedTv)
        timeRow.addView(lockCenterTv)
        timeRow.addView(remainTv)
        lower.addView(timeRow)

        val noticeBox = TextView(this).apply {
            text = "この曲を最後まで聴き終えると自動でデトックスが解除されます。\n途中で画面を閉じると 00:00 にリセットされます。"
            textSize = 12f
            setTextColor(Color.argb(205, 255, 255, 255))
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            background = pillBg(Color.argb(28, 255, 255, 255), 14f, Color.argb(42, 255, 255, 255))
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(18)
                bottomMargin = dp(12)
            }
        }
        lower.addView(noticeBox)

        val cancelBtn = TextView(this).apply {
            text = "デトックスを続ける（中止して戻る）"
            textSize = 14.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = pillBg(Color.argb(42, 255, 255, 255), 16f, Color.argb(65, 255, 255, 255))
            setPadding(dp(18), dp(14), dp(18), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { cancelCooldownPlayback(silent = true) }
        }
        lower.addView(cancelBtn)

        content.addView(lower)
        screen.addView(content)

        cooldownFullScreenView = screen
        rootFrame.addView(screen)
        ViewCompat.requestApplyInsets(content)
    }

    private fun updateDrawerDynamicViews() {
        if (!::drawerWhitelistCountLabel.isInitialized) return
        val wlCount = FocusDetoxStore.getWhitelist(this).size
        drawerWhitelistCountLabel.text = "${wlCount}件"

        val mediaCount = sniffedMediaUrls.size
        drawerMediaCountLabel.text = if (mediaCount > 0) "${mediaCount}件" else "スキャン"
        drawerMediaCountLabel.setTextColor(
            if (mediaCount > 0) AppleMusicSettingsUi.COLOR_ACCENT else AppleMusicSettingsUi.COLOR_TEXT_SECONDARY
        )

        drawerDesktopStatusLabel.text = if (desktopMode) "ON" else "OFF"
        drawerDesktopStatusLabel.setTextColor(
            if (desktopMode) AppleMusicSettingsUi.COLOR_GREEN else AppleMusicSettingsUi.COLOR_TEXT_SECONDARY
        )
        updateDetoxStartButtonLabel()
    }

    private fun exitFullscreenVideo() {
        val v = customFullscreenView ?: return
        customFullscreenView = null
        fullscreenContainer.removeView(v)
        fullscreenContainer.visibility = View.GONE
        if (!recordFullscreenMode) {
            applyTrueImmersiveFullscreen(false)
        }
        runCatching { customFullscreenCallback?.onCustomViewHidden() }
        customFullscreenCallback = null
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    private fun navigateFromAddressBar(rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        val url = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> {
                val q = runCatching { URLEncoder.encode(trimmed, "UTF-8") }.getOrDefault(trimmed)
                "https://www.google.com/search?q=$q"
            }
        }
        navigateToUrl(url)
    }

    private fun navigateToUrl(url: String) {
        if (FocusDetoxStore.isDetoxActive(this) && !FocusDetoxStore.isUrlAllowed(this, url)) {
            blockMessageView.text = "許可リスト外のURLです: ${url.take(64)}"
            blockBanner.visibility = View.VISIBLE
            return
        }
        blockBanner.visibility = View.GONE
        FocusDetoxStore.setCurrentUrl(this, url)
        addressInput.setText(url)
        webView.loadUrl(url)
    }

    private fun updateNavButtons() {
        val canBack = ::webView.isInitialized && webView.canGoBack()
        val canFwd = ::webView.isInitialized && webView.canGoForward()
        backBtn.alpha = if (canBack) 1.0f else 0.35f
        forwardBtn.alpha = if (canFwd) 1.0f else 0.35f
    }

    private fun updateDetoxUi() {
        val active = FocusDetoxStore.isDetoxActive(this)
        if (active) {
            val rem = FocusDetoxStore.remainingMs(this)
            val remText = FocusDetoxStore.formatRemaining(rem)
            timerPillView.text = "🔒 $remText"
            timerPillView.visibility = View.VISIBLE
            closeBtn.visibility = View.GONE
            addressInput.visibility = View.GONE
            lockedTitleView.visibility = View.VISIBLE
            hamburgerBtn.isEnabled = false
            hamburgerBtn.isClickable = false
            hamburgerBtn.alpha = 0.38f
            hamburgerBtn.background = pillBg(0xFF1F2127.toInt(), 12f, 0xFF323640.toInt())
            hamburgerBtn.setTextColor(0xFF6E7380.toInt())

            if (::whitelistTopBtn.isInitialized) {
                whitelistTopBtn.isEnabled = false
                whitelistTopBtn.isClickable = false
                whitelistTopBtn.alpha = 0.38f
                whitelistTopBtn.background = pillBg(0xFF1F2127.toInt(), 10f, 0xFF323640.toInt())
                whitelistTopBtn.setTextColor(0xFF6E7380.toInt())
            }
            if (::allowedAppsTopBtn.isInitialized) {
                val appCount = FocusDetoxStore.getAllowedApps(this).size
                allowedAppsTopBtn.text = if (appCount > 0) "📱 アプリ ($appCount)" else "📱 アプリ"
                allowedAppsTopBtn.isEnabled = appCount > 0
                allowedAppsTopBtn.alpha = if (appCount > 0) 1.0f else 0.45f
            }
            if (::webView.isInitialized && lockedTitleView.text.isNullOrBlank()) {
                lockedTitleView.text = "🔒 " + (webView.title?.takeIf { it.isNotBlank() } ?: webView.url.orEmpty())
            }

            if (::drawerModeBadge.isInitialized) {
                drawerModeBadge.text = "🔒 デトックス集中モード中"
                drawerModeBadge.setTextColor(AppleMusicSettingsUi.COLOR_ACCENT)
                drawerModeBadge.background = pillBg(AppleMusicSettingsUi.COLOR_ACCENT_SOFT, 10f, 0x66FA2D48)
                drawerDetoxCountdown.text = "残り $remText"
                drawerDetoxCountdown.visibility = View.VISIBLE
                drawerDetoxStopBtn.visibility = View.VISIBLE
                updateDetoxStartButtonLabel()
            }
        } else {
            timerPillView.visibility = View.GONE
            closeBtn.visibility = View.VISIBLE
            addressInput.visibility = View.VISIBLE
            lockedTitleView.visibility = View.GONE
            blockBanner.visibility = View.GONE
            hamburgerBtn.isEnabled = true
            hamburgerBtn.isClickable = true
            hamburgerBtn.alpha = 1.0f
            hamburgerBtn.background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 12f, AppleMusicSettingsUi.COLOR_BORDER)
            hamburgerBtn.setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)

            if (::whitelistTopBtn.isInitialized) {
                whitelistTopBtn.isEnabled = true
                whitelistTopBtn.isClickable = true
                whitelistTopBtn.alpha = 1.0f
                whitelistTopBtn.background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 10f, AppleMusicSettingsUi.COLOR_BORDER)
                whitelistTopBtn.setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            }
            if (::allowedAppsTopBtn.isInitialized) {
                val appCount = FocusDetoxStore.getAllowedApps(this).size
                allowedAppsTopBtn.text = if (appCount > 0) "📱 アプリ ($appCount)" else "📱 アプリ"
                allowedAppsTopBtn.isEnabled = true
                allowedAppsTopBtn.alpha = 1.0f
            }

            if (::drawerModeBadge.isInitialized) {
                drawerModeBadge.text = "フリーブラウズ"
                drawerModeBadge.setTextColor(AppleMusicSettingsUi.COLOR_BLUE)
                drawerModeBadge.background = pillBg(0x245AC8FA, 10f, 0x445AC8FA)
                drawerDetoxCountdown.visibility = View.GONE
                drawerDetoxStopBtn.visibility = View.GONE
                updateDetoxStartButtonLabel()
            }
        }
    }

    private fun inspectNetworkMediaRequest(
        url: String,
        headers: Map<String, String>?,
        isServiceWorker: Boolean
    ) {
        val lower = url.lowercase(Locale.US)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return

        val headerValue = { key: String ->
            headers?.entries?.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value.orEmpty()
        }
        val referer = headerValue("Referer")
        val origin = headerValue("Origin")
        val range = headerValue("Range")
        val secFetchDest = headerValue("Sec-Fetch-Dest").lowercase(Locale.US)
        val pathOnly = lower.substringBefore('?').substringBefore('#')

        // Skip obvious non-media static assets & telemetry endpoints
        val ignoredExts = listOf(
            ".js", ".mjs", ".css", ".html", ".htm", ".json", ".xml", ".svg",
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico", ".bmp",
            ".woff", ".woff2", ".ttf", ".otf", ".eot", ".map", ".txt"
        )
        val isStaticNonMedia = ignoredExts.any { pathOnly.endsWith(it) } ||
            lower.contains("/api/analytics") ||
            lower.contains("/api/heatmap") ||
            lower.contains("/api/qoe") ||
            lower.contains("/cdn-cgi/")

        val reqHost = runCatching { Uri.parse(url).host?.lowercase(Locale.US).orEmpty() }.getOrDefault("")
        val isPlayerReferer = referer.lowercase(Locale.US).let {
            it.contains("abyssplayer") || it.contains("player.") || it.contains("/embed")
        }
        val looksLikeObfuscatedStream = !isStaticNonMedia && (
            Regex("""/[0-9a-z]{1,4}/[0-9a-z]{1,4}/[0-9a-z]{1,4}/[0-9a-f]{16,}\.[0-9]+\.[0-9]+$""").containsMatchIn(pathOnly) ||
                Regex("""\.[0-9]{6,}\.[0-9]{1,3}$""").containsMatchIn(pathOnly)
            )

        val isVideoSegment = !isStaticNonMedia && (
            pathOnly.endsWith(".ts") ||
                pathOnly.endsWith(".m4s") ||
                pathOnly.endsWith(".m4v")
            )
        if (isVideoSegment && FocusVideoRecordService.isRecording && FocusVideoRecordService.isWaitingForPlayback) {
            FocusVideoRecordService.notifyPlaybackDetected(this)
        }

        val kind = when {
            lower.contains(".m3u8") -> "HLS動画 (m3u8)"
            lower.contains(".mpd") -> "DASH動画 (mpd)"
            lower.contains(".mp4") || lower.contains("mime=video/mp4") -> "MP4動画"
            lower.contains(".webm") || lower.contains("mime=video/webm") -> "WebM動画"
            lower.contains(".mov") -> "MOV動画"
            lower.contains(".mp3") || lower.contains("mime=audio/mpeg") -> "MP3音声"
            lower.contains(".m4a") || lower.contains("mime=audio/mp4") -> "M4A音声"
            lower.contains(".ogg") || lower.contains(".wav") -> "音声ファイル"
            !isStaticNonMedia && secFetchDest == "video" -> "動画ストリーム"
            !isStaticNonMedia && secFetchDest == "audio" -> "音声ストリーム"
            !isStaticNonMedia && range.isNotBlank() -> "動画ストリーム (Range)"
            looksLikeObfuscatedStream && (isServiceWorker || isPlayerReferer || reqHost.isNotEmpty()) ->
                "動画ストリーム (拡張子偽装)"
            else -> return
        }

        val srcTag = if (isServiceWorker) "SW" else "NET"
        val prevSize = sniffedMediaUrls.size
        sniffedMediaUrls[url] = DetectedMediaItem(
            url = url,
            kind = kind,
            source = srcTag,
            detail = if (referer.isNotBlank()) "Referer: $referer" else "通信から自動検出",
            referer = referer,
            origin = origin
        )
        if (FocusVideoRecordService.isRecording && FocusVideoRecordService.isWaitingForPlayback) {
            val isVideoLike = kind.contains("動画") || kind.contains("HLS") || kind.contains("DASH") || kind.contains("ストリーム")
            if (isVideoLike) {
                FocusVideoRecordService.notifyPlaybackDetected(this)
            }
        }
        if (sniffedMediaUrls.size != prevSize) {
            handler.post {
                updateMediaBadge()
                updateDrawerDynamicViews()
            }
        }
    }

    private fun updateMediaBadge() {
        if (!::mediaBadgeBtn.isInitialized) return
        if (FocusVideoRecordService.isRecording) {
            if (FocusVideoRecordService.isWaitingForPlayback) {
                mediaBadgeBtn.text = "待機中"
                mediaBadgeBtn.background = pillBg(AppleMusicSettingsUi.COLOR_AMBER, 10f, 0xFFFFD166.toInt())
                mediaBadgeBtn.setTextColor(Color.BLACK)
                setTextViewLeadingSvg(mediaBadgeBtn, SvgIcon.CLOCK_WAIT, Color.BLACK, sizeDp = 13, gapDp = 4)
            } else {
                val sec = FocusVideoRecordService.elapsedSeconds()
                val mm = sec / 60
                val ss = sec % 60
                mediaBadgeBtn.text = String.format(Locale.US, "%02d:%02d", mm, ss)
                mediaBadgeBtn.background = pillBg(0xFFFA2D48.toInt(), 10f, 0xFFFF6B82.toInt())
                mediaBadgeBtn.setTextColor(Color.WHITE)
                setTextViewLeadingSvg(mediaBadgeBtn, SvgIcon.STOP_SQUARE, Color.WHITE, sizeDp = 12, gapDp = 4)
            }
            return
        }
        val count = sniffedMediaUrls.size
        val savedRes = lastSavedCheckResult
        when (savedRes?.status) {
            SavedCheckStatus.SAVED_FULL -> {
                mediaBadgeBtn.text = "$count"
                mediaBadgeBtn.background = pillBg(0x2834C759, 10f, 0x8834C759.toInt())
                mediaBadgeBtn.setTextColor(AppleMusicSettingsUi.COLOR_GREEN)
                setTextViewLeadingSvg(mediaBadgeBtn, SvgIcon.CHECK_CIRCLE, AppleMusicSettingsUi.COLOR_GREEN, sizeDp = 13, gapDp = 4)
            }
            SavedCheckStatus.SAVED_PARTIAL -> {
                mediaBadgeBtn.text = "$count"
                mediaBadgeBtn.background = pillBg(0x28F59E0B, 10f, 0x88F59E0B.toInt())
                mediaBadgeBtn.setTextColor(AppleMusicSettingsUi.COLOR_AMBER)
                setTextViewLeadingSvg(mediaBadgeBtn, SvgIcon.ALERT_TRIANGLE, AppleMusicSettingsUi.COLOR_AMBER, sizeDp = 13, gapDp = 4)
            }
            SavedCheckStatus.SAVED_UNVERIFIED -> {
                mediaBadgeBtn.text = "$count"
                mediaBadgeBtn.background = pillBg(0x2838BDF8, 10f, 0x8838BDF8.toInt())
                mediaBadgeBtn.setTextColor(AppleMusicSettingsUi.COLOR_BLUE)
                setTextViewLeadingSvg(mediaBadgeBtn, SvgIcon.FILM, AppleMusicSettingsUi.COLOR_BLUE, sizeDp = 13, gapDp = 4)
            }
            else -> {
                mediaBadgeBtn.text = "$count"
                if (count > 0) {
                    mediaBadgeBtn.background = pillBg(AppleMusicSettingsUi.COLOR_ACCENT_SOFT, 10f, 0x66FA2D48)
                    mediaBadgeBtn.setTextColor(AppleMusicSettingsUi.COLOR_ACCENT)
                    setTextViewLeadingSvg(mediaBadgeBtn, SvgIcon.FILM, AppleMusicSettingsUi.COLOR_ACCENT, sizeDp = 13, gapDp = 4)
                } else {
                    mediaBadgeBtn.background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 10f, AppleMusicSettingsUi.COLOR_BORDER)
                    mediaBadgeBtn.setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                    setTextViewLeadingSvg(mediaBadgeBtn, SvgIcon.FILM, AppleMusicSettingsUi.COLOR_TEXT_SECONDARY, sizeDp = 13, gapDp = 4)
                }
            }
        }
    }

    private fun toggleDesktopMode() {
        desktopMode = !desktopMode
        webView.settings.userAgentString = if (desktopMode) DESKTOP_USER_AGENT else mobileUserAgent
        updateDrawerDynamicViews()
        Toast.makeText(
            this,
            if (desktopMode) "PC版サイト表示をONにしました" else "モバイル表示に戻しました",
            Toast.LENGTH_SHORT
        ).show()
        webView.reload()
    }

    private fun bookmarkCurrentPage() {
        val url = webView.url?.trim().orEmpty()
        if (url.isEmpty() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            Toast.makeText(this, "登録できるURLが表示されていません", Toast.LENGTH_SHORT).show()
            return
        }
        val title = webView.title?.trim().orEmpty().ifEmpty { url }
        FocusDetoxStore.addWhitelistEntry(
            this,
            FocusWhitelistEntry(
                title = title,
                url = url,
                matchMode = FocusWhitelistEntry.MATCH_DOMAIN
            )
        )
        val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
        Toast.makeText(
            this,
            "★ 登録しました: $title（${host.ifEmpty { "ドメイン" }} の派生URLも自動許可）",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun formatDurationCompact(ms: Long): String {
        if (ms <= 0L) return "不明"
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private fun normalizeTitleForSavedMatch(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("""\.(mp4|mkv|webm|mov)$""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""_\d{8}_\d{6}(_rescue)?$""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""[\\/:*?"<>|\r\n_\-\s]+"""), "")
        return s.lowercase(Locale.US)
    }

    private fun isSavedNameMatchingTitle(fileDisplayName: String, normPageTitle: String): Boolean {
        if (normPageTitle.length < 4) return false
        val normFile = normalizeTitleForSavedMatch(fileDisplayName)
        if (normFile.length < 4) return false
        if (normFile == normPageTitle) return true
        // 旧v1.0.296以前で40文字カットされた保存済みファイルも検知できるよう前方一致を許可
        val prefixLen = minOf(normFile.length, normPageTitle.length)
        if (prefixLen >= 10 && (normPageTitle.startsWith(normFile) || normFile.startsWith(normPageTitle))) {
            return true
        }
        if (normPageTitle.length >= 12 && normFile.contains(normPageTitle)) return true
        if (normFile.length >= 16 && normPageTitle.contains(normFile)) return true
        return false
    }

    private fun savedMetaPrefs(): android.content.SharedPreferences =
        getSharedPreferences("lunar_browser_saved_meta", MODE_PRIVATE)

    private fun normalizeSavedMetaUrlKey(rawUrl: String?): String {
        val u = rawUrl?.trim().orEmpty()
        if (u.isBlank()) return ""
        return runCatching {
            val uri = Uri.parse(u)
            val host = uri.host?.lowercase(Locale.US).orEmpty()
            val path = uri.path.orEmpty().trimEnd('/')
            val query = uri.query?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
            if (host.isBlank()) "" else "$host$path$query"
        }.getOrDefault("")
    }

    private fun rememberPageDurationForUrl(rawUrl: String?, durMs: Long) {
        if (durMs <= 1_000L || durMs >= 86_400_000L) return
        val key = normalizeSavedMetaUrlKey(rawUrl)
        if (key.isBlank()) return
        val prefs = savedMetaPrefs()
        val prev = prefs.getLong("dur|$key", 0L)
        if (durMs > prev) {
            prefs.edit().putLong("dur|$key", durMs).apply()
        }
    }

    private fun getRememberedPageDurationForUrl(rawUrl: String?): Long {
        val key = normalizeSavedMetaUrlKey(rawUrl)
        if (key.isBlank()) return 0L
        return savedMetaPrefs().getLong("dur|$key", 0L)
    }

    private fun rememberRecordingCompletion(savedFileName: String, rawUrl: String?, completedNaturally: Boolean) {
        val prefs = savedMetaPrefs()
        val state = if (completedNaturally) "COMPLETE" else "MANUAL_STOP"
        val editor = prefs.edit()
        val cleanName = savedFileName.trim().lowercase(Locale.US)
        if (cleanName.isNotBlank()) {
            editor.putString("rec|$cleanName", state)
        }
        val urlKey = normalizeSavedMetaUrlKey(rawUrl)
        if (urlKey.isNotBlank()) {
            editor.putString("url_status|$urlKey", state)
        }
        editor.apply()
    }

    private fun getRecordedCompletionState(displayName: String): String {
        val cleanName = displayName.trim().lowercase(Locale.US)
        if (cleanName.isBlank()) return ""
        return savedMetaPrefs().getString("rec|$cleanName", "").orEmpty()
    }

    private fun classifySingleSavedVideo(m: SavedVideoMatch, pageDurationMs: Long): SavedCheckStatus {
        val recState = getRecordedCompletionState(m.displayName)
        if (pageDurationMs > 1_000L) {
            // 本編の総尺が確定している場合は 90% 以上で完全版、未満なら途中録画／短尺扱い
            return if (m.durationMs >= (pageDurationMs * 0.90).toLong()) {
                SavedCheckStatus.SAVED_FULL
            } else {
                SavedCheckStatus.SAVED_PARTIAL
            }
        }
        // 本編総尺が未取得の場合：手動停止や3分未満は途中録画扱い。完走履歴があれば完全版、履歴なしは「尺未確認」
        return when {
            recState == "MANUAL_STOP" -> SavedCheckStatus.SAVED_PARTIAL
            m.durationMs in 1L..179_999L -> SavedCheckStatus.SAVED_PARTIAL
            recState == "COMPLETE" -> SavedCheckStatus.SAVED_FULL
            else -> SavedCheckStatus.SAVED_UNVERIFIED
        }
    }

    private fun classifySavedStatus(matches: List<SavedVideoMatch>, pageDurationMs: Long): SavedCheckStatus {
        if (matches.isEmpty()) return SavedCheckStatus.NOT_SAVED
        var hasUnverified = false
        for (m in matches) {
            when (classifySingleSavedVideo(m, pageDurationMs)) {
                SavedCheckStatus.SAVED_FULL -> return SavedCheckStatus.SAVED_FULL
                SavedCheckStatus.SAVED_UNVERIFIED -> hasUnverified = true
                else -> {}
            }
        }
        return if (hasUnverified) SavedCheckStatus.SAVED_UNVERIFIED else SavedCheckStatus.SAVED_PARTIAL
    }

    private fun probeVideoDurationMs(uri: Uri): Long {
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(this, uri)
            mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun refreshSavedVideoStatus(force: Boolean = false, onDone: ((SavedCheckResult) -> Unit)? = null) {
        if (!::webView.isInitialized) return
        val rawTitle = webView.title?.trim().orEmpty()
        val normTitle = normalizeTitleForSavedMatch(rawTitle)
        val treeUriStr = FocusDetoxStore.getRecordSaveTreeUri(this).trim()
        val folderLabel = FocusDetoxStore.getRecordSaveFolderLabel(this).ifBlank { "Downloads" }
        val key = "$normTitle|$treeUriStr"

        if (!force && key == lastSavedCheckKey) {
            val cached = lastSavedCheckResult
            if (cached != null && cached.status != SavedCheckStatus.CHECKING &&
                (System.currentTimeMillis() - cached.checkedAtMs) < 30_000L
            ) {
                onDone?.invoke(cached)
                return
            }
        }
        if (normTitle.length < 4) {
            val emptyRes = SavedCheckResult(
                status = SavedCheckStatus.NOT_SAVED,
                matches = emptyList(),
                pageDurationMs = embeddedVideoDurationMs,
                checkedAtMs = System.currentTimeMillis(),
                pageTitle = rawTitle
            )
            lastSavedCheckKey = key
            lastSavedCheckResult = emptyRes
            updateMediaBadge()
            onDone?.invoke(emptyRes)
            return
        }
        if (savedCheckInFlight && !force) return
        savedCheckInFlight = true
        lastSavedCheckKey = key
        val rememberedUrlDur = getRememberedPageDurationForUrl(webView.url)
        if (rememberedUrlDur > embeddedVideoDurationMs) {
            embeddedVideoDurationMs = rememberedUrlDur
        }
        val pageDurSnapshot = maxOf(embeddedVideoDurationMs, rememberedUrlDur)

        Thread {
            val found = ArrayList<SavedVideoMatch>()
            val seenNames = HashSet<String>()
            val videoExtRegex = Regex("""\.(mp4|mkv|webm|mov)$""", RegexOption.IGNORE_CASE)

            // 1. カスタム保存先フォルダ（SAF）を検索
            if (treeUriStr.isNotEmpty()) {
                runCatching {
                    val treeUri = Uri.parse(treeUriStr)
                    val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
                    val proj = arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_SIZE
                    )
                    contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                        val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                        val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                        while (c.moveToNext()) {
                            val docId = if (idIdx >= 0) c.getString(idIdx).orEmpty() else continue
                            val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else continue
                            if (!videoExtRegex.containsMatchIn(name)) continue
                            if (!isSavedNameMatchingTitle(name, normTitle)) continue
                            val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            val dur = probeVideoDurationMs(docUri)
                            seenNames.add(name.lowercase(Locale.US))
                            found.add(
                                SavedVideoMatch(
                                    displayName = name,
                                    locationLabel = folderLabel,
                                    durationMs = dur,
                                    sizeBytes = size,
                                    uriStr = docUri.toString()
                                )
                            )
                        }
                    }
                }
            }

            // 2. Downloads（MediaStore.Downloads）を検索
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val proj = arrayOf(
                        android.provider.MediaStore.Downloads._ID,
                        android.provider.MediaStore.Downloads.DISPLAY_NAME,
                        android.provider.MediaStore.Downloads.SIZE
                    )
                    contentResolver.query(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        proj,
                        null,
                        null,
                        "${android.provider.MediaStore.Downloads.DATE_ADDED} DESC"
                    )?.use { c ->
                        val idIdx = c.getColumnIndex(android.provider.MediaStore.Downloads._ID)
                        val nameIdx = c.getColumnIndex(android.provider.MediaStore.Downloads.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndex(android.provider.MediaStore.Downloads.SIZE)
                        var scanned = 0
                        while (c.moveToNext() && scanned < 400) {
                            scanned++
                            val id = if (idIdx >= 0) c.getLong(idIdx) else continue
                            val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else continue
                            if (seenNames.contains(name.lowercase(Locale.US))) continue
                            if (!videoExtRegex.containsMatchIn(name)) continue
                            if (!isSavedNameMatchingTitle(name, normTitle)) continue
                            val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                            val itemUri = Uri.withAppendedPath(
                                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                id.toString()
                            )
                            val dur = probeVideoDurationMs(itemUri)
                            seenNames.add(name.lowercase(Locale.US))
                            found.add(
                                SavedVideoMatch(
                                    displayName = name,
                                    locationLabel = "Downloads",
                                    durationMs = dur,
                                    sizeBytes = size,
                                    uriStr = itemUri.toString()
                                )
                            )
                        }
                    }
                }
            }

            // 3. 端末全体の動画（MediaStore.Video.Media）からも補助検出（別フォルダへ移動済みの完全版も拾う）
            runCatching {
                val proj = arrayOf(
                    android.provider.MediaStore.Video.Media._ID,
                    android.provider.MediaStore.Video.Media.DISPLAY_NAME,
                    android.provider.MediaStore.Video.Media.SIZE,
                    android.provider.MediaStore.Video.Media.DURATION
                )
                contentResolver.query(
                    android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    proj,
                    null,
                    null,
                    "${android.provider.MediaStore.Video.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    val idIdx = c.getColumnIndex(android.provider.MediaStore.Video.Media._ID)
                    val nameIdx = c.getColumnIndex(android.provider.MediaStore.Video.Media.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(android.provider.MediaStore.Video.Media.SIZE)
                    val durIdx = c.getColumnIndex(android.provider.MediaStore.Video.Media.DURATION)
                    var scanned = 0
                    while (c.moveToNext() && scanned < 600) {
                        scanned++
                        val id = if (idIdx >= 0) c.getLong(idIdx) else continue
                        val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else continue
                        if (seenNames.contains(name.lowercase(Locale.US))) continue
                        if (!isSavedNameMatchingTitle(name, normTitle)) continue
                        val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                        val itemUri = Uri.withAppendedPath(
                            android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                            id.toString()
                        )
                        val dur = (if (durIdx >= 0 && !c.isNull(durIdx)) c.getLong(durIdx) else 0L).let {
                            if (it > 0L) it else probeVideoDurationMs(itemUri)
                        }
                        seenNames.add(name.lowercase(Locale.US))
                        found.add(
                            SavedVideoMatch(
                                displayName = name,
                                locationLabel = "動画ライブラリ",
                                durationMs = dur,
                                sizeBytes = size,
                                uriStr = itemUri.toString()
                            )
                        )
                    }
                }
            }

            val sorted = found.sortedByDescending { it.durationMs }
            val latestPageDur = maxOf(pageDurSnapshot, embeddedVideoDurationMs)
            val result = SavedCheckResult(
                status = classifySavedStatus(sorted, latestPageDur),
                matches = sorted,
                pageDurationMs = latestPageDur,
                checkedAtMs = System.currentTimeMillis(),
                pageTitle = rawTitle
            )
            handler.post {
                savedCheckInFlight = false
                lastSavedCheckResult = result
                updateMediaBadge()
                onDone?.invoke(result)
            }
        }.start()
    }

    private fun deleteSavedVideoMatches(
        targets: List<SavedVideoMatch>,
        parentDialog: androidx.appcompat.app.AppCompatDialog?
    ) {
        if (targets.isEmpty()) return
        Thread {
            var deletedCount = 0
            val needsConsentUris = ArrayList<Uri>()
            var firstRecoverableSender: android.content.IntentSender? = null

            targets.forEach { m ->
                val uri = runCatching { Uri.parse(m.uriStr) }.getOrNull() ?: return@forEach
                val isSafTreeDoc = m.uriStr.contains("/tree/") && DocumentsContract.isDocumentUri(this, uri)
                if (isSafTreeDoc) {
                    val ok = runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }.getOrDefault(false)
                    if (ok) {
                        deletedCount++
                    } else {
                        val directOk = runCatching { contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
                        if (directOk) deletedCount++
                    }
                } else {
                    try {
                        val rows = contentResolver.delete(uri, null, null)
                        if (rows > 0) {
                            deletedCount++
                        } else if (uri.authority == "media") {
                            needsConsentUris.add(uri)
                        }
                    } catch (se: SecurityException) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && se is android.app.RecoverableSecurityException) {
                            if (firstRecoverableSender == null) {
                                firstRecoverableSender = se.userAction.actionIntent.intentSender
                            }
                            if (uri.authority == "media") {
                                needsConsentUris.add(uri)
                            }
                        } else if (uri.authority == "media") {
                            needsConsentUris.add(uri)
                        }
                    } catch (_: Throwable) {}
                }
            }

            handler.post {
                parentDialog?.dismiss()
                if (needsConsentUris.isNotEmpty()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        runCatching {
                            val pi = android.provider.MediaStore.createDeleteRequest(contentResolver, needsConsentUris)
                            pendingDeleteAfterConsentCount = deletedCount + needsConsentUris.size
                            deleteVideoIntentSenderLauncher.launch(
                                androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build()
                            )
                        }.onFailure {
                            Toast.makeText(this, "削除確認ダイアログを開けませんでした", Toast.LENGTH_SHORT).show()
                        }
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && firstRecoverableSender != null) {
                        runCatching {
                            pendingDeleteAfterConsentCount = deletedCount + 1
                            deleteVideoIntentSenderLauncher.launch(
                                androidx.activity.result.IntentSenderRequest.Builder(firstRecoverableSender!!).build()
                            )
                        }.onFailure {
                            Toast.makeText(this, "削除権限の確認に失敗しました", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(this, "一部ファイルの削除権限がありませんでした", Toast.LENGTH_SHORT).show()
                        refreshSavedVideoStatus(force = true)
                    }
                    return@post
                }

                if (deletedCount > 0) {
                    Toast.makeText(
                        this,
                        if (deletedCount > 1) "${deletedCount}件の動画を削除しました" else "動画を削除しました",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshSavedVideoStatus(force = true) { updated ->
                        if (updated.matches.isNotEmpty()) {
                            showSavedVideoDetailsDialog(updated)
                        }
                    }
                } else {
                    Toast.makeText(this, "動画を削除できませんでした", Toast.LENGTH_SHORT).show()
                    refreshSavedVideoStatus(force = true)
                }
            }
        }.start()
    }

    private fun confirmDeleteSavedVideos(
        targets: List<SavedVideoMatch>,
        parentDialog: androidx.appcompat.app.AppCompatDialog?
    ) {
        if (targets.isEmpty()) return
        val first = targets.first()
        val msg = if (targets.size == 1) {
            val mb = String.format(Locale.US, "%.1fMB", first.sizeBytes.toDouble() / (1024.0 * 1024.0))
            "[${first.locationLabel}] ${first.displayName}\n尺: ${formatDurationCompact(first.durationMs)} / $mb"
        } else {
            val totalMb = targets.sumOf { it.sizeBytes }.toDouble() / (1024.0 * 1024.0)
            "短尺・テスト動画 ${targets.size}件（合計 ${String.format(Locale.US, "%.1fMB", totalMb)}）を端末から削除します。"
        }
        val body = TextView(this).apply {
            text = msg
            textSize = 13f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        AppleMusicSettingsUi.showPopup(
            context = this,
            title = if (targets.size == 1) "この動画を削除しますか？" else "短尺動画をまとめて削除しますか？",
            subtitle = "削除したファイルは元に戻せません",
            contentView = body,
            positiveLabel = "削除する",
            negativeLabel = "キャンセル",
            destructive = true,
            titleIcon = createSvgDrawable(SvgIcon.TRASH, AppleMusicSettingsUi.COLOR_ACCENT, sizeDp = 20),
            onPositive = { dlg ->
                dlg.dismiss()
                deleteSavedVideoMatches(targets, parentDialog)
            }
        )
    }

    private fun showSavedVideoDetailsDialog(result: SavedCheckResult) {
        var dlgRef: androidx.appcompat.app.AppCompatDialog? = null
        val group = AppleMusicSettingsUi.cardGroup(this)
        val pageDurText = if (result.pageDurationMs > 0L) formatDurationCompact(result.pageDurationMs) else "未取得（再生すると精度UP）"
        val headerRow = AppleMusicSettingsUi.actionRow(
            context = this,
            title = "現在のページ本編尺",
            subtitle = "判定対象タイトル: ${result.pageTitle.ifBlank { "(タイトルなし)" }}",
            trailingValue = pageDurText,
            accentColor = AppleMusicSettingsUi.COLOR_BLUE,
            showChevron = false
        ) {}
        AppleMusicSettingsUi.addCardRow(this, group, headerRow, showDivider = result.matches.isNotEmpty())

        val shortMatches = ArrayList<SavedVideoMatch>()
        result.matches.forEachIndexed { idx, m ->
            val mb = String.format(Locale.US, "%.1fMB", m.sizeBytes.toDouble() / (1024.0 * 1024.0))
            val itemStatus = classifySingleSavedVideo(m, result.pageDurationMs)
            val recState = getRecordedCompletionState(m.displayName)
            if (itemStatus == SavedCheckStatus.SAVED_PARTIAL) shortMatches.add(m)
            val pctStr = if (result.pageDurationMs > 1_000L && m.durationMs > 0L) {
                " (${((m.durationMs.toDouble() / result.pageDurationMs.toDouble()) * 100.0).toInt().coerceIn(0, 100)}%)"
            } else ""
            val tag = when (itemStatus) {
                SavedCheckStatus.SAVED_FULL -> if (result.pageDurationMs > 1_000L) "完全版$pctStr" else "完全版(完走済)"
                SavedCheckStatus.SAVED_UNVERIFIED -> "尺未確認"
                else -> when {
                    result.pageDurationMs > 1_000L -> "途中録画$pctStr"
                    recState == "MANUAL_STOP" -> "途中録画(手動停止)"
                    else -> "短尺/テスト?"
                }
            }
            val accent = when (itemStatus) {
                SavedCheckStatus.SAVED_FULL -> AppleMusicSettingsUi.COLOR_GREEN
                SavedCheckStatus.SAVED_UNVERIFIED -> AppleMusicSettingsUi.COLOR_BLUE
                else -> AppleMusicSettingsUi.COLOR_AMBER
            }

            val openVideo = {
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(m.uriStr), "video/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(intent)
                }.onFailure {
                    Toast.makeText(this, "再生アプリを開けませんでした", Toast.LENGTH_SHORT).show()
                }
                Unit
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(12), dp(11))
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setOnClickListener { openVideo() }
            }
            val titleTv = TextView(this).apply {
                text = "${formatDurationCompact(m.durationMs)} ($tag) / $mb"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextViewLeadingSvg(
                    this,
                    when (itemStatus) {
                        SavedCheckStatus.SAVED_FULL -> SvgIcon.CHECK_CIRCLE
                        SavedCheckStatus.SAVED_UNVERIFIED -> SvgIcon.FILM
                        else -> SvgIcon.ALERT_TRIANGLE
                    },
                    accent,
                    sizeDp = 16,
                    gapDp = 6
                )
            }
            val subTv = TextView(this).apply {
                text = "[${m.locationLabel}] ${m.displayName}"
                textSize = 11.5f
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            infoCol.addView(titleTv)
            infoCol.addView(subTv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) })
            row.addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })

            val playBtn = TextView(this).apply {
                text = "再生"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(accent)
                gravity = Gravity.CENTER
                background = pillBg(0x22FFFFFF, 9f, 0x33FFFFFF)
                setPadding(dp(9), dp(6), dp(9), dp(6))
                setTextViewLeadingSvg(this, SvgIcon.PLAY, accent, sizeDp = 12, gapDp = 4)
                setOnClickListener { openVideo() }
            }
            row.addView(playBtn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })

            val delBtn = TextView(this).apply {
                text = "削除"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xFFFF6B82.toInt())
                gravity = Gravity.CENTER
                background = pillBg(0x2BFA2D48, 9f, 0x77FA2D48)
                setPadding(dp(9), dp(6), dp(9), dp(6))
                setTextViewLeadingSvg(this, SvgIcon.TRASH, 0xFFFF6B82.toInt(), sizeDp = 12, gapDp = 4)
                setOnClickListener {
                    confirmDeleteSavedVideos(listOf(m), dlgRef)
                }
            }
            row.addView(delBtn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))

            val hasMoreBelow = (idx < result.matches.lastIndex) || (shortMatches.size >= 2)
            AppleMusicSettingsUi.addCardRow(this, group, row, showDivider = hasMoreBelow)
        }

        if (shortMatches.size >= 2) {
            val batchDelRow = AppleMusicSettingsUi.actionRow(
                context = this,
                title = "短尺・テスト動画をまとめて削除",
                subtitle = "${shortMatches.size}件のテスト録画を一括クリーンアップ",
                trailingValue = "一括削除",
                accentColor = AppleMusicSettingsUi.COLOR_ACCENT,
                showChevron = false,
                icon = createSvgDrawable(SvgIcon.TRASH, AppleMusicSettingsUi.COLOR_ACCENT, sizeDp = 18)
            ) {
                confirmDeleteSavedVideos(shortMatches.toList(), dlgRef)
            }
            AppleMusicSettingsUi.addCardRow(this, group, batchDelRow, showDivider = false)
        }

        val statusTitle = when (result.status) {
            SavedCheckStatus.SAVED_FULL -> "保存済み（完全版あり）"
            SavedCheckStatus.SAVED_UNVERIFIED -> "保存済み（本編尺が未確認）"
            SavedCheckStatus.SAVED_PARTIAL -> "途中録画・短尺のみ（本編未完走）"
            else -> "未保存"
        }
        val statusIcon = when (result.status) {
            SavedCheckStatus.SAVED_FULL -> createSvgDrawable(SvgIcon.CHECK_CIRCLE, AppleMusicSettingsUi.COLOR_GREEN, sizeDp = 20)
            SavedCheckStatus.SAVED_UNVERIFIED -> createSvgDrawable(SvgIcon.FILM, AppleMusicSettingsUi.COLOR_BLUE, sizeDp = 20)
            SavedCheckStatus.SAVED_PARTIAL -> createSvgDrawable(SvgIcon.ALERT_TRIANGLE, AppleMusicSettingsUi.COLOR_AMBER, sizeDp = 20)
            else -> createSvgDrawable(SvgIcon.CIRCLE_EMPTY, AppleMusicSettingsUi.COLOR_TEXT_SECONDARY, sizeDp = 20)
        }
        dlgRef = AppleMusicSettingsUi.showPopup(
            context = this,
            title = statusTitle,
            subtitle = "同じタイトルで保存されている動画を尺の長い順に表示しています（再生・削除可）",
            contentView = group,
            positiveLabel = "再チェック",
            negativeLabel = "閉じる",
            titleIcon = statusIcon,
            onPositive = { dlg ->
                dlg.dismiss()
                refreshSavedVideoStatus(force = true) { updated ->
                    showSavedVideoDetailsDialog(updated)
                }
            }
        )
    }

    private fun buildSavedStatusMenuItem(res: SavedCheckResult?): AppleMenuItem {
        val pageDur = res?.pageDurationMs ?: embeddedVideoDurationMs
        val pageDurSuffix = if (pageDur > 0L) " / 本編 ${formatDurationCompact(pageDur)}" else ""
        return when (res?.status) {
            SavedCheckStatus.SAVED_FULL -> {
                val best = res.matches.firstOrNull()
                val mb = if (best != null) String.format(Locale.US, "%.1fMB", best.sizeBytes.toDouble() / (1024.0 * 1024.0)) else ""
                AppleMenuItem(
                    title = "保存済み（完全版 ${formatDurationCompact(best?.durationMs ?: 0L)}）",
                    subtitle = "${res.matches.size}件一致 ($mb$pageDurSuffix) ・ タップで詳細＆再チェック",
                    badge = "SAVED",
                    accentColor = AppleMusicSettingsUi.COLOR_GREEN,
                    icon = createSvgDrawable(SvgIcon.CHECK_CIRCLE, AppleMusicSettingsUi.COLOR_GREEN, sizeDp = 18),
                    onClick = { showSavedVideoDetailsDialog(res) }
                )
            }
            SavedCheckStatus.SAVED_UNVERIFIED -> {
                val best = res.matches.firstOrNull()
                val mb = if (best != null) String.format(Locale.US, "%.1fMB", best.sizeBytes.toDouble() / (1024.0 * 1024.0)) else ""
                AppleMenuItem(
                    title = "保存済み（尺未確認 ${formatDurationCompact(best?.durationMs ?: 0L)}）",
                    subtitle = "本編尺が未取得のため完全版判定を保留中 ($mb) ・ 再生すると自動判定",
                    badge = "未確認",
                    accentColor = AppleMusicSettingsUi.COLOR_BLUE,
                    icon = createSvgDrawable(SvgIcon.FILM, AppleMusicSettingsUi.COLOR_BLUE, sizeDp = 18),
                    onClick = { showSavedVideoDetailsDialog(res) }
                )
            }
            SavedCheckStatus.SAVED_PARTIAL -> {
                val best = res.matches.firstOrNull()
                val pctSuffix = if (pageDur > 1_000L && best != null && best.durationMs > 0L) {
                    " / ${((best.durationMs.toDouble() / pageDur.toDouble()) * 100.0).toInt().coerceIn(0, 100)}%"
                } else ""
                AppleMenuItem(
                    title = "途中録画/短尺のみ（${formatDurationCompact(best?.durationMs ?: 0L)}$pctSuffix）",
                    subtitle = "本編が未完走の可能性があります (${res.matches.size}件$pageDurSuffix) ・ タップで詳細",
                    badge = "PARTIAL",
                    accentColor = AppleMusicSettingsUi.COLOR_AMBER,
                    icon = createSvgDrawable(SvgIcon.ALERT_TRIANGLE, AppleMusicSettingsUi.COLOR_AMBER, sizeDp = 18),
                    onClick = { showSavedVideoDetailsDialog(res) }
                )
            }
            SavedCheckStatus.NOT_SAVED -> {
                AppleMenuItem(
                    title = "未保存（この動画はまだ保存されていません）",
                    subtitle = "タイトル一致ファイルなし$pageDurSuffix ・ タップで再チェック",
                    badge = "NEW",
                    accentColor = AppleMusicSettingsUi.COLOR_TEXT_SECONDARY,
                    icon = createSvgDrawable(SvgIcon.CIRCLE_EMPTY, AppleMusicSettingsUi.COLOR_TEXT_SECONDARY, sizeDp = 18),
                    onClick = {
                        refreshSavedVideoStatus(force = true) { updated ->
                            showSavedVideoDetailsDialog(updated)
                        }
                    }
                )
            }
            else -> {
                AppleMenuItem(
                    title = "保存済みチェックを実行中...",
                    subtitle = "保存先と動画の尺を照合しています ・ タップで詳細",
                    badge = "CHECK",
                    accentColor = AppleMusicSettingsUi.COLOR_BLUE,
                    icon = createSvgDrawable(SvgIcon.SEARCH, AppleMusicSettingsUi.COLOR_BLUE, sizeDp = 18),
                    onClick = {
                        refreshSavedVideoStatus(force = true) { updated ->
                            showSavedVideoDetailsDialog(updated)
                        }
                    }
                )
            }
        }
    }

    /**
     * 埋め込み動画・音声強制抽出コマンド。
     */
    private fun runMediaExtractorCommand() {
        val js = """
            (function() {
                var results = [];
                var seen = {};
                function add(u, kind, detail) {
                    if (!u || typeof u !== 'string') return;
                    u = u.trim();
                    if (!u || seen[u]) return;
                    seen[u] = true;
                    results.push({ url: u, kind: kind, detail: detail || '' });
                }
                var maxDur = 0;
                document.querySelectorAll('video').forEach(function(v, idx) {
                    if (isFinite(v.duration) && v.duration > maxDur) maxDur = v.duration;
                    if (v.currentSrc) add(v.currentSrc, 'video', 'video#' + (idx+1) + ' currentSrc');
                    if (v.src) add(v.src, 'video', 'video#' + (idx+1) + ' src');
                    v.querySelectorAll('source').forEach(function(s) {
                        if (s.src) add(s.src, 'video', 'video#' + (idx+1) + ' source ' + (s.type || ''));
                    });
                });
                document.querySelectorAll('audio').forEach(function(a, idx) {
                    if (a.currentSrc) add(a.currentSrc, 'audio', 'audio#' + (idx+1) + ' currentSrc');
                    if (a.src) add(a.src, 'audio', 'audio#' + (idx+1) + ' src');
                    a.querySelectorAll('source').forEach(function(s) {
                        if (s.src) add(s.src, 'audio', 'audio#' + (idx+1) + ' source ' + (s.type || ''));
                    });
                });
                document.querySelectorAll('iframe').forEach(function(f, idx) {
                    var s = f.src || '';
                    if (s && /(youtube|youtu\.be|vimeo|nicovideo|bilibili|dailymotion|twitch|player|embed|video)/i.test(s)) {
                        add(s, 'iframe', '埋め込みプレーヤー iframe#' + (idx+1));
                    }
                });
                var metaV = document.querySelector('meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"]');
                if (metaV && metaV.content) add(metaV.content, 'meta-video', 'og:video');
                try {
                    if (window.performance && performance.getEntriesByType) {
                        performance.getEntriesByType('resource').forEach(function(r) {
                            var n = r.name || '';
                            if (/\.(mp4|m3u8|webm|mpd|mov|mp3|m4a)(\?|$)/i.test(n)) {
                                add(n, 'perf-media', 'PerformanceAPI検出');
                            }
                        });
                    }
                } catch (e) {}
                if (maxDur > 1 && window.LunarPageShield && window.LunarPageShield.onEmbeddedVideoDuration) {
                    window.LunarPageShield.onEmbeddedVideoDuration(maxDur);
                }
                return JSON.stringify(results);
            })();
        """.trimIndent()

        refreshSavedVideoStatus(force = true)
        webView.evaluateJavascript(js) { rawResult ->
            val combined = LinkedHashMap<String, DetectedMediaItem>()
            runCatching {
                val jsonText = JSONTokenerUnwrap(rawResult)
                val arr = JSONArray(jsonText)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val u = obj.optString("url").trim()
                    if (u.isEmpty()) continue
                    combined[u] = DetectedMediaItem(
                        url = u,
                        kind = obj.optString("kind", "media"),
                        source = "DOM",
                        detail = obj.optString("detail", "")
                    )
                }
            }
            sniffedMediaUrls.values.forEach { item ->
                if (!combined.containsKey(item.url)) {
                    combined[item.url] = item
                }
            }

            val items = combined.values.toList()
            val menuItems = mutableListOf<AppleMenuItem>()
            val curPreset = FocusDetoxStore.getRecordPreset(this)
            menuItems.add(buildSavedStatusMenuItem(lastSavedCheckResult))
            menuItems.add(
                AppleMenuItem(
                    title = "ワンタップ自動録画（おすすめ）",
                    subtitle = "${FocusDetoxStore.getRecordPresetLabel(curPreset)} / 無音・黒画面自動カット",
                    badge = "AUTO",
                    accentColor = AppleMusicSettingsUi.COLOR_ACCENT,
                    icon = createSvgDrawable(SvgIcon.REC_DOT, AppleMusicSettingsUi.COLOR_ACCENT, sizeDp = 18),
                    onClick = { startOneTapAutoVideoRecord() }
                )
            )
            menuItems.add(
                AppleMenuItem(
                    title = "録画品質プリセット切替",
                    subtitle = "現在: ${FocusDetoxStore.getRecordPresetLabel(curPreset)}",
                    badge = when (curPreset) {
                        FocusVideoRecordService.PRESET_HIGH -> "1080p"
                        FocusVideoRecordService.PRESET_ASMR -> "ASMR"
                        else -> "720p"
                    },
                    accentColor = AppleMusicSettingsUi.COLOR_GREEN,
                    icon = createSvgDrawable(SvgIcon.SLIDERS, AppleMusicSettingsUi.COLOR_GREEN, sizeDp = 18),
                    onClick = { showRecordPresetPickerDialog() }
                )
            )
            menuItems.add(
                AppleMenuItem(
                    title = "録画の保存先フォルダ設定",
                    subtitle = "現在: ${FocusDetoxStore.getRecordSaveFolderLabel(this)}（一時ファイルは自動削除）",
                    badge = "FOLDER",
                    accentColor = AppleMusicSettingsUi.COLOR_BLUE,
                    icon = createSvgDrawable(SvgIcon.FOLDER, AppleMusicSettingsUi.COLOR_BLUE, sizeDp = 18),
                    onClick = { showRecordFolderSettingsDialog() }
                )
            )
            menuItems.add(
                AppleMenuItem(
                    title = "録画エリアを手動調整して開始",
                    subtitle = "赤枠で動画領域や音量固定を手動指定",
                    badge = "MANUAL",
                    accentColor = AppleMusicSettingsUi.COLOR_BLUE,
                    icon = createSvgDrawable(SvgIcon.CROSSHAIR, AppleMusicSettingsUi.COLOR_BLUE, sizeDp = 18),
                    onClick = { startVideoRecordPicker() }
                )
            )
            items.forEach { item ->
                val isBlob = item.url.startsWith("blob:")
                val badge = if (isBlob) "BLOB" else item.source
                val badgeColor = when (item.source) {
                    "SW" -> AppleMusicSettingsUi.COLOR_GREEN
                    "NET" -> AppleMusicSettingsUi.COLOR_ACCENT
                    else -> AppleMusicSettingsUi.COLOR_BLUE
                }
                menuItems.add(
                    AppleMenuItem(
                        title = "${item.kind}${if (isBlob) " (ストリーム)" else ""}",
                        subtitle = item.url.take(78),
                        badge = badge,
                        accentColor = if (isBlob) AppleMusicSettingsUi.COLOR_AMBER else badgeColor,
                        onClick = { showMediaActionDialog(item) }
                    )
                )
            }
            AppleMusicSettingsUi.showMenuPopup(
                context = this,
                title = "メディア抽出・録画 (${items.size}件)",
                subtitle = "動画エリアを録画保存、または検出URLをダウンロード",
                items = menuItems,
                titleIcon = createSvgDrawable(SvgIcon.FILM, AppleMusicSettingsUi.COLOR_ACCENT, sizeDp = 20)
            )
        }
    }

    private fun showMediaActionDialog(item: DetectedMediaItem) {
        val isBlob = item.url.startsWith("blob:")
        val actions = mutableListOf<AppleMenuItem>()
        if (!isBlob && (item.url.startsWith("http://") || item.url.startsWith("https://"))) {
            val suggestedExt = when {
                item.kind.contains("動画") -> ".mp4"
                item.kind.contains("音声") -> ".mp3"
                else -> null
            }
            actions.add(
                AppleMenuItem(
                    title = "端末にダウンロード保存",
                    icon = createSvgDrawable(SvgIcon.DOWNLOAD, AppleMusicSettingsUi.COLOR_ACCENT, sizeDp = 18),
                    subtitle = if (item.referer.isNotBlank()) {
                        "Downloads へ Cookie・Referer 付きで保存"
                    } else {
                        "Downloads フォルダへ Cookie 付きで保存"
                    },
                    accentColor = AppleMusicSettingsUi.COLOR_ACCENT,
                    onClick = {
                        enqueueDownload(
                            url = item.url,
                            userAgent = webView.settings.userAgentString,
                            contentDisposition = null,
                            mimeType = if (suggestedExt == ".mp4") "video/mp4" else null,
                            refererOverride = item.referer,
                            originOverride = item.origin,
                            suggestedExt = suggestedExt
                        )
                    }
                )
            )
        }
        actions.add(
            AppleMenuItem(
                title = "📋 メディアURLをコピー",
                subtitle = "クリップボードへコピー",
                onClick = { copyText("メディアURL", item.url) }
            )
        )
        if (!isBlob && (item.url.startsWith("http://") || item.url.startsWith("https://"))) {
            actions.add(
                AppleMenuItem(
                    title = "🌐 このURLをブラウザで直接開く",
                    subtitle = "プレーヤー単体で読み込み",
                    onClick = { navigateToUrl(item.url) }
                )
            )
        }

        AppleMusicSettingsUi.showMenuPopup(
            context = this,
            title = item.kind,
            subtitle = item.url.take(100),
            items = actions
        )
    }

    private fun enqueueDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        refererOverride: String? = null,
        originOverride: String? = null,
        suggestedExt: String? = null
    ) {
        runCatching {
            val req = DownloadManager.Request(Uri.parse(url))
            val cookies = CookieManager.getInstance().getCookie(url)
            if (!cookies.isNullOrBlank()) {
                req.addRequestHeader("Cookie", cookies)
            }
            if (!userAgent.isNullOrBlank()) {
                req.addRequestHeader("User-Agent", userAgent)
            }
            val effectiveReferer = refererOverride?.takeIf { it.isNotBlank() } ?: webView.url
            if (!effectiveReferer.isNullOrBlank()) {
                req.addRequestHeader("Referer", effectiveReferer)
            }
            if (!originOverride.isNullOrBlank()) {
                req.addRequestHeader("Origin", originOverride)
            }
            var fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                .ifBlank { "lunar_media_${System.currentTimeMillis()}" }
            if (!suggestedExt.isNullOrBlank()) {
                val lowName = fileName.lowercase(Locale.US)
                val hasMediaExt = listOf(".mp4", ".webm", ".mov", ".m3u8", ".mpd", ".mp3", ".m4a", ".ogg", ".wav")
                    .any { lowName.endsWith(it) }
                if (!hasMediaExt) {
                    fileName = fileName.removeSuffix(".bin") + suggestedExt
                }
            }
            req.setTitle(fileName)
            req.setDescription("Lunar Browserからダウンロード")
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            Toast.makeText(this, "ダウンロードを開始しました: $fileName", Toast.LENGTH_LONG).show()
        }.onFailure { err ->
            Toast.makeText(this, "ダウンロード開始に失敗: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showRunJsDialog() {
        val input = AppleMusicSettingsUi.inputField(
            context = this,
            hint = "例: document.title や document.querySelectorAll('img').length",
            initialText = "",
            singleLine = false,
            minLines = 4
        ).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
        }
        AppleMusicSettingsUi.showPopup(
            context = this,
            title = "🧩 JavaScript コマンド実行",
            subtitle = "現在表示中のページ上で任意のJSを実行します",
            contentView = input,
            positiveLabel = "実行",
            negativeLabel = "キャンセル",
            onPositive = {
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.isNotEmpty()) {
                    webView.evaluateJavascript(code) { res ->
                        val text = res ?: "null"
                        AppleMusicSettingsUi.showPopup(
                            context = this,
                            title = "実行結果",
                            contentView = TextView(this).apply {
                                this.text = text.take(2000)
                                textSize = 13f
                                typeface = Typeface.MONOSPACE
                                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
                                setTextIsSelectable(true)
                            },
                            positiveLabel = "コピー",
                            negativeLabel = "閉じる",
                            onPositive = { copyText("JS結果", text) }
                        )
                    }
                }
            }
        )
    }

    private fun runExtractLinksCommand() {
        val js = """
            (function() {
                var out = [];
                var seen = {};
                document.querySelectorAll('a[href]').forEach(function(a) {
                    var h = a.href || '';
                    if (!h || !/^https?:\/\//i.test(h) || seen[h]) return;
                    seen[h] = true;
                    var t = (a.innerText || a.title || h).replace(/\s+/g, ' ').trim();
                    out.push({ title: t.slice(0, 60) || h, url: h });
                });
                return JSON.stringify(out.slice(0, 80));
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { raw ->
            val links = mutableListOf<Pair<String, String>>()
            runCatching {
                val arr = JSONArray(JSONTokenerUnwrap(raw))
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("url")
                    if (u.isNotEmpty()) links.add(o.optString("title", u) to u)
                }
            }
            if (links.isEmpty()) {
                Toast.makeText(this, "ページ内にリンクが見つかりませんでした", Toast.LENGTH_SHORT).show()
                return@evaluateJavascript
            }
            val menuItems = links.map { (title, url) ->
                AppleMenuItem(
                    title = title,
                    subtitle = url.take(78),
                    onClick = { navigateToUrl(url) }
                )
            }
            AppleMusicSettingsUi.showMenuPopup(
                context = this,
                title = "🔗 ページ内リンク (${links.size}件)",
                subtitle = "タップするとそのURLへ移動します",
                items = menuItems
            )
        }
    }

    private fun JSONTokenerUnwrap(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return "[]"
        return runCatching {
            if (raw.startsWith("\"") && raw.endsWith("\"")) {
                JSONObject("{\"v\":$raw}").getString("v")
            } else {
                raw
            }
        }.getOrDefault("[]")
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "${label}をコピーしました", Toast.LENGTH_SHORT).show()
    }

    private fun showManualAddWhitelistDialog() {
        if (FocusDetoxStore.isDetoxActive(this)) {
            Toast.makeText(this, "デトックス中は許可URLを追加できません", Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        box.addView(TextView(this).apply {
            text = "URL（例: google.com / https://example.com）"
            textSize = 12f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setPadding(dp(2), 0, 0, dp(6))
        })
        val urlInput = AppleMusicSettingsUi.inputField(
            context = this,
            hint = "https://google.com",
            initialText = "",
            singleLine = true,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        box.addView(urlInput)

        box.addView(TextView(this).apply {
            text = "表示名（空欄なら自動設定）"
            textSize = 12f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setPadding(dp(2), dp(12), 0, dp(6))
        })
        val titleInput = AppleMusicSettingsUi.inputField(
            context = this,
            hint = "例: Google",
            initialText = "",
            singleLine = true
        )
        box.addView(titleInput)

        AppleMusicSettingsUi.showPopup(
            context = this,
            title = "＋ ホワイトリストへURL追加",
            subtitle = "追加したドメインから派生するURLも自動的に許可されます",
            contentView = box,
            positiveLabel = "追加",
            negativeLabel = "キャンセル",
            onPositive = {
                var u = urlInput.text?.toString()?.trim().orEmpty()
                if (u.isEmpty()) return@showPopup
                if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
                    u = "https://$u"
                }
                val host = runCatching { Uri.parse(u).host }.getOrNull().orEmpty()
                val t = titleInput.text?.toString()?.trim().orEmpty().ifEmpty { host.ifEmpty { u } }
                FocusDetoxStore.addWhitelistEntry(
                    this,
                    FocusWhitelistEntry(title = t, url = u, matchMode = FocusWhitelistEntry.MATCH_DOMAIN)
                )
                updateDrawerDynamicViews()
                Toast.makeText(this, "★ 追加しました: $t（派生URL自動許可）", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun showDeleteWhitelistDialog(entries: List<FocusWhitelistEntry>) {
        if (FocusDetoxStore.isDetoxActive(this)) {
            Toast.makeText(this, "デトックス中は許可URLを削除できません", Toast.LENGTH_SHORT).show()
            return
        }
        val items = entries.map { e ->
            AppleMenuItem(
                title = "削除: ${e.title}",
                subtitle = e.url.take(78),
                destructive = true,
                onClick = {
                    FocusDetoxStore.removeWhitelistEntry(this, e.url)
                    updateDrawerDynamicViews()
                    Toast.makeText(this, "削除しました: ${e.title}", Toast.LENGTH_SHORT).show()
                }
            )
        }
        AppleMusicSettingsUi.showMenuPopup(
            context = this,
            title = "🗑️ 登録URLを削除",
            subtitle = "削除するURLを選択してください",
            items = items
        )
    }

    private fun buildAppIconRow(
        icon: android.graphics.drawable.Drawable?,
        title: String,
        subtitle: String,
        trailingValue: String,
        trailingColor: Int,
        showChevron: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        val iconBox = FrameLayout(this).apply {
            background = pillBg(AppleMusicSettingsUi.COLOR_BG_ALT, 10f, AppleMusicSettingsUi.COLOR_BORDER)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                marginEnd = dp(12)
            }
        }
        if (icon != null) {
            iconBox.addView(ImageView(this).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(3), dp(3), dp(3), dp(3))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            })
        } else {
            iconBox.addView(TextView(this).apply {
                text = "📱"
                textSize = 18f
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            })
        }
        row.addView(iconBox)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            textSize = 11f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_TERTIARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(textCol)

        row.addView(TextView(this).apply {
            text = trailingValue
            textSize = 12f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(trailingColor)
        })

        if (showChevron) {
            row.addView(TextView(this).apply {
                text = "›"
                textSize = 16f
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_TERTIARY)
                setPadding(dp(6), 0, 0, 0)
            })
        }
        return row
    }

    private fun showAllowedAppsDialog() {
        val detoxActive = FocusDetoxStore.isDetoxActive(this)
        val apps = FocusDetoxStore.getAllowedApps(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (apps.isEmpty()) {
            container.addView(TextView(this).apply {
                text = if (detoxActive) {
                    "ホワイトリストにアプリが登録されていません。"
                } else {
                    "まだ許可アプリが登録されていません。\n下の「＋ アプリを追加・管理」からデトックス中に開きたいアプリを選んでください。"
                }
                textSize = 13.5f
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                setPadding(dp(4), dp(8), dp(4), dp(8))
            })
            AppleMusicSettingsUi.showPopup(
                context = this,
                title = "📱 許可アプリ（ホワイトリスト）",
                subtitle = if (detoxActive) "デトックス中は変更できません" else "デトックス中でもこのUIから開けます",
                contentView = container,
                positiveLabel = if (detoxActive) null else "＋ アプリを追加・管理",
                negativeLabel = "閉じる",
                onPositive = if (detoxActive) null else { _ -> showAppWhitelistManagerDialog() }
            )
            return
        }

        val group = AppleMusicSettingsUi.cardGroup(this)
        var dialogRef: androidx.appcompat.app.AppCompatDialog? = null

        apps.forEachIndexed { idx, app ->
            val icon = runCatching { packageManager.getApplicationIcon(app.packageName) }.getOrNull()
            val row = buildAppIconRow(
                icon = icon,
                title = app.label,
                subtitle = app.packageName,
                trailingValue = "開く",
                trailingColor = AppleMusicSettingsUi.COLOR_ACCENT,
                showChevron = true
            ) {
                dialogRef?.dismiss()
                launchAllowedApp(app.packageName, app.label)
            }
            AppleMusicSettingsUi.addCardRow(this, group, row, showDivider = idx < apps.lastIndex)
        }
        container.addView(group)

        dialogRef = AppleMusicSettingsUi.showPopup(
            context = this,
            title = "📱 許可アプリ (${apps.size}件)",
            subtitle = if (detoxActive) "タップして起動（デトックス中は編集不可）" else "タップして起動／下で追加・解除",
            contentView = container,
            positiveLabel = if (detoxActive) null else "＋ 追加・解除",
            negativeLabel = "閉じる",
            onPositive = if (detoxActive) null else { _ -> showAppWhitelistManagerDialog() }
        )
    }

    private fun launchAllowedApp(pkg: String, label: String) {
        val launchIntent = runCatching { packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
        if (launchIntent == null) {
            Toast.makeText(this, "アプリを起動できませんでした: $label", Toast.LENGTH_SHORT).show()
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(launchIntent) }
            .onFailure {
                Toast.makeText(this, "起動エラー: $label", Toast.LENGTH_SHORT).show()
            }
    }

    private fun showAppWhitelistManagerDialog() {
        if (FocusDetoxStore.isDetoxActive(this)) {
            Toast.makeText(this, "デトックス中は許可アプリを編集できません", Toast.LENGTH_SHORT).show()
            return
        }
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val installed = runCatching {
            pm.queryIntentActivities(mainIntent, 0)
                .mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                    if (pkg.isEmpty() || pkg == packageName) return@mapNotNull null
                    val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault(pkg)
                    FocusAllowedApp(pkg, label.ifEmpty { pkg })
                }
                .distinctBy { it.packageName.lowercase(Locale.US) }
                .sortedBy { it.label.lowercase(Locale.US) }
        }.getOrDefault(emptyList())

        val iconCache = HashMap<String, android.graphics.drawable.Drawable?>()
        val selectedSet = FocusDetoxStore.getAllowedApps(this)
            .map { it.packageName.lowercase(Locale.US) }
            .toMutableSet()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val searchInput = EditText(this).apply {
            hint = "アプリ名・パッケージ名で検索..."
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            setHintTextColor(AppleMusicSettingsUi.COLOR_TEXT_TERTIARY)
            textSize = 13.5f
            isSingleLine = true
            background = pillBg(AppleMusicSettingsUi.COLOR_CARD, 10f, AppleMusicSettingsUi.COLOR_BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(searchInput)

        val listHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(listHolder)

        fun renderList(query: String) {
            listHolder.removeAllViews()
            val q = query.trim().lowercase(Locale.US)
            val filtered = if (q.isEmpty()) installed else installed.filter {
                it.label.lowercase(Locale.US).contains(q) ||
                    it.packageName.lowercase(Locale.US).contains(q)
            }
            val group = AppleMusicSettingsUi.cardGroup(this)
            if (filtered.isEmpty()) {
                listHolder.addView(TextView(this).apply {
                    text = "該当するアプリが見つかりません"
                    textSize = 13f
                    setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                    setPadding(dp(8), dp(12), dp(8), dp(12))
                })
                return
            }
            val visible = filtered.take(120)
            visible.forEachIndexed { idx, app ->
                val isChecked = app.packageName.lowercase(Locale.US) in selectedSet
                val icon = iconCache.getOrPut(app.packageName) {
                    runCatching { pm.getApplicationIcon(app.packageName) }.getOrNull()
                }
                val row = buildAppIconRow(
                    icon = icon,
                    title = app.label,
                    subtitle = app.packageName,
                    trailingValue = if (isChecked) "✅ 許可中" else "追加",
                    trailingColor = if (isChecked) AppleMusicSettingsUi.COLOR_GREEN else AppleMusicSettingsUi.COLOR_TEXT_SECONDARY,
                    showChevron = false
                ) {
                    val nowAllowed = FocusDetoxStore.toggleAllowedApp(this, app)
                    if (nowAllowed) {
                        selectedSet.add(app.packageName.lowercase(Locale.US))
                    } else {
                        selectedSet.remove(app.packageName.lowercase(Locale.US))
                    }
                    updateDetoxUi()
                    renderList(searchInput.text?.toString().orEmpty())
                }
                AppleMusicSettingsUi.addCardRow(this, group, row, showDivider = idx < visible.lastIndex)
            }
            listHolder.addView(group)
        }

        renderList("")
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        AppleMusicSettingsUi.showPopup(
            context = this,
            title = "📱 許可アプリを選択",
            subtitle = "タップで許可／解除を即時切り替え（Drive自動同期対応）",
            contentView = root,
            positiveLabel = "完了",
            neutralLabel = "☁️ Drive同期",
            negativeLabel = null,
            onNeutral = { dlg ->
                dlg.dismiss()
                triggerCloudSync(force = true, showToast = true) { res ->
                    if (res.ok) {
                        showAppWhitelistManagerDialog()
                    }
                }
            }
        )
    }

    private fun showWhitelistPickerDialog() {
        if (FocusDetoxStore.isDetoxActive(this)) {
            Toast.makeText(this, "デトックス中はURLリストを操作できません", Toast.LENGTH_SHORT).show()
            return
        }
        val entries = FocusDetoxStore.getWhitelist(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (entries.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "まだURLが登録されていません。\n下の「＋ 手入力追加」またはサイドバーの「＋ 今のページを追加」から追加できます。"
                textSize = 13.5f
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                setPadding(dp(4), dp(8), dp(4), dp(8))
            })
            AppleMusicSettingsUi.showPopup(
                context = this,
                title = "★ ブックマーク／デトックス許可URL",
                subtitle = "登録したドメインから派生するURLも自動で許可されます（Drive自動同期対応）",
                contentView = container,
                positiveLabel = "＋ 手入力追加",
                neutralLabel = "☁️ Drive同期",
                negativeLabel = "閉じる",
                onNeutral = { dlg ->
                    dlg.dismiss()
                    triggerCloudSync(force = true, showToast = true) { res ->
                        if (res.ok && res.urlCount > 0) {
                            showWhitelistPickerDialog()
                        }
                    }
                },
                onPositive = { showManualAddWhitelistDialog() }
            )
            return
        }

        val group = AppleMusicSettingsUi.cardGroup(this)
        var dialogRef: androidx.appcompat.app.AppCompatDialog? = null

        entries.forEachIndexed { idx, e ->
            val modeLabel = when (FocusWhitelistEntry.normalizeMode(e.matchMode)) {
                FocusWhitelistEntry.MATCH_EXACT -> "完全一致"
                FocusWhitelistEntry.MATCH_PREFIX -> "配下パス"
                else -> "派生OK"
            }
            val row = AppleMusicSettingsUi.actionRow(
                context = this,
                title = "★ ${e.title}",
                subtitle = e.url.take(66),
                trailingValue = modeLabel,
                accentColor = AppleMusicSettingsUi.COLOR_TEXT_PRIMARY,
                showChevron = true
            ) {
                dialogRef?.dismiss()
                navigateToUrl(e.url)
            }
            AppleMusicSettingsUi.addCardRow(this, group, row, showDivider = true)
        }
        val syncRow = AppleMusicSettingsUi.actionRow(
            context = this,
            title = "☁️ Google Drive と今すぐ同期",
            subtitle = "他端末のホワイトリストURL・許可アプリ・ホームURLと統合",
            trailingValue = "同期",
            accentColor = AppleMusicSettingsUi.COLOR_ACCENT,
            showChevron = false
        ) {
            dialogRef?.dismiss()
            triggerCloudSync(force = true, showToast = true) { res ->
                if (res.ok && res.changedLocal) {
                    showWhitelistPickerDialog()
                }
            }
        }
        AppleMusicSettingsUi.addCardRow(this, group, syncRow, showDivider = false)
        container.addView(group)

        dialogRef = AppleMusicSettingsUi.showPopup(
            context = this,
            title = "★ ブックマーク／許可URL (${entries.size}件)",
            subtitle = "タップして移動（ドメイン派生URLは自動許可・Drive自動同期）",
            contentView = container,
            positiveLabel = "＋ 手入力追加",
            neutralLabel = "🗑️ 削除",
            negativeLabel = "閉じる",
            onNeutral = { dlg ->
                dlg.dismiss()
                showDeleteWhitelistDialog(entries)
            },
            onPositive = { showManualAddWhitelistDialog() }
        )
    }
}
