package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.random.Random

/**
 * プロンプトビルダーのプリセット保存・編集・適用・カテゴリ管理。
 */

internal fun MainActivity.showEditPresetDialog(preset: Preset) {
    val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_prompt_card)
    val etCategory = dialogView.findViewById<AutoCompleteTextView>(R.id.et_card_category)
    val etLabel = dialogView.findViewById<EditText>(R.id.et_card_label)
    val etMainPrompt = dialogView.findViewById<EditText>(R.id.et_main_prompt)
    val etNegativePrompt = dialogView.findViewById<EditText>(R.id.et_negative_prompt)
    val tvAppliedTags = dialogView.findViewById<TextView>(R.id.tv_applied_tags_display)
    val btnEditAppliedTags = dialogView.findViewById<Button>(R.id.btn_edit_applied_tags)
    ivDialogThumbnailPreview = dialogView.findViewById(R.id.iv_card_thumbnail_preview)
    val btnPickThumbnail = dialogView.findViewById<Button>(R.id.btn_pick_card_thumbnail)
    val btnGenerateThumbnail = dialogView.findViewById<Button>(R.id.btn_generate_card_thumbnail)
    val btnAiConvertPrompt = dialogView.findViewById<View>(R.id.btn_ai_convert_prompt_card)
    val btnDelete = dialogView.findViewById<Button>(R.id.btn_delete_card)
    val btnCancel = dialogView.findViewById<Button>(R.id.btn_cancel_edit)
    val btnSave = dialogView.findViewById<Button>(R.id.btn_save_card)
    val tvTitle = dialogView.findViewById<TextView>(R.id.tv_dialog_title)

    tvTitle.text = "プリセットの編集"
    etLabel.hint = "プリセット名"
    bindPresetCategoryPicker(etCategory, preset.category)
    etLabel.setText(preset.name)
    
    // プリセットの場合は個別のプロンプト編集は隠す（カードの組み合わせだからね）
    etMainPrompt.visibility = View.GONE
    dialogView.findViewById<View>(R.id.tv_main_prompt_label).visibility = View.GONE
    dialogView.findViewById<View>(R.id.til_main_prompt).visibility = View.GONE
    btnAiConvertPrompt.visibility = View.GONE
    etNegativePrompt.visibility = View.GONE
    dialogView.findViewById<View>(R.id.tv_negative_prompt_label).visibility = View.GONE
    dialogView.findViewById<View>(R.id.til_negative_prompt).visibility = View.GONE
    dialogView.findViewById<View>(R.id.ll_applied_tags_block).visibility = View.GONE
    tvAppliedTags.visibility = View.GONE
    btnEditAppliedTags.visibility = View.GONE
    dialogView.findViewById<View>(R.id.ll_randomizer_block).visibility = View.GONE

    val btnOverwriteSelection = dialogView.findViewById<Button>(R.id.btn_overwrite_preset_selection)
    btnOverwriteSelection.visibility = View.VISIBLE
    btnOverwriteSelection.text = PresetSavePolicy.OVERWRITE_BUTTON_LABEL

    val cbApplyGenSettings = attachPresetGenSettingsToggle(
        dialogView = dialogView,
        anchorView = btnOverwriteSelection,
        initialChecked = preset.applyGenSettings,
        modelLabel = preset.baseModelName?.let { BaseModelManager.displayName(it) }
            ?: BaseModelManager.activeName?.let { BaseModelManager.displayName(it) },
        summaryText = "${preset.width}×${preset.height} / Steps ${preset.steps} / CFG ${BuilderGenSettingPolicy.formatCfgScale(preset.cfgScale ?: genCfgScale)}"
    )

    tempCardThumbnailUri = preset.thumbnailUri
    loadThumbnailPreview(preset.thumbnailUri)
    btnDelete.visibility = View.VISIBLE

    val previewListener = ThumbnailBinder.Listener { target, uri ->
        if (target.kind == ThumbnailBindPolicy.KIND_PRESET && target.id == preset.id) {
            tempCardThumbnailUri = uri
            loadThumbnailPreview(uri)
        }
    }
    ThumbnailBinder.addListener(previewListener)

    btnGenerateThumbnail.setOnClickListener {
        val request = thumbnailRequestForPreset(preset)
        if (request == null) {
            Toast.makeText(this, "カードもランダム対象も無い。", Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        ThumbnailGenerationCoordinator.start(
            this,
            listOf(ThumbnailBindPolicy.Item(ThumbnailBindPolicy.Target.preset(preset.id), request))
        )
    }

    val dialog = Md3PopupDialog.show(this, dialogView)
    dialog.setOnDismissListener { ThumbnailBinder.removeListener(previewListener) }

    btnPickThumbnail.setOnClickListener {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        pickCardThumbnailLauncher.launch(intent)
    }

    btnOverwriteSelection.setOnClickListener {
        preset.applyGenSettings = cbApplyGenSettings.isChecked
        if (cbApplyGenSettings.isChecked) {
            preset.width = genWidth
            preset.height = genHeight
            preset.steps = genSteps
            preset.batchCount = genBatchCount
            preset.sampler = genSampler
            preset.cfgScale = genCfgScale
            preset.seedLock = genSeedLock
            preset.baseNegativePrompt = genBaseNegativePrompt
            preset.baseModelName = BaseModelManager.activeName
        }
        PresetManager.overwriteSelection(
            this,
            preset,
            PromptCardManager.selectionLevels.toMap(),
            PromptCardManager.randomEnabledCategories.toSet()
        )
        presetAdapter.updateList(PresetManager.presets)
        refreshPresetMatchHighlight(forceRebind = true)
        Toast.makeText(
            this,
            "いま選んでいるカード ${preset.activePromptStates.size} 枚を反映した。",
            Toast.LENGTH_SHORT
        ).show()
    }

    btnDelete.setOnClickListener {
        AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("プリセットの削除")
            .setMessage("プリセット『${preset.name}』を削除しますか？")
            .setPositiveButton("削除") { _, _ ->
                PresetManager.deletePreset(this, preset)
                presetAdapter.updateList(PresetManager.presets)
                dialog.dismiss()
            }
            .setNegativeButton("キャンセル", null).show()
    }

    btnCancel.setOnClickListener { dialog.dismiss() }

    btnSave.setOnClickListener {
        val label = etLabel.text.toString().trim()
        val category = etCategory.text.toString().trim().ifEmpty { "未分類" }
        if (label.isEmpty()) {
            Toast.makeText(this, "名称を入力してください。", Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        preset.name = label
        preset.category = category
        preset.applyGenSettings = cbApplyGenSettings.isChecked
        if (cbApplyGenSettings.isChecked && preset.baseModelName.isNullOrBlank()) {
            preset.baseModelName = BaseModelManager.activeName
        }
        preset.thumbnailUri = ThumbnailBinder.resolveForSave(
            this,
            ThumbnailBindPolicy.KIND_PRESET,
            preset.id,
            tempCardThumbnailUri
        )
        PresetManager.savePresets(this)
        presetAdapter.updateList(PresetManager.presets)
        dialog.dismiss()
    }
}


internal fun MainActivity.refreshPresetMatchHighlight(forceRebind: Boolean = false) {
    if (!::presetAdapter.isInitialized) return
    val availableCardIds = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
    val matchingIds = PresetManager.presets.asSequence()
        .filter { preset ->
            PresetMatchPolicy.matches(
                preset = preset,
                selectionLevels = PromptCardManager.selectionLevels,
                randomEnabledCategories = PromptCardManager.randomEnabledCategories,
                width = genWidth,
                height = genHeight,
                steps = genSteps,
                batchCount = genBatchCount,
                sampler = genSampler,
                availableCardIds = availableCardIds
            )
        }
        .map { it.id }
        .toSet()
    presetAdapter.updateMatchingPresetIds(matchingIds, forceRebind)
}


internal fun MainActivity.bindPresetCategoryPicker(field: AutoCompleteTextView, selected: String) {
    bindCategoryDropdown(
        field,
        PresetSavePolicy.selectableCategories(PresetManager.categoryOrder + listOf(selected)),
        selected.ifBlank { PresetSavePolicy.defaultCategory(PresetManager.categoryOrder) }
    )
}


internal fun MainActivity.showAddPresetDialog(initialCategory: String? = null) {
    val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_prompt_card)
    val etName = dialogView.findViewById<EditText>(R.id.et_card_label)
    val etCategory = dialogView.findViewById<AutoCompleteTextView>(R.id.et_card_category)
    val btnCancel = dialogView.findViewById<Button>(R.id.btn_cancel_edit)
    val btnSave = dialogView.findViewById<Button>(R.id.btn_save_card)
    dialogView.findViewById<View>(R.id.et_main_prompt).visibility = View.GONE
    dialogView.findViewById<View>(R.id.tv_main_prompt_label).visibility = View.GONE
    dialogView.findViewById<View>(R.id.til_main_prompt).visibility = View.GONE
    dialogView.findViewById<View>(R.id.btn_ai_convert_prompt_card).visibility = View.GONE
    dialogView.findViewById<View>(R.id.et_negative_prompt).visibility = View.GONE
    dialogView.findViewById<View>(R.id.tv_negative_prompt_label).visibility = View.GONE
    dialogView.findViewById<View>(R.id.til_negative_prompt).visibility = View.GONE
    dialogView.findViewById<View>(R.id.btn_pick_card_thumbnail).visibility = View.GONE
    dialogView.findViewById<View>(R.id.btn_generate_card_thumbnail).visibility = View.GONE
    dialogView.findViewById<View>(R.id.tv_thumbnail_label).visibility = View.GONE
    dialogView.findViewById<View>(R.id.iv_card_thumbnail_preview).visibility = View.GONE
    dialogView.findViewById<View>(R.id.ll_applied_tags_block).visibility = View.GONE
    dialogView.findViewById<View>(R.id.ll_randomizer_block).visibility = View.GONE
    dialogView.findViewById<View>(R.id.btn_overwrite_preset_selection).visibility = View.GONE
    dialogView.findViewById<View>(R.id.btn_delete_card).visibility = View.GONE
    dialogView.findViewById<TextView>(R.id.tv_dialog_title).text = "現在の状態をプリセット保存"
    etName.hint = "プリセット名"
    etName.setText(PresetSavePolicy.defaultName(genWidth, genHeight))
    bindPresetCategoryPicker(
        etCategory,
        PresetSavePolicy.saveDialogCategory(initialCategory, PresetManager.categoryOrder)
    )
    val cbApplyGenSettings = attachPresetGenSettingsToggle(
        dialogView = dialogView,
        anchorView = dialogView.findViewById(R.id.btn_overwrite_preset_selection),
        initialChecked = true,
        modelLabel = BaseModelManager.activeName?.let { BaseModelManager.displayName(it) },
        summaryText = "${genWidth}×${genHeight} / Steps ${genSteps} / CFG ${BuilderGenSettingPolicy.formatCfgScale(genCfgScale)}"
    )
    val dialog = Md3PopupDialog.show(this, dialogView)
    btnCancel.setOnClickListener { dialog.dismiss() }
    btnSave.setOnClickListener {
        val name = etName.text.toString().trim()
        val category = etCategory.text.toString().trim()
            .ifEmpty { PresetSavePolicy.defaultCategory(PresetManager.categoryOrder) }
        if (name.isEmpty()) {
            Toast.makeText(this, "名称を入力してください。", Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        val includeSettings = cbApplyGenSettings.isChecked
        val preset = Preset(
            id = UUID.randomUUID().toString(),
            name = name,
            category = category,
            activePromptStates = PromptCardManager.selectionLevels.toMap(),
            width = genWidth,
            height = genHeight,
            steps = genSteps,
            batchCount = genBatchCount,
            sampler = genSampler,
            randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
            applyGenSettings = includeSettings,
            baseModelName = if (includeSettings) BaseModelManager.activeName else null,
            cfgScale = if (includeSettings) genCfgScale else null,
            seedLock = if (includeSettings) genSeedLock else null,
            baseNegativePrompt = if (includeSettings) genBaseNegativePrompt else null
        )
        PresetManager.addPreset(this, preset)
        presetAdapter.updateList(PresetManager.presets)
        Toast.makeText(this, "プリセットを保存しました。", Toast.LENGTH_SHORT).show()
        dialog.dismiss()
    }
}

internal fun MainActivity.applyPreset(preset: Preset) {
    suspendBuilderHistory = true
    try {
        val availableCardIds = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
        PromptCardManager.selectionLevels.clear()
        // 削除済みカードの古いIDがプリセットに残っていても、現在利用できる
        // カードだけを適用する。適用直後に一致判定が崩れる原因を除く。
        PromptCardManager.selectionLevels.putAll(
            preset.activePromptStates.filterKeys { it in availableCardIds }
        )
        PromptCardManager.randomEnabledCategories.clear()
        PromptCardManager.randomEnabledCategories.addAll(preset.randomEnabledCategories)
        if (preset.applyGenSettings) {
            genWidth = preset.width
            genHeight = preset.height
            genSteps = preset.steps
            genBatchCount = preset.batchCount
            genSampler = preset.sampler
            preset.cfgScale?.let { genCfgScale = BuilderGenSettingPolicy.sanitizeCfgScale(it) }
            genSeedLock = preset.seedLock
            preset.baseNegativePrompt?.let { genBaseNegativePrompt = it }
            saveGenSettings()
        }
        PromptCardManager.saveInteractiveState(this)
        promptCardAdapter.updateList(PromptCardManager.promptCards)
        updateSelectedCardStrip()
    } finally {
        suspendBuilderHistory = false
    }
    commitBuilderState()
    // RecyclerViewのクリック処理が完了した次フレームでも再同期し、
    // pressed状態や再bindのタイミングで枠が消えるのを防止する。
    refreshPresetMatchHighlight(forceRebind = true)
    recyclerViewPresets.post { refreshPresetMatchHighlight(forceRebind = true) }
    if (preset.applyGenSettings) {
        val targetModel = preset.baseModelName?.trim().orEmpty()
        if (targetModel.isNotEmpty() && targetModel != BaseModelManager.activeName) {
            selectBaseModel(targetModel)
        }
    }
    Toast.makeText(this, "プリセット『${preset.name}』を適用しました。", Toast.LENGTH_SHORT).show()
}

internal fun MainActivity.showAddPresetCategoryDialog() {
    val input = EditText(this).apply { hint = "例：ポートレート、夜"; setTextColor(Color.WHITE) }
    AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
        .setTitle(PresetSavePolicy.ADD_CATEGORY_LABEL)
        .setView(input)
        .setPositiveButton("追加") { _, _ ->
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) {
                PresetManager.addCategory(this, text)
                presetAdapter.updateList(PresetManager.presets)
            }
        }
        .setNegativeButton("キャンセル", null)
        .show()
}


internal fun MainActivity.showBulkPresetThumbnailGenerationDialog(category: String) {
    val presets = PresetManager.presets.filter { it.category == category }
    BulkThumbnailDialog.show(
        activity = this,
        title = "プリセットの一括サムネイル",
        entries = presets.map { BulkThumbnailPickerPolicy.entry(it.id, it.name, it.thumbnailUri?.toString()) }
    ) { ids ->
        val selected = presets.filter { it.id in ids.toSet() }
        val items = selected.mapNotNull { preset ->
            val request = thumbnailRequestForPreset(preset) ?: return@mapNotNull null
            ThumbnailBindPolicy.Item(ThumbnailBindPolicy.Target.preset(preset.id), request)
        }
        if (items.isEmpty()) {
            Toast.makeText(this, "カードもランダム対象も無い。", Toast.LENGTH_SHORT).show()
            return@show
        }
        ThumbnailGenerationCoordinator.start(this, items)
    }
}

internal fun MainActivity.thumbnailRequestForPreset(preset: Preset): AgentGenerationRequest? =
    PresetThumbnailPromptPolicy.request(
        preset = preset,
        roster = PromptCardManager.promptCards.toList(),
        randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
        chance = { Random.nextInt(100) },
        pickIndex = { size -> Random.nextInt(size) }
    )


internal fun MainActivity.showPresetCategorySettingsDialog(category: String) {
    CategorySettingsDialog.show(
        activity = this,
        category = category,
        title = "プリセット分類の設定",
        deleteMessage = "カテゴリー『$category』および含まれるすべてのプリセットを削除します。よろしいですか？",
        onSave = { newName ->
            PresetManager.renameCategory(this, category, newName)
            presetAdapter.updateList(PresetManager.presets)
        },
        onDelete = {
            PresetManager.deleteCategory(this, category)
            presetAdapter.updateList(PresetManager.presets)
        },
        onBulkThumbnails = { showBulkPresetThumbnailGenerationDialog(category) }
    )
}

private fun MainActivity.attachPresetGenSettingsToggle(
    dialogView: View,
    anchorView: View?,
    initialChecked: Boolean,
    modelLabel: String?,
    summaryText: String
): CheckBox {
    val density = resources.displayMetrics.density
    val dp = { v: Int -> (v * density).toInt() }
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(4), dp(8), dp(4), dp(8))
    }
    val checkBox = CheckBox(this).apply {
        text = "モデル・生成設定も一緒に保存・適用する"
        isChecked = initialChecked
        setTextColor(Color.WHITE)
        textSize = 13.5f
    }
    val detail = TextView(this).apply {
        val modelPart = if (!modelLabel.isNullOrBlank()) "モデル: $modelLabel / " else ""
        text = "${modelPart}${summaryText}"
        setTextColor(Color.parseColor("#A1A1AA"))
        textSize = 11.5f
        setPadding(dp(32), dp(2), dp(4), dp(2))
    }
    box.addView(checkBox)
    box.addView(detail)

    val parent = anchorView?.parent as? ViewGroup
    if (parent != null) {
        val insertIdx = parent.indexOfChild(anchorView).coerceAtLeast(0)
        parent.addView(box, insertIdx)
    } else if (dialogView is ViewGroup) {
        dialogView.addView(box)
    }
    return checkBox
}
