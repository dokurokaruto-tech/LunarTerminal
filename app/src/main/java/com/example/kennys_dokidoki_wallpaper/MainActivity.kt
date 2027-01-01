package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import java.io.FileInputStream
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.random.Random

class MainActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {

    /** アプリが所有していない画像もOSの承認ダイアログで削除するための仕掛け */
    private val imageDeletionRequester = ImageDeletionRequester(this)

    private lateinit var allImagesAdapter: AllImagesAdapter
    private lateinit var imageSetAdapter: ImageSetAdapter
    private lateinit var tagPromptAdapter: TagPromptAdapter
    internal lateinit var promptCardAdapter: PromptCardAdapter
    internal lateinit var presetAdapter: PresetAdapter
    internal lateinit var baseModelAdapter: BaseModelAdapter
    internal var switchingBaseModel = false
    private lateinit var settingsLayout: LinearLayout
    private lateinit var layoutBuilder: View
    internal lateinit var builderScroll: NestedScrollView
    internal lateinit var promptBuilderAppleUi: PromptBuilderAppleUi
    private lateinit var recyclerViewAllImages: RecyclerView
    private lateinit var recyclerViewSets: RecyclerView
    private lateinit var recyclerViewTagPrompts: RecyclerView
    internal lateinit var recyclerViewPromptCards: RecyclerView
    internal lateinit var recyclerViewPresets: RecyclerView
    private lateinit var fabAdd: FloatingActionButton
    private lateinit var fabAddPromptCategory: FloatingActionButton
    private lateinit var bottomNavVisual: BottomNavigationView
    private var syncingBottomNav = false
    internal lateinit var selectedStripAdapter: SelectedCardStripAdapter
    internal lateinit var selectedStrip: CollapsibleCardStrip
    private var isStripCollapsed = false
    internal lateinit var recyclerSelectedCards: RecyclerView
    internal var lastStripPad = -1
    internal lateinit var btnUndo: View
    internal lateinit var btnRedo: View
    internal lateinit var generationRing: ProgressRingView
    internal lateinit var generationOverallRing: ProgressRingView

    // ===== プロンプトビルダーの undo/redo =====
    internal val builderHistory = mutableListOf<BuilderSnapshot>()

    internal val isBaseModelAdapterReady: Boolean get() = ::baseModelAdapter.isInitialized
    internal val isPresetAdapterReady: Boolean get() = ::presetAdapter.isInitialized
    internal val isPromptCardAdapterReady: Boolean get() = ::promptCardAdapter.isInitialized
    internal val isRecyclerViewPromptCardsReady: Boolean get() = ::recyclerViewPromptCards.isInitialized
    internal val isPromptBuilderAppleUiReady: Boolean get() = ::promptBuilderAppleUi.isInitialized
    internal val isSelectedStripReady: Boolean get() = ::selectedStrip.isInitialized
    internal val isBtnGenerateConcatenatedTopReady: Boolean get() = ::btnGenerateConcatenatedTop.isInitialized
    internal val isBtnSwitchColumnsReady: Boolean get() = ::btnSwitchColumns.isInitialized
    internal val isUndoRedoReady: Boolean get() = ::btnUndo.isInitialized && ::btnRedo.isInitialized
    internal val isGenerationRingsReady: Boolean get() = ::generationRing.isInitialized && ::generationOverallRing.isInitialized
    internal val isBtnRestorePipReady: Boolean get() = ::btnRestorePip.isInitialized
    internal var builderHistoryCursor = -1
    internal var suspendBuilderHistory = false
    internal var builderSelectionUiRefreshPosted = false

    private lateinit var selectionActionBar: LinearLayout
    private lateinit var tvSelectionCount: TextView
    private lateinit var allImagesActionBar: LinearLayout
    private lateinit var imageSetsActionBar: LinearLayout
    private lateinit var cbShowTags: CheckBox
    private lateinit var btnVisualCloudSync: View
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
    private lateinit var btnSortDirection: ImageButton
    private lateinit var tvFilterCount: TextView
    internal lateinit var btnGenerateConcatenatedTop: MaterialButton
    private lateinit var btnViewGenerated: Button
    internal lateinit var btnRestorePip: Button
    internal lateinit var btnSwitchColumns: Button
    private val pipPresenceListener: (Boolean) -> Unit = {
        runOnUiThread { syncBuilderRestorePipButton() }
    }

    // Generation Settings Views
    internal lateinit var tvSettingResolution: TextView
    internal lateinit var tvSettingSteps: TextView
    internal lateinit var tvSettingBatch: TextView
    internal lateinit var tvSettingSampler: TextView

    // Generation Settings Values
    internal var genWidth = 720
    internal var genHeight = 1280
    internal var genSteps = 20
    internal var genBatchCount = 1
    internal var genSampler = "Euler a"
    internal var genCfgScale = BuilderGenSettingPolicy.DEFAULT_CFG_SCALE
    internal var genSeedLock: Long? = null
    internal var genBaseNegativePrompt = ""

    // いま出している機能。ボトムメニューの代わりに状態をここで持つ
    private var currentSectionId: Int = R.id.nav_all_images
    private var currentFilterTarget: String? = null
    private var currentFilterHas: Boolean = true
    private var isSortAscending: Boolean = true
    internal var promptCardColumnCount = 2

    internal var tempCardThumbnailUri: Uri? = null
    internal var ivDialogThumbnailPreview: ImageView? = null

    private lateinit var promptItemTouchHelper: ItemTouchHelper
    private lateinit var presetItemTouchHelper: ItemTouchHelper

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.action == MotionEvent.ACTION_DOWN) {
            val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_SHOW_SET_NAME")
            intent.setPackage(packageName)
            sendBroadcast(intent)
        }
        return super.dispatchTouchEvent(ev)
    }

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val urisString = data?.getStringArrayListExtra("selected_uris")
            if (urisString.isNullOrEmpty()) {
                return@registerForActivityResult
            }
            lifecycleScope.launch(Dispatchers.IO) {
                var addedCount = 0
                val newlyAdded = ArrayList<ImageEntry>()
                for (uriStr in urisString) {
                    val srcUri = Uri.parse(uriStr)
                    val managedUri = ManagedVisualStorage.copyIntoManagedDir(this@MainActivity, srcUri) ?: continue
                    val managedStr = managedUri.toString()
                    if (DataManager.allImages.none { it.uri.toString() == managedStr }) {
                        val entry = ImageEntry(managedUri)
                        DataManager.allImages.add(entry)
                        newlyAdded.add(entry)
                        addedCount++
                    }
                }
                if (newlyAdded.isNotEmpty()) {
                    PngPromptTagExtractor.enrichEmptyEntries(this@MainActivity, newlyAdded)
                }
                if (addedCount > 0) {
                    DataManager.saveData(this@MainActivity)
                }
                withContext(Dispatchers.Main) {
                    allImagesAdapter.notifyDataSetChanged()
                    if (addedCount > 0) {
                        Toast.makeText(
                            this@MainActivity,
                            "${addedCount}枚を MyDigitalRecord へコピーして追加しました",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private val importTavernCardLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                processImportedTavernCard(uri)
            }
        }
    }

    private val civitaiBrowserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            refreshBaseModels(silent = true)
        }
    }

    private fun processImportedTavernCard(sourceUri: Uri) {
        try {
            val inputStream = contentResolver.openInputStream(sourceUri)
            if (inputStream == null) {
                Toast.makeText(this, "ファイルを開けなかったわ。", Toast.LENGTH_SHORT).show()
                return
            }

            val json = TavernCardParser.parsePng(inputStream)
            if (json == null) {
                AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                    .setTitle("インポート失敗")
                    .setMessage("選択したPNG画像からキャラクター情報（Tavern/Chub仕様）が見つからなかったわ。通常の画像としてアルバムに追加する？")
                    .setPositiveButton("通常の画像として追加") { _, _ ->
                        val localUri = TavernCardParser.copyUriToLocalFiles(this, sourceUri, "imported_image", "png") ?: sourceUri
                        if (DataManager.allImages.none { it.uri.toString() == localUri.toString() }) {
                            DataManager.allImages.add(ImageEntry(localUri))
                            DataManager.saveData(this)
                            applyQuickFilter()
                            Toast.makeText(this, "通常の画像として追加したわよ！", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
                return
            }

            val charData = TavernCardParser.extractCharacterData(json)

            // ここで編集ダイアログを表示するわよ！
            CharacterImportEditor.showImportEditorDialog(this, charData) { editedCharData ->
                val formattedText = TavernCardParser.formatDescriptionText(editedCharData)
                val localUri = TavernCardParser.copyUriToLocalFiles(this, sourceUri, "tavern_character", "png") ?: sourceUri

                val newEntry = ImageEntry(
                    uri = localUri,
                    description = formattedText
                )

                // 「chub」タグを自動付与して、タグが存在しない場合は「その他」に自動生成するわ♡
                TagManager.addTag(this, "chub")
                newEntry.tags.add("chub")

                if (DataManager.allImages.none { it.uri.toString() == localUri.toString() }) {
                    DataManager.allImages.add(newEntry)
                    DataManager.saveData(this)
                    applyQuickFilter()

                    AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                        .setTitle("🎭 キャラクターインポート完了")
                        .setMessage("『${editedCharData.name}』のインポートに成功したわよ！\n\n【最初のセリフ】:\n${editedCharData.firstMes.ifEmpty { "（未設定）" }}\n\nチャット画面を開くと、このセリフから会話がスタートするわ☆")
                        .setPositiveButton("チャットを開始") { _, _ ->
                            val intent = Intent(this, ChatOverlayActivity::class.java).apply {
                                putExtra("IMAGE_URI", localUri.toString())
                            }
                            startActivity(intent)
                        }
                        .setNegativeButton("一覧に戻る", null)
                        .show()
                } else {
                    Toast.makeText(this, "このキャラクター画像は既に登録されているわ。", Toast.LENGTH_SHORT).show()
                }
            }

        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "エラーが発生しました: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showAddImageOptionsDialog() {
        val options = arrayOf(
            "🖼️ ギャラリーから画像を選択 (通常)",
            "📁 フォルダから一括取り込み（サブフォルダ含む）",
            "🎭 Chub / Tavern キャラカードをインポート (PNG)",
            "🌐 Chub.ai から直接インポート (アプリ内ブラウザ)",
            getString(R.string.concierge_menu_ask)
        )
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("画像の追加方法を選択")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val intent = Intent(this, CustomFilePickerActivity::class.java)
                        pickImagesLauncher.launch(intent)
                    }
                    1 -> pickRecursiveImportFolderLauncher.launch(null)
                    2 -> {
                        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "image/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                        importTavernCardLauncher.launch(intent)
                    }
                    3 -> {
                        val intent = Intent(this, ChubBrowserActivity::class.java)
                        startActivity(intent)
                    }
                    4 -> JevConciergeDialog.show(this, ConciergeEntry.ALL_IMAGES, conciergeHost())
                }
            }
            .show()
    }

    /** 采配コンシェルジュの実行口。適用・選択・遷移はメインスレッドで受ける */
    private fun conciergeHost(): ConciergeHost = object : ConciergeHost {
        override fun refreshBuilder() {
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            notifyLiveBatchBuilderChanged()
        }

        override fun refreshTags() {
            tagPromptAdapter.refreshItemsFromManager()
            applyQuickFilter()
        }

        override fun applyPreset(preset: Preset) {
            this@MainActivity.applyPreset(preset)
        }

        override fun selectCards(ids: Collection<String>, mode: CardSelectionMode) {
            val valid = ids.filter { id ->
                PromptCardManager.promptCards.any { it.id == id }
            }.toSet()
            val replace = mode == CardSelectionMode.REPLACE
            if (replace && valid.isEmpty()) {
                return
            }
            val changed = mutableSetOf<String>()
            if (replace) {
                changed += PromptCardManager.selectionLevels.keys
                PromptCardManager.selectionLevels.clear()
            }
            valid.forEach {
                if (PromptCardManager.selectionLevels.put(it, 1) != 1) {
                    changed += it
                }
            }
            if (changed.isEmpty()) {
                return
            }
            PromptCardManager.saveInteractiveState(this@MainActivity)
            changed.forEach { promptCardAdapter.notifyCardChanged(it) }
            val hasSelection = PromptCardManager.selectionLevels.isNotEmpty() ||
                PromptCardManager.randomEnabledCategories.isNotEmpty()
            btnGenerateConcatenatedTop.isEnabled = hasSelection
            btnGenerateConcatenatedTop.alpha = if (hasSelection) 1.0f else 0.5f
            scheduleBuilderSelectionUiRefresh()
        }

        override fun filterImages(tag: String) {
            showSection(R.id.nav_all_images)
            currentFilterTarget = tag
            currentFilterHas = true
            applyQuickFilter()
            Toast.makeText(this@MainActivity, "タグ『$tag』で絞り込みました。", Toast.LENGTH_SHORT).show()
        }

        override fun startGeneration() {
            showSection(R.id.nav_builder)
            btnGenerateConcatenatedTop.performClick()
        }

        override fun selectionSnapshot(): Map<String, Int> =
            PromptCardManager.selectionLevels.toMap()

        override fun restoreSelection(levels: Map<String, Int>) {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(levels)
            PromptCardManager.saveInteractiveState(this@MainActivity)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
            commitBuilderState()
        }

        override fun builderSnapshot(): ConciergeBuilderState = ConciergeBuilderState(
            selection = PromptCardManager.selectionLevels.toMap(),
            random = PromptCardManager.randomEnabledCategories.toSet(),
            width = genWidth,
            height = genHeight,
            steps = genSteps,
            batch = genBatchCount,
            sampler = genSampler
        )

        override fun restoreBuilder(state: ConciergeBuilderState) {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(state.selection)
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(state.random)
            genWidth = state.width
            genHeight = state.height
            genSteps = state.steps
            genBatchCount = state.batch
            genSampler = state.sampler
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putInt("gen_width", genWidth)
                .putInt("gen_height", genHeight)
                .putInt("gen_steps", genSteps)
                .putInt("gen_batch_count", genBatchCount)
                .putString("gen_sampler", genSampler)
                .apply()
            updateGenSettingsUI()
            PromptCardManager.saveCards(this@MainActivity)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
            commitBuilderState()
        }

        override fun filterSnapshot(): ConciergeFilterState =
            ConciergeFilterState(currentFilterTarget, currentFilterHas)

        override fun setFilter(target: String?, has: Boolean) {
            showSection(R.id.nav_all_images)
            currentFilterTarget = target
            currentFilterHas = has
            applyQuickFilter()
        }

        override fun openBulkThumbnails(kind: ThumbKind, category: String, onDone: (Int) -> Unit) {
            if (kind == ThumbKind.CARD) {
                val cards = PromptCardManager.promptCards.filter { it.category == category }
                if (cards.isEmpty()) {
                    Toast.makeText(this@MainActivity, "このカテゴリーには対象がありません。", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return
                }
                BulkThumbnailDialog.show(
                    this@MainActivity,
                    "カードの一括サムネイル",
                    cards.map { BulkThumbnailPickerPolicy.entry(it.id, it.label, it.thumbnailUri?.toString()) }
                ) { ids ->
                    val items = cards.filter { it.id in ids.toSet() }.map { card ->
                        val (prompt, negative) = getConcatenatedPromptForCard(card.mainPrompt, card.negativePrompt)
                        ThumbnailBindPolicy.Item(
                            ThumbnailBindPolicy.Target.card(card.id),
                            thumbnailRequest(prompt, negative)
                        )
                    }
                    onDone(if (ThumbnailGenerationCoordinator.start(this@MainActivity, items)) ids.size else 0)
                }
            } else {
                val presets = PresetManager.presets.filter { it.category == category }
                if (presets.isEmpty()) {
                    Toast.makeText(this@MainActivity, "このカテゴリーには対象がありません。", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return
                }
                BulkThumbnailDialog.show(
                    this@MainActivity,
                    "プリセットの一括サムネイル",
                    presets.map { BulkThumbnailPickerPolicy.entry(it.id, it.name, it.thumbnailUri?.toString()) }
                ) { ids ->
                    val items = presets.filter { it.id in ids.toSet() }.mapNotNull { preset ->
                        val request = thumbnailRequestForPreset(preset) ?: return@mapNotNull null
                        ThumbnailBindPolicy.Item(ThumbnailBindPolicy.Target.preset(preset.id), request)
                    }
                    if (items.isEmpty()) {
                        Toast.makeText(this@MainActivity, "カードもランダム対象も無い。", Toast.LENGTH_SHORT).show()
                        onDone(0)
                        return@show
                    }
                    onDone(if (ThumbnailGenerationCoordinator.start(this@MainActivity, items)) ids.size else 0)
                }
            }
        }
    }

    internal val pickCardThumbnailLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = result.data?.data
            if (uri != null) {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                tempCardThumbnailUri = uri
                loadThumbnailPreview(uri)
            }
        }
    }

    /**
     * 編集ダイアログのサムネイルプレビューを更新する。
     * 画像本来の比率を保ったまま表示するため、リアル画像を読み込むときは
     * ImageView に設定された tint を解除する（かけたままだと単色化されてしまう）。
     * 画像がないときはギャラリーアイコンを淡色で表示する。
     */
    internal fun loadThumbnailPreview(uri: Uri?) {
        val iv = ivDialogThumbnailPreview ?: return
        if (uri != null) {
            iv.imageTintList = null
            Glide.with(this)
                .load(uri)
                .diskCacheStrategy(ImageStoragePolicy.glideDiskCache(uri))
                .into(iv)
        } else {
            iv.setImageResource(android.R.drawable.ic_menu_gallery)
            iv.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#CAC4D0"))
        }
    }

    private val pickSaveFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, 
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            prefs.edit().putString("gen_save_folder_uri", uri.toString()).apply()
            Toast.makeText(this, "保存先フォルダーを設定しました。", Toast.LENGTH_SHORT).show()
            updateSaveFolderDisplay()
        }
    }

    private val pickThumbnailSaveFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, 
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            prefs.edit().putString("gen_thumbnail_save_folder_uri", uri.toString()).apply()
            Toast.makeText(this, "サムネイルの保存先を設定しました。", Toast.LENGTH_SHORT).show()
            updateSaveFolderDisplay()
        }
    }

    private val pickRelinkFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        runRelinkFromTree(uri)
    }

    private val pickRecursiveImportFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        runRecursiveFolderImport(uri)
    }

    private val relinkMediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.any { it }) {
            executeMediaStoreRelink()
        } else {
            Toast.makeText(this, "画像へのアクセス権限が必要です。", Toast.LENGTH_LONG).show()
        }
    }

    private val mediaRenameWriteRequestLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            runTimestampRename(RenamePromptMode.SKIP_PROMPT)
        } else {
            Toast.makeText(this, "リネームの変更許可がキャンセルされました。", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickDbJsonLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            runMigration(uri)
        }
    }

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { outputStream ->
                    if (BackupManager.exportBackup(this, outputStream)) {
                        Toast.makeText(this, "バックアップを保存したわよ！✨", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "バックアップの保存に失敗したわ…", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(this, "エラーが発生したわ: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
                .setTitle("復元の確認")
                .setMessage("選択したファイルから復元しますか？\n現在の全てのタグ、画像、プロンプト、プリセットなどのデータが上書きされるわよ！")
                .setPositiveButton("復元する") { _, _ ->
                    try {
                        contentResolver.openInputStream(uri)?.use { inputStream ->
                            if (BackupManager.importBackup(this, inputStream)) {
                                TagManager.loadTags(this, forceReload = true)
                                DataManager.loadData(this, forceReload = true)
                                PromptCardManager.loadCards(this)
                                PresetManager.loadPresets(this)
                                
                                tagPromptAdapter.refreshItemsFromManager()
                                allImagesAdapter.notifyDataSetChanged()
                                applyQuickFilter()
                                
                                Toast.makeText(this, "データを復元したわよ！復活！✨", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this, "データの復元に失敗したわ…", Toast.LENGTH_LONG).show()
                            }
                        }
                    } catch (e: Exception) {
                        Toast.makeText(this, "エラーが発生したわ: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
    }

    private var tvSaveFolderDisplay: TextView? = null
    private var tvThumbFolderDisplay: TextView? = null
    private var tvThreePowerSummary: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TagManager.loadTags(this)
        PromptCardManager.loadCards(this)
        PresetManager.loadPresets(this)
        
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        isSortAscending = settingsPrefs.getBoolean("sort_ascending", true)
        promptCardColumnCount = settingsPrefs.getInt("prompt_card_columns", 2)
        
        loadBuilderGenSettingsFromPrefs()
        
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        setupUI()
        showSection(sectionIdFrom(intent))
        observeGenerationProgress()
        // アプリを閉じている間もPC側で続いたジョブへ再接続する。
        // 問い合わせが終わるまで生成ボタンを新規受付に使わせず、二重送信を防ぐ。
        if (GenerationAgentClient.hasPendingJob(this)) {
            GenerationProgressManager.startGeneration(
                batchMode = true,
                total = 1,
                silent = false
            )
            if (!GenerationProgressActivity.isPipActive &&
                !GenerationPipExpandPolicy.shouldSuppressPipRelaunch()
            ) {
                startActivity(Intent(this, GenerationProgressActivity::class.java))
            }
        }
        ThumbnailGenerationCoordinator.ensureWatching(this)
        // 生成ジョブの有無や以前の「聞いた」記録は見ない。
        // いまホーム壁紙でなければ、インストール直後の最初の画面で必ず出す。
        window.decorView.post { WallpaperSetupCoordinator.offerIfNeeded(this) }

        getSharedPreferences("wallpaper_prefs", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(this)
        getSharedPreferences("settings", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(this)
        
        updateActiveImageHighlight()

        // 画像一覧の読み込み・サムネ復旧・自動バックアップは画面表示を止めないよう裏スレッドで実行する
        lifecycleScope.launch(Dispatchers.IO) {
            val loadedNow = !DataManager.isLoaded
            if (loadedNow) {
                DataManager.loadData(this@MainActivity)
            }
            runCatching { ThumbnailLocalCache.adoptExisting(this@MainActivity) }
            runCatching {
                DriveBackupSync.pullPromptCardInboxIfNeeded(
                    context = this@MainActivity,
                    onCardsUpdated = {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                if (::promptCardAdapter.isInitialized) {
                                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                                }
                                if (::selectedStripAdapter.isInitialized) {
                                    updateSelectedCardStrip()
                                }
                            }
                        }
                    }
                )
            }
            runCatching {
                val builderSync = PromptBuilderCloudSync.syncNow(this@MainActivity)
                if (builderSync.hasChanges) {
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) {
                            refreshPromptBuilderUiAfterCloudSync()
                        }
                    }
                }
            }
            runCatching {
                DriveBackupSync.restoreBrokenThumbnailsFromDrive(
                    context = this@MainActivity,
                    onBatchUpdated = {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                if (::promptCardAdapter.isInitialized) {
                                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                                }
                                if (::selectedStripAdapter.isInitialized) {
                                    updateSelectedCardStrip()
                                }
                                if (::presetAdapter.isInitialized) {
                                    presetAdapter.updateList(PresetManager.presets)
                                }
                            }
                        }
                    }
                )
            }
            runCatching { BackupManager.initializeLastKnownCounts(this@MainActivity) }
            runCatching { BackupManager.createAutoBackup(this@MainActivity) }
            if (loadedNow) {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        refreshAllUI()
                        updateActiveImageHighlight()
                    }
                }
            }
        }
        window.decorView.post { maybePromptDriveVaultSyncOnStartup() }
    }

    private fun observeGenerationProgress() {
        lifecycleScope.launch {
            GenerationProgressManager.state.collect { state ->
                runOnUiThread {
                if (state.isGenerating) {
                    // 生成中は割り込み・停止メニューを開く。
                    btnGenerateConcatenatedTop.text = "生成操作"
                    btnGenerateConcatenatedTop.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF3366"))

                    // 通常画像だけでなく、プロンプトカード／プリセットカードの
                    // サムネイル生成(silent)でも同じ角丸プログレスバーを表示する。
                    // silent はPiPを出さないという意味であり、トップバーの進捗は隠さない。
                    if (::generationRing.isInitialized && ::generationOverallRing.isInitialized) {
                        val current = GenerationRingProgressPolicy.currentImage(
                            state.currentImageProgress.takeIf { it > 0f || state.completedCount > 0 },
                            state.progress,
                            state.completedCount,
                            state.totalBatch
                        )
                        val overall = GenerationRingProgressPolicy.overall(
                            state.completedCount,
                            state.totalBatch,
                            current
                        )
                        generationRing.visibility = View.VISIBLE
                        generationOverallRing.visibility = View.VISIBLE
                        generationRing.setProgress(current)
                        generationOverallRing.setProgress(overall)
                        syncGenerationRing()
                    }

                    // PiPが閉じてる時だけ復活ボタンを出すわよ。
                    // ただしサムネイル生成(silent)ではPiP画面がないので出さない
                    // （これを出すとトップバーのボタンが詰まってタイトル/生成ボタンが縦長になる）。
                    syncBuilderRestorePipButton()
                } else {
                    btnGenerateConcatenatedTop.text = "生成"
                    btnGenerateConcatenatedTop.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FA2D48"))
                    if (::generationRing.isInitialized) {
                        generationRing.visibility = View.GONE
                        generationRing.setProgress(0f)
                    }
                    if (::generationOverallRing.isInitialized) {
                        generationOverallRing.visibility = View.GONE
                        generationOverallRing.setProgress(0f)
                    }
                    syncBuilderRestorePipButton()
                }
                }
            }
        }
        handleChatConciergeExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra(HomeSection.EXTRA_KEY) || intent.hasExtra(EXTRA_SECTION_ID)) {
            showSection(sectionIdFrom(intent))
        }
        handleChatConciergeExtras(intent)
    }

    /** チャット画面のコンシェルジュからの依頼。生成開始と画像絞り込みを受け付ける */
    private fun handleChatConciergeExtras(intent: Intent?) {
        if (intent == null) {
            return
        }
        if (intent.getBooleanExtra("concierge_auto_generate", false)) {
            intent.removeExtra("concierge_auto_generate")
            showSection(R.id.nav_builder)
            btnGenerateConcatenatedTop.post { btnGenerateConcatenatedTop.performClick() }
        }
        if (intent.hasExtra("concierge_filter_apply")) {
            intent.removeExtra("concierge_filter_apply")
            val tag = intent.getStringExtra("concierge_filter_tag")
            intent.removeExtra("concierge_filter_tag")
            showSection(R.id.nav_all_images)
            currentFilterTarget = tag
            currentFilterHas = tag != null
            applyQuickFilter()
            if (tag != null) {
                Toast.makeText(this, "タグ『$tag』で絞り込みました。", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        getSharedPreferences("wallpaper_prefs", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(this)
        getSharedPreferences("settings", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(this)
        GenerationPipPresence.removeListener(pipPresenceListener)
    }

    override fun onResume() {
        super.onResume()
        TagManager.loadTags(this)
        if (!DataManager.isLoaded) {
            lifecycleScope.launch(Dispatchers.IO) {
                DataManager.loadData(this@MainActivity)
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        refreshAllUI()
                        updateActiveImageHighlight()
                    }
                }
            }
        }
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        loadBuilderGenSettingsFromPrefs()
        updateGenSettingsUI()
        tvThreePowerSummary?.text = ThreeJsPowerStore.buildSummaryText(this)
        applyQuickFilter()
        imageSetAdapter.notifyDataSetChanged()
        tagPromptAdapter.refreshItemsFromManager()
        presetAdapter.updateList(PresetManager.presets)
        promptCardAdapter.updateList(PromptCardManager.promptCards)
        updateSelectedCardStrip()
        syncBuilderRestorePipButton()
        resumePendingCivitaiImport()
        applyPendingBuilderCardSet()
        if (currentSectionId == R.id.nav_builder) {
            syncPromptBuilderFromCloudAsync(force = false)
        }
    }

    override fun onPause() {
        super.onPause()
        PromptBuilderCloudSync.flushPendingPushesAsync(this)
    }

    private fun refreshPromptBuilderUiAfterCloudSync() {
        if (::promptCardAdapter.isInitialized) {
            promptCardAdapter.updateList(PromptCardManager.promptCards)
        }
        if (::presetAdapter.isInitialized) {
            presetAdapter.updateList(PresetManager.presets)
        }
        if (::selectedStripAdapter.isInitialized) {
            updateSelectedCardStrip()
        }
        refreshPresetMatchHighlight(forceRebind = true)
        if (::promptBuilderAppleUi.isInitialized) {
            promptBuilderAppleUi.refreshState()
        }
    }

    private fun syncPromptBuilderFromCloudAsync(force: Boolean = false) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching {
                PromptBuilderCloudSync.syncNow(this@MainActivity, force = force)
            }.getOrNull() ?: return@launch
            if (result.hasChanges) {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        refreshPromptBuilderUiAfterCloudSync()
                    }
                }
            }
        }
    }

    /** 閲覧画面で確定したカード構成（と生成時の解像度）を受け取り、今のセットを上書きする。 */
    private fun applyPendingBuilderCardSet() {
        val request = BuilderCardSetHandoff.consume() ?: return
        val available = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
        val selection = BuilderCardSetApplyPolicy.selectionFor(request.source, request.mode, available)
        val randomCategories = BuilderCardSetApplyPolicy.randomCategoriesFor(request.source, request.mode)
        val resolution = BuilderCardSetApplyPolicy.resolutionFor(request.source)
        if (selection.isEmpty() && randomCategories.isEmpty()) {
            Toast.makeText(this, BuilderCardSetApplyPolicy.EMPTY_CARDS, Toast.LENGTH_LONG).show()
            return
        }
        suspendBuilderHistory = true
        try {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(selection)
            // そのまま復元は当たりを固定選択にし分類をオフ、ランダマイザー再現は
            // 分類をオンのまま残し当たったカードだけ次の抽選に任せ直す。
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(randomCategories)
            PromptCardManager.saveInteractiveState(this)
            if (resolution != null) {
                genWidth = resolution.first
                genHeight = resolution.second
                saveGenSettings()
            }
            showSection(R.id.nav_builder)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
        } finally {
            suspendBuilderHistory = false
        }
        commitBuilderState()
        refreshPresetMatchHighlight(forceRebind = true)
        Toast.makeText(
            this,
            BuilderCardSetApplyPolicy.appliedLabel(selection.size, randomCategories, resolution),
            Toast.LENGTH_SHORT
        ).show()
    }

    // An import interrupted by app kill completes here: PC kept downloading.
    private fun resumePendingCivitaiImport() {
        val pending = CivitaiImportStore.loadPending(this)
        if (pending == null) {
            CivitaiImportStore.takeLastError(this)?.let {
                Toast.makeText(this, "前回のインポートは失敗: $it", Toast.LENGTH_LONG).show()
            }
            return
        }
        lifecycleScope.launch {
            val done = try {
                CivitaiImportFinalizer.awaitAndFinalize(this@MainActivity, pending, null)
            } catch (_: Exception) {
                null
            }
            if (done == true) {
                promptCardAdapter.updateList(PromptCardManager.promptCards)
                Toast.makeText(this@MainActivity, "インポート完了: ${pending.label}", Toast.LENGTH_LONG).show()
            } else if (done == false) {
                CivitaiImportStore.takeLastError(this@MainActivity)?.let {
                    Toast.makeText(this@MainActivity, "インポート失敗: $it", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        val watchKeys = listOf("all_images", "image_sets", DataManager.KEY_REVISION, "tag_prompts", "active_image_index", "active_album_name", "show_tags_on_thumbnail", "sort_ascending")
        if (key in watchKeys) {
            runOnUiThread {
                if (!DataManager.isLoaded) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        DataManager.loadData(this@MainActivity)
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                updateActiveImageHighlight()
                                applyQuickFilter()
                                imageSetAdapter.notifyDataSetChanged()
                            }
                        }
                    }
                }
                TagManager.loadTags(this)
                if (key == "sort_ascending") {
                    isSortAscending = sharedPreferences?.getBoolean("sort_ascending", true) ?: true
                    updateSortDirectionIcon()
                }
                updateActiveImageHighlight()
                applyQuickFilter()
                imageSetAdapter.notifyDataSetChanged()
                tagPromptAdapter.refreshItemsFromManager()
            }
        }
    }

    private fun updateActiveImageHighlight() {
        if (!::allImagesAdapter.isInitialized) return
        val home = DataManager.getActiveWallpaperImage(this, forChat = false)
        val chat = DataManager.getActiveWallpaperImage(this, forChat = true)
        allImagesAdapter.homeImageUri = home?.uri?.toString()
        allImagesAdapter.chatImageUri = chat?.uri?.toString()
        allImagesAdapter.activeImageUri = home?.uri?.toString() ?: chat?.uri?.toString()
        
        if (::recyclerViewAllImages.isInitialized) {
            recyclerViewAllImages.invalidateItemDecorations()
        }
    }

    private fun setupUI() {
        fabAdd = findViewById(R.id.fab_add_album)
        recyclerViewAllImages = findViewById(R.id.recycler_view_all_images)
        recyclerViewSets = findViewById(R.id.recycler_view_sets)
        recyclerViewTagPrompts = findViewById(R.id.recycler_view_tag_prompts)
        layoutBuilder = findViewById(R.id.layout_builder)
        builderScroll = findViewById(R.id.builder_scroll)
        recyclerViewPromptCards = findViewById(R.id.recycler_view_prompt_cards)
        recyclerViewPresets = findViewById(R.id.recycler_view_presets)
        fabAddPromptCategory = findViewById(R.id.fab_add_prompt_category)
        bottomNavVisual = findViewById(R.id.bottom_nav_visual)
        // ルートViewでシステムバー下余白を適用済みなので、ボトムバー側の二重余白を防ぐ。
        ViewCompat.setOnApplyWindowInsetsListener(bottomNavVisual) { v, insets ->
            v.setPadding(0, 0, 0, 0)
            insets
        }
        bottomNavVisual.setOnItemSelectedListener { item ->
            if (syncingBottomNav || item.itemId == currentSectionId) {
                return@setOnItemSelectedListener true
            }
            showSection(item.itemId)
            true
        }
        
        selectionActionBar = findViewById(R.id.selection_action_bar)
        tvSelectionCount = findViewById(R.id.tv_selection_count)
        allImagesActionBar = findViewById(R.id.all_images_action_bar)
        val visualThemeBtn = TextView(this).apply {
            text = "テーマ"
            textSize = 12f
            setTextColor(Color.parseColor("#F5F5F7"))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            val dp = resources.displayMetrics.density
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(Color.parseColor("#2A2238"))
                setStroke((1f * dp).toInt().coerceAtLeast(1), Color.parseColor("#6B5B8A"))
            }
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (6 * dp).toInt()
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            setOnClickListener {
                LunarThemeManager.showThemePickerDialog(this@MainActivity) {
                    SettingsHubBuilder.refreshRootView(settingsLayout)
                    if (LunarThemeManager.hasActiveVisualTheme(this@MainActivity)) {
                        startActivity(Intent(this@MainActivity, VisualThemeActivity::class.java))
                    }
                }
            }
        }
        allImagesActionBar.addView(visualThemeBtn)
        imageSetsActionBar = findViewById(R.id.image_sets_action_bar)

        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)

        cbShowTags = findViewById(R.id.cb_show_tags)
        btnVisualCloudSync = findViewById(R.id.btn_visual_cloud_sync)
        ivVisualCloudIcon = findViewById(R.id.iv_visual_cloud_icon)
        pbVisualCloudLoading = findViewById(R.id.pb_visual_cloud_loading)
        tvVisualCloudBadge = findViewById(R.id.tv_visual_cloud_badge)
        tvVisualCloudBadge.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 10f * resources.displayMetrics.density
            setColor(Color.parseColor("#FA2D48"))
        }
        renderVisualCloudBtn(VisualCloudBtnState.IDLE)
        btnVisualCloudSync.setOnClickListener { onVisualCloudSyncClicked() }
        lifecycleScope.launch {
            VisualCloudDiffSync.sessionState.collect { st ->
                if (st.running) {
                    renderVisualCloudBtn(VisualCloudBtnState.SCANNING)
                } else if (!st.completedSummary.isNullOrBlank()) {
                    val summary = VisualCloudDiffSync.consumeCompletedSummary()
                    if (!summary.isNullOrBlank()) {
                        Toast.makeText(this@MainActivity, summary, Toast.LENGTH_LONG).show()
                    }
                    cachedVisualScan = null
                    refreshAllUI()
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
        btnSortDirection = findViewById(R.id.btn_sort_direction)
        tvFilterCount = findViewById(R.id.tv_filter_count)
        btnGenerateConcatenatedTop = findViewById(R.id.btn_generate_concatenated_top)
        btnViewGenerated = findViewById(R.id.btn_view_generated)
        btnRestorePip = findViewById(R.id.btn_restore_pip)
        btnSwitchColumns = findViewById(R.id.btn_switch_columns)

        btnViewGenerated.setOnClickListener {
            // 日付選択を独立Activityとして保持することで、画像一覧への遷移時や
            // 戻る時にプロンプトビルダーが一瞬露出するのを防ぐ。
            startActivity(Intent(this, GeneratedFolderPickerActivity::class.java))
        }
        btnRestorePip.setOnClickListener {
            val intent = Intent(this, GenerationProgressActivity::class.java)
            intent.flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            startActivity(intent)
        }
        GenerationPipPresence.addListener(pipPresenceListener)
        syncBuilderRestorePipButton()

        tvSettingResolution = findViewById(R.id.btn_setting_resolution)
        tvSettingSteps = findViewById(R.id.btn_setting_steps)
        tvSettingBatch = findViewById(R.id.btn_setting_batch)
        tvSettingSampler = findViewById(R.id.btn_setting_sampler)
        
        updateGenSettingsUI()

        findViewById<View>(R.id.btn_setting_resolution).setOnClickListener { showGenSettingDialog(BuilderGenSettingPolicy.Kind.RESOLUTION) }
        findViewById<View>(R.id.btn_setting_steps).setOnClickListener { showGenSettingDialog(BuilderGenSettingPolicy.Kind.STEPS) }
        findViewById<View>(R.id.btn_setting_batch).setOnClickListener { showGenSettingDialog(BuilderGenSettingPolicy.Kind.BATCH) }
        findViewById<View>(R.id.btn_setting_sampler).setOnClickListener { showGenSettingDialog(BuilderGenSettingPolicy.Kind.SAMPLER) }
        findViewById<View>(R.id.btn_reset_builder).setOnClickListener { showResetBuilderDialog() }

        cbShowTags.isChecked = settingsPrefs.getBoolean("show_tags_on_thumbnail", true)
        cbShowTags.setOnCheckedChangeListener { _, isChecked ->
            settingsPrefs.edit().putBoolean("show_tags_on_thumbnail", isChecked).apply()
            allImagesAdapter.notifyDataSetChanged()
        }

        updateSortDirectionIcon()
        btnSortDirection.setOnClickListener {
            isSortAscending = !isSortAscending
            settingsPrefs.edit().putBoolean("sort_ascending", isSortAscending).apply()
            updateSortDirectionIcon()
            applyQuickFilter()
        }

        findViewById<Button>(R.id.btn_quick_sort).setOnClickListener {
            showQuickSortDialog()
        }

        allImagesAdapter = AllImagesAdapter(
            images = DataManager.allImages,
            onImageClick = { entry, _ ->
                val intent = Intent(this, ChatOverlayActivity::class.java).apply {
                    putExtra("IMAGE_URI", entry.uri.toString())
                }
                val token = TransitionOverlayManager.trigger(
                    type = TransitionTriggerType.FEATURE_LAUNCH,
                    target = TransitionOverlayConfig.TARGET_FEATURE_AI_CHAT,
                    activity = this
                ) {
                    if (!isFinishing && !isDestroyed) {
                        startActivity(intent)
                    }
                }
                if (token != null) {
                    window.decorView.postDelayed({
                        TransitionOverlayManager.markTargetReady(token)
                    }, 300L)
                }
            },
            onDeleteClick = { entry, position ->
                AlertDialog.Builder(this)
                    .setTitle("画像の削除")
                    .setMessage("選択した画像をどうしますか？")
                    .setPositiveButton("リストから外す") { _, _ ->
                        GeneratedImageDraftStore.deleteImageAndMaybeChat(this, entry.uri)
                        DataManager.allImages.remove(entry)
                        DataManager.saveData(this)
                        applyQuickFilter()
                        Toast.makeText(this, "リストから除外しました。", Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("ファイルごと削除") { _, _ ->
                        imageDeletionRequester.request(listOf(entry)) { outcome ->
                            if (outcome.deleted.isNotEmpty()) {
                                GeneratedImageDraftStore.deleteImageAndMaybeChat(this, entry.uri)
                                DataManager.allImages.remove(entry)
                                DataManager.saveData(this)
                                applyQuickFilter()
                                Toast.makeText(this, "ファイルを削除しました。", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(
                                    this,
                                    ImageDeleteReportPolicy.singleFailure(outcome.userDeclined),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            },
            onEditTagsClick = { entry ->
                val intent = Intent(this, ImageTagEditorActivity::class.java)
                intent.putExtra("IMAGE_URI", entry.uri.toString())
                startActivity(intent)
            },
            onSelectionModeChanged = { isSelectionMode ->
                if (isSelectionMode) {
                    selectionActionBar.visibility = View.VISIBLE
                    allImagesActionBar.visibility = View.GONE
                    fabAdd.visibility = View.GONE
                    fabAddPromptCategory.visibility = View.GONE
                } else {
                    selectionActionBar.visibility = View.GONE
                    updateFabVisibility(currentSectionId)
                    if (recyclerViewAllImages.visibility == View.VISIBLE) {
                        allImagesActionBar.visibility = View.VISIBLE
                    }
                }
            },
            onSelectionCountChanged = { count ->
                tvSelectionCount.text = "${count}件選択中"
            }
        )
        recyclerViewAllImages.layoutManager = GridLayoutManager(this, 3)
        recyclerViewAllImages.adapter = allImagesAdapter
        recyclerViewAllImages.addItemDecoration(CurrentWallpaperIndicatorDecoration(
            getCurrentIndex = { allImagesAdapter.getActiveImageIndex() },
            getItemCount = { allImagesAdapter.itemCount }
        ))
        
        FastScrollHelper.attach(recyclerViewAllImages)
        FastScrollHelper.attach(recyclerViewSets)
        applyQuickFilter()

        imageSetAdapter = ImageSetAdapter(DataManager.imageSetList)
        recyclerViewSets.layoutManager = GridLayoutManager(this, 2)
        recyclerViewSets.adapter = imageSetAdapter
        
        val setTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
        ) {
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val fromPos = viewHolder.adapterPosition
                val toPos = target.adapterPosition
                java.util.Collections.swap(DataManager.imageSetList, fromPos, toPos)
                imageSetAdapter.notifyItemMoved(fromPos, toPos)
                return true
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                DataManager.saveData(this@MainActivity)
            }
        })
        setTouchHelper.attachToRecyclerView(recyclerViewSets)

        tagPromptAdapter = TagPromptAdapter(
            items = mutableListOf(),
            onTagClick = { clickedTag ->
                val intent = Intent(this, TagPromptEditorActivity::class.java)
                intent.putExtra("TAG_NAME", clickedTag)
                startActivity(intent)
            },
            onCategoryClick = { categoryName ->
                showCategoryOptionsDialog(categoryName)
            }
        )
        
        val tagLayoutManager = GridLayoutManager(this, 3)
        tagLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (tagPromptAdapter.getItemViewType(position) == 0) 3 else 1
            }
        }
        recyclerViewTagPrompts.layoutManager = tagLayoutManager
        recyclerViewTagPrompts.adapter = tagPromptAdapter
        
        val tagTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 
            0
        ) {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                val pos = viewHolder.adapterPosition
                if (tagPromptAdapter.getItemViewType(pos) == 0) return makeMovementFlags(0, 0)
                return if (tagPromptAdapter.moveItem(pos, pos)) {
                    super.getMovementFlags(recyclerView, viewHolder)
                } else {
                    makeMovementFlags(0, 0)
                }
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                return tagPromptAdapter.moveItem(viewHolder.adapterPosition, target.adapterPosition)
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                tagPromptAdapter.syncTagsToManager(this@MainActivity)
            }
        })
        tagTouchHelper.attachToRecyclerView(recyclerViewTagPrompts)

        setupSettingsLayout()

        fabAdd.setOnClickListener {
            if (recyclerViewAllImages.visibility == View.VISIBLE) {
                showAddImageOptionsDialog()
            } else if (recyclerViewSets.visibility == View.VISIBLE) {
                val options = arrayOf("新しいセットを作る", getString(R.string.concierge_menu_ask))
                AlertDialog.Builder(this)
                    .setTitle("追加する方法を選んでね")
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> {
                                val intent = Intent(this, ImageTagEditorActivity::class.java)
                                intent.putExtra("CREATE_NEW_SET", true)
                                startActivity(intent)
                            }
                            else -> JevConciergeDialog.show(this, ConciergeEntry.SETS, conciergeHost())
                        }
                    }
                    .show()
            } else if (recyclerViewTagPrompts.visibility == View.VISIBLE) {
                val options = arrayOf("新しいジャンル（カテゴリー）", "新しいタグ", "Jevでカードとタグを一括生成", getString(R.string.concierge_menu_ask))
                AlertDialog.Builder(this)
                    .setTitle("新しく作るものを選んでね")
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> showAddCategoryDialog()
                            1 -> showAddTagDialog()
                            2 -> launchJevElementDialog()
                            3 -> JevConciergeDialog.show(this, ConciergeEntry.TAGS, conciergeHost())
                        }
                    }
                    .show()
            }
        }

        findViewById<ImageButton>(R.id.btn_selection_delete).setOnClickListener {
            val selectedEntries = allImagesAdapter.getSelectedEntries()
            if (selectedEntries.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("一括削除")
                .setMessage("${selectedEntries.size}件の画像をどうしますか？")
                .setPositiveButton("リストから外す") { _, _ ->
                    selectedEntries.forEach { GeneratedImageDraftStore.deleteImageAndMaybeChat(this, it.uri) }
                    DataManager.allImages.removeAll(selectedEntries)
                    DataManager.saveData(this)
                    allImagesAdapter.stopSelectionMode()
                    applyQuickFilter()
                    Toast.makeText(this, "${selectedEntries.size}件をリストから除外しました。", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("ファイルごと全て削除") { _, _ ->
                    imageDeletionRequester.request(selectedEntries) { outcome ->
                        outcome.deleted.forEach { GeneratedImageDraftStore.deleteImageAndMaybeChat(this, it.uri) }
                        // 実際に消せた分だけをリストから除去する（失敗分は残す）
                        if (outcome.deleted.isNotEmpty()) {
                            DataManager.allImages.removeAll(outcome.deleted)
                            DataManager.saveData(this)
                        }
                        allImagesAdapter.stopSelectionMode()
                        applyQuickFilter()
                        Toast.makeText(
                            this,
                            ImageDeleteReportPolicy.summary(outcome.deleted.size, outcome.failed.size),
                            if (outcome.failed.isEmpty()) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
        findViewById<ImageButton>(R.id.btn_selection_close).setOnClickListener { allImagesAdapter.stopSelectionMode() }
        findViewById<Button>(R.id.btn_select_all).setOnClickListener { allImagesAdapter.selectAll() }
        findViewById<ImageButton>(R.id.btn_selection_tag).setOnClickListener { showBatchTagPicker() }
        findViewById<ImageButton>(R.id.btn_selection_inspect).setOnClickListener { showInspectionCategorySelector() }

        // --- Prompt-Builder (生成) の初期化 ---
        promptCardAdapter = PromptCardAdapter(
            cards = PromptCardManager.promptCards,
            onSelectionChanged = {
                // CardViewHolder has already painted the new overlay synchronously.
                // Tiny-state persistence and list/history/preset work run after this frame,
                // so the tap never waits behind JSON or RecyclerView rebinding.
                val hasSelection = PromptCardManager.selectionLevels.isNotEmpty() ||
                    PromptCardManager.randomEnabledCategories.isNotEmpty()
                btnGenerateConcatenatedTop.isEnabled = hasSelection
                btnGenerateConcatenatedTop.alpha = if (hasSelection) 1.0f else 0.5f
                scheduleBuilderSelectionUiRefresh()
            },
            onLongClick = { card ->
                showEditPromptCardDialog(card)
            },
            onAddNewClick = { category ->
                showEditPromptCardDialog(null, category)
            },
            onCategorySettingsClick = { category ->
                showPromptCategorySettingsDialog(category)
            },
            onRandomToggleClick = { category ->
                PromptCardManager.toggleRandom(this, category)
                val isRandom = PromptCardManager.randomEnabledCategories.contains(category)
                Toast.makeText(this, "『$category』のランダム選択を${if (isRandom) "オン" else "オフ"}にしました。", Toast.LENGTH_SHORT).show()
                val hasSelection = PromptCardManager.selectionLevels.isNotEmpty() ||
                    PromptCardManager.randomEnabledCategories.isNotEmpty()
                btnGenerateConcatenatedTop.isEnabled = hasSelection
                btnGenerateConcatenatedTop.alpha = if (hasSelection) 1.0f else 0.5f
                scheduleBuilderSelectionUiRefresh()
            },
            onStartDrag = { viewHolder ->
                promptItemTouchHelper.startDrag(viewHolder)
            }
        )
        
        updateColumnSwitchButton()
        btnSwitchColumns.setOnClickListener {
            promptCardColumnCount = if (promptCardColumnCount >= 4) 2 else promptCardColumnCount + 1
            updateColumnSwitchButton()
            (recyclerViewPromptCards.layoutManager as GridLayoutManager).spanCount = promptCardColumnCount
            (recyclerViewPresets.layoutManager as GridLayoutManager).apply {
                spanCount = promptCardColumnCount
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int = presetAdapter.getSpanSize(position, promptCardColumnCount)
                }
            }
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putInt("prompt_card_columns", promptCardColumnCount).apply()
        }
        
        val builderLayoutManager = GridLayoutManager(this, promptCardColumnCount)
        builderLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return promptCardAdapter.getSpanSize(position, promptCardColumnCount)
            }
        }
        recyclerViewPromptCards.layoutManager = builderLayoutManager
        recyclerViewPromptCards.isNestedScrollingEnabled = false
        recyclerViewPromptCards.adapter = promptCardAdapter

        promptItemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                return if (viewHolder is PromptCardAdapter.HeaderViewHolder) {
                    makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
                } else {
                    makeMovementFlags(0, 0)
                }
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                return if (target is PromptCardAdapter.HeaderViewHolder) {
                    promptCardAdapter.moveCategory(viewHolder.adapterPosition, target.adapterPosition)
                } else {
                    false
                }
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                PromptCardManager.saveCards(this@MainActivity)
                recyclerView.post {
                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                }
            }
        })
        promptItemTouchHelper.attachToRecyclerView(recyclerViewPromptCards)

        presetAdapter = PresetAdapter(
            presets = PresetManager.presets,
            onPresetClick = { preset -> applyPreset(preset) },
            onPresetLongClick = { preset -> showEditPresetDialog(preset) },
            onAddNewClick = { category -> showAddPresetDialog(category) },
            onCategorySettingsClick = { category ->
                showPresetCategorySettingsDialog(category)
            },
            onStartDrag = { viewHolder ->
                presetItemTouchHelper.startDrag(viewHolder)
            }
        )
        val presetLayoutManager = GridLayoutManager(this, promptCardColumnCount)
        presetLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = presetAdapter.getSpanSize(position, promptCardColumnCount)
        }
        recyclerViewPresets.layoutManager = presetLayoutManager
        recyclerViewPresets.isNestedScrollingEnabled = false
        recyclerViewPresets.adapter = presetAdapter

        baseModelAdapter = BaseModelAdapter(
            { name -> selectBaseModel(name) },
            { name -> showEditBaseModelDialog(name) }
        )
        findViewById<RecyclerView>(R.id.recycler_view_models).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            isNestedScrollingEnabled = false
            adapter = baseModelAdapter
        }
        findViewById<View>(R.id.btn_refresh_models).setOnClickListener {
            refreshBaseModels(silent = false)
        }
        refreshPresetMatchHighlight()
        ThumbnailBinder.addListener { target, _ ->
            when (target.kind) {
                ThumbnailBindPolicy.KIND_CARD -> {
                    if (::promptCardAdapter.isInitialized) {
                        promptCardAdapter.notifyCardChanged(target.id)
                    }
                    if (::selectedStripAdapter.isInitialized) {
                        updateSelectedCardStrip()
                    }
                }
                ThumbnailBindPolicy.KIND_PRESET -> {
                    if (::presetAdapter.isInitialized) {
                        presetAdapter.notifyPresetChanged(target.id)
                    }
                }
            }
        }

        presetItemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                return if (viewHolder is PresetAdapter.HeaderViewHolder) {
                    makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
                } else {
                    makeMovementFlags(0, 0)
                }
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                return if (target is PresetAdapter.HeaderViewHolder) {
                    presetAdapter.moveCategory(viewHolder.adapterPosition, target.adapterPosition)
                } else {
                    false
                }
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                PresetManager.savePresets(this@MainActivity)
                recyclerView.post {
                    presetAdapter.updateList(PresetManager.presets)
                }
            }
        })
        presetItemTouchHelper.attachToRecyclerView(recyclerViewPresets)
        // 選択中カードの横スクロールストリップ（画面下部常駐）
        recyclerSelectedCards = findViewById(R.id.recycler_selected_cards)
        selectedStripAdapter = SelectedCardStripAdapter(this, { card ->
            if (isStripCollapsed) return@SelectedCardStripAdapter
            PromptCardManager.selectionLevels.remove(card.id)
            promptCardAdapter.notifyCardChanged(card.id)
            val hasSelection = PromptCardManager.selectionLevels.isNotEmpty() ||
                PromptCardManager.randomEnabledCategories.isNotEmpty()
            btnGenerateConcatenatedTop.isEnabled = hasSelection
            btnGenerateConcatenatedTop.alpha = if (hasSelection) 1f else 0.5f
            scheduleBuilderSelectionUiRefresh()
        }, { card ->
            scrollToCardInBuilder(card)
        })
        recyclerSelectedCards.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        recyclerSelectedCards.adapter = selectedStripAdapter
        // レイアウト確定（画面幅が分かったタイミング）でも中央寄せを再計算
        recyclerSelectedCards.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            centerSelectedStrip()
        }

        selectedStrip = findViewById(R.id.layout_selected_strip)
        isStripCollapsed = BuilderStripStatePolicy.isCollapsed(
            settingsPrefs.getBoolean(BuilderStripStatePolicy.KEY_COLLAPSED, false)
        )
        selectedStrip.onCollapsedChanged = { collapsed ->
            isStripCollapsed = collapsed
            settingsPrefs.edit().putBoolean(BuilderStripStatePolicy.KEY_COLLAPSED, collapsed).apply()
        }
        selectedStrip.applyCollapsed(isStripCollapsed, animate = false)
        promptBuilderAppleUi = PromptBuilderAppleUi(
            activity = this,
            builderRoot = layoutBuilder,
            builderScroll = builderScroll,
            recyclerPromptCards = recyclerViewPromptCards,
            selectedStrip = selectedStrip,
            stripHeader = findViewById(R.id.builder_strip_header),
            onRefreshModels = { refreshBaseModels(silent = false) },
            onGenSettingsChanged = {
                loadBuilderGenSettingsFromPrefs()
                updateGenSettingsUI()
                commitBuilderState()
            },
            onRequestGenerate = { btnGenerateConcatenatedTop.performClick() },
            onRequestReset = { showResetBuilderDialog() },
            onCardListChanged = {
                promptCardAdapter.updateList(PromptCardManager.promptCards)
                updateSelectedCardStrip()
            }
        )
        promptBuilderAppleUi.attach()
        updateSelectedCardStrip()

        // undo/redo ボタン
        btnUndo = findViewById(R.id.btn_undo)
        btnRedo = findViewById(R.id.btn_redo)
        btnUndo.setOnClickListener { undoBuilder() }
        btnRedo.setOnClickListener { redoBuilder() }
        // 初期状態を履歴の起点にする（最初のundoはここへ戻る）
        builderHistory.clear()
        builderHistory.add(captureBuilderSnapshot())
        builderHistoryCursor = 0
        updateUndoRedoButtons()

        val ringHost = findViewById<GenerationButtonHost>(R.id.generate_button_host)
        generationOverallRing = ProgressRingView(this).apply {
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            elevation = 7f * resources.displayMetrics.density
            setProgressColor(GenerationRingProgressPolicy.OUTER_COLOR)
            setTrackColor(GenerationRingProgressPolicy.OUTER_TRACK_COLOR)
        }
        generationRing = ProgressRingView(this).apply {
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            elevation = 8f * resources.displayMetrics.density
            setProgressColor(GenerationRingProgressPolicy.INNER_COLOR)
            setTrackColor(GenerationRingProgressPolicy.INNER_TRACK_COLOR)
        }
        ringHost.addView(generationOverallRing, FrameLayout.LayoutParams(0, 0))
        ringHost.addView(generationRing, FrameLayout.LayoutParams(0, 0))
        btnGenerateConcatenatedTop.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            btnGenerateConcatenatedTop.post { syncGenerationRing() }
        }
        btnGenerateConcatenatedTop.post { syncGenerationRing() }

        btnGenerateConcatenatedTop.isEnabled = PromptCardManager.randomEnabledCategories.isNotEmpty() || promptCardAdapter.getSelectedCardsWithLevels().isNotEmpty()
        btnGenerateConcatenatedTop.alpha = if (btnGenerateConcatenatedTop.isEnabled) 1.0f else 0.5f
        btnGenerateConcatenatedTop.setOnClickListener {
            if (GenerationProgressManager.state.value.isGenerating || GenerationAgentClient.hasPendingJob(this) ||
                GenerationAgentClient.hasPendingInsertion(this)
            ) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("生成中の操作")
                    .setItems(arrayOf("現在の設定で1枚を次に生成", "この1枚で終了", "今すぐ中断")) { _, action ->
                        when (action) {
                            0 -> queueBuilderNext()
                            1 -> GenerationProgressManager.shouldStopGracefully = true
                            2 -> GenerationProgressManager.shouldInterrupt = true
                        }
                    }
                    .show()
                return@setOnClickListener
            }

            // 押した瞬間の枚数でPCへ載せる。未着手の枚は、あとからビルダーを変えたら差し替える。
            val startSnapshot = GeneratedImageTagBinding.snapshotAtStart(
                selected = promptCardAdapter.getSelectedCardsWithLevels(),
                roster = PromptCardManager.promptCards.toList(),
                randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
                randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
                width = genWidth,
                height = genHeight,
                steps = genSteps,
                sampler = genSampler,
                batchCount = genBatchCount,
                cfgScale = genCfgScale,
                seed = genSeedLock,
                baseNegativePrompt = genBaseNegativePrompt
            )
            val preparedImages = GeneratedImageTagBinding.buildPreparedImages(
                startSnapshot,
                chance = { Random.nextInt(100) },
                pickIndex = { size -> Random.nextInt(size) }
            )
            val totalImages = preparedImages.size

            // 先に全枚数分のプロンプトを確定し、一括でPCへ渡す。これによりアプリを
            // 閉じても、指定枚数がPCの永続キューに残って最後まで生成される。
            GenerationProgressManager.startGeneration(batchMode = true, total = totalImages.coerceAtLeast(1))
            startActivity(Intent(this, GenerationProgressActivity::class.java))

            lifecycleScope.launch {
                val requests = preparedImages.map { prepared ->
                    AgentGenerationRequest(
                        prompt = prepared.prompt,
                        negativePrompt = prepared.negativePrompt,
                        width = startSnapshot.width,
                        height = startSnapshot.height,
                        steps = startSnapshot.steps,
                        samplerName = startSnapshot.sampler,
                        cfgScale = prepared.cfgScale,
                        seed = prepared.seed,
                        tags = TagManager.minimizeTags(prepared.tags.toSet()).toList(),
                        cardStates = prepared.cardStates,
                        randomPickedIds = prepared.randomPickedIds,
                        randomEnabledCategories = prepared.randomEnabledCategories
                    )
                }

                if (requests.isEmpty()) {
                    GenerationProgressManager.endGeneration(force = true)
                    Toast.makeText(this@MainActivity, "生成できるプロンプトがありません。", Toast.LENGTH_LONG).show()
                    return@launch
                }

                if (ModalImageGenStore.isCloudGpuActive(this@MainActivity)) {
                    runModalGenerationBatch(startSnapshot, preparedImages)
                    return@launch
                }

                val probe = GenerationAgentClient.probe(this@MainActivity)
                if (probe.code == AgentConnectionClassifier.OK ||
                    probe.code == AgentConnectionClassifier.SD_DOWN
                ) {
                    if (probe.code == AgentConnectionClassifier.SD_DOWN) {
                        Toast.makeText(
                            this@MainActivity,
                            "エージェントには届いたがSDが応答していない。キューには載せる。",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    try {
                        val accepted = GenerationAgentClient.submit(this@MainActivity, requests)
                        LiveBatchCoordinator.recordInitial(
                            accepted.id,
                            preparedImages,
                            LiveBatchPromptPolicy.fingerprint(startSnapshot)
                        )
                        notifyLiveBatchBuilderChanged()
                        val completed = GenerationAgentClient.monitor(this@MainActivity, accepted)
                        val preparedForUrls = LiveBatchCoordinator.currentPrepared().ifEmpty { preparedImages }
                        val tagsByUrl = GeneratedImageTagBinding.tagsForCompletedUrls(completed.legacyImageUrls, preparedForUrls).toMap()
                        val cardsByUrl = GeneratedImageTagBinding.cardStatesForCompletedUrls(completed.legacyImageUrls, preparedForUrls).toMap()
                        completed.legacyImageUrls.forEachIndexed { order, url ->
                            val prepared = GeneratedImageTagBinding.taskIndexFromUrl(url)
                                ?.let { preparedForUrls.getOrNull(it - 1) }
                                ?: preparedForUrls.getOrNull(order)
                            GeneratedImageDraftStore.seedGeneratedSource(
                                this@MainActivity,
                                Uri.parse(url),
                                tagsByUrl[url] ?: prepared?.tags.orEmpty(),
                                cardsByUrl[url] ?: prepared?.cardStates.orEmpty(),
                                prepared?.width?.takeIf { it > 0 } ?: startSnapshot.width,
                                prepared?.height?.takeIf { it > 0 } ?: startSnapshot.height,
                                prepared?.steps?.takeIf { it > 0 } ?: startSnapshot.steps,
                                prepared?.sampler?.takeIf { it.isNotBlank() } ?: startSnapshot.sampler,
                                prepared?.prompt,
                                prepared?.randomPickedIds.orEmpty(),
                                prepared?.randomEnabledCategories.orEmpty()
                            )
                        }
                        Toast.makeText(
                            this@MainActivity,
                            "PC生成完了: ${completed.completed}/${completed.total}枚（閲覧から確認できます）",
                            Toast.LENGTH_LONG
                        ).show()
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        GenerationProgressManager.endGeneration(force = true)
                        Log.e("Generation", "PC agent job failed", error)
                        AgentConnectionUi.showDiagnosis(
                            this@MainActivity,
                            AgentConnectionLog.last ?: AgentConnectionClassifier.fromException(error),
                            "PC生成エージェントとの通信に失敗"
                        )
                    }
                } else {
                    // PC保存を唯一の生成経路にする。エージェント不在時に端末へ
                    // フォールバック保存すると、ユーザーの保存方針に反するため生成しない。
                    GenerationProgressManager.endGeneration(force = true)
                    AgentConnectionUi.showDiagnosis(
                        this@MainActivity,
                        probe,
                        "PC生成エージェントに接続できない"
                    )
                }
            }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_add_preset_inline).setOnClickListener {
            showAddPresetCategoryDialog()
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_add_category_inline).setOnClickListener {
            showAddPromptCategoryDialog()
        }
        fabAddPromptCategory.setOnClickListener {
            val options = arrayOf("Civitaiブラウザでモデルを探す", "Jevでカードとタグを一括生成", getString(R.string.concierge_menu_ask))
            AlertDialog.Builder(this)
                .setTitle("追加する方法を選んでね")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> civitaiBrowserLauncher.launch(Intent(this, CivitaiBrowserActivity::class.java))
                        1 -> launchJevElementDialog()
                        else -> JevConciergeDialog.show(this, ConciergeEntry.BUILDER, conciergeHost())
                    }
                }
                .show()
        }
    }

    private fun updateFabVisibility(itemId: Int) {
        fabAdd.visibility = View.GONE
        fabAddPromptCategory.visibility = View.GONE
        when (itemId) {
            R.id.nav_all_images, R.id.nav_sets, R.id.nav_tag_prompts -> {
                fabAdd.visibility = View.VISIBLE
            }
            R.id.nav_builder -> {
                fabAddPromptCategory.visibility = View.VISIBLE
            }
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(intent)
        }
    }


    override fun onBackPressed() {
        if (allImagesAdapter.isSelectionMode) {
            allImagesAdapter.stopSelectionMode()
        } else if (currentFilterTarget != null) {
            currentFilterTarget = null
            applyQuickFilter()
        } else {
            super.onBackPressed()
        }
    }

    private fun showInspectionCategorySelector() {
        val selectedEntries = allImagesAdapter.getSelectedEntries()
        if (selectedEntries.isEmpty()) return

        val categoryNames = TagManager.categories.map { it.name }.toTypedArray()
        val prefs = getSharedPreferences("inspection_prefs", Context.MODE_PRIVATE)

        val dialogView = layoutInflater.inflate(R.layout.dialog_inspection_setup, null)
        val llCategories = dialogView.findViewById<LinearLayout>(R.id.ll_categories)
        val cbForceInspection = dialogView.findViewById<CheckBox>(R.id.cb_force_inspection)
        val rgForceBehavior = dialogView.findViewById<android.widget.RadioGroup>(R.id.rg_force_behavior)

        val checkBoxes = mutableListOf<CheckBox>()
        for (categoryName in categoryNames) {
            val cb = CheckBox(this).apply {
                text = categoryName
                setTextColor(Color.WHITE)
                isChecked = prefs.getBoolean("inspect_cat_$categoryName", true)
            }
            checkBoxes.add(cb)
            llCategories.addView(cb)
        }

        cbForceInspection.isChecked = prefs.getBoolean("force_inspection", false)
        rgForceBehavior.visibility = if (cbForceInspection.isChecked) View.VISIBLE else View.GONE
        rgForceBehavior.check(prefs.getInt("force_behavior_id", R.id.rb_behavior_overwrite))

        cbForceInspection.setOnCheckedChangeListener { _, isChecked ->
            rgForceBehavior.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        dialogView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        AppleMusicSettingsUi.showPopup(
            context = this,
            title = "検査項目の設定",
            contentView = dialogView,
            positiveLabel = "検査開始",
            negativeLabel = "キャンセル",
            autoDismissPositive = false
        ) { dlg ->
            val targetCategories = ArrayList<String>()
            for (i in checkBoxes.indices) {
                val isChecked = checkBoxes[i].isChecked
                val catName = categoryNames[i]
                prefs.edit().putBoolean("inspect_cat_$catName", isChecked).apply()
                if (isChecked) targetCategories.add(catName)
            }
            if (targetCategories.isEmpty()) {
                Toast.makeText(this, "検査項目を選択してください。", Toast.LENGTH_SHORT).show()
                return@showPopup
            }
            prefs.edit().putBoolean("force_inspection", cbForceInspection.isChecked).apply()
            prefs.edit().putInt("force_behavior_id", rgForceBehavior.checkedRadioButtonId).apply()
            val behaviorMode = when (rgForceBehavior.checkedRadioButtonId) {
                R.id.rb_behavior_overwrite -> 0
                R.id.rb_behavior_select -> 1
                R.id.rb_behavior_keep -> 2
                else -> 0
            }
            val uris = ArrayList(selectedEntries.map { it.uri.toString() })
            val intent = Intent(this, InspectionActivity::class.java).apply {
                putStringArrayListExtra("IMAGE_URIS", uris)
                putStringArrayListExtra("TARGET_CATEGORIES", targetCategories)
                putExtra("FORCE_INSPECTION", cbForceInspection.isChecked)
                putExtra("FORCE_BEHAVIOR_MODE", behaviorMode)
            }
            dlg.dismiss()
            startActivity(intent)
            allImagesAdapter.stopSelectionMode()
        }
    }

    private fun updateSortDirectionIcon() {
        btnSortDirection.setImageResource(if (isSortAscending) android.R.drawable.arrow_up_float else android.R.drawable.arrow_down_float)
    }



    /** カルーセルホームや壁紙メニューが指定した機能。専用画面を持つ機能はここには来ない */
    private fun sectionIdFrom(intent: Intent): Int {
        val explicit = intent.getIntExtra(EXTRA_SECTION_ID, 0)
        if (explicit != 0) {
            return explicit
        }
        return HomeSection.of(intent.getStringExtra(HomeSection.EXTRA_KEY)).navId ?: R.id.nav_all_images
    }

    /** 画面の切り替えはここに集約し、ビジュアル配下の4画面ではボトムメニューを同期する */
    private fun showSection(sectionId: Int) {
        currentSectionId = sectionId
        if (sectionId != R.id.nav_all_images && allImagesAdapter.isSelectionMode) {
            allImagesAdapter.stopSelectionMode()
        }
        syncBottomNav(sectionId)
        recyclerViewAllImages.visibility = View.GONE
        recyclerViewSets.visibility = View.GONE
        recyclerViewTagPrompts.visibility = View.GONE
        layoutBuilder.visibility = View.GONE
        settingsLayout.visibility = View.GONE
        updateFabVisibility(sectionId)
        allImagesActionBar.visibility = View.GONE
        imageSetsActionBar.visibility = View.GONE
        when (sectionId) {
            R.id.nav_all_images -> {
                recyclerViewAllImages.visibility = View.VISIBLE
                allImagesActionBar.visibility = if (!allImagesAdapter.isSelectionMode) View.VISIBLE else View.GONE
                applyQuickFilter() 
            }
            R.id.nav_sets -> {
                recyclerViewSets.visibility = View.VISIBLE
                imageSetsActionBar.visibility = View.VISIBLE
            }
            R.id.nav_tag_prompts -> {
                recyclerViewTagPrompts.visibility = View.VISIBLE
                tagPromptAdapter.refreshItemsFromManager()
            }
            R.id.nav_builder -> {
                layoutBuilder.visibility = View.VISIBLE
                syncBuilderRestorePipButton()
                if (::promptBuilderAppleUi.isInitialized) {
                    promptBuilderAppleUi.refreshState()
                    promptBuilderAppleUi.probeActiveEngine(showToast = false)
                }
                refreshBaseModels(silent = true)
                syncPromptBuilderFromCloudAsync(force = false)
            }
            R.id.nav_settings -> {
                SettingsHubBuilder.refreshRootView(settingsLayout)
                settingsLayout.visibility = View.VISIBLE
            }
        }
    }

    /** ビジュアル配下の4画面でのみボトムメニューを表示し、選択タブを同期する */
    private fun syncBottomNav(sectionId: Int) {
        val isVisualSection = sectionId in VISUAL_SECTION_IDS
        bottomNavVisual.visibility = if (isVisualSection) View.VISIBLE else View.GONE
        if (!isVisualSection || bottomNavVisual.selectedItemId == sectionId) {
            return
        }
        syncingBottomNav = true
        try {
            bottomNavVisual.selectedItemId = sectionId
        } finally {
            syncingBottomNav = false
        }
    }

    private fun showAddCategoryDialog() {
        val input = EditText(this).apply { hint = "新しいジャンル名を入力" }
        AlertDialog.Builder(this).setTitle("新しいジャンルを追加").setView(input).setPositiveButton("追加") { _, _ ->
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) { TagManager.addCategory(this, text); tagPromptAdapter.refreshItemsFromManager(); applyQuickFilter() }
        }.setNegativeButton("キャンセル", null).show()
    }

    private fun showAddTagDialog() {
        val input = EditText(this).apply { hint = "新しいタグ名を入力" }
        AlertDialog.Builder(this).setTitle("新しいタグを追加").setView(input).setPositiveButton("追加") { _, _ ->
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) { TagManager.addTag(this, text); tagPromptAdapter.refreshItemsFromManager(); applyQuickFilter() }
        }.setNegativeButton("キャンセル", null).show()
    }

    // --- Jevによるカード＋タグの一括生成 ---

    private var jevJob: Job? = null
    private var jevRunId = 0

    private fun launchJevElementDialog() {
        if (!TagManager.isLoaded) {
            Toast.makeText(this, "タグを読み込み中です。表示を切り替えてからもう一度開いてください。", Toast.LENGTH_SHORT).show()
            return
        }
        JevElementService.ensureCategories(this)
        val firstCatalog = JevElementService.catalog()
        if (firstCatalog.cards.isEmpty() || firstCatalog.tags.isEmpty()) {
            Toast.makeText(this, "カードとタグのカテゴリーが必要です。", Toast.LENGTH_SHORT).show()
            return
        }

        val (_, view) = Md3PopupDialog.inflate(this, R.layout.dialog_jev_element)
        val etCommand = view.findViewById<EditText>(R.id.et_jev_command)
        val etCardName = view.findViewById<EditText>(R.id.et_jev_card_name)
        val ddCardCategory = view.findViewById<AutoCompleteTextView>(R.id.dd_jev_card_category)
        val ddTagCategory = view.findViewById<AutoCompleteTextView>(R.id.dd_jev_tag_category)
        val etMainPrompt = view.findViewById<EditText>(R.id.et_jev_main_prompt)
        val etNegativePrompt = view.findViewById<EditText>(R.id.et_jev_negative_prompt)
        val etChatInstruction = view.findViewById<EditText>(R.id.et_jev_chat_instruction)
        val tilCommand = view.findViewById<TextInputLayout>(R.id.til_jev_command)
        val progress = view.findViewById<LinearProgressIndicator>(R.id.jev_progress)
        val tvStatus = view.findViewById<TextView>(R.id.tv_jev_status)
        val btnSettings = view.findViewById<MaterialButton>(R.id.btn_jev_open_settings)
        val btnGenerate = view.findViewById<MaterialButton>(R.id.btn_jev_generate)
        val btnSave = view.findViewById<MaterialButton>(R.id.btn_jev_save)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btn_jev_cancel)

        // 既存のカテゴリーからのみ選べるようにする
        ddCardCategory.setAdapter(
            ArrayAdapter(view.context, android.R.layout.simple_list_item_1, firstCatalog.cards))
        ddTagCategory.setAdapter(
            ArrayAdapter(view.context, android.R.layout.simple_list_item_1, firstCatalog.tags))

        // コマンドの先頭行を名前の初期値にする。手で編集した欄は追従しない。
        var applyingCommand = false
        var elementNameEdited = false
        etCommand.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(editable: Editable?) {
                val base = editable.toString().lineSequence()
                    .firstOrNull { it.isNotBlank() }?.trim()?.take(JevElementPolicy.MAX_NAME).orEmpty()
                applyingCommand = true
                if (!elementNameEdited) {
                    etCardName.setText(base)
                }
                applyingCommand = false
            }
        })
        etCardName.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(editable: Editable?) {
                if (!applyingCommand) elementNameEdited = true
            }
        })

        val dialog = Md3PopupDialog.show(this, view)
        dialog.setOnDismissListener {
            jevJob?.cancel()
            jevJob = null
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSettings.setOnClickListener { showJevSettingsDialog() }

        btnGenerate.setOnClickListener {
            val word = etCommand.text.toString().trim()
            if (word.isEmpty()) {
                tilCommand.error = "追加したい要素を書いてください（例：笑顔）"
                return@setOnClickListener
            }
            tilCommand.error = null
            jevJob?.cancel()
            btnGenerate.isEnabled = false
            btnSave.isEnabled = false
            progress.visibility = View.VISIBLE
            tvStatus.text = "既存カテゴリーへの割り当てを判断中…"
            val runId = ++jevRunId
            jevJob = lifecycleScope.launch {
                try {
                    val key = OpenRouterManager.getActiveApiKey(this@MainActivity)
                        ?: throw IllegalStateException("OpenRouter APIキーが未設定です。設定画面の『AIのAPI Keyを設定』から登録してください。")
                    val settings = JevElementService.settings(this@MainActivity)
                    val catalog = JevElementService.catalog()
                    val (cardCategory, tagCategory) = JevElementService.decide(
                        settings.endpoint, key, word, catalog, settings.jev)
                    tvStatus.text = "画像用・会話用の文章を生成中…"
                    val text = JevElementService.write(
                        JevElementClient.CHAT_ENDPOINT, key, word, settings.writer, settings.instruction)

                    applyJevChoice(ddCardCategory, cardCategory)
                    applyJevChoice(ddTagCategory, tagCategory)
                    etMainPrompt.setText(text.main)
                    etNegativePrompt.setText(text.negative)
                    etChatInstruction.setText(text.chat)
                    tvStatus.text = "Jevの判断: カード「${cardCategory.name ?: "未判定"}」${jevRate(cardCategory)}・" +
                        "タグ「${tagCategory.name ?: "未判定"}」${jevRate(tagCategory)}\n" +
                        "違う場合は上のカテゴリー欄を開いて選び直し、内容を確認して保存してください。"
                    btnSave.isEnabled = true
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.e("MainActivity", "Jev element generation failed", error)
                    tvStatus.text = "失敗: ${error.message}"
                } finally {
                    // 新しい実行に置き換わった後は、その表示を上書きしない
                    if (runId == jevRunId) {
                        progress.visibility = View.GONE
                        btnGenerate.isEnabled = true
                    }
                }
            }
        }

        btnSave.setOnClickListener {
            val cardCategory = ddCardCategory.text.toString().trim()
            val tagCategory = ddTagCategory.text.toString().trim()
            if (cardCategory.isEmpty() || tagCategory.isEmpty()) {
                tvStatus.text = "カードとタグのカテゴリーを両方選んでください。"
                return@setOnClickListener
            }
            val draft = ElementDraft(
                name = etCardName.text.toString().trim(),
                cardCategory = cardCategory,
                tagCategory = ddTagCategory.text.toString().trim(),
                text = ElementText(
                    main = etMainPrompt.text.toString().trim(),
                    negative = etNegativePrompt.text.toString().trim(),
                    chat = etChatInstruction.text.toString().trim()))
            btnSave.isEnabled = false
            progress.visibility = View.VISIBLE
            tvStatus.text = "保存中…"
            val runId = ++jevRunId
            jevJob = lifecycleScope.launch {
                try {
                    JevElementService.persist(this@MainActivity, draft)
                    val saved = draft.name
                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                    if (::tagPromptAdapter.isInitialized) {
                        tagPromptAdapter.refreshItemsFromManager()
                        applyQuickFilter()
                    }
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "『$saved』を保存しました。生成で使うときはカードを選択してください。", Toast.LENGTH_LONG).show()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (runId == jevRunId) {
                        Log.e("MainActivity", "Jev element persist failed", error)
                        tvStatus.text = "保存に失敗: ${error.message}"
                        progress.visibility = View.GONE
                        btnSave.isEnabled = true
                    }
                }
            }
        }
    }

    private fun applyJevChoice(drop: AutoCompleteTextView, choice: ElementCategory) {
        if (choice.name == null) {
            drop.setText("", false)
            return
        }
        drop.setText(choice.name, false)
    }

    private fun jevRate(choice: ElementCategory): String =
        choice.probability?.let { "（確度${(it * 100).toInt()}%）" } ?: ""

    private fun showJevSettingsDialog() {
        val (_, view) = AppleMusicSettingsUi.inflatePopupLayout(this, R.layout.dialog_jev_settings)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val etEndpoint = view.findViewById<EditText>(R.id.et_jev_endpoint)
        val etJevModel = view.findViewById<EditText>(R.id.et_jev_model)
        val etWriter = view.findViewById<EditText>(R.id.et_jev_writer)
        val etInstruction = view.findViewById<EditText>(R.id.et_jev_instruction)
        val tvError = view.findViewById<TextView>(R.id.tv_jev_settings_error)

        etEndpoint.setText(prefs.getString("jev_endpoint", null) ?: JevElementPolicy.DEFAULT_ENDPOINT)
        etJevModel.setText(prefs.getString("jev_model", null) ?: JevElementPolicy.DEFAULT_JEV)
        etWriter.setText(prefs.getString("jev_writer_model", null) ?: JevElementPolicy.DEFAULT_WRITER)
        etInstruction.setText(prefs.getString("jev_writer_instruction", null)
            ?: JevElementPolicy.DEFAULT_INSTRUCTION)

        val dialog = AppleMusicSettingsUi.showInflatedPopup(this, view)
        view.findViewById<MaterialButton>(R.id.btn_pick_jev).setOnClickListener {
            JevModelPicker.show(this, "判断モデル（Jev）", etJevModel.text.toString().trim()) { id ->
                etJevModel.setText(id)
            }
        }
        view.findViewById<MaterialButton>(R.id.btn_pick_writer).setOnClickListener {
            JevModelPicker.show(this, "文章生成用LLM", etWriter.text.toString().trim()) { id ->
                etWriter.setText(id)
            }
        }
        view.findViewById<MaterialButton>(R.id.btn_jev_default).setOnClickListener {
            etEndpoint.setText(JevElementPolicy.DEFAULT_ENDPOINT)
            etJevModel.setText(JevElementPolicy.DEFAULT_JEV)
            etWriter.setText(JevElementPolicy.DEFAULT_WRITER)
            etInstruction.setText(JevElementPolicy.DEFAULT_INSTRUCTION)
            tvError.visibility = View.GONE
        }
        view.findViewById<MaterialButton>(R.id.btn_jev_settings_cancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<MaterialButton>(R.id.btn_jev_settings_save).setOnClickListener {
            val instruction = etInstruction.text.toString().trim()
            if (instruction.isEmpty()) {
                tvError.text = "自動生成に使う指示書を空にはできません。"
                tvError.visibility = View.VISIBLE
                return@setOnClickListener
            }
            try {
                val endpoint = JevElementPolicy.endpoint(etEndpoint.text.toString())
                val jevModel = JevElementPolicy.model(etJevModel.text.toString())
                val writer = JevElementPolicy.writer(etWriter.text.toString())
                prefs.edit()
                    .putString("jev_endpoint", endpoint)
                    .putString("jev_model", jevModel)
                    .putString("jev_writer_model", writer)
                    .putString("jev_writer_instruction", instruction)
                    .apply()
                Toast.makeText(this, "Jevの接続設定を保存しました。", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } catch (error: IllegalArgumentException) {
                tvError.text = error.message
                tvError.visibility = View.VISIBLE
            }
        }
    }

    private fun showCategoryOptionsDialog(categoryName: String) {
        val options = arrayOf(
            "✨ AI召喚用文章を一括生成",
            "名前の変更",
            "統一規格（親カテゴリー）の設定",
            "上へ移動",
            "下へ移動",
            "削除する"
        )
        AppleMusicSettingsUi.showChoicePopup(this, categoryName, options) { which ->
            when (which) {
                0 -> {
                    TagBulkAiGeneratorDialog(this, categoryName) {
                        tagPromptAdapter.refreshItemsFromManager()
                    }.show()
                }
                1 -> {
                    AppleMusicSettingsUi.showTextInputPopup(
                        context = this,
                        title = "名前の変更",
                        initialText = categoryName,
                        positiveLabel = "保存"
                    ) { newName ->
                        TagManager.renameCategory(this, categoryName, newName.trim())
                        tagPromptAdapter.refreshItemsFromManager(); applyQuickFilter()
                    }
                }
                2 -> showSetParentCategoryDialog(categoryName)
                3 -> { TagManager.moveCategoryUp(this, categoryName); tagPromptAdapter.refreshItemsFromManager() }
                4 -> { TagManager.moveCategoryDown(this, categoryName); tagPromptAdapter.refreshItemsFromManager() }
                5 -> {
                    val category = TagManager.categories.find { it.name == categoryName }
                    if (category != null && category.tags.isNotEmpty()) {
                        AppleMusicSettingsUi.showConfirmPopup(
                            context = this,
                            title = "削除できません",
                            message = "カテゴリー『$categoryName』内にはまだ ${category.tags.size} 個のタグが存在しているわ！\n危険だから削除は許可しないわよ。削除する前に中のタグを全部別のカテゴリーに移動させてね！",
                            positiveLabel = "わかった",
                            negativeLabel = null
                        ) {}
                    } else {
                        TagManager.deleteCategory(this, categoryName)
                        tagPromptAdapter.refreshItemsFromManager()
                        applyQuickFilter()
                    }
                }
            }
        }
    }

    private fun showSetParentCategoryDialog(categoryName: String) {
        val otherCategories = TagManager.categories.map { it.name }.toMutableList()
        otherCategories.remove(categoryName)
        otherCategories.add(0, "(設定しない/オフ)")
        AppleMusicSettingsUi.showChoicePopup(
            context = this,
            title = "『$categoryName』の親カテゴリーを選択",
            items = otherCategories.toTypedArray()
        ) { which ->
            val selected = if (which == 0) null else otherCategories[which]
            TagManager.setParentCategory(this, categoryName, selected)
            tagPromptAdapter.refreshItemsFromManager()
        }
    }

    private fun showBatchTagPicker() {
        val selectedEntries = allImagesAdapter.getSelectedEntries()
        if (selectedEntries.isEmpty()) return
        val uris = ArrayList(selectedEntries.map { it.uri.toString() })
        startActivity(Intent(this, ImageTagEditorActivity::class.java).apply { putStringArrayListExtra("SELECTED_URIS", uris) })
        allImagesAdapter.stopSelectionMode()
    }

    private fun createSettingsRow(titleText: String, subTitleText: String? = null, onClick: () -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32); isClickable = true
            val outValue = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            setBackgroundResource(outValue.resourceId)
            addView(TextView(this@MainActivity).apply { text = titleText; setTextColor(android.graphics.Color.parseColor("#D0BCFF")); textSize = 16f })
            if (subTitleText != null) {
                addView(TextView(this@MainActivity).apply { 
                    if (titleText.contains("取り込む画像")) {
                        tvSaveFolderDisplay = this
                    }
                    if (titleText.contains("サムネイルの画像")) {
                        tvThumbFolderDisplay = this
                    }
                    if (titleText.contains("three.js の省電力")) {
                        tvThreePowerSummary = this
                    }
                    text = subTitleText; setTextColor(Color.GRAY); textSize = 12f 
                })
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createThreeJsSettingsFrame(): View {
        val density = resources.displayMetrics.density
        val strokePx = (1f * density).toInt().coerceAtLeast(1)
        val marginV = (8f * density).toInt()
        val headerPadH = (16f * density).toInt()
        val headerPadTop = (12f * density).toInt()

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, marginV, 0, marginV)
            }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.parseColor("#13121C"))
                setStroke(strokePx, Color.parseColor("#2E2842"))
            }
            addView(
                TextView(this@MainActivity).apply {
                    text = "three.js の設定"
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(Color.parseColor("#9E92C4"))
                    setPadding(headerPadH, headerPadTop, headerPadH, 0)
                }
            )
            addView(
                createSettingsRow("three.js の管理", "作品のサムネイル一覧・名前とJSONの編集・ファイル追加・Web探索") {
                    startActivity(Intent(this@MainActivity, ThreeJsManagerActivity::class.java))
                }
            )
            addView(
                View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        strokePx
                    )
                    setBackgroundColor(Color.parseColor("#242034"))
                }
            )
            addView(
                createSettingsRow(
                    "three.js の省電力・動作設定",
                    ThreeJsPowerStore.buildSummaryText(this@MainActivity)
                ) {
                    startActivity(Intent(this@MainActivity, ThreeJsPowerSettingsActivity::class.java))
                }
            )
        }
    }

    /** アプリ全体（音楽・壁紙・チャット・日記）のクラウド連携と共通保存先をまとめる総合設定枠 */
    private fun createCloudAndStorageSettingsFrame(): LinearLayout {
        val density = resources.displayMetrics.density
        val marginV = (6 * density).toInt()
        val strokePx = (1 * density).toInt().coerceAtLeast(1)
        val headerPadH = (14 * density).toInt()
        val headerPadTop = (10 * density).toInt()
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(this)
        val folder = MusicLibraryStore.snapshot.value.driveFolders.firstOrNull()
        val driveSummary = if (url.isNotBlank() && token.isNotBlank()) {
            val folderText = folder?.name ?: "フォルダ未選択"
            "連携済み・音楽フォルダ: $folderText"
        } else {
            "未設定（タップして GAS URL・トークン・Drive フォルダを設定）"
        }
        val storageSummary = PersistentStorageResolver.getStatusSummary(this)
        val storageModeLabel = when (storageSummary.mode) {
            StorageLocationMode.AUTO -> "自動検出"
            StorageLocationMode.INTERNAL -> "内部ストレージ"
            StorageLocationMode.SD_CARD -> "SDカード"
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, marginV, 0, marginV)
            }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.parseColor("#13121C"))
                setStroke(strokePx, Color.parseColor("#2E2842"))
            }
            addView(
                TextView(this@MainActivity).apply {
                    text = "クラウド同期・保存先（アプリ全体共通）"
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(Color.parseColor("#D0BCFF"))
                    setPadding(headerPadH, headerPadTop, headerPadH, 0)
                }
            )
            addView(
                createSettingsRow("☁️ Google Drive 総合連携設定", driveSummary) {
                    AppCloudSyncSettingsDialog.show(this@MainActivity) {
                        refreshAllUI()
                    }
                }
            )
            addView(
                View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        strokePx
                    )
                    setBackgroundColor(Color.parseColor("#242034"))
                }
            )
            addView(
                createSettingsRow(
                    "💾 保存先ストレージ・移住設定（音楽 / イラスト個別）",
                    PersistentStorageResolver.buildShortSummary(this@MainActivity)
                ) {
                    PersistentStorageResolver.showSettingsDialog(this@MainActivity) {
                        refreshAllUI()
                    }
                }
            )
            addView(
                View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        strokePx
                    )
                    setBackgroundColor(Color.parseColor("#242034"))
                }
            )
            addView(
                createSettingsRow(
                    "📦 Google Drive クラウド Vault（一括保存）",
                    "全画像・タグ・チャット・日記・音楽スナップショットの一括保存（復元・同期はビジュアルクラウド同期を使用）"
                ) {
                    showDriveBackupMenuDialog()
                }
            )
        }
    }

    private fun setupSettingsLayout() {
        settingsLayout = SettingsHubBuilder.buildRootView(this) { buildSettingsCategories() }
        findViewById<android.widget.FrameLayout>(R.id.nav_host_content).addView(settingsLayout)
        settingsLayout.visibility = View.GONE
    }

    /** 総合設定の全項目を 6 カテゴリ（2列の大きなアイコンカード）へ統合・整理して構築する */
    private fun buildSettingsCategories(): List<SettingsCategorySpec> {
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(this)
        val rootFolder = DriveRootResolver.getRootFolder(this)
        val cloudSubtitle = when {
            url.isBlank() || token.isBlank() -> "未接続"
            rootFolder != null -> "${rootFolder.second} 連携済み"
            else -> "親フォルダ未選択"
        }
        val storageSubtitle = PersistentStorageResolver.buildShortSummary(this)
        val autoBackupCount = BackupManager.getAutoBackupList(this).size

        return listOf(
            SettingsCategorySpec(
                title = "クラウド連携",
                subtitle = cloudSubtitle,
                iconRes = R.drawable.ic_settings_cloud,
                accentColor = SettingsHubBuilder.ACCENT_CLOUD,
                rows = {
                    val (u, t) = MusicLibraryStore.loadDriveSyncConfig(this)
                    val rf = DriveRootResolver.getRootFolder(this)
                    val summary = if (u.isNotBlank() && t.isNotBlank()) {
                        "親フォルダ: ${rf?.second ?: "未選択"}"
                    } else {
                        "GAS URL・トークン・My digital record フォルダを設定"
                    }
                    listOf(
                        SettingsRowSpec("Google Drive 総合設定", summary) {
                            AppCloudSyncSettingsDialog.show(this) {
                                refreshAllUI()
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec(
                            "この端末の設定・マルチ端末分離",
                            DeviceProfileStore.buildShortSummary(this)
                        ) {
                            DeviceProfileStore.showDeviceSettingsDialog(this) {
                                refreshAllUI()
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec(
                            "クラウド Vault 一括保存",
                            "全画像・タグ・AIチャット・日記・音楽スナップショットの保存（復元・同期はビジュアルクラウド同期を使用）"
                        ) {
                            showDriveBackupMenuDialog()
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "ストレージ・保存先",
                subtitle = storageSubtitle,
                iconRes = R.drawable.ic_settings_storage,
                accentColor = SettingsHubBuilder.ACCENT_STORAGE,
                rows = {
                    val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                    val currentFolderUri = prefs.getString("gen_save_folder_uri", null)
                    val importFolderName = if (currentFolderUri != null) {
                        DocumentFile.fromTreeUri(this, Uri.parse(currentFolderUri))?.name ?: "設定済み"
                    } else {
                        "未設定（タップして選択）"
                    }
                    listOf(
                        SettingsRowSpec(
                            "音楽 / イラストの保存先と移住",
                            PersistentStorageResolver.buildShortSummary(this)
                        ) {
                            PersistentStorageResolver.showSettingsDialog(this) {
                                refreshAllUI()
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec("取り込み画像の保存先フォルダ", importFolderName) {
                            pickSaveFolderLauncher.launch(null)
                        },
                        SettingsRowSpec(
                            "サムネイルの保存先と容量上限",
                            "端末に残す圧縮サムネイルの保存先（本体 / SD）と上限"
                        ) {
                            showThumbnailStorageDialog()
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "AI・モデル",
                subtitle = "APIキー・音声モデル・ローカルLLM",
                iconRes = R.drawable.ic_settings_ai,
                accentColor = SettingsHubBuilder.ACCENT_AI,
                rows = {
                    listOf(
                        SettingsRowSpec("AI API Key の設定", "Gemini / OpenRouter などの API キー管理") {
                            showApiKeyDialog()
                        },
                        SettingsRowSpec("システムプロンプトの編集", "AI への基本指示をカスタマイズ") {
                            showAiPromptDialog()
                        },
                        SettingsRowSpec(
                            "音声入力モデル（TinyASR）",
                            TinyAsrModelManager.buildSummaryLabel(this)
                        ) {
                            TinyAsrSettingsUi.showSettingsDialog(this, fullScreen = true) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec("ローカル LLM モデルの管理", "端末内モデルのダウンロード・切替") {
                            startActivity(Intent(this, LocalModelActivity::class.java))
                        },
                        SettingsRowSpec(
                            "エラー時の自動再試行回数",
                            ChatGenerationManager.formatAutoRetriesSummary(this)
                        ) {
                            ChatGenerationManager.showAutoRetryCountDialog(this) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "操作・3D表示",
                subtitle = "テーマ・タップ操作・three.js",
                iconRes = R.drawable.ic_settings_controls,
                accentColor = SettingsHubBuilder.ACCENT_CONTROLS,
                rows = {
                    listOf(
                        SettingsRowSpec(
                            "テーマ・UIプリセット",
                            LunarThemeManager.buildActiveThemeSummary(this)
                        ) {
                            LunarThemeManager.showThemePickerDialog(this) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec(
                            "演出オーバーレイ設定",
                            TransitionOverlayStore.buildSummaryText(this)
                        ) {
                            TransitionOverlaySettingsDialog.show(this) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec(
                            "メニューの高速復帰（メモリ保持時間）",
                            MenuThemeActivity.buildWarmCacheSummary(this)
                        ) {
                            MenuThemeActivity.showWarmCacheSettingsDialog(this) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec(
                            "ホーム壁紙タッチシールドの枠線表示",
                            MenuWallpaperTouchShieldStore.buildOutlineModeSummary(this)
                        ) {
                            MenuWallpaperTouchShieldStore.showOutlineModeDialog(this) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec("タップ操作のカスタム設定", "壁紙タップ時のアクションを割り当て") {
                            startActivity(Intent(this, TapSettingsActivity::class.java))
                        },
                        SettingsRowSpec(
                            "画面端ダブルタップメニュー（上・下バー）",
                            StatusBarQuickMenuStore.buildSummaryText(this)
                        ) {
                            StatusBarQuickMenuStore.showSettingsDialog(this) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                            }
                        },
                        SettingsRowSpec(
                            "three.js の管理",
                            "作品のサムネイル一覧・名前と JSON の編集・ファイル追加・Web 探索"
                        ) {
                            startActivity(Intent(this, ThreeJsManagerActivity::class.java))
                        },
                        SettingsRowSpec(
                            "three.js の省電力・動作設定",
                            ThreeJsPowerStore.buildSummaryText(this)
                        ) {
                            startActivity(Intent(this, ThreeJsPowerSettingsActivity::class.java))
                        },
                        SettingsRowSpec(
                            "バッテリー最適化の除外設定",
                            "バックグラウンド処理の安定動作のため「制限なし」を推奨"
                        ) {
                            requestIgnoreBatteryOptimizations()
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "PC生成連携",
                subtitle = "サーバー接続・タグ復元・ログ",
                iconRes = R.drawable.ic_settings_pc,
                accentColor = SettingsHubBuilder.ACCENT_PC,
                rows = {
                    listOf(
                        SettingsRowSpec("PC 生成エージェントの接続設定", "URL / API キー / 接続テスト") {
                            showServerUrlDialog()
                        },
                        SettingsRowSpec(
                            "Modal クラウドGPU生成設定",
                            ModalImageGenStore.buildSummaryLabel(this)
                        ) {
                            ModalImageGenSettingsUi.showSettingsDialog(this, fullScreen = true) {
                                SettingsHubBuilder.refreshRootView(settingsLayout)
                                if (isPromptBuilderAppleUiReady) {
                                    promptBuilderAppleUi.refreshState()
                                }
                            }
                        },
                        SettingsRowSpec(
                            "生成画像の参照フォルダ（Google Drive）",
                            DriveGeneratedLibraryClient.getDriveFolderName(this)
                        ) {
                            showDriveGeneratedFolderDialog()
                        },
                        SettingsRowSpec(
                            "PC 生成画像の保存先フォルダ",
                            GenerationAgentClient.getPcOutputDir(this)
                        ) {
                            showPcOutputDirDialog()
                        },
                        SettingsRowSpec(
                            "PC から画像タグ・迷子タグを一括復元",
                            "PC の生成履歴と端末内画像を照合してタグを自動復元"
                        ) {
                            runPcTagRestore()
                        },
                        SettingsRowSpec("PC 接続の失敗ログ", "原因コードと確認手順を表示・コピー") {
                            AgentConnectionUi.showLog(this)
                        }
                    )
                }
            ),
            SettingsCategorySpec(
                title = "データ整備・復元",
                subtitle = "自動保存 ${autoBackupCount}件・再紐づけ・救出",
                iconRes = R.drawable.ic_settings_data,
                accentColor = SettingsHubBuilder.ACCENT_DATA,
                rows = {
                    val backups = BackupManager.getAutoBackupList(this)
                    listOf(
                        SettingsRowSpec(
                            "自動バックアップから復元",
                            "自動保存された履歴 (${backups.size}件) から過去のデータを復元"
                        ) {
                            showAutoRestoreDialog()
                        },
                        SettingsRowSpec(
                            "画像の再紐づけ（サムネイル修復）",
                            "Download や SD カードから参照切れ画像を一括修復"
                        ) {
                            showImageRelinkDialog()
                        },
                        SettingsRowSpec(
                            "作成日時先頭のファイル名へ整理",
                            "端末内画像を YYYYMMDD_HHmmss_... 形式へ統一"
                        ) {
                            runTimestampRename()
                        },
                        SettingsRowSpec(
                            "迷子のタグを救出する",
                            "画像やプロンプトカードに残っている未登録タグを復旧"
                        ) {
                            val count = TagManager.resurrectHiddenTags(this)
                            if (count > 0) {
                                Toast.makeText(this, "${count}個のタグを復旧しました", Toast.LENGTH_LONG).show()
                                refreshAllUI()
                            } else {
                                Toast.makeText(this, "未登録の迷子タグは見つかりませんでした", Toast.LENGTH_SHORT).show()
                            }
                        },
                        SettingsRowSpec(
                            "属性整合性モニターの設定",
                            "指定したカテゴリーのタグ欠落を警告"
                        ) {
                            showIntegrityMonitorSettings()
                        },
                        SettingsRowSpec(
                            "外部データのインポート (db.json)",
                            "db.json からプロンプトカード・プリセットを移行"
                        ) {
                            AppleMusicSettingsUi.showConfirmPopup(
                                context = this,
                                title = "データのインポート",
                                message = "db.json からデータを移行します。現在のプロンプトカード、プリセットは上書きされます。よろしいですか？",
                                positiveLabel = "実行",
                                negativeLabel = "キャンセル"
                            ) { pickDbJsonLauncher.launch("*/*") }
                        }
                    )
                }
            )
        )
    }

    private fun showImageRelinkDialog() {
        val scaffold = AppleMusicSettingsUi.createFullScreenScaffold(
            context = this,
            title = "画像の再紐づけ（サムネイル修復）",
            subtitle = "参照切れになった画像ファイルを端末ストレージから再探索します"
        )
        val group = AppleMusicSettingsUi.cardGroup(this)
        AppleMusicSettingsUi.addCardRow(
            this,
            group,
            AppleMusicSettingsUi.actionRow(
                context = this,
                title = "端末メディアから自動再紐づけ（推奨）",
                subtitle = "Download / SDカードなどを一括スキャンして修復"
            ) {
                scaffold.dialog.dismiss()
                runRelinkFromMediaStore()
            },
            showDivider = true
        )
        AppleMusicSettingsUi.addCardRow(
            this,
            group,
            AppleMusicSettingsUi.actionRow(
                context = this,
                title = "フォルダを選んで再紐づけ",
                subtitle = "SD card / picture / Android-toolkits 等を指定"
            ) {
                scaffold.dialog.dismiss()
                pickRelinkFolderLauncher.launch(null)
            },
            showDivider = false
        )
        scaffold.body.addView(group)
        scaffold.dialog.show()
    }

    private fun runRelinkFromTree(treeUri: Uri) {
        Toast.makeText(this, "フォルダ内をスキャンして再紐づけ中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = ImageRelinkManager.relinkFromTree(this@MainActivity, treeUri)
            showRelinkReport(report)
        }
    }

    private fun runRelinkFromMediaStore() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            relinkMediaPermissionLauncher.launch(missing.toTypedArray())
            return
        }
        executeMediaStoreRelink()
    }

    private fun executeMediaStoreRelink() {
        Toast.makeText(this, "端末メディアから再紐づけ中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = ImageRelinkManager.relinkFromMediaStore(this@MainActivity)
            showRelinkReport(report)
        }
    }

    private fun runPcTagRestore() {
        PcTagRestoreDialog(this) {
            refreshAllUI()
        }.show()
    }

    private enum class RenamePromptMode {
        PROMPT_IF_NEEDED,
        SKIP_PROMPT
    }

    private fun runTimestampRename(mode: RenamePromptMode = RenamePromptMode.PROMPT_IF_NEEDED) {
        Toast.makeText(this, "作成日時の取得とファイル名整理を実行中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = ImageRelinkManager.renameDeviceImagesByTimestamp(this@MainActivity)
            refreshAllUI()

            if (mode == RenamePromptMode.PROMPT_IF_NEEDED &&
                report.needsWritePermissionUris.isNotEmpty() &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ) {
                val batch = report.needsWritePermissionUris.take(300)
                val pi = android.provider.MediaStore.createWriteRequest(contentResolver, batch)
                mediaRenameWriteRequestLauncher.launch(
                    androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build()
                )
                return@launch
            }

            val msg = buildString {
                appendLine("対象画像: ${report.totalChecked} 枚")
                appendLine("作成日時先頭へリネーム: ${report.renamedFiles} 枚")
                appendLine("すでに日時先頭: ${report.alreadyPrefixed} 枚")
                appendLine("作成日時を新規記録: ${report.timestampsIndexed} 枚")
                if (report.skippedNoTimestamp > 0) {
                    appendLine("作成時期不明のためスキップ: ${report.skippedNoTimestamp} 枚")
                }
                if (report.skippedProtected > 0 || report.needsWritePermissionUris.isNotEmpty()) {
                    val remain = report.skippedProtected + report.needsWritePermissionUris.size
                    append("権限待ち/リネーム不可: $remain 枚")
                }
            }.trim()
            AlertDialog.Builder(this@MainActivity, R.style.Theme_Kennys_dokidoki_wallpaper)
                .setTitle("作成日時ファイル名整理の結果")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun runRecursiveFolderImport(treeUri: Uri) {
        Toast.makeText(this, "サブフォルダを含めて一括取り込み中...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val report = ImageRelinkManager.importFolderRecursive(this@MainActivity, treeUri)
            refreshAllUI()
            val msg = buildString {
                appendLine("検出したメディア: ${report.scannedFiles} 件")
                appendLine("新規追加: ${report.addedCount} 件")
                if (report.relinkedCount > 0) {
                    appendLine("既存参照切れの修復: ${report.relinkedCount} 件")
                }
                appendLine("重複スキップ: ${report.skippedDuplicateCount} 件")
                if (report.rescuedTags > 0) {
                    appendLine("迷子タグ救出: ${report.rescuedTags} 個")
                }
            }.trim()
            AlertDialog.Builder(this@MainActivity, R.style.Theme_Kennys_dokidoki_wallpaper)
                .setTitle("フォルダ一括取り込み結果")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun showRelinkReport(report: ImageRelinkReport) {
        refreshAllUI()
        val msg = buildString {
            appendLine("スキャンしたファイル: ${report.scannedFiles} 件")
            appendLine("画像再紐づけ成功: ${report.relinked} 件")
            appendLine("すでに有効な画像: ${report.alreadyValid} 件")
            if (report.relinkedCardThumbs > 0) {
                appendLine("プロンプトカードサムネ復活: ${report.relinkedCardThumbs} 件")
            }
            if (report.relinkedPresetThumbs > 0) {
                appendLine("プリセットサムネ復活: ${report.relinkedPresetThumbs} 件")
            }
            if (report.croppedCleared > 0) {
                appendLine("無効クロップ参照を修復: ${report.croppedCleared} 件")
            }
            appendLine("残り未紐づけ画像: ${report.stillBroken} 件")
            if (report.rescuedTags > 0) {
                appendLine("迷子タグ救出: ${report.rescuedTags} 個")
            }
        }.trim()

        val builder = AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("再紐づけ結果")
            .setMessage(msg)
            .setPositiveButton("閉じる", null)
        builder.setNeutralButton("別のフォルダも選ぶ") { _, _ ->
            pickRelinkFolderLauncher.launch(null)
        }
        builder.show()
    }

    private fun showDriveBackupMenuDialog() {
        DriveVaultDialog(this) {
            refreshAllUI()
        }.show()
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
            val scan = VisualCloudDiffSync.scanDiffs(this@MainActivity) {}
            if (!scan.errorMessage.isNullOrBlank()) {
                cachedVisualScan = null
                renderVisualCloudBtn(VisualCloudBtnState.IDLE)
                VisualCloudSyncDialog.show(
                    context = this@MainActivity,
                    preloadedScan = scan,
                    onSyncCompleted = {
                        cachedVisualScan = null
                        refreshAllUI()
                        renderVisualCloudBtn(VisualCloudBtnState.UP_TO_DATE)
                    }
                )
                return@launch
            }
            cachedVisualScan = scan
            if (scan.hasAnyDiff) {
                renderVisualCloudBtn(VisualCloudBtnState.HAS_CHANGES, changeCount = scan.items.size)
            } else {
                CloudDirtyTracker.clearAll(this@MainActivity, SyncDomain.VISUAL)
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
                refreshAllUI()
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

    private fun maybePromptDriveVaultSyncOnStartup() {
        DriveVaultDialog.showStartupPromptIfNeeded(this) {
            refreshAllUI()
        }
    }

    private fun showAutoRestoreDialog() {
        val files = BackupManager.getAutoBackupList(this)
        if (files.isEmpty()) {
            Toast.makeText(this, "自動バックアップ履歴が見つからないわ…", Toast.LENGTH_SHORT).show()
            return
        }
        
        val fileNames = files.map { file ->
            val formattedTime = try {
                val name = file.nameWithoutExtension.removePrefix("auto_backup_")
                val date = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.getDefault()).parse(name)
                java.text.SimpleDateFormat("yyyy/MM/dd HH:mm:ss.SSS", java.util.Locale.getDefault()).format(date!!)
            } catch (e: Exception) {
                file.name
            }
            formattedTime
        }.toTypedArray()
        
        val scaffold = AppleMusicSettingsUi.createFullScreenScaffold(
            context = this,
            title = "自動バックアップから復元",
            subtitle = "復元したいスナップショットを選択してください（${files.size}件）"
        )
        val group = AppleMusicSettingsUi.cardGroup(this)
        fileNames.forEachIndexed { index, label ->
            AppleMusicSettingsUi.addCardRow(
                this,
                group,
                AppleMusicSettingsUi.actionRow(
                    context = this,
                    title = label,
                    subtitle = files[index].name
                ) {
                    val selectedFile = files[index]
                    AppleMusicSettingsUi.showConfirmPopup(
                        context = this,
                        title = "ロールバックの確認",
                        message = "選択した日時の状態にタイムトラベルする？\n現在の全てのタグ、画像、プロンプトなどのデータが置き換わるわよ！",
                        positiveLabel = "タイムトラベルする！",
                        negativeLabel = "やめておく",
                        destructive = true
                    ) {
                        try {
                            java.io.FileInputStream(selectedFile).use { fis ->
                                if (BackupManager.importBackup(this, fis)) {
                                    TagManager.loadTags(this, forceReload = true)
                                    DataManager.loadData(this, forceReload = true)
                                    PromptCardManager.loadCards(this)
                                    PresetManager.loadPresets(this)
                                    BackupManager.initializeLastKnownCounts(this)
                                    refreshAllUI()
                                    scaffold.dialog.dismiss()
                                    Toast.makeText(this, "タイムトラベル成功よ！✨", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(this, "復元に失敗しちゃった…", Toast.LENGTH_LONG).show()
                                }
                            }
                        } catch (e: Exception) {
                            Toast.makeText(this, "エラーよ: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                },
                showDivider = index < fileNames.lastIndex
            )
        }
        scaffold.body.addView(group)
        scaffold.dialog.show()
    }

    fun refreshAllUI() {
        runOnUiThread {
            tagPromptAdapter.refreshItemsFromManager()
            allImagesAdapter.notifyDataSetChanged()
            imageSetAdapter.notifyDataSetChanged()
            presetAdapter.updateList(PresetManager.presets)
            applyQuickFilter()
        }
    }

    private fun showIntegrityMonitorSettings() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val monitoredCats = prefs.getStringSet("integrity_monitored_categories", emptySet()) ?: emptySet()
        val monitorImageDesc = prefs.getBoolean("integrity_monitor_image_description", false)

        val tagCats = TagManager.categories.map { it.name }
        val allItems = tagCats + listOf("画像個別プロンプト")
        val checkedItems = BooleanArray(allItems.size) { index ->
            if (index < tagCats.size) monitoredCats.contains(tagCats[index])
            else monitorImageDesc
        }

        val group = AppleMusicSettingsUi.cardGroup(this)
        allItems.forEachIndexed { idx, label ->
            val (row, _) = AppleMusicSettingsUi.toggleRow(
                context = this,
                title = label,
                initialChecked = checkedItems[idx]
            ) { checked ->
                checkedItems[idx] = checked
            }
            AppleMusicSettingsUi.addCardRow(this, group, row, showDivider = idx < allItems.lastIndex)
        }
        AppleMusicSettingsUi.showFullScreen(
            context = this,
            title = "属性整合性モニターの設定",
            subtitle = "指定したカテゴリーのタグ欠落をチャット画面で警告します",
            contentView = group,
            positiveLabel = "保存",
            negativeLabel = "キャンセル"
        ) {
            val selectedCats = mutableSetOf<String>()
            var selectedImageDesc = false
            for (i in checkedItems.indices) {
                if (checkedItems[i]) {
                    if (i < tagCats.size) selectedCats.add(tagCats[i])
                    else selectedImageDesc = true
                }
            }
            prefs.edit()
                .putStringSet("integrity_monitored_categories", selectedCats)
                .putBoolean("integrity_monitor_image_description", selectedImageDesc)
                .apply()
            Toast.makeText(this, "設定を保存しました。チャット画面で反映されるわよ！", Toast.LENGTH_SHORT).show()
        }
    }

    private fun runMigration(fileUri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val inputStream = contentResolver.openInputStream(fileUri)
                val jsonString = inputStream?.bufferedReader()?.use { it.readText() } ?: ""
                if (jsonString.isEmpty()) return@launch

                val root = JSONObject(jsonString)
                val idToCatName = mutableMapOf<String, String>()
                val newCards = mutableListOf<PromptCard>()
                val newCatOrder = mutableListOf<String>()
                
                val catsArray = root.getJSONArray("categories")
                for (i in 0 until catsArray.length()) {
                    val catObj = catsArray.getJSONObject(i)
                    val catName = catObj.getString("name")
                    val catId = catObj.getString("id")
                    idToCatName[catId] = catName
                    newCatOrder.add(catName)
                    
                    val promptsArray = catObj.getJSONArray("prompts")
                    for (j in 0 until promptsArray.length()) {
                        val pObj = promptsArray.getJSONObject(j)
                        val card = PromptCard(
                            id = pObj.getString("id"),
                            label = pObj.getString("label"),
                            mainPrompt = pObj.getString("mainPrompt"),
                            negativePrompt = pObj.getString("negativePrompt"),
                            thumbnailUri = null,
                            category = catName
                        )
                        val tagsArray = pObj.optJSONArray("appliedTags")
                        if (tagsArray != null) {
                            for (k in 0 until tagsArray.length()) {
                                card.appliedTags.add(tagsArray.getString(k))
                            }
                        }
                        newCards.add(card)
                    }
                }

                val newPresets = mutableListOf<Preset>()
                val newPresetCatOrder = mutableListOf<String>()
                val presetsArray = root.getJSONArray("presets")
                for (i in 0 until presetsArray.length()) {
                    val pSetObj = presetsArray.getJSONObject(i)
                    val pSetCatName = pSetObj.getString("name")
                    if (!newPresetCatOrder.contains(pSetCatName)) newPresetCatOrder.add(pSetCatName)
                    
                    val promptsInPreset = pSetObj.getJSONArray("prompts")
                    for (j in 0 until promptsInPreset.length()) {
                        val pObj = promptsInPreset.getJSONObject(j)
                        val settings = pObj.getJSONObject("settings")
                        val statesMap = mutableMapOf<String, Int>()
                        val activeStates = pObj.getJSONArray("activePromptStates")
                        for (k in 0 until activeStates.length()) {
                            val state = activeStates.getJSONArray(k)
                            statesMap[state.getString(0)] = state.getInt(1)
                        }

                        val randomCats = mutableSetOf<String>()
                        val catRandomStates = pObj.optJSONObject("categoryRandomizerStates")
                        catRandomStates?.keys()?.forEach { id ->
                            if (catRandomStates.getInt(id) == 2) {
                                idToCatName[id]?.let { randomCats.add(it) }
                            }
                        }

                        newPresets.add(Preset(
                            id = pObj.getString("id"),
                            name = pObj.optString("name", "Preset $j"),
                            category = pSetCatName,
                            activePromptStates = statesMap,
                            width = settings.optInt("resolutionWidth", 720),
                            height = settings.optInt("resolutionHeight", 1280),
                            steps = settings.optInt("steps", 20),
                            batchCount = 1,
                            sampler = settings.optString("sampler_index", "Euler a"),
                            randomEnabledCategories = randomCats
                        ))
                    }
                }

                withContext(Dispatchers.Main) {
                    PromptCardManager.promptCards.clear()
                    PromptCardManager.promptCards.addAll(newCards)
                    PromptCardManager.categoryOrder.clear()
                    PromptCardManager.categoryOrder.addAll(newCatOrder)
                    PromptCardManager.randomEnabledCategories.clear()
                    PromptCardManager.selectionLevels.clear()
                    
                    PresetManager.presets.clear()
                    PresetManager.presets.addAll(newPresets)
                    PresetManager.categoryOrder.clear()
                    PresetManager.categoryOrder.addAll(newPresetCatOrder)

                    PromptCardManager.saveCards(this@MainActivity)
                    PresetManager.savePresets(this@MainActivity)
                    
                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                    presetAdapter.updateList(PresetManager.presets)
                    
                    Toast.makeText(this@MainActivity, "移行が完了しました。", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Log.e("Migration", "Failed", e)
                withContext(Dispatchers.Main) { Toast.makeText(this@MainActivity, "移行に失敗しました。形式を確認してください。", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun updateSaveFolderDisplay() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        
        val currentFolderUri = prefs.getString("gen_save_folder_uri", null)
        tvSaveFolderDisplay?.text = if (currentFolderUri != null) {
            DocumentFile.fromTreeUri(this, Uri.parse(currentFolderUri))?.name ?: "設定済み"
        } else {
            "未設定 (タップして選択)"
        }

        val currentThumbFolderUri = prefs.getString("gen_thumbnail_save_folder_uri", null)
        tvThumbFolderDisplay?.text = if (currentThumbFolderUri != null) {
            DocumentFile.fromTreeUri(this, Uri.parse(currentThumbFolderUri))?.name ?: "設定済み"
        } else {
            "未設定 (タップして選択)"
        }
    }

    private suspend fun runModalGenerationBatch(
        startSnapshot: GeneratedImageTagBinding.Snapshot,
        preparedImages: List<GeneratedImageTagBinding.PreparedImage>
    ) {
        val modalSettings = ModalImageGenStore.load(this)
        if (!modalSettings.isActiveEndpointConfigured) {
            GenerationProgressManager.endGeneration(force = true)
            Toast.makeText(
                this,
                if (modalSettings.isColabBackend) {
                    "Colab Bridge 共有フォルダが未設定です。設定画面から登録してください。"
                } else {
                    "Modal エンドポイント URL が未設定です。設定画面から登録してください。"
                },
                Toast.LENGTH_LONG
            ).show()
            ModalImageGenSettingsUi.showSettingsDialog(this, fullScreen = false) {
                if (isPromptBuilderAppleUiReady) promptBuilderAppleUi.refreshState()
            }
            return
        }

        val backendLabel = modalSettings.activeBackendDisplayName
        val backendShort = modalSettings.activeBackendShortName
        val total = preparedImages.size.coerceAtLeast(1)
        var savedCount = 0
        var lastError: String? = null
        try {
            for ((idx, prepared) in preparedImages.withIndex()) {
                if (GenerationProgressManager.shouldInterrupt) break
                val humanIdx = idx + 1
                GenerationProgressManager.updateBatchProgress(humanIdx, total, completedCount = idx)
                GenerationProgressManager.updateState(
                    isGenerating = true,
                    progress = idx.toFloat() / total.toFloat(),
                    currentImage = GenerationProgressManager.state.value.currentImage,
                    statusText = "$backendLabel で生成中... ($humanIdx/$total)",
                    currentImageProgress = 0.2f,
                    completedCount = idx
                )

                val result = ModalImageGenClient.generate(
                    context = this,
                    prompt = prepared.prompt,
                    negativePrompt = prepared.negativePrompt,
                    width = startSnapshot.width,
                    height = startSnapshot.height,
                    steps = startSnapshot.steps,
                    cfgScale = prepared.cfgScale,
                    sampler = startSnapshot.sampler,
                    seed = prepared.seed,
                    batchCount = 1
                )

                result.onSuccess { response ->
                    val first = response.images.firstOrNull()
                    if (first != null) {
                        val previewBmp = withContext(Dispatchers.Default) {
                            runCatching {
                                android.graphics.BitmapFactory.decodeByteArray(first.pngBytes, 0, first.pngBytes.size)
                            }.getOrNull()
                        }
                        if (modalSettings.autoSaveToGallery) {
                            val savedUri = ModalImageGenClient.saveGeneratedPngToLibrary(
                                context = this,
                                pngBytes = first.pngBytes,
                                prepared = prepared,
                                width = startSnapshot.width,
                                height = startSnapshot.height,
                                steps = startSnapshot.steps,
                                sampler = startSnapshot.sampler,
                                seed = first.seed,
                                sequenceIndex = humanIdx
                            )
                            if (savedUri != null) {
                                savedCount++
                                if (::allImagesAdapter.isInitialized) {
                                    allImagesAdapter.notifyDataSetChanged()
                                }
                            }
                        } else {
                            savedCount++
                        }
                        val elapsedLabel = response.elapsedSec?.let { String.format(java.util.Locale.US, "%.1fs", it) } ?: ""
                        GenerationProgressManager.updateState(
                            isGenerating = true,
                            progress = humanIdx.toFloat() / total.toFloat(),
                            currentImage = previewBmp,
                            statusText = "$backendShort (${response.gpu}) $humanIdx/$total 完了 $elapsedLabel".trim(),
                            currentImageProgress = 1.0f,
                            completedCount = humanIdx
                        )
                    }
                }.onFailure { err ->
                    lastError = err.message ?: err.javaClass.simpleName
                    Log.e("Generation", "$backendShort image #$humanIdx failed", err)
                }

                if (GenerationProgressManager.shouldStopGracefully) break
            }
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            lastError = err.message ?: err.javaClass.simpleName
            Log.e("Generation", "$backendShort batch failed", err)
        } finally {
            GenerationProgressManager.endGeneration(force = true)
        }

        if (savedCount > 0) {
            val suffix = if (lastError != null) "（一部エラーあり）" else ""
            Toast.makeText(
                this,
                "${backendShort}生成完了: $savedCount/${preparedImages.size}枚$suffix（ギャラリーに保存しました）",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(
                this,
                "${backendShort}生成に失敗しました: ${lastError ?: "不明なエラー"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showServerUrlDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        val urlInput = EditText(this).apply {
            setText(prefs.getString("remote_server_url", "") ?: "")
            hint = "PC画面の ANDROID APP URL を入力"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val altInput = EditText(this).apply {
            setText(prefs.getString("remote_server_url_alts", "") ?: "")
            hint = "例: http://100.x.x.x:3001"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val keyInput = EditText(this).apply {
            setText(prefs.getString("generation_agent_api_key", "") ?: "")
            hint = "APIキー（config.jsonで設定した場合のみ）"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        container.addView(TextView(this).apply { text = "主URL（LANの 192.168...）"; setTextColor(Color.LTGRAY) })
        container.addView(urlInput)
        container.addView(TextView(this).apply { text = "予備URL（黒い画面の Alternative / Tailscale 100.x）"; setTextColor(Color.LTGRAY) })
        container.addView(altInput)
        container.addView(TextView(this).apply { text = "APIキー（任意）"; setTextColor(Color.LTGRAY) })
        container.addView(keyInput)
        container.addView(AppleMusicSettingsUi.secondaryButton(this, "接続テストを実行") {
            saveAgentConnection(prefs, urlInput.text.toString(), altInput.text.toString(), keyInput.text.toString())
            lifecycleScope.launch {
                val diagnosis = GenerationAgentClient.probe(this@MainActivity)
                AgentConnectionUi.showDiagnosis(
                    this@MainActivity,
                    diagnosis,
                    if (diagnosis.code == AgentConnectionClassifier.OK) "接続テスト成功" else "接続テスト失敗"
                )
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * resources.displayMetrics.density).toInt() }
        })
        AppleMusicSettingsUi.showFullScreen(
            context = this,
            title = "PC生成エージェント接続設定",
            subtitle = "LAN / Tailscale URL と API キー",
            contentView = container,
            positiveLabel = "保存",
            negativeLabel = "キャンセル"
        ) {
            saveAgentConnection(prefs, urlInput.text.toString(), altInput.text.toString(), keyInput.text.toString())
            Toast.makeText(this, "PC生成エージェントの接続設定を保存しました。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveAgentConnection(prefs: SharedPreferences, rawUrl: String, rawAlt: String, rawKey: String) {
        var url = rawUrl.trim()
        if (url.isNotEmpty() && !url.startsWith("http")) url = "http://$url"
        var alt = rawAlt.trim()
        if (alt.isNotEmpty() && !alt.startsWith("http")) alt = "http://$alt"
        prefs.edit()
            .putString("remote_server_url", url.removeSuffix("/"))
            .putString("remote_server_url_alts", alt.removeSuffix("/"))
            .putString("generation_agent_api_key", rawKey.trim())
            .apply()
    }

    private fun showDriveGeneratedFolderDialog() {
        val currentName = DriveGeneratedLibraryClient.getDriveFolderName(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        val nameInput = EditText(this).apply {
            setText(currentName)
            hint = DriveGeneratedLibraryClient.DEFAULT_DRIVE_FOLDER_NAME
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            isSingleLine = true
        }
        container.addView(TextView(this).apply {
            text = "Prompt Builder の閲覧で直接参照する Google Drive フォルダ名"
            setTextColor(Color.LTGRAY)
        })
        container.addView(nameInput)
        container.addView(TextView(this).apply {
            text = "デフォルト: ${DriveGeneratedLibraryClient.DEFAULT_DRIVE_FOLDER_NAME}"
            setTextColor(Color.GRAY)
            textSize = 12f
            setPadding(0, 8, 0, 0)
        })
        container.addView(AppleMusicSettingsUi.secondaryButton(this, "デフォルトに戻す") {
            nameInput.setText(DriveGeneratedLibraryClient.DEFAULT_DRIVE_FOLDER_NAME)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * resources.displayMetrics.density).toInt() }
        })
        AppleMusicSettingsUi.showFullScreen(
            context = this,
            title = "生成画像の参照フォルダ（Drive）",
            subtitle = "Prompt Builder で閲覧する Google Drive フォルダ名",
            contentView = container,
            positiveLabel = "保存",
            negativeLabel = "キャンセル"
        ) {
            val target = nameInput.text?.toString().orEmpty().trim()
                .ifEmpty { DriveGeneratedLibraryClient.DEFAULT_DRIVE_FOLDER_NAME }
            DriveGeneratedLibraryClient.setDriveFolderName(this, target)
            if (::settingsLayout.isInitialized) {
                SettingsHubBuilder.refreshRootView(settingsLayout)
            }
            Toast.makeText(this, "Google Drive 参照フォルダを『$target』に設定しました。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showPcOutputDirDialog() {
        val currentDir = GenerationAgentClient.getPcOutputDir(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        val pathInput = EditText(this).apply {
            setText(currentDir)
            hint = GenerationAgentClient.DEFAULT_PC_OUTPUT_DIR
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            isSingleLine = true
        }
        container.addView(TextView(this).apply {
            text = "Prompt Builder で取得・保存する PC 側のフォルダパス"
            setTextColor(Color.LTGRAY)
        })
        container.addView(pathInput)
        container.addView(TextView(this).apply {
            text = "デフォルト: ${GenerationAgentClient.DEFAULT_PC_OUTPUT_DIR}"
            setTextColor(Color.GRAY)
            textSize = 12f
            setPadding(0, 8, 0, 0)
        })
        container.addView(AppleMusicSettingsUi.secondaryButton(this, "デフォルトに戻す") {
            pathInput.setText(GenerationAgentClient.DEFAULT_PC_OUTPUT_DIR)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * resources.displayMetrics.density).toInt() }
        })
        AppleMusicSettingsUi.showFullScreen(
            context = this,
            title = "PC 生成画像の参照フォルダ",
            subtitle = "PC 側の保存先フォルダパス",
            contentView = container,
            positiveLabel = "保存",
            negativeLabel = "キャンセル"
        ) {
            applyPcOutputDirSetting(pathInput.text?.toString().orEmpty())
        }
    }

    private fun applyPcOutputDirSetting(rawPath: String) {
        val target = rawPath.trim().ifEmpty { GenerationAgentClient.DEFAULT_PC_OUTPUT_DIR }
        GenerationAgentClient.setPcOutputDir(this, target)
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .remove(GeneratedFolderCachePolicy.KEY)
            .apply()
        if (::settingsLayout.isInitialized) {
            SettingsHubBuilder.refreshRootView(settingsLayout)
        }
        lifecycleScope.launch {
            val result = GenerationAgentClient.syncPcOutputDir(this@MainActivity, target)
            val msg = result.fold(
                onSuccess = { applied -> "PC側の参照フォルダを反映しました: $applied" },
                onFailure = { "設定を保存しました（次回のPC接続時に自動反映されます）" }
            )
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun showThumbnailStorageDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val currentLocation = ThumbnailStoragePolicy.locationOf(
            prefs.getString(ThumbnailStoragePolicy.PREF_LOCATION, null)
        )
        val currentCapacity = ThumbnailStoragePolicy.capacityBytes(
            prefs.getLong(ThumbnailStoragePolicy.PREF_CAPACITY_BYTES, 0L)
        )
        val sd = ThumbnailLocalCache.sdCardDir(this)
        var chosenLocation = currentLocation
        var chosenCapacity = currentCapacity

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }

        container.addView(TextView(this).apply { text = "圧縮サムネイルの保存先"; setTextColor(Color.LTGRAY) })
        // M3 のラジオで統一。排他は RadioGroup に任せ、ボタン単位のリスナーは持たせない。
        val internalButton = com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
            id = View.generateViewId()
            text = "本体ストレージ（アプリ内）"
        }
        val sdButton = com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
            id = View.generateViewId()
            text = if (sd != null) "SDカード（${sd.absolutePath}）" else "SDカード（見つかりません）"
            isEnabled = sd != null
        }
        val locationGroup = RadioGroup(this)
        locationGroup.addView(internalButton)
        locationGroup.addView(sdButton)
        locationGroup.setOnCheckedChangeListener { _, checkedId ->
            chosenLocation = if (checkedId == sdButton.id) {
                ThumbnailStoragePolicy.Location.SD_CARD
            } else {
                ThumbnailStoragePolicy.Location.INTERNAL
            }
        }
        locationGroup.check(
            if (currentLocation == ThumbnailStoragePolicy.Location.SD_CARD) sdButton.id else internalButton.id
        )
        container.addView(locationGroup)

        container.addView(
            TextView(this).apply {
                text = "容量上限（超えたら古いサムネイルから削除）"
                setTextColor(Color.LTGRAY)
            }
        )
        val capacityGroup = RadioGroup(this)
        val capacityIds = mutableMapOf<Int, Long>()
        ThumbnailStoragePolicy.CAPACITY_CHOICES.forEach { bytes ->
            val button = com.google.android.material.radiobutton.MaterialRadioButton(this).apply {
                text = ThumbnailStoragePolicy.label(bytes)
            }
            capacityIds[button.id] = bytes
            capacityGroup.addView(button)
        }
        capacityGroup.setOnCheckedChangeListener { _, checkedId ->
            capacityIds[checkedId]?.let { chosenCapacity = it }
        }
        capacityIds.entries.firstOrNull { it.value == currentCapacity }
            ?.let { capacityGroup.check(it.key) }
        container.addView(capacityGroup)

        val usageView = TextView(this).apply { setTextColor(Color.GRAY); textSize = 12f }
        container.addView(usageView)
        lifecycleScope.launch(Dispatchers.IO) {
            val (bytes, count) = ThumbnailLocalCache.usage(applicationContext)
            val total = ThumbnailLocalCache.totalSavedBytes(applicationContext)
            withContext(Dispatchers.Main) {
                usageView.text =
                    "現在の使用量: %s（%d件）\n累計保存量: %s（削除しても減らない）".format(
                        ThumbnailStoragePolicy.usageLabel(bytes),
                        count,
                        ThumbnailStoragePolicy.usageLabel(total)
                    )
            }
        }

        container.addView(
            MaterialButton(this).apply {
                text = "保存フォルダの中身を見る"
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, ThumbnailFolderActivity::class.java))
                }
            }
        )

        var fullDialog: android.app.Dialog? = null
        container.addView(AppleMusicSettingsUi.destructiveButton(this, "サムネイルを削除") {
            fullDialog?.let { confirmThumbnailWipe(it) }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * resources.displayMetrics.density).toInt() }
        })
        fullDialog = AppleMusicSettingsUi.showFullScreen(
            context = this,
            title = "サムネイルの保存先と容量",
            subtitle = "圧縮サムネイルの保存ボリュームと上限設定",
            contentView = container,
            positiveLabel = "保存",
            negativeLabel = "キャンセル"
        ) {
            prefs.edit()
                .putString(ThumbnailStoragePolicy.PREF_LOCATION, chosenLocation.name)
                .putLong(ThumbnailStoragePolicy.PREF_CAPACITY_BYTES, chosenCapacity)
                .apply()
            lifecycleScope.launch(Dispatchers.IO) {
                ThumbnailLocalCache.relocate(applicationContext)
                ThumbnailLocalCache.prune(applicationContext)
            }
            val where = if (chosenLocation == ThumbnailStoragePolicy.Location.SD_CARD) {
                "SDカード"
            } else {
                "本体ストレージ"
            }
            Toast.makeText(
                this,
                "サムネイルの保存先を${where}・上限を${ThumbnailStoragePolicy.label(chosenCapacity)}にしたわ。",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun confirmThumbnailWipe(storageDialog: android.app.Dialog) {
        AppleMusicSettingsUi.showConfirmPopup(
            context = this,
            title = "サムネイルを削除",
            message = "端末に保存した全サムネイル（カード・プリセット・閲覧キャッシュ）を削除する。\n\n" +
                "削除後は表示時や次回起動時にPCから自動で取り直してまた保存する。\n" +
                "PCに元データが無いサムネイルは戻らない。本当に削除するか？",
            positiveLabel = "削除する",
            negativeLabel = "キャンセル",
            destructive = true
        ) {
            storageDialog.dismiss()
            lifecycleScope.launch(Dispatchers.IO) {
                val deleted = ThumbnailLocalCache.wipeAll(applicationContext)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "サムネイル ${deleted}件を削除した。",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun showApiKeyDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val input = AppleMusicSettingsUi.inputField(
            context = this,
            hint = "xai- から始まるAPI Key",
            initialText = prefs.getString("xai_api_key", "") ?: ""
        )
        AppleMusicSettingsUi.showFullScreen(
            context = this,
            title = "AI API Key の設定",
            subtitle = "xAI / Grok API キー管理",
            contentView = input,
            positiveLabel = "保存",
            negativeLabel = "キャンセル"
        ) {
            prefs.edit().putString("xai_api_key", input.text.toString().trim()).apply()
            Toast.makeText(this, "API Keyを保存しました。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showQuickSortDialog() {
        val targets = mutableListOf<String>()
        targets.add("--- ジャンル ---"); TagManager.categories.forEach { targets.add("[ジャンル] ${it.name}") }
        targets.add("--- 個別タグ ---"); DataManager.allImages.flatMap { it.tags }.distinct().sorted().forEach { targets.add(it) }
        var selectedHasIdx = if (currentFilterHas) 0 else 1
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 32, 48, 32)
            addView(TextView(this@MainActivity).apply { text = "ソート条件を選んでね"; setTextColor(Color.WHITE); setPadding(0, 0, 0, 24) })
            val btnTarget = Button(this@MainActivity).apply {
                text = currentFilterTarget ?: "ターゲットを選択..."; setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("ターゲットを選択").setItems(targets.toTypedArray()) { _, which ->
                        if (!targets[which].startsWith("---")) text = targets[which]
                    }.show()
                }
            }
            addView(btnTarget)
            addView(TextView(this@MainActivity).apply { text = "を"; setTextColor(Color.WHITE); gravity = android.view.Gravity.CENTER; setPadding(0, 16, 0, 16) })
            val conditionOptions = arrayOf("持っている", "持っていない")
            val btnCondition = Button(this@MainActivity).apply {
                text = conditionOptions[selectedHasIdx]; setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("条件を選択").setItems(conditionOptions) { _, which ->
                        selectedHasIdx = which; text = conditionOptions[which]
                    }.show()
                }
            }
            addView(btnCondition)
            addView(TextView(this@MainActivity).apply { text = "画像でソート"; setTextColor(Color.WHITE); gravity = android.view.Gravity.CENTER; setPadding(0, 16, 0, 0) })
        }
        AlertDialog.Builder(this).setView(dialogView).setPositiveButton("適用") { _, _ ->
            val targetText = (dialogView.getChildAt(1) as Button).text.toString()
            if (targetText != "ターゲットを選択...") { currentFilterTarget = targetText; currentFilterHas = selectedHasIdx == 0; applyQuickFilter() }
        }.setNeutralButton("フィルタ解除") { _, _ -> currentFilterTarget = null; applyQuickFilter() }.setNegativeButton("キャンセル", null).show()
    }

    private fun applyQuickFilter() {
        val target = currentFilterTarget
        val btnQuickSort = findViewById<Button>(R.id.btn_quick_sort)
        val home = DataManager.getActiveWallpaperImage(this, forChat = false)
        val chat = DataManager.getActiveWallpaperImage(this, forChat = true)
        if (target == null) {
            val sortedList = if (isSortAscending) DataManager.allImages.toList() else DataManager.allImages.reversed()
            val pinned = ImageListOrdering.pinToFront(sortedList, listOf(home, chat)) { it.uri.toString() }
            allImagesAdapter.updateList(pinned)
            btnQuickSort.text = "クイックソート"
            btnQuickSort.setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            tvFilterCount.text = "${pinned.size} 枚"
            updateActiveImageHighlight()
            return
        }
        btnQuickSort.text = "フィルタ中: $target"
        btnQuickSort.setTextColor(android.graphics.Color.parseColor("#FFCC00"))
        val filteredList = if (target.startsWith("[ジャンル] ")) {
            val categoryTags = TagManager.categories.find { it.name == target.substringAfter("[ジャンル] ") }?.tags?.toSet() ?: emptySet()
            DataManager.allImages.filter { entry -> (entry.tags.any { it in categoryTags }) == currentFilterHas }
        } else {
            DataManager.allImages.filter { entry -> entry.tags.contains(target) == currentFilterHas }
        }
        val finalOrderedList = if (isSortAscending) filteredList else filteredList.reversed()
        val pinned = ImageListOrdering.pinToFront(finalOrderedList, listOf(home, chat)) { it.uri.toString() }
        allImagesAdapter.updateList(pinned)
        tvFilterCount.text = "${pinned.size} 枚"
        updateActiveImageHighlight()
    }

    companion object {
        const val EXTRA_SECTION_ID = "MAIN_SECTION_ID"

        private val VISUAL_SECTION_IDS = setOf(
            R.id.nav_all_images,
            R.id.nav_sets,
            R.id.nav_tag_prompts,
            R.id.nav_builder
        )
    }
}

/** TextWatcher の空実装。afterTextChanged だけ使う箇所のため。 */
private abstract class SimpleTextWatcher : TextWatcher {
    override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
}
