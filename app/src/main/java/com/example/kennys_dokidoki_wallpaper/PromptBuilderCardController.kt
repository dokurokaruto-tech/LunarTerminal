package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import org.json.JSONArray
import org.json.JSONObject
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
import com.google.android.material.textfield.TextInputLayout

/**
 * プロンプトカード・ベースモデル・AIプロンプト生成・一括リセットの管理。
 */

internal fun MainActivity.refreshBaseModels(silent: Boolean) {
    val activity = this
    if (!isBaseModelAdapterReady) {
        return
    }
    lifecycleScope.launch {
        try {
            BaseModelManager.load(activity)
            baseModelAdapter.submit(BaseModelManager.models, BaseModelManager.activeName)
        } catch (error: Exception) {
            if (!silent) {
                Toast.makeText(activity, "モデル一覧の取得に失敗: ${error.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

internal fun MainActivity.selectBaseModel(name: String) {
    val activity = this
    if (switchingBaseModel || BaseModelManager.activeName == name) {
        return
    }
    switchingBaseModel = true
    baseModelAdapter.submit(BaseModelManager.models, name)
    Toast.makeText(this, "ベースモデルを切り替え中...", Toast.LENGTH_SHORT).show()
    lifecycleScope.launch {
        try {
            val switched = BaseModelManager.select(activity, name)
            baseModelAdapter.submit(BaseModelManager.models, BaseModelManager.activeName)
            if (switched != null) {
                Toast.makeText(activity, "切り替えました: ${BaseModelManager.displayName(switched)}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "切り替えに失敗しました。", Toast.LENGTH_SHORT).show()
            }
        } catch (error: Exception) {
            baseModelAdapter.submit(BaseModelManager.models, BaseModelManager.activeName)
            Toast.makeText(activity, "切り替えに失敗: ${error.message}", Toast.LENGTH_SHORT).show()
        } finally {
            switchingBaseModel = false
        }
    }
}


internal fun MainActivity.showEditBaseModelDialog(modelName: String) {
    val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_prompt_card)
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

    tvTitle.text = "ベースモデルの編集"
    etLabel.setText(BaseModelManager.displayName(modelName))
    etLabel.isEnabled = false

    // A base model only carries a thumbnail; everything else stays hidden.
    dialogView.findViewById<View>(R.id.til_card_category).visibility = View.GONE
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
    btnGenerateThumbnail.visibility = View.GONE
    dialogView.findViewById<Button>(R.id.btn_overwrite_preset_selection).visibility = View.GONE

    tempCardThumbnailUri = BaseModelManager.thumbnailFor(modelName)?.let { Uri.parse(it) }
    if (tempCardThumbnailUri != null) {
        loadThumbnailPreview(tempCardThumbnailUri)
    } else {
        showBaseModelPcPreview(modelName)
    }

    val dialog = Md3PopupDialog.show(this, dialogView)

    btnPickThumbnail.setOnClickListener {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        pickCardThumbnailLauncher.launch(intent)
    }

    // No model to delete here; the red button clears back to the PC image.
    btnDelete.visibility = View.VISIBLE
    btnDelete.text = "サムネイルをクリア"
    btnDelete.setOnClickListener {
        tempCardThumbnailUri = null
        showBaseModelPcPreview(modelName)
    }

    btnCancel.setOnClickListener { dialog.dismiss() }

    btnSave.setOnClickListener {
        BaseModelManager.setThumbnail(this, modelName, tempCardThumbnailUri?.toString())
        baseModelAdapter.submit(BaseModelManager.models, BaseModelManager.activeName)
        dialog.dismiss()
    }
}

internal fun MainActivity.showBaseModelPcPreview(modelName: String) {
    val iv = ivDialogThumbnailPreview ?: return
    iv.imageTintList = null
    Glide.with(this)
        .load(GenerationAgentClient.checkpointPreviewUrl(this, modelName))
        .error(android.R.drawable.ic_menu_gallery)
        .centerCrop()
        .into(iv)
}


internal fun MainActivity.bindPromptCardCategoryPicker(field: AutoCompleteTextView, selected: String) {
    bindCategoryDropdown(
        field,
        CategoryPickerPolicy.selectable(PromptCardManager.categoryOrder, selected),
        selected
    )
}

internal fun MainActivity.bindCategoryDropdown(
    field: AutoCompleteTextView,
    categories: List<String>,
    selected: String
) {
    val options = CategoryPickerPolicy.selectable(categories, selected)
    val current = CategoryPickerPolicy.defaultSelected(options, selected)
    field.inputType = android.text.InputType.TYPE_NULL
    field.keyListener = null
    field.isCursorVisible = false
    field.threshold = Int.MAX_VALUE
    field.setAdapter(ArrayAdapter(field.context, android.R.layout.simple_list_item_1, options))
    field.setText(current, false)
    field.setOnClickListener { field.showDropDown() }
    field.setOnFocusChangeListener { _, hasFocus ->
        if (hasFocus) field.showDropDown()
    }
}


internal fun MainActivity.showAddPromptCategoryDialog() {
    val input = EditText(this).apply { hint = "例：ポーズ、背景など"; setTextColor(Color.WHITE) }
    AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper)
        .setTitle("新しいカテゴリーを追加")
        .setView(input)
        .setPositiveButton("追加") { _, _ ->
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) {
                PromptCardManager.addCategory(this, text)
                promptCardAdapter.updateList(PromptCardManager.promptCards)
                updateSelectedCardStrip()
            }
        }
        .setNegativeButton("キャンセル", null)
        .show()
}

internal fun MainActivity.showPromptCategorySettingsDialog(category: String) {
    CategorySettingsDialog.show(
        activity = this,
        category = category,
        title = "カテゴリーの設定",
        deleteMessage = "カテゴリー『$category』および含まれるすべてのカードを削除します。よろしいですか？",
        onSave = { newName ->
            PromptCardManager.renameCategory(this, category, newName)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
            notifyLiveBatchBuilderChanged()
        },
        onDelete = {
            PromptCardManager.deleteCategory(this, category)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            updateSelectedCardStrip()
            notifyLiveBatchBuilderChanged()
        },
        onBulkThumbnails = { showBulkThumbnailGenerationDialog(category) }
    )
}

internal fun MainActivity.getConcatenatedPromptForCard(targetMainPrompt: String, targetNegativePrompt: String): Pair<String, String> {
    val baseSelectedWithLevels = promptCardAdapter.getSelectedCardsWithLevels()
    val allAppliedPrompts = baseSelectedWithLevels.toMutableList()
    
    val finalMainPrompt = (allAppliedPrompts.map { (card, level) ->
        when (level) {
            2 -> "(${card.mainPrompt}:1.2)"
            3 -> "(${card.mainPrompt}:1.6)"
            else -> card.mainPrompt
        }
    } + targetMainPrompt).filter { it.isNotEmpty() }.joinToString(", ").trim()
    
    val finalNegativePrompt = (allAppliedPrompts.map { it.first.negativePrompt } + targetNegativePrompt)
        .filter { it.isNotEmpty() }.distinct().joinToString(", ").trim()
        
    return finalMainPrompt to finalNegativePrompt
}

internal fun MainActivity.showBulkThumbnailGenerationDialog(category: String) {
    val cards = PromptCardManager.promptCards.filter { it.category == category }
    BulkThumbnailDialog.show(
        activity = this,
        title = "カードの一括サムネイル",
        entries = cards.map { BulkThumbnailPickerPolicy.entry(it.id, it.label, it.thumbnailUri?.toString()) }
    ) { ids ->
        val selected = cards.filter { it.id in ids.toSet() }
        val items = selected.map { card ->
            val (p, np) = getConcatenatedPromptForCard(card.mainPrompt, card.negativePrompt)
            ThumbnailBindPolicy.Item(
                ThumbnailBindPolicy.Target.card(card.id),
                thumbnailRequest(p, np)
            )
        }
        ThumbnailGenerationCoordinator.start(this, items)
    }
}


internal fun MainActivity.showEditPromptCardDialog(card: PromptCard?, initialCategory: String = "未分類") {
    val activity = this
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

    val cbUseRandomizer = dialogView.findViewById<android.widget.CompoundButton>(R.id.cb_use_individual_randomizer)
    val llRandomizerSettings = dialogView.findViewById<LinearLayout>(R.id.ll_randomizer_settings)
    val etRandomProbability = dialogView.findViewById<android.widget.TextView>(R.id.et_random_probability)
    val sbRandomProbability = dialogView.findViewById<com.google.android.material.slider.Slider>(R.id.sb_random_probability)

    val tempAppliedTags = mutableSetOf<String>()
    var boundCardId = card?.id

    if (card != null) {
        bindPromptCardCategoryPicker(etCategory, card.category)
        etLabel.setText(card.label)
        etMainPrompt.setText(card.mainPrompt)
        etNegativePrompt.setText(card.negativePrompt)
        tempAppliedTags.addAll(card.appliedTags)
        tempCardThumbnailUri = card.thumbnailUri
        loadThumbnailPreview(card.thumbnailUri)
        cbUseRandomizer.isChecked = card.useIndividualRandomizer
        etRandomProbability.setText(card.randomizerProbability.toString())
        sbRandomProbability.value = card.randomizerProbability.toFloat()
        btnDelete.visibility = View.VISIBLE
    } else {
        bindPromptCardCategoryPicker(etCategory, initialCategory)
        tempCardThumbnailUri = null
        loadThumbnailPreview(null)
        cbUseRandomizer.isChecked = false
        etRandomProbability.setText("50")
        sbRandomProbability.value = 50f
    }

    llRandomizerSettings.visibility = if (cbUseRandomizer.isChecked) View.VISIBLE else View.GONE
    cbUseRandomizer.setOnCheckedChangeListener { _, isChecked ->
        llRandomizerSettings.visibility = if (isChecked) View.VISIBLE else View.GONE
    }

    sbRandomProbability.addOnChangeListener { slider, value, fromUser ->
        if (fromUser) {
            etRandomProbability.text = value.toInt().toString()
        }
    }



    fun updateAppliedTagsDisplay() {
        if (tempAppliedTags.isEmpty()) {
            tvAppliedTags.text = "なし"
            tvAppliedTags.setTextColor(Color.GRAY)
        } else {
            tvAppliedTags.text = tempAppliedTags.joinToString(", ")
            tvAppliedTags.setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
        }
    }
    updateAppliedTagsDisplay()

    btnEditAppliedTags.setOnClickListener {
        val pickerDialogView = LayoutInflater.from(this).inflate(R.layout.dialog_tag_picker, null)
        val rvTags = pickerDialogView.findViewById<RecyclerView>(R.id.recycler_view_tags)
        val btnDone = pickerDialogView.findViewById<Button>(R.id.btn_dialog_done)
        val pickerAdapter = CategorizedTagPickerAdapter(tempAppliedTags) { _, _ -> }
        rvTags.layoutManager = GridLayoutManager(this, 3)
        rvTags.adapter = pickerAdapter
        pickerAdapter.refreshItems(this)
        val pickerDialog = AlertDialog.Builder(this, R.style.Theme_Kennys_dokidoki_wallpaper).setView(pickerDialogView).create()
        btnDone.setOnClickListener { updateAppliedTagsDisplay(); pickerDialog.dismiss() }
        pickerDialog.show()
    }

    btnAiConvertPrompt.setOnClickListener {
        PromptCardAiDialog(this).show(
            cardLabel = etLabel.text.toString(),
            existingMain = etMainPrompt.text.toString(),
            existingNegative = etNegativePrompt.text.toString()
        ) { converted ->
            etMainPrompt.setText(converted.mainPrompt)
            etNegativePrompt.setText(converted.negativePrompt)
        }
    }

    val previewListener = ThumbnailBinder.Listener { target, uri ->
        if (target.kind == ThumbnailBindPolicy.KIND_CARD && target.id == boundCardId) {
            tempCardThumbnailUri = uri
            loadThumbnailPreview(uri)
        }
    }
    ThumbnailBinder.addListener(previewListener)

    btnGenerateThumbnail.setOnClickListener {
        val pMain = etMainPrompt.text.toString().trim()
        val pNeg = etNegativePrompt.text.toString().trim()
        if (pMain.isEmpty()) {
            Toast.makeText(this, "プロンプトを入力してください。", Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        if (boundCardId == null) boundCardId = UUID.randomUUID().toString()
        val (p, np) = getConcatenatedPromptForCard(pMain, pNeg)
        ThumbnailGenerationCoordinator.start(
            this,
            listOf(
                ThumbnailBindPolicy.Item(
                    ThumbnailBindPolicy.Target.card(boundCardId!!),
                    thumbnailRequest(p, np)
                )
            )
        )
    }

    val dialog = Md3PopupDialog.show(this, dialogView)
    val editorKey = card?.id ?: UUID.randomUUID().toString()
    dialogView.findViewById<View>(R.id.btn_card_concierge).apply {
        visibility = View.VISIBLE
        setOnClickListener {
            ConciergeEditorDialog.show(activity, read = {
                if (dialog.isShowing) {
                    ConciergeEditorPolicy.Draft(
                        editorKey, ConciergeEditorPolicy.Kind.CARD,
                        "${etCategory.text} / ${etLabel.text}",
                        etMainPrompt.text.toString(), etNegativePrompt.text.toString()
                    )
                } else {
                    null
                }
            }, apply = { draft ->
                etMainPrompt.setText(draft.main)
                etNegativePrompt.setText(draft.negative)
            })
        }
    }

    dialog.setOnDismissListener { ThumbnailBinder.removeListener(previewListener) }

    btnPickThumbnail.setOnClickListener {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        pickCardThumbnailLauncher.launch(intent)
    }

    btnDelete.setOnClickListener {
        if (card != null) {
            PromptCardManager.deleteCard(this, card)
            promptCardAdapter.updateList(PromptCardManager.promptCards)
            notifyLiveBatchBuilderChanged()
            dialog.dismiss()
        }
    }

    btnCancel.setOnClickListener { dialog.dismiss() }

    btnSave.setOnClickListener {
        val label = etLabel.text.toString().trim()
        val category = etCategory.text.toString().trim().ifEmpty { "未分類" }
        if (label.isEmpty()) {
            Toast.makeText(this, "ラベルを入力してね", Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        if (card == null) {
            val newId = boundCardId ?: UUID.randomUUID().toString()
            val newCard = PromptCard(
                id = newId,
                label = label,
                mainPrompt = etMainPrompt.text.toString().trim(),
                negativePrompt = etNegativePrompt.text.toString().trim(),
                thumbnailUri = ThumbnailBinder.resolveForSave(
                    this,
                    ThumbnailBindPolicy.KIND_CARD,
                    newId,
                    tempCardThumbnailUri
                ),
                category = category,
                appliedTags = tempAppliedTags,
                useIndividualRandomizer = cbUseRandomizer.isChecked,
                randomizerProbability = sbRandomProbability.value.toInt()
            )
            PromptCardManager.addCard(this, newCard)
        } else {
            card.label = label
            card.category = category
            card.mainPrompt = etMainPrompt.text.toString().trim()
            card.negativePrompt = etNegativePrompt.text.toString().trim()
            card.thumbnailUri = ThumbnailBinder.resolveForSave(
                this,
                ThumbnailBindPolicy.KIND_CARD,
                card.id,
                tempCardThumbnailUri
            )
            card.appliedTags.clear()
            card.appliedTags.addAll(tempAppliedTags)
            card.useIndividualRandomizer = cbUseRandomizer.isChecked
            card.randomizerProbability = sbRandomProbability.value.toInt()
            PromptCardManager.saveCards(this)
        }
        promptCardAdapter.updateList(PromptCardManager.promptCards)
        notifyLiveBatchBuilderChanged()
        dialog.dismiss()
    }
}

internal fun MainActivity.showResetBuilderDialog() {
    val prefs = getSharedPreferences("reset_builder_prefs", Context.MODE_PRIVATE)
    val resetSettings = prefs.getBoolean("reset_gen_settings", true)
    val resetSelection = prefs.getBoolean("reset_card_selection", true)
    val resetRandomOn = prefs.getBoolean("reset_random_on_off", true)
    val resetRandomInclusion = prefs.getBoolean("reset_random_inclusion", true)

    val dialogView = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(64, 32, 64, 32)
        
        val cbSettings = CheckBox(context).apply { text = "生成設定のリセット"; isChecked = resetSettings; setTextColor(Color.WHITE) }
        val cbSelection = CheckBox(context).apply { text = "選択中のカードをクリア"; isChecked = resetSelection; setTextColor(Color.WHITE) }
        val cbRandomOn = CheckBox(context).apply { text = "ランダマイザーのON/OFFを解除"; isChecked = resetRandomOn; setTextColor(Color.WHITE) }
        val cbRandomInclusion = CheckBox(context).apply { text = "ランダマイザーの個別指定をクリア"; isChecked = resetRandomInclusion; setTextColor(Color.WHITE) }
        
        addView(cbSettings)
        addView(cbSelection)
        addView(cbRandomOn)
        addView(cbRandomInclusion)
    }

    AppleMusicSettingsUi.showPopup(
        context = this,
        title = "一括リセット",
        subtitle = "リセットする項目を選択してください",
        contentView = dialogView,
        positiveLabel = "実行",
        negativeLabel = "キャンセル"
    ) {
            val cbSettings = (dialogView.getChildAt(0) as CheckBox).isChecked
            val cbSelection = (dialogView.getChildAt(1) as CheckBox).isChecked
            val cbRandomOn = (dialogView.getChildAt(2) as CheckBox).isChecked
            val cbRandomInclusion = (dialogView.getChildAt(3) as CheckBox).isChecked

            prefs.edit().apply {
                putBoolean("reset_gen_settings", cbSettings)
                putBoolean("reset_card_selection", cbSelection)
                putBoolean("reset_random_on_off", cbRandomOn)
                putBoolean("reset_random_inclusion", cbRandomInclusion)
            }.apply()

            suspendBuilderHistory = true
            try {
                if (cbSettings) {
                    genWidth = 720
                    genHeight = 1280
                    genSteps = 20
                    genBatchCount = 1
                    genSampler = "Euler a"
                    genCfgScale = BuilderGenSettingPolicy.DEFAULT_CFG_SCALE
                    genSeedLock = null
                    genBaseNegativePrompt = ""
                    saveGenSettings()
                }
                if (cbSelection) {
                    PromptCardManager.selectionLevels.clear()
                }
                if (cbRandomOn) {
                    PromptCardManager.randomEnabledCategories.clear()
                }
                if (cbRandomInclusion) {
                    PromptCardManager.randomizerIncludedIds.clear()
                    PromptCardManager.promptCards.forEach {
                        it.useIndividualRandomizer = false
                        it.randomizerProbability = 50
                    }
                }

                if (cbSelection || cbRandomOn || cbRandomInclusion) {
                    PromptCardManager.saveCards(this)
                    promptCardAdapter.updateList(PromptCardManager.promptCards)
                    updateSelectedCardStrip()
                }
            } finally {
                suspendBuilderHistory = false
            }
            commitBuilderState()
            Toast.makeText(this, "リセットが完了しました。", Toast.LENGTH_SHORT).show()
        }
}




internal fun MainActivity.thumbnailRequest(
    prompt: String,
    negativePrompt: String,
    steps: Int = 20,
    sampler: String = "Euler a"
): AgentGenerationRequest = AgentGenerationRequest(
    prompt = prompt,
    negativePrompt = negativePrompt,
    width = 1080,
    height = 1920,
    steps = steps,
    samplerName = sampler,
    purpose = "thumbnail"
)


internal fun MainActivity.showAiPromptDialog() {
    val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
    val defaultSystemPrompt = """
        あなたはAIキャラクターチャットのコンテキスト設計におけるスペシャリストです。
        このアプリは、複数の独立した『タグ』をパズルのように組み合わせることで一人のキャラクターを完成させる『非破壊적・プロシージャル・コンテキスト・システム』を採用しています。

        あなたの任務は、指定されたタグの要素を, 以下の制約を遵守しながらAIチャット内に正しく、かつ奥深く『召喚』するための指示書（プロンプト）を書き出すことです。

        【厳守すべき設計指針】
        1. **文字数と簡潔さ**: 300文字から500文字以内で簡潔に記述してください。ただし、その要素が正しく, かつ奥深くチャットの中に反映されるような密度の高い内容にしてください。
        2. **独立性の原則（カプセル化）**: 指定されたタグの 担当領域のみを記述してください。他の領域に干渉することは厳禁です。
        3. **肉体美と官能性の描写**: 身体部位や容姿に関する入力の場合、その質感、形状、魅力を官能적かつ詩的な語彙で描写し、キャラクター設定として汎用性の高い濃厚な内容にしてください。
        4. **直接的な召喚**: AIキャラクターがその設定を深く自己に刻み込み、なりきるための『純粋な設定文』のみを出力してください。挨拶や解説は一切不要です。
        5. **キャラの セリフへの影響防止**: キャラのセリフに直接的な影響を与えないため、例文（セリフ例）は作らないようにしてください。

        【出力例】
        ターゲットタグ: 「ドヤ顔」
        出力例:
        キャラクターは現在の状況と、今自分が身につけている格好に対して、絶対的な自信と強い満足感を抱いています。常に胸を張り、得意げで鼻高々な「ドヤ顔」を浮かべて会話をします。自分の魅力や、今のシチュエーションがいかに自分に有利で似合っているかを隠すことなく全面的にアピールします。会話の端々に「自分のすごさを分かってほしい」「褒められたい」という優越感や自己肯定感の高さがにじみ出ます。
    """.trimIndent()

    fun getProfiles(): MutableList<JSONObject> {
        val json = prefs.getString("ai_system_prompt_profiles", null)
        if (json == null) {
            val old = prefs.getString("ai_system_prompt", null)
            val initial = JSONObject().apply { 
                put("name", "メイン")
                put("content", old ?: defaultSystemPrompt) 
            }
            return mutableListOf(initial)
        }
        val arr = JSONArray(json)
        val list = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        return list
    }

    fun saveProfiles(list: List<JSONObject>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString("ai_system_prompt_profiles", arr.toString()).apply()
    }

    val profiles = getProfiles()
    val names = profiles.map { it.getString("name") }.toTypedArray()

    val scaffold = AppleMusicSettingsUi.createFullScreenScaffold(
        context = this,
        title = "AI指示プロファイル管理",
        subtitle = "システムプロンプトの追加・編集",
        trailingText = "＋ 新規作成",
        onTrailingClick = { listDlg ->
            listDlg.dismiss()
            val etName = AppleMusicSettingsUi.inputField(this, hint = "例: 人物設定用")
            val etContent = AppleMusicSettingsUi.inputField(
                this,
                hint = "システムプロンプト内容",
                initialText = defaultSystemPrompt,
                singleLine = false,
                minLines = 10
            )
            val addView = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(AppleMusicSettingsUi.sectionHeader(context, "プロファイル名", 0))
                addView(etName)
                addView(AppleMusicSettingsUi.sectionHeader(context, "システムプロンプト内容", 14))
                addView(etContent)
            }
            AppleMusicSettingsUi.showFullScreen(
                context = this,
                title = "プロファイルの追加",
                contentView = addView,
                positiveLabel = "追加",
                negativeLabel = "キャンセル"
            ) {
                val newProfile = JSONObject().apply {
                    put("name", etName.text.toString().trim().ifEmpty { "無題" })
                    put("content", etContent.text.toString().trim())
                }
                profiles.add(newProfile)
                saveProfiles(profiles)
                showAiPromptDialog()
            }
        }
    )
    val group = AppleMusicSettingsUi.cardGroup(this)
    names.forEachIndexed { which, name ->
        AppleMusicSettingsUi.addCardRow(
            this,
            group,
            AppleMusicSettingsUi.actionRow(this, title = name) {
                scaffold.dialog.dismiss()
                val profile = profiles[which]
                val etName = AppleMusicSettingsUi.inputField(this, hint = "プロファイル名", initialText = profile.getString("name"))
                val etContent = AppleMusicSettingsUi.inputField(
                    this,
                    hint = "システムプロンプト内容",
                    initialText = profile.getString("content"),
                    singleLine = false,
                    minLines = 12
                )
                val editView = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(AppleMusicSettingsUi.sectionHeader(context, "プロファイル名", 0))
                    addView(etName)
                    addView(AppleMusicSettingsUi.sectionHeader(context, "システムプロンプト内容", 14))
                    addView(etContent)
                }
                var editDlg: android.app.Dialog? = null
                editView.addView(AppleMusicSettingsUi.destructiveButton(this, "このプロファイルを削除") {
                    if (profiles.size > 1) {
                        profiles.removeAt(which)
                        saveProfiles(profiles)
                        editDlg?.dismiss()
                        showAiPromptDialog()
                    } else {
                        Toast.makeText(this, "最後の1つは消せないわ！", Toast.LENGTH_SHORT).show()
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (14 * resources.displayMetrics.density).toInt() }
                })
                editDlg = AppleMusicSettingsUi.showFullScreen(
                    context = this,
                    title = "指示内容の編集",
                    contentView = editView,
                    positiveLabel = "保存",
                    negativeLabel = "戻る"
                ) {
                    profile.put("name", etName.text.toString().trim())
                    profile.put("content", etContent.text.toString().trim())
                    saveProfiles(profiles)
                    Toast.makeText(this, "保存したわよ！", Toast.LENGTH_SHORT).show()
                    showAiPromptDialog()
                }
            },
            showDivider = which < names.lastIndex
        )
    }
    scaffold.body.addView(group)
    scaffold.dialog.show()
}
