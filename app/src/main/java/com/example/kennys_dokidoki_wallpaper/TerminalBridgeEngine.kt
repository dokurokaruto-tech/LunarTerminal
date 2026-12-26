package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.os.Environment
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Terminal Storage Bridge のパス検証・カテゴリ分類・JSON パースを担う純粋ポリシー。
 * Android フレームワークに依存せず単体テスト可能。
 */
internal object TerminalBridgePolicy {

    const val MAX_INDEX_SINGLE_BYTES = 8 * 1024 * 1024 // 8MB 超なら 9MB 未満チャンクへ自動分割
    const val DEFAULT_CHUNK_MB = 9.0
    const val DUPLICATE_MIN_BYTES = 1024L * 1024L // 1MB 以上を重複候補の対象
    const val TRASH_DIR_NAME = ".lunarterminal-trash"

    private val BLOCKED_PREFIXES = listOf(
        "android/data",
        "android/obb",
        "android/media",
        ".lunarterminal-trash",
        ".git"
    )

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "dng", "avif")
    private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp", "ts")
    private val AUDIO_EXTS = setOf("mp3", "ogg", "flac", "wav", "m4a", "aac", "opus", "wma")
    private val DOC_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "json", "xml", "epub")
    private val ARCHIVE_EXTS = setOf("zip", "7z", "rar", "tar", "gz", "bz2", "xz")
    private val APK_EXTS = setOf("apk", "apks", "xapk", "aab")

    fun classifyCategory(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            in IMAGE_EXTS -> "Images"
            in VIDEO_EXTS -> "Video"
            in AUDIO_EXTS -> "Audio"
            in DOC_EXTS -> "Documents"
            in ARCHIVE_EXTS -> "Archives"
            in APK_EXTS -> "Apps"
            else -> "Other"
        }
    }

    fun isImageFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in IMAGE_EXTS
    }

    fun normalizeRelativePath(rawPath: String): String? {
        val cleaned = rawPath.trim()
            .replace('\\', '/')
            .removePrefix("/storage/emulated/0/")
            .removePrefix("/sdcard/")
            .trimStart('/')
        if (cleaned.isBlank()) return null
        val segments = cleaned.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) return null
        val normalized = segments.joinToString("/")
        val lower = normalized.lowercase(Locale.US)
        if (BLOCKED_PREFIXES.any { lower == it || lower.startsWith("$it/") }) {
            return null
        }
        return normalized
    }

    fun resolveSafeFile(storageRoot: File, rawRelativePath: String): File? {
        val rel = normalizeRelativePath(rawRelativePath) ?: return null
        return try {
            val rootCanonical = storageRoot.canonicalFile
            val target = File(rootCanonical, rel).canonicalFile
            val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separator
            if (target.path.startsWith(rootPrefix)) target else null
        } catch (_: Exception) {
            null
        }
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L * 1024L ->
                String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L ->
                String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L ->
                String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun parseCleanupPlan(jsonText: String): TerminalCleanupPlan {
        val root = JSONObject(jsonText)
        val planId = root.optString("planId", "").ifBlank {
            "plan_${System.currentTimeMillis()}"
        }
        val title = root.optString("title", "クリーンアップ提案")
        val note = root.optString("note", "")
        val createdAtMs = root.optLong("createdAtMs", System.currentTimeMillis())
        val itemsArr = root.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<TerminalCleanupItem>()
        for (i in 0 until itemsArr.length()) {
            val obj = itemsArr.optJSONObject(i) ?: continue
            val rawPath = obj.optString("path", "")
            val safePath = normalizeRelativePath(rawPath) ?: continue
            items.add(
                TerminalCleanupItem(
                    relativePath = safePath,
                    reason = obj.optString("reason", "整理候補"),
                    sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                    category = obj.optString("category", classifyCategory(safePath))
                )
            )
        }
        return TerminalCleanupPlan(
            planId = planId,
            title = title,
            note = note,
            createdAtMs = createdAtMs,
            items = items
        )
    }

    fun parseInspectRequest(jsonText: String): TerminalInspectRequest {
        val root = JSONObject(jsonText)
        val requestId = root.optString("requestId", "").ifBlank {
            "inspect_${System.currentTimeMillis()}"
        }
        val itemsArr = root.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<TerminalInspectItem>()
        for (i in 0 until itemsArr.length()) {
            val obj = itemsArr.optJSONObject(i) ?: continue
            val safePath = normalizeRelativePath(obj.optString("path", "")) ?: continue
            val mode = obj.optString("mode", "auto").lowercase(Locale.US)
            items.add(
                TerminalInspectItem(
                    relativePath = safePath,
                    mode = mode,
                    maxSide = obj.optInt("maxSide", 1024).coerceIn(256, 2048)
                )
            )
        }
        return TerminalInspectRequest(requestId = requestId, items = items)
    }
}

data class TerminalStorageOverview(
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long,
    val lunarAppFilesBytes: Long,
    val lunarAppCacheBytes: Long,
    val lunarExternalFilesBytes: Long,
    val trashCount: Int,
    val trashBytes: Long
) {
    val usedPercent: Int
        get() = if (totalBytes <= 0L) 0 else ((usedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)

    val lunarTotalBytes: Long
        get() = lunarAppFilesBytes + lunarAppCacheBytes + lunarExternalFilesBytes
}

data class TerminalScanUploadResult(
    val scannedFiles: Int,
    val scannedDirs: Int,
    val totalScannedBytes: Long,
    val duplicateGroupCount: Int,
    val uploadedParts: Int,
    val drivePathLabel: String,
    val copyMessage: String
)

data class TerminalCleanupItem(
    val relativePath: String,
    val reason: String,
    val sizeBytes: Long,
    val category: String
)

data class TerminalCleanupPlan(
    val planId: String,
    val title: String,
    val note: String,
    val createdAtMs: Long,
    val items: List<TerminalCleanupItem>
)

data class TerminalInspectItem(
    val relativePath: String,
    val mode: String,
    val maxSide: Int
)

data class TerminalInspectRequest(
    val requestId: String,
    val items: List<TerminalInspectItem>
)

data class TerminalInboxStatus(
    val cleanupPlan: TerminalCleanupPlan?,
    val cleanupPlanFileId: String?,
    val inspectRequest: TerminalInspectRequest?,
    val inspectRequestFileId: String?
)

data class TerminalTrashItem(
    val id: String,
    val originalRelativePath: String,
    val trashedFileName: String,
    val sizeBytes: Long,
    val trashedAtMs: Long,
    val reason: String
)

data class TerminalCleanupApplyResult(
    val movedCount: Int,
    val skippedCount: Int,
    val reclaimedBytes: Long
)

data class TerminalInspectFulfillResult(
    val uploadedCount: Int,
    val skippedCount: Int,
    val copyMessage: String
)

data class RemovableVolumeInfo(
    val root: File,
    val uuid: String,
    val description: String,
    val state: String,
    val isMountedWritable: Boolean
)

data class ResolvedStorageFile(
    val root: File,
    val file: File,
    val relativePath: String,
    val storageLabel: String,
    val displayPath: String
)

data class TerminalFileOpOutcome(
    val ok: Boolean,
    val skipped: Boolean = false,
    val detail: String = "",
    val timestampPreserved: Boolean = false
)

data class VisualLibraryRegisterItem(
    val localFile: File,
    val tags: Set<String> = emptySet(),
    val description: String? = null,
    val driveFileName: String? = null,
    val driveFileId: String? = null
)

internal object TerminalBridgePrefs {
    private const val PREF_NAME = "lunar_terminal_bridge_prefs"
    private const val KEY_ENABLED = "bridge_enabled"
    private const val KEY_LAST_SCAN_MS = "last_scan_ms"
    private const val KEY_LAST_SCAN_SUMMARY = "last_scan_summary"
    private const val KEY_LIVE_PUBLIC_URL = "live_public_url"
    private const val KEY_LIVE_BIND_ALL = "live_bind_all"
    private const val KEY_LIVE_READ_ONLY = "live_read_only"
    private const val KEY_LAST_LIVE_CMD_ID = "last_live_cmd_id"

    fun isBridgeEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setBridgeEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun getLastScanTimeMs(context: Context): Long =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_SCAN_MS, 0L)

    fun getLastScanSummary(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SCAN_SUMMARY, "") ?: ""

    fun saveLastScan(context: Context, timeMs: Long, summary: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SCAN_MS, timeMs)
            .putString(KEY_LAST_SCAN_SUMMARY, summary)
            .apply()
    }

    fun getPublicUrl(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LIVE_PUBLIC_URL, "") ?: ""

    fun setPublicUrl(context: Context, url: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LIVE_PUBLIC_URL, url.trim())
            .apply()
    }

    fun isBindAllInterfaces(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_BIND_ALL, true)

    fun setBindAllInterfaces(context: Context, bindAll: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LIVE_BIND_ALL, bindAll)
            .apply()
    }

    fun isLiveReadOnly(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_READ_ONLY, true)

    fun setLiveReadOnly(context: Context, readOnly: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LIVE_READ_ONLY, readOnly)
            .apply()
    }

    fun getLastLiveCmdId(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_LIVE_CMD_ID, "") ?: ""

    fun setLastLiveCmdId(context: Context, cmdId: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_LIVE_CMD_ID, cmdId)
            .apply()
    }
}

/**
 * LunarTerminal の「Terminal（データ受け渡し飛行場）」中核エンジン。
 *
 * Google Drive 配下の構成:
 * - My digital record/terminal/index/     … スマホの軽量ストレージ索引 (storage_index.json / 9MB分割)
 * - My digital record/terminal/inbox/     … Gemini からのリクエスト (cleanup_plan.json / inspect_request.json)
 * - My digital record/terminal/outbox/    … 実行結果・サムネイル・分割ファイル返却先
 */
internal object TerminalBridgeEngine {

    private const val MAX_SCAN_FILES = 80_000
    private const val MAX_LARGEST_FILES = 200
    private const val MAX_TEXT_INSPECT_BYTES = 64 * 1024

    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

    fun storageRoot(): File = Environment.getExternalStorageDirectory()

    private const val VOLUME_CACHE_TTL_MS = 5_000L
    private const val MIN_FREE_HEADROOM_BYTES = 16L * 1024L * 1024L
    private const val FAT32_MAX_FILE_BYTES = (4L * 1024L * 1024L * 1024L) - 1L
    private const val TEMP_FILE_PREFIX = ".lt_tmp_"

    @Volatile
    private var cachedVolumes: List<RemovableVolumeInfo>? = null

    @Volatile
    private var cachedVolumesAtMs: Long = 0L

    fun invalidateVolumeCache() {
        cachedVolumes = null
        cachedVolumesAtMs = 0L
    }

    /**
     * Android 11+ 公式 API（StorageManager.storageVolumes / StorageVolume.directory）を優先し、
     * マウント済みリムーバブルボリュームを一覧検出する（5秒キャッシュ付き）。
     * SD カードを USB-OTG より優先して先頭に並べる。
     */
    fun detectRemovableVolumes(context: Context, forceRefresh: Boolean = false): List<RemovableVolumeInfo> {
        val now = System.currentTimeMillis()
        val cached = cachedVolumes
        if (!forceRefresh && cached != null && (now - cachedVolumesAtMs) < VOLUME_CACHE_TTL_MS) {
            return cached
        }

        val app = context.applicationContext
        val primaryCanon = runCatching { Environment.getExternalStorageDirectory().canonicalPath }.getOrNull()
        val primaryAbs = runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull()
        val found = LinkedHashMap<String, RemovableVolumeInfo>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sm = runCatching { app.getSystemService(StorageManager::class.java) }.getOrNull()
            val volumes = runCatching { sm?.storageVolumes }.getOrNull().orEmpty()
            for (vol in volumes) {
                if (vol.isPrimary || !vol.isRemovable) continue
                val dir = runCatching { vol.directory }.getOrNull() ?: continue
                val state = runCatching { vol.state }.getOrDefault(Environment.MEDIA_UNKNOWN)
                if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
                if (canon == primaryCanon || dir.absolutePath == primaryAbs) continue
                if (!dir.isDirectory || !dir.canRead()) continue
                val desc = runCatching { vol.getDescription(app) }.getOrDefault("Removable Storage")
                val uuid = runCatching { vol.uuid.orEmpty() }.getOrDefault(dir.name)
                found[canon] = RemovableVolumeInfo(
                    root = dir,
                    uuid = uuid,
                    description = desc,
                    state = state,
                    isMountedWritable = (state == Environment.MEDIA_MOUNTED)
                )
            }
        }

        // フォールバック: API 30 未満または StorageManager で取れなかった環境向け
        if (found.isEmpty()) {
            val dirs = runCatching { app.getExternalFilesDirs(null) }.getOrNull().orEmpty()
            for (dir in dirs) {
                if (dir == null) continue
                val fullPath = dir.absolutePath
                val markerIdx = fullPath.indexOf("/Android/data/")
                if (markerIdx <= 0) continue
                val rootPath = fullPath.substring(0, markerIdx)
                val rootFile = File(rootPath)
                val canon = runCatching { rootFile.canonicalPath }.getOrDefault(rootPath)
                if (canon == primaryCanon || rootPath == primaryAbs || canon == primaryAbs) continue
                if (!rootFile.isDirectory || !rootFile.canRead()) continue
                val state = runCatching { Environment.getExternalStorageState(rootFile) }.getOrDefault(Environment.MEDIA_MOUNTED)
                if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                found[canon] = RemovableVolumeInfo(
                    root = rootFile,
                    uuid = rootFile.name,
                    description = "SD Card",
                    state = state,
                    isMountedWritable = (state == Environment.MEDIA_MOUNTED)
                )
            }
        }

        // SD カード優先ソート: MyDigitalRecord があるボリューム > 名称に SD を含む > 書き込み可能 > その他
        val sorted = found.values.sortedWith(
            compareByDescending<RemovableVolumeInfo> { File(it.root, "MyDigitalRecord").isDirectory }
                .thenByDescending {
                    val d = it.description.lowercase(Locale.US)
                    d.contains("sd") && !d.contains("usb")
                }
                .thenByDescending { it.isMountedWritable }
        )

        cachedVolumes = sorted
        cachedVolumesAtMs = now
        return sorted
    }

    fun primarySdVolume(context: Context, forceRefresh: Boolean = false): RemovableVolumeInfo? =
        detectRemovableVolumes(context, forceRefresh).firstOrNull()

    fun sdCardRoot(context: Context): File? = primarySdVolume(context)?.root

    /**
     * exFAT / FAT32 の命名制約（禁止文字・制御文字・末尾スペース/ドット・255文字上限）に沿って
     * 安全なファイル名へサニタイズする。
     */
    fun sanitizeStorageFileName(rawName: String, fallback: String = "file"): String {
        val cleaned = rawName
            .replace(Regex("[\\u0000-\\u001F\\\\/:*?\"<>|]"), "_")
            .trim()
            .trimEnd('.', ' ')
        val baseCandidate = cleaned.ifBlank { fallback }
        if (baseCandidate.length <= 240) return baseCandidate
        val dotIdx = baseCandidate.lastIndexOf('.')
        return if (dotIdx > 0 && dotIdx >= baseCandidate.length - 12) {
            val ext = baseCandidate.substring(dotIdx)
            val stem = baseCandidate.substring(0, (240 - ext.length).coerceAtLeast(1)).trimEnd('.', ' ')
            "$stem$ext"
        } else {
            baseCandidate.take(240).trimEnd('.', ' ')
        }
    }

    /**
     * 内部ストレージ・microSDカードの両方を安全に解決する。
     * 指定方法:
     * - "@sd/..." または "sd:..." または "/storage/<UUID>/..." -> SDカード
     * - "@internal/..." または "internal:..." -> 内部ストレージ
     * - storageHint == "sd" / "sd_card" / "sdcard" -> SDカード
     * - それ以外（デフォルト） -> 内部ストレージ
     */
    fun resolveStorageRootAndRelative(
        context: Context,
        rawPath: String,
        storageHint: String = ""
    ): Triple<File, String, String>? {
        val cleaned = rawPath.trim().replace('\\', '/')
        val lower = cleaned.lowercase(Locale.US)
        val hintLower = storageHint.trim().lowercase(Locale.US)

        val root: File
        val storageLabel: String
        val relRaw: String

        when {
            lower == "@sd" || lower.startsWith("@sd/") -> {
                root = sdCardRoot(context) ?: return null
                storageLabel = "sd"
                relRaw = if (cleaned.length <= 3) "" else cleaned.substring(4).trimStart('/')
            }
            lower == "sd:" || lower.startsWith("sd:") -> {
                root = sdCardRoot(context) ?: return null
                storageLabel = "sd"
                relRaw = cleaned.substring(3).trimStart('/')
            }
            lower == "@internal" || lower.startsWith("@internal/") -> {
                root = storageRoot()
                storageLabel = "internal"
                relRaw = if (cleaned.length <= 9) "" else cleaned.substring(10).trimStart('/')
            }
            lower == "internal:" || lower.startsWith("internal:") -> {
                root = storageRoot()
                storageLabel = "internal"
                relRaw = cleaned.substring(9).trimStart('/')
            }
            else -> {
                val volumes = detectRemovableVolumes(context)
                var matchedVolRoot: File? = null
                var matchedPrefix: String? = null
                for (vol in volumes) {
                    val vAbs = vol.root.absolutePath.replace('\\', '/').trimEnd('/')
                    val vCanon = runCatching { vol.root.canonicalPath.replace('\\', '/').trimEnd('/') }.getOrNull()
                    when {
                        cleaned == vAbs || cleaned.startsWith("$vAbs/") -> {
                            matchedVolRoot = vol.root; matchedPrefix = vAbs; break
                        }
                        vCanon != null && (cleaned == vCanon || cleaned.startsWith("$vCanon/")) -> {
                            matchedVolRoot = vol.root; matchedPrefix = vCanon; break
                        }
                    }
                }
                if (matchedVolRoot != null && matchedPrefix != null) {
                    root = matchedVolRoot
                    storageLabel = "sd"
                    relRaw = cleaned.removePrefix(matchedPrefix).trimStart('/')
                } else if (hintLower == "sd" || hintLower == "sd_card" || hintLower == "sdcard" || hintLower == "removable") {
                    root = sdCardRoot(context) ?: return null
                    storageLabel = "sd"
                    relRaw = cleaned.trimStart('/')
                } else {
                    root = storageRoot()
                    storageLabel = "internal"
                    relRaw = cleaned
                        .removePrefix("/storage/emulated/0/")
                        .removePrefix("/storage/emulated/0")
                        .removePrefix("/sdcard/")
                        .removePrefix("/sdcard")
                        .trimStart('/')
                }
            }
        }

        if (relRaw.isBlank()) {
            return Triple(root, "", storageLabel)
        }
        val safeRel = TerminalBridgePolicy.normalizeRelativePath(relRaw) ?: return null
        return Triple(root, safeRel, storageLabel)
    }

    fun resolveStorageFile(
        context: Context,
        rawPath: String,
        storageHint: String = ""
    ): ResolvedStorageFile? {
        val (root, safeRel, label) = resolveStorageRootAndRelative(context, rawPath, storageHint) ?: return null
        if (safeRel.isBlank()) return null
        val file = TerminalBridgePolicy.resolveSafeFile(root, safeRel) ?: return null
        val display = if (label == "sd") "@sd/$safeRel" else safeRel
        return ResolvedStorageFile(
            root = root,
            file = file,
            relativePath = safeRel,
            storageLabel = label,
            displayPath = display
        )
    }

    fun resolveStorageDirOrRoot(
        context: Context,
        rawPath: String,
        storageHint: String = ""
    ): Triple<File, File, String>? {
        val (root, safeRel, label) = resolveStorageRootAndRelative(context, rawPath, storageHint) ?: return null
        val dir = if (safeRel.isBlank()) {
            root
        } else {
            TerminalBridgePolicy.resolveSafeFile(root, safeRel)
        } ?: return null
        if (!dir.exists() || !dir.isDirectory) return null
        return Triple(root, dir, label)
    }

    fun notifyMediaScanner(context: Context, file: File) {
        runCatching {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(file.absolutePath),
                null,
                null
            )
        }
    }

    fun computeHeadSha256Short(file: File): String {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(minOf(file.length(), 64 * 1024L).toInt())
                val n = input.read(buf)
                if (n > 0) md.update(buf, 0, n)
            }
            md.digest().take(8).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 異常終了で残った .lt_tmp_* 一時ファイルを掃除する（10分以上経過したもののみ）。
     */
    fun cleanupStaleTempFiles(dir: File?, olderThanMs: Long = 10 * 60 * 1000L): Int {
        if (dir == null || !dir.isDirectory) return 0
        val cutoff = System.currentTimeMillis() - olderThanMs
        var cleaned = 0
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return 0
        for (c in children) {
            if (c.isFile && c.name.startsWith(TEMP_FILE_PREFIX) && c.lastModified() < cutoff) {
                if (runCatching { c.delete() }.getOrDefault(false)) {
                    cleaned++
                }
            }
        }
        return cleaned
    }

    private fun isVolumeWritable(context: Context, target: File): Boolean {
        val sdVol = detectRemovableVolumes(context).firstOrNull { vol ->
            val vPath = runCatching { vol.root.canonicalPath }.getOrDefault(vol.root.absolutePath)
            val tPath = runCatching { target.canonicalPath }.getOrDefault(target.absolutePath)
            tPath == vPath || tPath.startsWith(vPath.trimEnd(File.separatorChar) + File.separator)
        }
        return sdVol?.isMountedWritable ?: true
    }

    private fun checkAvailableSpace(dir: File, requiredBytes: Long): Pair<Boolean, Long> {
        return try {
            var probe: File? = dir
            while (probe != null && !probe.exists()) {
                probe = probe.parentFile
            }
            if (probe == null) return true to -1L
            val avail = StatFs(probe.path).availableBytes
            (avail >= requiredBytes + MIN_FREE_HEADROOM_BYTES) to avail
        } catch (_: Exception) {
            true to -1L
        }
    }

    /**
     * 内部ストレージ ⇄ SDカード間を含む安全なファイルコピー。
     * - マウント状態（書き込み可能か）・事前空き容量チェック
     * - exFAT 大文字小文字衝突検知
     * - 既存スキップ時はサイズ＋先頭64KB SHA-256ハッシュ一致を検証
     * - 一時ファイル書き込み＋サイズ検証＋原子的リネーム（残骸は必ず削除）
     */
    fun copyFileSafely(
        context: Context,
        src: File,
        dest: File,
        overwrite: Boolean = false
    ): TerminalFileOpOutcome {
        if (!src.exists() || !src.isFile) {
            return TerminalFileOpOutcome(false, false, "コピー元ファイルが見つかりません")
        }
        val sameFile = runCatching { src.canonicalPath == dest.canonicalPath }.getOrDefault(false)
        if (sameFile) {
            return TerminalFileOpOutcome(true, true, "同一ファイルのためスキップ")
        }
        if (!isVolumeWritable(context, dest)) {
            return TerminalFileOpOutcome(false, false, "保存先ボリュームが読み取り専用マウント状態です")
        }

        val expectedBytes = src.length()
        val parent = dest.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return TerminalFileOpOutcome(false, false, "保存先フォルダの作成に失敗しました: ${parent.absolutePath}")
        }

        // 既存ファイルおよび大文字小文字違いの衝突を確認
        val existingDest: File? = when {
            dest.exists() -> dest
            parent != null -> runCatching {
                parent.listFiles()?.firstOrNull { it.name.equals(dest.name, ignoreCase = true) }
            }.getOrNull()
            else -> null
        }
        if (existingDest != null) {
            if (existingDest.isDirectory) {
                return TerminalFileOpOutcome(false, false, "コピー先と同名のフォルダが存在します")
            }
            if (!overwrite) {
                if (existingDest.length() == expectedBytes) {
                    val srcHash = computeHeadSha256Short(src)
                    val dstHash = computeHeadSha256Short(existingDest)
                    if (srcHash.isNotEmpty() && srcHash == dstHash) {
                        return TerminalFileOpOutcome(true, true, "同一内容ファイルが既に存在するためスキップ")
                    }
                }
                return TerminalFileOpOutcome(false, false, "同名（または大文字小文字違い）の別ファイルが既に存在します（overwrite=true が必要）")
            }
        }

        // 事前空き容量チェック（16MB 余裕込み）
        val (hasSpace, availBytes) = checkAvailableSpace(parent ?: dest, expectedBytes)
        if (!hasSpace) {
            return TerminalFileOpOutcome(
                false,
                false,
                "保存先の空き容量が不足しています（必要: ${TerminalBridgePolicy.formatBytes(expectedBytes)}, 空き: ${TerminalBridgePolicy.formatBytes(availBytes)}）"
            )
        }

        val tmpDest = File(parent ?: dest.parentFile, "${TEMP_FILE_PREFIX}${System.nanoTime()}_${sanitizeStorageFileName(dest.name).take(24)}")
        return try {
            src.inputStream().use { input ->
                tmpDest.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.flush()
                }
            }
            if (tmpDest.length() != expectedBytes) {
                return TerminalFileOpOutcome(false, false, "書き込みサイズ検証に失敗しました")
            }
            if (existingDest != null && overwrite) {
                existingDest.delete()
            }
            val finalized = if (tmpDest.renameTo(dest)) {
                true
            } else {
                // 一部 FUSE/exFAT 環境でドットファイルからの renameTo が弾かれる場合のみ1回フォールバック
                runCatching { tmpDest.delete() }
                src.inputStream().use { input ->
                    dest.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                        output.flush()
                    }
                }
                dest.exists() && dest.length() == expectedBytes
            }
            if (!finalized) {
                return TerminalFileOpOutcome(
                    false,
                    false,
                    if (expectedBytes > FAT32_MAX_FILE_BYTES) {
                        "ファイルの確定に失敗しました（FAT32 の 4GB 上限の可能性があります）"
                    } else {
                        "ファイルの確定に失敗しました"
                    }
                )
            }
            val tsOk = runCatching { dest.setLastModified(src.lastModified()) }.getOrDefault(false)
            notifyMediaScanner(context, dest)
            TerminalFileOpOutcome(
                ok = true,
                skipped = false,
                detail = "コピー完了 (${TerminalBridgePolicy.formatBytes(expectedBytes)})",
                timestampPreserved = tsOk
            )
        } catch (e: Exception) {
            val errMsg = e.message ?: "コピーエラー"
            val hint = if (expectedBytes > FAT32_MAX_FILE_BYTES) "（FAT32 の 4GB 上限の可能性があります）" else ""
            TerminalFileOpOutcome(false, false, "$errMsg$hint")
        } finally {
            if (tmpDest.exists()) {
                runCatching { tmpDest.delete() }
            }
        }
    }

    /**
     * 内部ストレージ ⇄ SDカード間を含む安全なファイル移動（コピー＋サイズ検証後に元削除）。
     */
    fun moveFileCrossStorageSafely(
        context: Context,
        src: File,
        dest: File,
        overwrite: Boolean = false
    ): TerminalFileOpOutcome {
        if (!src.exists() || !src.isFile) {
            return TerminalFileOpOutcome(false, false, "移動元ファイルが見つかりません")
        }
        val sameFile = runCatching { src.canonicalPath == dest.canonicalPath }.getOrDefault(false)
        if (sameFile) {
            return TerminalFileOpOutcome(true, true, "同一ファイルのためスキップ")
        }
        if (!isVolumeWritable(context, dest)) {
            return TerminalFileOpOutcome(false, false, "移動先ボリュームが読み取り専用マウント状態です")
        }
        val parent = dest.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return TerminalFileOpOutcome(false, false, "移動先フォルダの作成に失敗しました")
        }
        val expectedBytes = src.length()
        if (!dest.exists() && src.renameTo(dest)) {
            notifyMediaScanner(context, src)
            notifyMediaScanner(context, dest)
            return TerminalFileOpOutcome(true, false, "移動完了 (${TerminalBridgePolicy.formatBytes(expectedBytes)})", timestampPreserved = true)
        }
        val copied = copyFileSafely(context, src, dest, overwrite = overwrite)
        if (!copied.ok) {
            return copied
        }
        val deleted = src.delete()
        if (deleted) {
            notifyMediaScanner(context, src)
            return TerminalFileOpOutcome(
                ok = true,
                skipped = false,
                detail = "移動完了 (${TerminalBridgePolicy.formatBytes(expectedBytes)})",
                timestampPreserved = copied.timestampPreserved
            )
        }
        return TerminalFileOpOutcome(false, false, "コピーは成功しましたが元ファイルの削除に失敗しました")
    }

    /**
     * SDカード等へ配置した画像を LunarTerminal 本体のギャラリー台帳（images_and_sets.json）と
     * Vault 同期マニフェスト（drive_vault_manifest.json）へ一括登録する。
     * これにより、アプリ内の手動同期なしで即座にギャラリーへ反映される。
     */
    @Synchronized
    fun registerVisualImagesBatch(
        context: Context,
        items: List<VisualLibraryRegisterItem>
    ): Pair<Int, Int> {
        if (items.isEmpty()) return 0 to 0
        val app = context.applicationContext
        if (!DataManager.isLoaded) {
            DataManager.loadData(app, forceReload = false)
        }
        if (!DataManager.isLoaded) {
            return 0 to 0
        }

        val existingUriSet = HashSet<String>(DataManager.allImages.size * 2)
        val existingNameSet = HashSet<String>(DataManager.allImages.size * 2)
        for (e in DataManager.allImages) {
            existingUriSet.add(e.uri.toString())
            val seg = Uri.decode(e.uri.toString()).substringAfterLast('/')
            if (seg.isNotBlank()) existingNameSet.add(seg)
        }

        val now = System.currentTimeMillis()
        var addedToGallery = 0
        val manifestPairs = ArrayList<Pair<String, VaultMediaRecord>>()

        for (item in items) {
            if (!item.localFile.isFile || item.localFile.length() <= 0L) continue
            val fileUri = Uri.fromFile(item.localFile)
            val uriStr = fileUri.toString()
            val fileName = item.localFile.name

            if (!existingUriSet.contains(uriStr) && !existingNameSet.contains(fileName)) {
                val createdMs = ImageTimestampPolicy.extractTimestampMs(fileName)
                    ?: item.localFile.lastModified().takeIf { it > 0L }
                    ?: now
                val entry = ImageEntry(
                    uri = fileUri,
                    tags = item.tags.toMutableSet(),
                    isActive = true,
                    description = item.description?.takeIf { it.isNotBlank() },
                    createdAtMs = createdMs,
                    updatedAtMs = now
                )
                DataManager.sortEntryTags(app, entry)
                DataManager.allImages.add(entry)
                existingUriSet.add(uriStr)
                existingNameSet.add(fileName)
                addedToGallery++
            }

            if (!item.driveFileName.isNullOrBlank() && !item.driveFileId.isNullOrBlank()) {
                manifestPairs.add(
                    uriStr to VaultMediaRecord(
                        category = VaultMediaCategory.IMAGES,
                        cloudFileName = item.driveFileName,
                        driveFileId = item.driveFileId
                    )
                )
            }
        }

        if (addedToGallery > 0) {
            DataManager.rebuildUriIndex()
            DataManager.saveData(app, createBackup = true)
        }
        val manifestUpdated = if (manifestPairs.isNotEmpty()) {
            DriveBackupSync.recordSyncedMediaBatch(app, manifestPairs)
        } else {
            0
        }
        return addedToGallery to manifestUpdated
    }

    private fun trashRoot(context: Context): File {
        val primary = File(storageRoot(), TerminalBridgePolicy.TRASH_DIR_NAME)
        return if (hasAllFilesAccess()) {
            primary
        } else {
            File(context.applicationContext.getExternalFilesDir(null) ?: context.filesDir, "terminal_trash")
        }
    }

    private fun trashManifestFile(context: Context): File = File(trashRoot(context), "trash_manifest.json")

    suspend fun loadStorageOverview(context: Context): TerminalStorageOverview = withContext(Dispatchers.IO) {
        val root = storageRoot()
        var total = 0L
        var free = 0L
        try {
            val stat = StatFs(root.path)
            total = stat.totalBytes
            free = stat.availableBytes
        } catch (_: Exception) {
        }
        val used = (total - free).coerceAtLeast(0L)

        val app = context.applicationContext
        val internalFiles = dirSizeQuick(app.filesDir)
        val internalCache = dirSizeQuick(app.cacheDir)
        val extFiles = app.getExternalFilesDir(null)?.let { dirSizeQuick(it) } ?: 0L
        val trashItems = listTrashItems(app)
        val trashBytes = trashItems.sumOf { it.sizeBytes }

        TerminalStorageOverview(
            totalBytes = total,
            freeBytes = free,
            usedBytes = used,
            lunarAppFilesBytes = internalFiles,
            lunarAppCacheBytes = internalCache,
            lunarExternalFilesBytes = extFiles,
            trashCount = trashItems.size,
            trashBytes = trashBytes
        )
    }

    private fun dirSizeQuick(dir: File, maxDepth: Int = 8): Long {
        if (!dir.exists() || maxDepth < 0) return 0L
        if (dir.isFile) return dir.length()
        var sum = 0L
        val children = dir.listFiles() ?: return 0L
        for (c in children) {
            sum += if (c.isDirectory) dirSizeQuick(c, maxDepth - 1) else c.length()
        }
        return sum
    }

    internal suspend fun <T> withDriveTerminal(
        context: Context,
        block: suspend (accessToken: String, terminalFolderId: String) -> T
    ): T {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定が未設定です。設定画面から接続してください。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record ルートフォルダが未設定です。")
        return DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val deviceId = DeviceProfileStore.getDeviceId(app)
            val terminalId = DeviceProfileStore.ensureDeviceTerminalFolder(
                accessToken = session.accessToken,
                rootFolderId = rootFolderId,
                deviceId = deviceId
            )
            runCatching {
                DeviceProfileStore.syncRegistryIfNeeded(
                    context = app,
                    accessToken = session.accessToken,
                    rootFolderId = rootFolderId,
                    liveBridgeOnline = TerminalBridgeService.isRunning,
                    screenAgentArmed = LunarScreenAgentService.isArmed,
                    force = false
                )
            }
            block(session.accessToken, terminalId)
        }
    }

    /**
     * スマホの共有ストレージ＋LunarTerminal内部ストレージをスキャンし、
     * 軽量な索引 JSON を My digital record/terminal/index へアップロードする。
     * 8MB 超になった場合は自動的に 9MB 以下に分割送信する。
     */
    suspend fun scanAndUploadIndex(
        context: Context,
        onProgress: (percent: Int, status: String) -> Unit,
        onLog: (String) -> Unit
    ): TerminalScanUploadResult = withContext(Dispatchers.IO) {
        if (!hasAllFilesAccess()) {
            throw IOException("「すべてのファイルへのアクセス」権限が必要です。")
        }

        val root = storageRoot()
        val rootPathPrefix = root.absolutePath.trimEnd(File.separatorChar) + File.separator
        onProgress(5, "ストレージ情報を取得中...")
        val overview = loadStorageOverview(context)

        val folderBytes = HashMap<String, Long>()
        val folderCounts = HashMap<String, Int>()
        val categoryBytes = HashMap<String, Long>()
        val categoryCounts = HashMap<String, Int>()
        val sizeBuckets = HashMap<Long, MutableList<ScannedEntry>>()
        val allEntries = ArrayList<ScannedEntry>(4096)

        var scannedDirs = 0
        var totalBytes = 0L
        var truncated = false

        val stack = ArrayDeque<File>()
        stack.add(root)
        onLog("スキャン開始: ${root.absolutePath}")

        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            scannedDirs++
            val children = dir.listFiles() ?: continue
            for (child in children) {
                val rel = child.absolutePath.removePrefix(rootPathPrefix).replace('\\', '/')
                val lowerRel = rel.lowercase(Locale.US)
                if (lowerRel == "android/data" || lowerRel == "android/obb" ||
                    lowerRel == TerminalBridgePolicy.TRASH_DIR_NAME ||
                    lowerRel.startsWith("android/data/") || lowerRel.startsWith("android/obb/") ||
                    lowerRel.startsWith("${TerminalBridgePolicy.TRASH_DIR_NAME}/")
                ) {
                    continue
                }
                if (child.isDirectory) {
                    stack.add(child)
                } else if (child.isFile) {
                    if (allEntries.size >= MAX_SCAN_FILES) {
                        truncated = true
                        break
                    }
                    val len = child.length().coerceAtLeast(0L)
                    val mtime = child.lastModified()
                    val cat = TerminalBridgePolicy.classifyCategory(child.name)
                    val entry = ScannedEntry(rel, len, mtime, cat)
                    allEntries.add(entry)
                    totalBytes += len

                    categoryBytes[cat] = (categoryBytes[cat] ?: 0L) + len
                    categoryCounts[cat] = (categoryCounts[cat] ?: 0) + 1

                    // 第1階層・第2階層フォルダ別集計
                    val parts = rel.split('/')
                    val topKey = if (parts.size > 1) parts[0] else "(root)"
                    folderBytes[topKey] = (folderBytes[topKey] ?: 0L) + len
                    folderCounts[topKey] = (folderCounts[topKey] ?: 0) + 1
                    if (parts.size > 2) {
                        val subKey = "${parts[0]}/${parts[1]}"
                        folderBytes[subKey] = (folderBytes[subKey] ?: 0L) + len
                        folderCounts[subKey] = (folderCounts[subKey] ?: 0) + 1
                    }

                    if (len >= TerminalBridgePolicy.DUPLICATE_MIN_BYTES) {
                        sizeBuckets.getOrPut(len) { mutableListOf() }.add(entry)
                    }

                    if (allEntries.size % 2000 == 0) {
                        onProgress(35, "スキャン中... (${allEntries.size} 件)")
                    }
                }
            }
            if (truncated) break
        }

        onProgress(55, "重複候補と容量ランキングを集計中...")
        onLog("スキャン完了: ${allEntries.size} ファイル / ${TerminalBridgePolicy.formatBytes(totalBytes)}")

        // 重複候補（同サイズ1MB以上 → 先頭64KB＋末尾64KBの高速ハッシュで判定）
        val dupGroupsJson = JSONArray()
        var dupGroupCount = 0
        val potentialDupes = sizeBuckets.entries
            .filter { it.value.size >= 2 }
            .sortedByDescending { it.key * it.value.size }
            .take(150)

        for ((size, group) in potentialDupes) {
            val byHash = HashMap<String, MutableList<ScannedEntry>>()
            for (item in group) {
                val f = File(root, item.relativePath)
                val sig = fastPartialHash(f) ?: continue
                byHash.getOrPut(sig) { mutableListOf() }.add(item)
            }
            for ((sig, matched) in byHash) {
                if (matched.size >= 2) {
                    dupGroupCount++
                    val pathsArr = JSONArray()
                    matched.sortedBy { it.modifiedMs }.forEach { pathsArr.put(it.relativePath) }
                    dupGroupsJson.put(
                        JSONObject()
                            .put("sizeBytes", size)
                            .put("wastedBytes", size * (matched.size - 1))
                            .put("fastHash", sig)
                            .put("paths", pathsArr)
                    )
                }
            }
        }

        // 大容量ファイル上位200件
        val largestJson = JSONArray()
        allEntries.sortedByDescending { it.sizeBytes }.take(MAX_LARGEST_FILES).forEach { e ->
            largestJson.put(
                JSONObject()
                    .put("path", e.relativePath)
                    .put("sizeBytes", e.sizeBytes)
                    .put("modifiedMs", e.modifiedMs)
                    .put("category", e.category)
            )
        }

        // フォルダ別集計上位120件
        val foldersJson = JSONArray()
        folderBytes.entries.sortedByDescending { it.value }.take(120).forEach { (folder, bytes) ->
            foldersJson.put(
                JSONObject()
                    .put("folder", folder)
                    .put("sizeBytes", bytes)
                    .put("fileCount", folderCounts[folder] ?: 0)
            )
        }

        // カテゴリ集計
        val categoriesJson = JSONObject()
        for ((cat, bytes) in categoryBytes) {
            categoriesJson.put(
                cat,
                JSONObject()
                    .put("sizeBytes", bytes)
                    .put("fileCount", categoryCounts[cat] ?: 0)
            )
        }

        // 全ファイルコンパクト一覧 [path, sizeBytes, modifiedEpochSec]
        val compactFiles = JSONArray()
        for (e in allEntries) {
            compactFiles.put(
                JSONArray()
                    .put(e.relativePath)
                    .put(e.sizeBytes)
                    .put(e.modifiedMs / 1000L)
            )
        }

        val nowMs = System.currentTimeMillis()
        val indexObj = JSONObject()
            .put("schemaVersion", 1)
            .put("generatedAtMs", nowMs)
            .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("truncated", truncated)
            .put("scannedFiles", allEntries.size)
            .put("scannedDirs", scannedDirs)
            .put("totalScannedBytes", totalBytes)
            .put(
                "storageOverview",
                JSONObject()
                    .put("totalBytes", overview.totalBytes)
                    .put("usedBytes", overview.usedBytes)
                    .put("freeBytes", overview.freeBytes)
                    .put("lunarAppFilesBytes", overview.lunarAppFilesBytes)
                    .put("lunarAppCacheBytes", overview.lunarAppCacheBytes)
                    .put("lunarExternalFilesBytes", overview.lunarExternalFilesBytes)
                    .put("trashCount", overview.trashCount)
                    .put("trashBytes", overview.trashBytes)
            )
            .put("categories", categoriesJson)
            .put("topFolders", foldersJson)
            .put("largestFiles", largestJson)
            .put("duplicateCandidates", dupGroupsJson)
            .put("files", compactFiles)

        val payloadBytes = indexObj.toString().toByteArray(Charsets.UTF_8)
        onProgress(70, "Google Drive へ送信中 (${TerminalBridgePolicy.formatBytes(payloadBytes.size.toLong())})...")

        var uploadedParts = 1
        var drivePathLabel = ""
        withDriveTerminal(context) { accessToken, terminalId ->
            val indexFolderId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = terminalId,
                defaultName = "index",
                aliasNames = listOf("index", "Index")
            )
            // 受信・返却フォルダも事前に用意しておく
            GoogleDriveClient.ensureSubfolderDirect(accessToken, terminalId, "inbox", listOf("inbox", "Inbox"))
            GoogleDriveClient.ensureSubfolderDirect(accessToken, terminalId, "outbox", listOf("outbox", "Outbox"))

            if (payloadBytes.size <= TerminalBridgePolicy.MAX_INDEX_SINGLE_BYTES) {
                uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = indexFolderId,
                    fileName = "storage_index.json",
                    mimeType = "application/json",
                    bytes = payloadBytes
                )
                drivePathLabel = "${DeviceProfileStore.getDriveTerminalPathLabel(context)}/index/storage_index.json"
            } else {
                // 8MB 超なら 9MB 未満チャンクに自動分割（9MB 分割思想の融合）
                val chunkSize = 8 * 1024 * 1024
                val partsArr = JSONArray()
                var offset = 0
                var partIndex = 0
                while (offset < payloadBytes.size) {
                    partIndex++
                    val end = minOf(payloadBytes.size, offset + chunkSize)
                    val slice = payloadBytes.copyOfRange(offset, end)
                    val partName = String.format(Locale.US, "storage_index.json.%03d", partIndex)
                    val fid = uploadOrOverwrite(
                        accessToken = accessToken,
                        folderId = indexFolderId,
                        fileName = partName,
                        mimeType = "application/octet-stream",
                        bytes = slice
                    )
                    partsArr.put(
                        JSONObject()
                            .put("index", partIndex)
                            .put("name", partName)
                            .put("size", slice.size)
                            .put("driveFileId", fid)
                    )
                    offset = end
                }
                uploadedParts = partIndex
                val manifest = JSONObject()
                    .put("originalName", "storage_index.json")
                    .put("totalBytes", payloadBytes.size)
                    .put("partsCount", partIndex)
                    .put("parts", partsArr)
                    .put("createdAtMs", nowMs)
                uploadOrOverwrite(
                    accessToken = accessToken,
                    folderId = indexFolderId,
                    fileName = "storage_index_manifest.json",
                    mimeType = "application/json",
                    bytes = manifest.toString(2).toByteArray(Charsets.UTF_8)
                )
                drivePathLabel = "${DeviceProfileStore.getDriveTerminalPathLabel(context)}/index/storage_index_manifest.json ($partIndex 分割)"
            }
        }

        val summaryLine = "${allEntries.size}件 / 空き ${TerminalBridgePolicy.formatBytes(overview.freeBytes)}"
        TerminalBridgePrefs.saveLastScan(context, nowMs, summaryLine)
        onProgress(100, "索引の送信が完了しました")
        onLog("送信完了: $drivePathLabel")

        val copyMsg = "LunarTerminal から「$drivePathLabel」にスマホのストレージ索引（${allEntries.size}件・空き ${TerminalBridgePolicy.formatBytes(overview.freeBytes)}・重複候補 ${dupGroupCount}組）を送ったよ！容量圧迫の原因を分析して、削除候補の cleanup_plan.json や確認したいファイルの inspect_request.json を作って！"
        TerminalScanUploadResult(
            scannedFiles = allEntries.size,
            scannedDirs = scannedDirs,
            totalScannedBytes = totalBytes,
            duplicateGroupCount = dupGroupCount,
            uploadedParts = uploadedParts,
            drivePathLabel = drivePathLabel,
            copyMessage = copyMsg
        )
    }

    /**
     * My digital record/terminal/inbox/ を確認し、Gemini が置いた
     * cleanup_plan.json や inspect_request.json を取得する。
     */
    suspend fun checkInboxRequests(context: Context): TerminalInboxStatus = withContext(Dispatchers.IO) {
        withDriveTerminal(context) { accessToken, terminalId ->
            val inboxId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = terminalId,
                defaultName = "inbox",
                aliasNames = listOf("inbox", "Inbox")
            )
            val files = GoogleDriveClient.listFolderFilesDirect(accessToken, inboxId)
            val planId = files["cleanup_plan.json"]
            val inspectId = files["inspect_request.json"]

            val plan = if (!planId.isNullOrBlank()) {
                val text = GoogleDriveClient.downloadFileTextDirect(accessToken, planId)
                TerminalBridgePolicy.parseCleanupPlan(text)
            } else {
                null
            }
            val inspect = if (!inspectId.isNullOrBlank()) {
                val text = GoogleDriveClient.downloadFileTextDirect(accessToken, inspectId)
                TerminalBridgePolicy.parseInspectRequest(text)
            } else {
                null
            }
            TerminalInboxStatus(
                cleanupPlan = plan,
                cleanupPlanFileId = planId,
                inspectRequest = inspect,
                inspectRequestFileId = inspectId
            )
        }
    }

    /**
     * Gemini からの inspect_request.json に応じ、指定ファイルのサムネイル／テキスト抜粋／
     * 大容量 9MB 分割ファイルを My digital record/terminal/outbox/inspect/ へアップロードする。
     */
    suspend fun fulfillInspectRequest(
        context: Context,
        request: TerminalInspectRequest,
        onProgress: (percent: Int, status: String) -> Unit,
        onLog: (String) -> Unit
    ): TerminalInspectFulfillResult = withContext(Dispatchers.IO) {
        if (!hasAllFilesAccess()) {
            throw IOException("「すべてのファイルへのアクセス」権限が必要です。")
        }
        val root = storageRoot()
        var uploaded = 0
        var skipped = 0
        val reportArr = JSONArray()

        withDriveTerminal(context) { accessToken, terminalId ->
            val outboxId = GoogleDriveClient.ensureSubfolderDirect(accessToken, terminalId, "outbox", listOf("outbox"))
            val inspectOutId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken,
                outboxId,
                "inspect_${request.requestId}",
                listOf("inspect_${request.requestId}")
            )

            val total = request.items.size.coerceAtLeast(1)
            request.items.forEachIndexed { idx, item ->
                val pct = ((idx * 90) / total).coerceIn(5, 90)
                onProgress(pct, "確認データを準備中 (${idx + 1}/$total)")
                val file = TerminalBridgePolicy.resolveSafeFile(root, item.relativePath)
                if (file == null || !file.exists() || !file.isFile) {
                    skipped++
                    onLog("スキップ（見つかりません）: ${item.relativePath}")
                    return@forEachIndexed
                }

                val safeName = file.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val mode = if (item.mode == "auto") {
                    when {
                        TerminalBridgePolicy.isImageFileName(file.name) -> "thumb"
                        file.length() > TerminalBridgePolicy.MAX_INDEX_SINGLE_BYTES -> "split_upload"
                        else -> "text"
                    }
                } else {
                    item.mode
                }

                when (mode) {
                    "thumb" -> {
                        val jpegBytes = encodeThumbnailJpeg(file, item.maxSide)
                        if (jpegBytes != null) {
                            val outName = "${idx + 1}_${safeName}.thumb.jpg"
                            val fid = uploadOrOverwrite(accessToken, inspectOutId, outName, "image/jpeg", jpegBytes)
                            uploaded++
                            reportArr.put(
                                JSONObject()
                                    .put("path", item.relativePath)
                                    .put("mode", "thumb")
                                    .put("outputName", outName)
                                    .put("driveFileId", fid)
                            )
                            onLog("サムネイル送信: $outName")
                        } else {
                            skipped++
                            onLog("サムネイル作成不可: ${item.relativePath}")
                        }
                    }

                    "split_upload" -> {
                        val chunkBytes = (TerminalBridgePolicy.DEFAULT_CHUNK_MB * 1024 * 1024).toLong()
                        val subId = GoogleDriveClient.ensureSubfolderDirect(
                            accessToken,
                            inspectOutId,
                            "${safeName}_parts",
                            listOf("${safeName}_parts")
                        )
                        val partsArr = JSONArray()
                        val tmp = File(context.cacheDir, "terminal_inspect_${System.currentTimeMillis()}.tmp")
                        val buf = ByteArray(64 * 1024)
                        var partIdx = 0
                        try {
                            FileInputStream(file).use { input ->
                                var eof = false
                                while (!eof) {
                                    var written = 0L
                                    FileOutputStream(tmp).use { out ->
                                        while (written < chunkBytes) {
                                            val n = input.read(buf, 0, minOf(buf.size.toLong(), chunkBytes - written).toInt())
                                            if (n == -1) {
                                                eof = true
                                                break
                                            }
                                            if (n > 0) {
                                                out.write(buf, 0, n)
                                                written += n
                                            }
                                        }
                                    }
                                    if (written <= 0L) break
                                    partIdx++
                                    val pName = String.format(Locale.US, "%s.%03d", safeName, partIdx)
                                    val fid = GoogleDriveClient.uploadFileDirect(
                                        accessToken = accessToken,
                                        folderId = subId,
                                        fileName = pName,
                                        mimeType = "application/octet-stream",
                                        file = tmp
                                    )
                                    partsArr.put(
                                        JSONObject().put("index", partIdx).put("name", pName).put("size", written).put("driveFileId", fid)
                                    )
                                }
                            }
                        } finally {
                            tmp.delete()
                        }
                        val manifest = JSONObject()
                            .put("originalName", file.name)
                            .put("originalPath", item.relativePath)
                            .put("totalBytes", file.length())
                            .put("partsCount", partIdx)
                            .put("parts", partsArr)
                        uploadOrOverwrite(
                            accessToken,
                            subId,
                            "manifest.json",
                            "application/json",
                            manifest.toString(2).toByteArray(Charsets.UTF_8)
                        )
                        uploaded++
                        reportArr.put(
                            JSONObject()
                                .put("path", item.relativePath)
                                .put("mode", "split_upload")
                                .put("partsCount", partIdx)
                        )
                        onLog("9MB分割送信完了: ${file.name} ($partIdx パート)")
                    }

                    else -> {
                        val raw = FileInputStream(file).use { input ->
                            val buf = ByteArray(minOf(file.length(), MAX_TEXT_INSPECT_BYTES.toLong()).toInt())
                            val read = input.read(buf)
                            if (read > 0) buf.copyOf(read) else ByteArray(0)
                        }
                        val outName = "${idx + 1}_${safeName}.txt"
                        val fid = uploadOrOverwrite(accessToken, inspectOutId, outName, "text/plain", raw)
                        uploaded++
                        reportArr.put(
                            JSONObject()
                                .put("path", item.relativePath)
                                .put("mode", "text")
                                .put("outputName", outName)
                                .put("driveFileId", fid)
                        )
                        onLog("テキスト抜粋送信: $outName")
                    }
                }
            }

            val resultObj = JSONObject()
                .put("requestId", request.requestId)
                .put("completedAtMs", System.currentTimeMillis())
                .put("uploadedCount", uploaded)
                .put("skippedCount", skipped)
                .put("items", reportArr)
            uploadOrOverwrite(
                accessToken,
                inspectOutId,
                "inspect_result.json",
                "application/json",
                resultObj.toString(2).toByteArray(Charsets.UTF_8)
            )
        }

        onProgress(100, "確認データの送信完了")
        val copyMsg = "Driveの「${DeviceProfileStore.getDriveTerminalPathLabel(context)}/outbox/inspect_${request.requestId}」に確認用データ（${uploaded}件）を送信したよ！中身を見て判断して！"
        TerminalInspectFulfillResult(uploaded, skipped, copyMsg)
    }

    /**
     * ユーザーが承認したクリーンアップ対象を .lunarterminal-trash へ安全退避する（ソフトデリート）。
     */
    suspend fun applyCleanupPlan(
        context: Context,
        plan: TerminalCleanupPlan,
        selectedItems: List<TerminalCleanupItem>,
        onProgress: (percent: Int, status: String) -> Unit,
        onLog: (String) -> Unit
    ): TerminalCleanupApplyResult = withContext(Dispatchers.IO) {
        if (!hasAllFilesAccess()) {
            throw IOException("「すべてのファイルへのアクセス」権限が必要です。")
        }
        val root = storageRoot()
        val trashDir = trashRoot(context)
        if (!trashDir.exists()) trashDir.mkdirs()

        val manifestItems = listTrashItems(context).toMutableList()
        var moved = 0
        var skipped = 0
        var reclaimed = 0L
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

        val total = selectedItems.size.coerceAtLeast(1)
        selectedItems.forEachIndexed { idx, item ->
            val pct = ((idx * 85) / total).coerceIn(5, 85)
            onProgress(pct, "安全退避中 (${idx + 1}/$total)")
            val src = TerminalBridgePolicy.resolveSafeFile(root, item.relativePath)
            if (src == null || !src.exists() || !src.isFile) {
                skipped++
                onLog("スキップ: ${item.relativePath}")
                return@forEachIndexed
            }
            val size = src.length()
            val id = UUID.randomUUID().toString().take(8)
            val safeName = src.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val destName = "${stamp}_${id}_${safeName}"
            val dest = File(trashDir, destName)

            val ok = moveFileSafely(src, dest)
            if (ok) {
                moved++
                reclaimed += size
                manifestItems.add(
                    TerminalTrashItem(
                        id = id,
                        originalRelativePath = item.relativePath,
                        trashedFileName = destName,
                        sizeBytes = size,
                        trashedAtMs = System.currentTimeMillis(),
                        reason = item.reason
                    )
                )
                onLog("退避: ${item.relativePath} (${TerminalBridgePolicy.formatBytes(size)})")
            } else {
                skipped++
                onLog("退避失敗: ${item.relativePath}")
            }
        }

        saveTrashManifest(context, manifestItems)

        // Drive の outbox にも結果レポートを記録（失敗してもローカル退避は有効）
        runCatching {
            withDriveTerminal(context) { accessToken, terminalId ->
                val outboxId = GoogleDriveClient.ensureSubfolderDirect(accessToken, terminalId, "outbox", listOf("outbox"))
                val report = JSONObject()
                    .put("planId", plan.planId)
                    .put("appliedAtMs", System.currentTimeMillis())
                    .put("movedCount", moved)
                    .put("skippedCount", skipped)
                    .put("reclaimedBytes", reclaimed)
                uploadOrOverwrite(
                    accessToken,
                    outboxId,
                    "cleanup_result_${plan.planId}.json",
                    "application/json",
                    report.toString(2).toByteArray(Charsets.UTF_8)
                )
            }
        }

        onProgress(100, "安全退避が完了しました")
        TerminalCleanupApplyResult(moved, skipped, reclaimed)
    }

    /**
     * Live Bridge の /trash エンドポイントから呼ばれる単一ファイル安全退避（同期版）。
     * 物理削除は行わず、指定 root 直下の .lunarterminal-trash へ移動してマニフェストへ記録する。
     */
    @Synchronized
    fun trashSingleFileSync(
        context: Context,
        root: File,
        rawRelativePath: String,
        reason: String
    ): Pair<Boolean, String> {
        val safeRel = TerminalBridgePolicy.normalizeRelativePath(rawRelativePath)
            ?: return false to "対象外または不正なパスです"
        val src = TerminalBridgePolicy.resolveSafeFile(root, safeRel)
            ?: return false to "対象外または不正なパスです"
        if (!src.exists() || !src.isFile) {
            return false to "ファイルが見つかりません: $safeRel"
        }
        // SDカード上のファイルは SDカード自身の .lunarterminal-trash へ退避し、内蔵ストレージを圧迫しない
        val isSdRoot = runCatching { root.canonicalPath != storageRoot().canonicalPath }.getOrDefault(false)
        val trashDir = if (isSdRoot) {
            File(root, TerminalBridgePolicy.TRASH_DIR_NAME)
        } else {
            trashRoot(context)
        }
        if (!trashDir.exists()) trashDir.mkdirs()

        val storedRelPath = if (isSdRoot) "@sd/$safeRel" else safeRel
        val size = src.length()
        val id = UUID.randomUUID().toString().take(8)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeName = sanitizeStorageFileName(src.name)
        val destName = "${stamp}_${id}_${safeName}"
        val dest = File(trashDir, destName)

        val ok = moveFileSafely(src, dest)
        if (!ok) {
            return false to "安全退避に失敗しました: $storedRelPath"
        }
        notifyMediaScanner(context, src)

        runCatching {
            val manifestItems = listTrashItems(context).toMutableList()
            manifestItems.add(
                TerminalTrashItem(
                    id = id,
                    originalRelativePath = storedRelPath,
                    trashedFileName = destName,
                    sizeBytes = size,
                    trashedAtMs = System.currentTimeMillis(),
                    reason = reason.ifBlank { "Live Bridge 経由で安全退避" }
                )
            )
            saveTrashManifest(context, manifestItems)
        }
        return true to "安全退避しました: $storedRelPath (${TerminalBridgePolicy.formatBytes(size)})"
    }

    private fun resolveTrashedFileLocation(context: Context, originalRelativePath: String, trashedFileName: String): File? {
        if (originalRelativePath.startsWith("@sd/", ignoreCase = true)) {
            val sd = sdCardRoot(context)
            if (sd != null) {
                val sdCandidate = File(File(sd, TerminalBridgePolicy.TRASH_DIR_NAME), trashedFileName)
                if (sdCandidate.exists()) return sdCandidate
            }
        }
        val internalCandidate = File(trashRoot(context), trashedFileName)
        return if (internalCandidate.exists()) internalCandidate else null
    }

    fun listTrashItems(context: Context): List<TerminalTrashItem> {
        val manifest = trashManifestFile(context)
        if (!manifest.exists()) return emptyList()
        return try {
            val arr = JSONArray(manifest.readText(Charsets.UTF_8))
            val list = mutableListOf<TerminalTrashItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val origPath = o.optString("originalRelativePath", "")
                val tName = o.optString("trashedFileName", "")
                val f = resolveTrashedFileLocation(context, origPath, tName) ?: continue
                list.add(
                    TerminalTrashItem(
                        id = o.optString("id", ""),
                        originalRelativePath = origPath,
                        trashedFileName = tName,
                        sizeBytes = o.optLong("sizeBytes", f.length()),
                        trashedAtMs = o.optLong("trashedAtMs", f.lastModified()),
                        reason = o.optString("reason", "")
                    )
                )
            }
            list.sortedByDescending { it.trashedAtMs }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun restoreTrashItem(context: Context, item: TerminalTrashItem): Boolean = withContext(Dispatchers.IO) {
        val src = resolveTrashedFileLocation(context, item.originalRelativePath, item.trashedFileName)
            ?: return@withContext false
        val dest = resolveStorageFile(context, item.originalRelativePath)?.file
            ?: return@withContext false
        dest.parentFile?.mkdirs()
        val finalDest = if (dest.exists()) {
            File(dest.parentFile, "restored_${System.currentTimeMillis()}_${dest.name}")
        } else {
            dest
        }
        val ok = moveFileSafely(src, finalDest)
        if (ok) {
            notifyMediaScanner(context, finalDest)
            val remaining = listTrashItems(context).filterNot { it.id == item.id }
            saveTrashManifest(context, remaining)
        }
        ok
    }

    suspend fun emptyTrash(context: Context): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val items = listTrashItems(context)
        var deletedCount = 0
        var freedBytes = 0L
        for (item in items) {
            val f = resolveTrashedFileLocation(context, item.originalRelativePath, item.trashedFileName)
            if (f != null && f.exists()) {
                val len = f.length()
                if (f.delete()) {
                    deletedCount++
                    freedBytes += len
                }
            }
        }
        saveTrashManifest(context, emptyList())
        deletedCount to freedBytes
    }

    private fun saveTrashManifest(context: Context, items: List<TerminalTrashItem>) {
        val trashDir = trashRoot(context)
        if (!trashDir.exists()) trashDir.mkdirs()
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("originalRelativePath", item.originalRelativePath)
                    .put("trashedFileName", item.trashedFileName)
                    .put("sizeBytes", item.sizeBytes)
                    .put("trashedAtMs", item.trashedAtMs)
                    .put("reason", item.reason)
            )
        }
        trashManifestFile(context).writeText(arr.toString(2), Charsets.UTF_8)
    }

    private fun moveFileSafely(src: File, dest: File): Boolean {
        if (src.renameTo(dest)) return true
        return try {
            src.inputStream().use { input ->
                dest.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (dest.length() == src.length()) {
                src.delete()
                true
            } else {
                dest.delete()
                false
            }
        } catch (_: Exception) {
            dest.delete()
            false
        }
    }

    internal suspend fun uploadOrOverwrite(
        accessToken: String,
        folderId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ): String {
        val existing = GoogleDriveClient.listFolderFilesDirect(accessToken, folderId)[fileName]
        return if (!existing.isNullOrBlank()) {
            GoogleDriveClient.overwriteFileDirect(accessToken, existing, fileName, mimeType, bytes)
            existing
        } else {
            GoogleDriveClient.uploadFileDirect(accessToken, folderId, fileName, mimeType, bytes)
        }
    }

    private fun fastPartialHash(file: File): String? {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val len = file.length()
            val chunk = 64 * 1024
            FileInputStream(file).use { input ->
                val head = ByteArray(minOf(len, chunk.toLong()).toInt())
                val r1 = input.read(head)
                if (r1 > 0) md.update(head, 0, r1)
                if (len > chunk * 2L) {
                    input.channel.position(len - chunk)
                    val tail = ByteArray(chunk)
                    val r2 = input.read(tail)
                    if (r2 > 0) md.update(tail, 0, r2)
                }
            }
            md.digest().take(8).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    internal fun encodeThumbnailJpeg(file: File, maxSide: Int): ByteArray? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while ((opts.outWidth / sample) > maxSide * 2 || (opts.outHeight / sample) > maxSide * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
            val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height).toFloat())
            val finalBmp = if (scale < 1f) {
                val w = (bmp.width * scale).toInt().coerceAtLeast(1)
                val h = (bmp.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, w, h, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            } else {
                bmp
            }
            val out = ByteArrayOutputStream()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
            finalBmp.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private data class ScannedEntry(
        val relativePath: String,
        val sizeBytes: Long,
        val modifiedMs: Long,
        val category: String
    )
}
