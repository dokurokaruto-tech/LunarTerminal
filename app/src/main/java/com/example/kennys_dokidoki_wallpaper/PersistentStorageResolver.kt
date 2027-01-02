package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class StorageLocationMode(val wireName: String, val label: String) {
    AUTO("auto", "Auto-detect"),
    INTERNAL("internal", "Internal"),
    SD_CARD("sd_card", "SD Card");

    companion object {
        fun fromWire(raw: String?): StorageLocationMode = when (raw) {
            INTERNAL.wireName -> INTERNAL
            SD_CARD.wireName -> SD_CARD
            else -> AUTO
        }
    }
}

enum class StorageDataCategory(val dirName: String, val label: String) {
    MUSIC("music", "Music Data"),
    VISUAL("visual", "Visual Data")
}

data class VolumeCategoryStats(
    val fileCount: Int,
    val totalBytes: Long
)

data class StorageMigrationResult(
    val movedFiles: Int,
    val skippedFiles: Int,
    val failedFiles: Int,
    val movedBytes: Long,
    val errorMessage: String? = null
)

data class StorageStatusSummary(
    val mode: StorageLocationMode,
    val musicMode: StorageLocationMode,
    val visualMode: StorageLocationMode,
    val hasAllFilesAccess: Boolean,
    val activeRootDir: File,
    val activeMusicDir: File,
    val activeVisualDir: File,
    val internalRootDir: File,
    val sdCardRootDir: File?,
    val internalMusic: VolumeCategoryStats,
    val sdMusic: VolumeCategoryStats,
    val internalVisual: VolumeCategoryStats,
    val sdVisual: VolumeCategoryStats,
    val legacyAppDataCount: Int
)

/**
 * アンインストール後も残る共有外部ストレージ（本体 / SDカード）の固定フォルダ
 * `<VolumeRoot>/MyDigitalRecord/` を、音楽データ・イラストデータ個別に管理するストレージ層。
 *
 *   - 音楽 (`music/`) とイラスト (`visual/`) で本体・SDカードを別々に選択可能
 *   - 本体 ⇄ SDカード 間のワンタップ移住（コピー＋サイズ検証＋元削除＋パス自動再解決）に対応
 */
internal object PersistentStorageResolver {

    private const val PREFS_NAME = "persistent_storage_prefs"
    private const val KEY_MODE = "storage_location_mode"
    private const val KEY_MUSIC_MODE = "music_storage_mode"
    private const val KEY_VISUAL_MODE = "visual_storage_mode"
    private const val APP_STORAGE_DIR_NAME = "MyDigitalRecord"
    private const val DIR_MUSIC = "music"
    private const val DIR_AUDIO = "audio"
    private const val DIR_ART = "art"
    private const val DIR_VISUAL = "visual"
    private const val DIR_IMAGES = "images"
    private const val DIR_THUMBS = "thumbnails"
    private const val DIR_RECORDINGS = "recordings"
    private const val DIR_VAULT = "vault"
    private const val FILE_VISUAL_DATA = "images_and_sets.json"
    private const val LEGACY_APP_DATA_DIR = "app_data"
    private const val LEGACY_VAULT_IMAGES = "vault_restored/images"
    private const val LEGACY_VAULT_THUMBS = "vault_restored/thumbnails"
    private const val LEGACY_MANIFEST = "drive_vault_manifest.json"
    private const val ANDROID_DATA_MARKER = "/Android/data/"
    private const val COLOR_CARD_BG = 0xFF1A1B22.toInt()
    private const val COLOR_BORDER = 0x26FFFFFF
    private const val STORAGE_CACHE_TTL_MS = 30_000L

    @Volatile
    private var cachedInternalBaseDir: File? = null

    @Volatile
    private var cachedSdBaseDir: File? = null

    @Volatile
    private var cachedSdCheckedAtMs: Long = 0L

    private data class CachedBaseDir(val dir: File, val checkedAtMs: Long)
    private val cachedResolvedDirs = ConcurrentHashMap<StorageDataCategory, CachedBaseDir>()

    fun invalidateCache() {
        cachedSdCheckedAtMs = 0L
        cachedResolvedDirs.clear()
    }

    fun getMode(context: Context): StorageLocationMode = getMode(context, StorageDataCategory.MUSIC)

    fun getMode(context: Context, category: StorageDataCategory): StorageLocationMode {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = when (category) {
            StorageDataCategory.MUSIC -> KEY_MUSIC_MODE
            StorageDataCategory.VISUAL -> KEY_VISUAL_MODE
        }
        val specific = prefs.getString(key, null)
        if (!specific.isNullOrBlank()) {
            return StorageLocationMode.fromWire(specific)
        }
        if (PersistentSyncConfigStore.restoreStorageModesIfMissing(app)) {
            val restored = prefs.getString(key, null)
            if (!restored.isNullOrBlank()) {
                return StorageLocationMode.fromWire(restored)
            }
        }
        return StorageLocationMode.fromWire(prefs.getString(KEY_MODE, StorageLocationMode.AUTO.wireName))
    }

    fun setMode(context: Context, mode: StorageLocationMode) {
        setMode(context, StorageDataCategory.MUSIC, mode, persistToExternal = false)
        setMode(context, StorageDataCategory.VISUAL, mode, persistToExternal = false)
        val app = context.applicationContext
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.wireName)
            .apply()
        PersistentSyncConfigStore.saveCurrentConfig(app)
    }

    fun setMode(
        context: Context,
        category: StorageDataCategory,
        mode: StorageLocationMode,
        persistToExternal: Boolean = true
    ) {
        val app = context.applicationContext
        val key = when (category) {
            StorageDataCategory.MUSIC -> KEY_MUSIC_MODE
            StorageDataCategory.VISUAL -> KEY_VISUAL_MODE
        }
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(key, mode.wireName)
            .apply()
        invalidateCache()
        if (persistToExternal) {
            PersistentSyncConfigStore.saveCurrentConfig(app)
        }
    }

    fun buildShortSummary(context: Context): String {
        val music = getMode(context, StorageDataCategory.MUSIC).label
        val visual = getMode(context, StorageDataCategory.VISUAL).label
        return "Music: $music / Visual: $visual"
    }

    fun hasAllFilesAccess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        }
        return true
    }

    fun createAllFilesPermissionIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
        }
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }

    fun internalBaseDir(): File {
        cachedInternalBaseDir?.let { return it }
        val dir = File(Environment.getExternalStorageDirectory(), APP_STORAGE_DIR_NAME)
        cachedInternalBaseDir = dir
        return dir
    }

    fun sdCardBaseDir(context: Context): File? {
        val now = System.currentTimeMillis()
        val checkedAt = cachedSdCheckedAtMs
        if (checkedAt > 0L && now - checkedAt < STORAGE_CACHE_TTL_MS) {
            return cachedSdBaseDir
        }
        val sdRoot = detectRemovableRoot(context.applicationContext)
        val result = sdRoot?.let { File(it, APP_STORAGE_DIR_NAME) }
        cachedSdBaseDir = result
        cachedSdCheckedAtMs = now
        return result
    }

    fun resolveBaseDir(context: Context): File = resolveBaseDir(context, StorageDataCategory.MUSIC)

    fun resolveBaseDir(context: Context, category: StorageDataCategory): File {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        cachedResolvedDirs[category]?.let { cached ->
            if (now - cached.checkedAtMs < STORAGE_CACHE_TTL_MS) {
                return cached.dir
            }
        }
        if (!hasAllFilesAccess()) {
            return app.filesDir
        }
        val internalDir = internalBaseDir()
        val resolved = when (getMode(app, category)) {
            StorageLocationMode.INTERNAL -> internalDir
            StorageLocationMode.SD_CARD -> sdCardBaseDir(app) ?: internalDir
            StorageLocationMode.AUTO -> selectAutoBaseDirFor(internalDir, sdCardBaseDir(app), category)
        }
        cachedResolvedDirs[category] = CachedBaseDir(resolved, now)
        return resolved
    }

    fun musicDir(context: Context): File =
        File(resolveBaseDir(context, StorageDataCategory.MUSIC), DIR_MUSIC).apply { mkdirs() }

    fun musicAudioDir(context: Context): File = File(musicDir(context), DIR_AUDIO).apply { mkdirs() }

    fun musicArtDir(context: Context): File = File(musicDir(context), DIR_ART).apply { mkdirs() }

    fun visualImagesDir(context: Context): File =
        File(File(resolveBaseDir(context, StorageDataCategory.VISUAL), DIR_VISUAL), DIR_IMAGES).apply { mkdirs() }

    fun visualThumbsDir(context: Context): File =
        File(File(resolveBaseDir(context, StorageDataCategory.VISUAL), DIR_VISUAL), DIR_THUMBS).apply { mkdirs() }

    fun visualRecordingsDir(context: Context): File =
        File(File(resolveBaseDir(context, StorageDataCategory.VISUAL), DIR_VISUAL), DIR_RECORDINGS).apply { mkdirs() }

    fun visualRecordingsDisplayLabel(context: Context): String {
        val baseDir = resolveBaseDir(context, StorageDataCategory.VISUAL)
        val sdBase = sdCardBaseDir(context)
        val where = when {
            sdBase != null && baseDir.absolutePath == sdBase.absolutePath -> "SDカード"
            baseDir.absolutePath == internalBaseDir().absolutePath -> "本体"
            else -> "アプリ内"
        }
        return "Visual/recordings ($where)"
    }

    /** 壁紙の全画像・セット定義 JSON の永続パス（旧 filesDir にのみ存在すれば自動コピー移行する） */
    fun visualDataFile(context: Context): File {
        val app = context.applicationContext
        val targetDir = File(resolveBaseDir(app, StorageDataCategory.VISUAL), DIR_VISUAL).apply { mkdirs() }
        val targetFile = File(targetDir, FILE_VISUAL_DATA)
        if (targetFile.isFile) {
            return targetFile
        }
        val legacyFile = File(File(app.filesDir, LEGACY_APP_DATA_DIR), FILE_VISUAL_DATA)
        if (legacyFile.isFile && targetFile.canonicalPath != legacyFile.canonicalPath) {
            runCatching { legacyFile.copyTo(targetFile, overwrite = false) }
        }
        return targetFile
    }

    fun vaultManifestFile(context: Context): File {
        val app = context.applicationContext
        val targetDir = File(resolveBaseDir(app, StorageDataCategory.VISUAL), DIR_VAULT).apply { mkdirs() }
        val targetFile = File(targetDir, LEGACY_MANIFEST)
        if (targetFile.isFile) {
            return targetFile
        }
        val legacyFile = File(app.filesDir, LEGACY_MANIFEST)
        if (legacyFile.isFile && targetFile.canonicalPath != legacyFile.canonicalPath) {
            runCatching { legacyFile.copyTo(targetFile, overwrite = false) }
        }
        return targetFile
    }

    /** 記録されていた絶対パスが無効な場合、現在の共有フォルダ配下の同名ファイルへ再解決する */
    fun resolveExistingFile(recordedPath: String?, fallbackDir: File): File? {
        if (recordedPath.isNullOrBlank()) {
            return null
        }
        val direct = File(recordedPath)
        if (direct.isFile) {
            return direct
        }
        val byName = File(fallbackDir, direct.name)
        if (byName.isFile) {
            return byName
        }
        return null
    }

    fun getStatusSummary(context: Context): StorageStatusSummary {
        val app = context.applicationContext
        val internalDir = internalBaseDir()
        val sdDir = sdCardBaseDir(app)
        val hasAccess = hasAllFilesAccess()
        val musicMode = getMode(app, StorageDataCategory.MUSIC)
        val visualMode = getMode(app, StorageDataCategory.VISUAL)
        return StorageStatusSummary(
            mode = musicMode,
            musicMode = musicMode,
            visualMode = visualMode,
            hasAllFilesAccess = hasAccess,
            activeRootDir = resolveBaseDir(app, StorageDataCategory.MUSIC),
            activeMusicDir = File(resolveBaseDir(app, StorageDataCategory.MUSIC), DIR_MUSIC),
            activeVisualDir = File(resolveBaseDir(app, StorageDataCategory.VISUAL), DIR_VISUAL),
            internalRootDir = internalDir,
            sdCardRootDir = sdDir,
            internalMusic = if (hasAccess) measureCategoryStats(internalDir, StorageDataCategory.MUSIC) else VolumeCategoryStats(0, 0L),
            sdMusic = if (hasAccess && sdDir != null) measureCategoryStats(sdDir, StorageDataCategory.MUSIC) else VolumeCategoryStats(0, 0L),
            internalVisual = if (hasAccess) measureCategoryStats(internalDir, StorageDataCategory.VISUAL) else VolumeCategoryStats(0, 0L),
            sdVisual = if (hasAccess && sdDir != null) measureCategoryStats(sdDir, StorageDataCategory.VISUAL) else VolumeCategoryStats(0, 0L),
            legacyAppDataCount = countLegacyAppFiles(app)
        )
    }

    private val migrationInProgress = AtomicBoolean(false)
    private val migrationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val MIGRATION_FREE_SPACE_MARGIN_BYTES = 64L * 1024L * 1024L

    private fun categoryDirNames(category: StorageDataCategory): List<String> = when (category) {
        StorageDataCategory.MUSIC -> listOf(DIR_MUSIC)
        StorageDataCategory.VISUAL -> listOf(DIR_VISUAL, DIR_VAULT)
    }

    private fun availableBytesForPath(targetDir: File): Long {
        var probe: File? = targetDir
        while (probe != null && !probe.exists()) {
            probe = probe.parentFile
        }
        val existing = probe ?: return -1L
        return runCatching { StatFs(existing.absolutePath).availableBytes }.getOrDefault(-1L)
    }

    /**
     * 指定カテゴリ（音楽 or イラスト）の全データを本体 ⇄ SDカード間で移住する。
     * 再生停止・未保存フラッシュ・空き容量チェック・サイズ検証を行ってから元ファイルを削除するため安全。
     */
    fun migrateCategoryBetweenVolumes(
        context: Context,
        category: StorageDataCategory,
        targetMode: StorageLocationMode,
        deleteSourceAfterVerify: Boolean = true,
        onProgress: (String) -> Unit = {}
    ): StorageMigrationResult {
        val app = context.applicationContext
        if (!migrationInProgress.compareAndSet(false, true)) {
            return StorageMigrationResult(0, 0, 1, 0L, errorMessage = "別の移住処理が実行中です。")
        }
        try {
            if (!hasAllFilesAccess()) {
                return StorageMigrationResult(0, 0, 1, 0L, errorMessage = "全ファイルアクセス権限がありません。")
            }
            val internalDir = internalBaseDir()
            val sdDir = sdCardBaseDir(app)
                ?: return StorageMigrationResult(0, 0, 1, 0L, errorMessage = "SDカードが検出できません。")
            val (srcBase, dstBase) = when (targetMode) {
                StorageLocationMode.SD_CARD -> internalDir to sdDir
                StorageLocationMode.INTERNAL -> sdDir to internalDir
                StorageLocationMode.AUTO -> return StorageMigrationResult(0, 0, 0, 0L)
            }

            // 移住前に再生停止と未書き出しメタデータのフラッシュを確定させる
            onProgress("${category.label} の事前フラッシュを実行中...")
            if (category == StorageDataCategory.MUSIC) {
                MusicPlayerController.prepareForStorageMigration()
                MusicLibraryStore.flushPersistNow()
                MusicPlaybackStateStore.flushPendingSave()
            } else {
                DataManager.flushPendingSave(app)
            }

            val dirPairs = categoryDirNames(category).map { dirName ->
                File(srcBase, dirName) to File(dstBase, dirName)
            }
            val plannedFiles = ArrayList<Pair<File, File>>()
            for ((srcDir, dstDir) in dirPairs) {
                if (!srcDir.isDirectory) continue
                val subFiles = ArrayList<File>()
                collectFilesRecursive(srcDir, subFiles)
                val srcPrefix = srcDir.absolutePath
                for (srcFile in subFiles) {
                    if (srcFile.name.endsWith(".migtmp")) continue
                    val rel = srcFile.absolutePath.removePrefix(srcPrefix).trimStart(File.separatorChar, '/')
                    plannedFiles.add(srcFile to File(dstDir, rel))
                }
            }

            if (plannedFiles.isEmpty()) {
                setMode(app, category, targetMode)
                reloadCategoryAfterMigration(app, category)
                return StorageMigrationResult(0, 0, 0, 0L)
            }

            // 移住先ボリュームの空き容量チェック（JSON は必ず上書きコピーするため常に加算）
            var neededBytes = 0L
            for ((srcFile, dstFile) in plannedFiles) {
                val isJson = srcFile.name.endsWith(".json", ignoreCase = true)
                val canSkip = !isJson && dstFile.isFile && dstFile.length() == srcFile.length() && srcFile.length() > 0L
                if (!canSkip) {
                    neededBytes += srcFile.length()
                }
            }
            val availableBytes = availableBytesForPath(dstBase)
            val requiredWithMargin = neededBytes + MIGRATION_FREE_SPACE_MARGIN_BYTES
            if (availableBytes in 0L until requiredWithMargin) {
                return StorageMigrationResult(
                    movedFiles = 0,
                    skippedFiles = 0,
                    failedFiles = 1,
                    movedBytes = 0L,
                    errorMessage = "移住先の空き容量が不足しています（必要: ${formatMb(requiredWithMargin)} / 空き: ${formatMb(availableBytes)}）"
                )
            }

            var moved = 0
            var skipped = 0
            var failed = 0
            var movedBytes = 0L

            for ((idx, pair) in plannedFiles.withIndex()) {
                val (srcFile, dstFile) = pair
                onProgress("Migrating ${category.label} (${idx + 1}/${plannedFiles.size}): ${srcFile.name}")
                val isJson = srcFile.name.endsWith(".json", ignoreCase = true)
                if (!isJson && dstFile.isFile && dstFile.length() == srcFile.length() && srcFile.length() > 0L) {
                    skipped++
                    if (deleteSourceAfterVerify) {
                        runCatching { srcFile.delete() }
                    }
                    continue
                }
                val ok = runCatching {
                    dstFile.parentFile?.mkdirs()
                    val tmp = File(dstFile.parentFile, "${dstFile.name}.migtmp")
                    srcFile.copyTo(tmp, overwrite = true)
                    val valid = tmp.isFile && tmp.length() == srcFile.length()
                    if (!valid) {
                        tmp.delete()
                        false
                    } else {
                        if (dstFile.exists()) {
                            dstFile.delete()
                        }
                        if (!tmp.renameTo(dstFile)) {
                            tmp.copyTo(dstFile, overwrite = true)
                            tmp.delete()
                        }
                        true
                    }
                }.getOrDefault(false)

                if (ok) {
                    moved++
                    movedBytes += srcFile.length()
                    if (deleteSourceAfterVerify) {
                        runCatching { srcFile.delete() }
                    }
                } else {
                    failed++
                }
            }

            if (deleteSourceAfterVerify && failed == 0) {
                for ((srcDir, _) in dirPairs) {
                    if (srcDir.isDirectory) {
                        pruneEmptyDirs(srcDir)
                    }
                }
            }

            val shouldSwitchMode = failed == 0 || (moved + skipped) > 0
            if (shouldSwitchMode) {
                setMode(app, category, targetMode)
                reloadCategoryAfterMigration(app, category)
            }
            val errMsg = if (!shouldSwitchMode) {
                "移住に失敗したため保存先を切り替えませんでした（失敗: ${failed}件）"
            } else {
                null
            }
            return StorageMigrationResult(moved, skipped, failed, movedBytes, errorMessage = errMsg)
        } finally {
            migrationInProgress.set(false)
        }
    }

    private fun reloadCategoryAfterMigration(app: Context, category: StorageDataCategory) {
        if (category == StorageDataCategory.MUSIC) {
            MusicLibraryStore.reloadFromStorage(app)
        } else {
            DataManager.loadData(app, forceReload = true)
            PromptCardManager.relocateThumbnails(app)
            PresetManager.relocateThumbnails(app)
        }
    }

    /** アプリ専用領域 (filesDir) に残っている既存コンテンツを現在の共有フォルダへ安全にコピー移行する */
    fun migrateLegacyAppData(context: Context): Int {
        val app = context.applicationContext
        if (!hasAllFilesAccess()) {
            return 0
        }
        val musicTarget = File(resolveBaseDir(app, StorageDataCategory.MUSIC), DIR_MUSIC)
        val visualBase = resolveBaseDir(app, StorageDataCategory.VISUAL)
        var copied = 0
        if (musicTarget.canonicalPath != File(app.filesDir, DIR_MUSIC).canonicalPath) {
            copied += copyDirectoryMissing(File(app.filesDir, DIR_MUSIC), musicTarget)
        }
        if (visualBase.canonicalPath != app.filesDir.canonicalPath) {
            copied += copyDirectoryMissing(
                File(app.filesDir, LEGACY_VAULT_IMAGES),
                File(File(visualBase, DIR_VISUAL), DIR_IMAGES)
            )
            copied += copyDirectoryMissing(
                File(app.filesDir, LEGACY_VAULT_THUMBS),
                File(File(visualBase, DIR_VISUAL), DIR_THUMBS)
            )
            val legacyManifest = File(app.filesDir, LEGACY_MANIFEST)
            val targetManifest = File(File(visualBase, DIR_VAULT), LEGACY_MANIFEST)
            if (legacyManifest.isFile && !targetManifest.exists()) {
                targetManifest.parentFile?.mkdirs()
                runCatching {
                    legacyManifest.copyTo(targetManifest, overwrite = false)
                    copied++
                }
            }
            val legacyVisualData = File(File(app.filesDir, LEGACY_APP_DATA_DIR), FILE_VISUAL_DATA)
            val targetVisualData = File(File(visualBase, DIR_VISUAL), FILE_VISUAL_DATA)
            if (legacyVisualData.isFile && !targetVisualData.exists()) {
                targetVisualData.parentFile?.mkdirs()
                runCatching {
                    legacyVisualData.copyTo(targetVisualData, overwrite = false)
                    copied++
                }
            }
        }
        return copied
    }

    fun showSettingsDialog(context: Context, onChanged: () -> Unit = {}) {
        val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * dp).toInt(), pad, (8 * dp).toInt())
        }
        val loadingView = TextView(context).apply {
            text = "ストレージ容量と構成を確認しています..."
            textSize = 13f
            setTextColor(Color.parseColor("#B0B5C0"))
            setPadding(0, (12 * dp).toInt(), 0, (12 * dp).toInt())
        }
        root.addView(loadingView)

        var rgMusicRef: RadioGroup? = null
        var rgVisualRef: RadioGroup? = null

        val dialog = AppleMusicSettingsUi.showFullScreen(
            context = context,
            title = "Storage Location & Migration",
            subtitle = "音楽・画像データの保存先（内蔵ストレージ / SDカード）",
            contentView = root,
            positiveLabel = "Save",
            negativeLabel = "Close"
        ) {
            val rgMusic = rgMusicRef ?: return@showFullScreen
            val rgVisual = rgVisualRef ?: return@showFullScreen
            val nextMusic = when (rgMusic.checkedRadioButtonId) {
                102 -> StorageLocationMode.INTERNAL
                103 -> StorageLocationMode.SD_CARD
                else -> StorageLocationMode.AUTO
            }
            val nextVisual = when (rgVisual.checkedRadioButtonId) {
                202 -> StorageLocationMode.INTERNAL
                203 -> StorageLocationMode.SD_CARD
                else -> StorageLocationMode.AUTO
            }
            val appCtx = context.applicationContext
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                val summaryLabel = withContext(Dispatchers.IO) {
                    setMode(appCtx, StorageDataCategory.MUSIC, nextMusic, persistToExternal = false)
                    setMode(appCtx, StorageDataCategory.VISUAL, nextVisual, persistToExternal = true)
                    MusicLibraryStore.reloadFromStorage(appCtx)
                    DataManager.loadData(appCtx, forceReload = true)
                    PromptCardManager.relocateThumbnails(appCtx)
                    PresetManager.relocateThumbnails(appCtx)
                    buildShortSummary(appCtx)
                }
                Toast.makeText(appCtx, "Storage location updated ($summaryLabel)", Toast.LENGTH_LONG).show()
                onChanged()
            }
        }
        dialog.setOnDismissListener { dialogScope.cancel() }

        fun refreshDialogContent(statusBanner: String? = null) {
            dialogScope.launch {
                val summary = withContext(Dispatchers.IO) { getStatusSummary(context) }
                root.removeAllViews()
                populateSettingsDialogContent(
                    context = context,
                    root = root,
                    summary = summary,
                    dialogScope = dialogScope,
                    dp = dp,
                    initialStatusMessage = statusBanner,
                    onRequestRefresh = { banner -> refreshDialogContent(banner) },
                    onChanged = onChanged,
                    onRadioGroupsReady = { m, v ->
                        rgMusicRef = m
                        rgVisualRef = v
                    }
                )
                AppleMusicSettingsUi.applyAppleThemeToViewTree(root)
            }
        }
        refreshDialogContent()
    }

    private fun populateSettingsDialogContent(
        context: Context,
        root: LinearLayout,
        summary: StorageStatusSummary,
        dialogScope: CoroutineScope,
        dp: Float,
        initialStatusMessage: String? = null,
        onRequestRefresh: (String?) -> Unit = {},
        onChanged: () -> Unit,
        onRadioGroupsReady: (RadioGroup, RadioGroup) -> Unit
    ) {

        val permText = TextView(context).apply {
            textSize = 12.5f
            if (summary.hasAllFilesAccess) {
                text = "● External storage access granted\nYou can choose separate storage locations (Internal / SD Card) for Music and Visual data."
                setTextColor(Color.parseColor("#86EFAC"))
            } else {
                text = "● External storage access not granted (saving in app storage)\nGrant All Files Access below to select Internal/SD Card storage and migrate data."
                setTextColor(Color.parseColor("#FCA5A5"))
            }
        }
        root.addView(permText)

        if (!summary.hasAllFilesAccess) {
            root.addView(MaterialButton(context).apply {
                text = "Grant All Files Access"
                setOnClickListener {
                    runCatching { context.startActivity(createAllFilesPermissionIntent(context)) }
                }
            })
        }

        val tvMigrationStatus = TextView(context).apply {
            textSize = 12f
            setTextColor(AppleMusicSettingsUi.COLOR_ACCENT)
            setPadding(0, (6 * dp).toInt(), 0, (4 * dp).toInt())
            if (!initialStatusMessage.isNullOrBlank()) {
                text = initialStatusMessage
                visibility = android.view.View.VISIBLE
            } else {
                visibility = android.view.View.GONE
            }
        }
        root.addView(tvMigrationStatus)

        val sdAvailable = summary.sdCardRootDir != null

        fun createCategoryCard(
            category: StorageDataCategory,
            icon: String,
            currentMode: StorageLocationMode,
            internalStats: VolumeCategoryStats,
            sdStats: VolumeCategoryStats,
            radioIdOffset: Int
        ): Pair<LinearLayout, RadioGroup> {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_CARD_BG)
                    setStroke((1 * dp).toInt(), COLOR_BORDER)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (10 * dp).toInt()
                }
            }
            card.addView(TextView(context).apply {
                text = if (icon.isNotBlank()) "$icon ${category.label}" else category.label
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            })
            card.addView(TextView(context).apply {
                textSize = 11.5f
                setTextColor(Color.parseColor("#B0B5C0"))
                setPadding(0, (4 * dp).toInt(), 0, (6 * dp).toInt())
                val sdText = if (sdAvailable) {
                    "SD Card: ${sdStats.fileCount} files (${formatMb(sdStats.totalBytes)})"
                } else {
                    "SD Card: Not detected"
                }
                text = "Internal: ${internalStats.fileCount} files (${formatMb(internalStats.totalBytes)})  /  $sdText"
            })

            val rg = RadioGroup(context)
            val rbAuto = RadioButton(context).apply {
                id = radioIdOffset + 1
                text = "Auto-detect (volume with existing data)"
            }
            val rbInternal = RadioButton(context).apply {
                id = radioIdOffset + 2
                text = "Internal Storage (fastest loading)"
            }
            val rbSd = RadioButton(context).apply {
                id = radioIdOffset + 3
                text = if (sdAvailable) "SD Card (saves internal space)" else "SD Card (not inserted)"
                isEnabled = sdAvailable
            }
            rg.addView(rbAuto)
            rg.addView(rbInternal)
            rg.addView(rbSd)
            when (currentMode) {
                StorageLocationMode.AUTO -> rg.check(rbAuto.id)
                StorageLocationMode.INTERNAL -> rg.check(rbInternal.id)
                StorageLocationMode.SD_CARD -> rg.check(if (sdAvailable) rbSd.id else rbInternal.id)
            }
            card.addView(rg)

            // 移住ボタン（すでに片方にデータが入っている場合にワンタップ移住）
            if (summary.hasAllFilesAccess && sdAvailable) {
                fun addMigrateButton(label: String, targetMode: StorageLocationMode) {
                    card.addView(MaterialButton(context).apply {
                        text = label
                        setOnClickListener {
                            AppleMusicSettingsUi.showConfirmPopup(
                                context = context,
                                title = "Migrate ${category.label}",
                                message = "Run \"$label\"?\nFiles will be copied, verified by size, removed from the source, and the storage location will switch automatically.",
                                positiveLabel = "Start Migration",
                                negativeLabel = "Cancel"
                            ) {
                                    isEnabled = false
                                    tvMigrationStatus.visibility = android.view.View.VISIBLE
                                    tvMigrationStatus.text = "Starting ${category.label} migration..."
                                    val appCtx = context.applicationContext
                                    // ダイアログを閉じても移住コピーが途中で中断されないようアプリ寿命スコープで実行する
                                    migrationScope.launch {
                                        val res = migrateCategoryBetweenVolumes(
                                            context = appCtx,
                                            category = category,
                                            targetMode = targetMode,
                                            deleteSourceAfterVerify = true
                                        ) { msg ->
                                            dialogScope.launch {
                                                tvMigrationStatus.text = msg
                                            }
                                        }
                                        val msg = res.errorMessage ?: (
                                            "${category.label} migration complete: moved ${res.movedFiles} files (${formatMb(res.movedBytes)})" +
                                                (if (res.skippedFiles > 0) " / skipped ${res.skippedFiles}" else "") +
                                                (if (res.failedFiles > 0) " / failed ${res.failedFiles}" else "")
                                        )
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                                            onChanged()
                                        }
                                        dialogScope.launch {
                                            if (res.errorMessage != null) {
                                                isEnabled = true
                                                tvMigrationStatus.text = msg
                                            } else {
                                                onRequestRefresh(msg)
                                            }
                                        }
                                    }
                                }
                            }
                        })
                }
                if (internalStats.fileCount > 0) {
                    addMigrateButton("Migrate Internal → SD Card (${internalStats.fileCount} files)", StorageLocationMode.SD_CARD)
                }
                if (sdStats.fileCount > 0) {
                    addMigrateButton("Migrate SD Card → Internal (${sdStats.fileCount} files)", StorageLocationMode.INTERNAL)
                }
            }
            return card to rg
        }

        val (musicCard, rgMusic) = createCategoryCard(
            category = StorageDataCategory.MUSIC,
            icon = "",
            currentMode = summary.musicMode,
            internalStats = summary.internalMusic,
            sdStats = summary.sdMusic,
            radioIdOffset = 100
        )
        val (visualCard, rgVisual) = createCategoryCard(
            category = StorageDataCategory.VISUAL,
            icon = "",
            currentMode = summary.visualMode,
            internalStats = summary.internalVisual,
            sdStats = summary.sdVisual,
            radioIdOffset = 200
        )
        root.addView(musicCard)
        root.addView(visualCard)

        if (summary.hasAllFilesAccess && summary.legacyAppDataCount > 0) {
            root.addView(MaterialButton(context).apply {
                text = "Migrate legacy app data (${summary.legacyAppDataCount} files) to shared folder"
                setOnClickListener {
                    isEnabled = false
                    text = "Migrating..."
                    dialogScope.launch {
                        val moved = withContext(Dispatchers.IO) {
                            val c = migrateLegacyAppData(context)
                            MusicLibraryStore.reloadFromStorage(context)
                            DataManager.loadData(context, forceReload = true)
                            c
                        }
                        Toast.makeText(context, "Migrated $moved files to shared folder", Toast.LENGTH_LONG).show()
                        onChanged()
                        text = "Migration complete ($moved files)"
                    }
                }
            })
        }
        onRadioGroupsReady(rgMusic, rgVisual)
    }

    private fun selectAutoBaseDirFor(
        internalDir: File,
        sdDir: File?,
        category: StorageDataCategory
    ): File {
        if (sdDir == null) {
            return internalDir
        }
        val internalCount = countCategoryEntriesFast(internalDir, category)
        val sdCount = countCategoryEntriesFast(sdDir, category)
        return if (sdCount > internalCount) sdDir else internalDir
    }

    private fun countCategoryEntriesFast(baseDir: File, category: StorageDataCategory): Int {
        val target = when (category) {
            StorageDataCategory.MUSIC -> File(File(baseDir, DIR_MUSIC), DIR_AUDIO)
            StorageDataCategory.VISUAL -> File(File(baseDir, DIR_VISUAL), DIR_IMAGES)
        }
        if (!target.isDirectory) return 0
        return target.list()?.size ?: 0
    }

    private fun measureCategoryStats(baseDir: File, category: StorageDataCategory): VolumeCategoryStats {
        val files = ArrayList<File>()
        for (dirName in categoryDirNames(category)) {
            val target = File(baseDir, dirName)
            if (target.isDirectory) {
                collectFilesRecursive(target, files)
            }
        }
        var count = 0
        var bytes = 0L
        for (f in files) {
            if (f.name.endsWith(".migtmp")) continue
            count++
            bytes += f.length()
        }
        return VolumeCategoryStats(count, bytes)
    }

    private fun collectFilesRecursive(dir: File, out: MutableList<File>) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                collectFilesRecursive(child, out)
            } else if (child.isFile) {
                out.add(child)
            }
        }
    }

    private fun pruneEmptyDirs(dir: File) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                pruneEmptyDirs(child)
                if (child.listFiles()?.isEmpty() == true) {
                    runCatching { child.delete() }
                }
            }
        }
    }

    private fun formatMb(bytes: Long): String {
        if (bytes <= 0L) {
            return "0 MB"
        }
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.1f MB", mb)
        }
    }

    private fun detectRemovableRoot(app: Context): File? {
        val dirs = runCatching { app.getExternalFilesDirs(null) }.getOrNull() ?: return null
        val primaryPath = runCatching { internalBaseDir().parentFile?.absolutePath ?: Environment.getExternalStorageDirectory().absolutePath }
            .getOrNull() ?: return null
        for (dir in dirs) {
            if (dir == null) {
                continue
            }
            val fullPath = dir.absolutePath
            val markerIdx = fullPath.indexOf(ANDROID_DATA_MARKER)
            if (markerIdx <= 0) {
                continue
            }
            val rootPath = fullPath.substring(0, markerIdx)
            if (rootPath == primaryPath) {
                continue
            }
            val rootFile = File(rootPath)
            if (rootFile.isDirectory && rootFile.canRead()) {
                return rootFile
            }
        }
        return null
    }

    private fun countLegacyAppFiles(app: Context): Int {
        var total = 0
        total += File(File(app.filesDir, DIR_MUSIC), DIR_AUDIO).listFiles()?.count { it.isFile } ?: 0
        total += File(app.filesDir, LEGACY_VAULT_IMAGES).listFiles()?.count { it.isFile } ?: 0
        return total
    }

    private fun copyDirectoryMissing(src: File, dst: File): Int {
        if (!src.isDirectory) {
            return 0
        }
        dst.mkdirs()
        var count = 0
        val children = src.listFiles() ?: return 0
        for (child in children) {
            val target = File(dst, child.name)
            if (child.isDirectory) {
                count += copyDirectoryMissing(child, target)
            } else if (child.isFile && !target.exists()) {
                runCatching {
                    child.copyTo(target, overwrite = false)
                    count++
                }
            }
        }
        return count
    }
}
