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
import androidx.recyclerview.widget.LinearLayoutManager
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
 * プロンプトビルダーの状態管理・Undo/Redo・選択カードストリップ・生成設定同期。
 */
internal data class BuilderSnapshot(
    val selectionLevels: Map<String, Int>,
    val randomEnabledCategories: Set<String>,
    val randomizerIncludedIds: Set<String>,
    val genWidth: Int,
    val genHeight: Int,
    val genSteps: Int,
    val genBatchCount: Int,
    val genSampler: String,
    val genCfgScale: Float = BuilderGenSettingPolicy.DEFAULT_CFG_SCALE,
    val genSeedLock: Long? = null,
    val genBaseNegativePrompt: String = ""
)

internal fun MainActivity.queueBuilderNext() {
    val snapshot = GeneratedImageTagBinding.snapshotAtStart(
        selected = promptCardAdapter.getSelectedCardsWithLevels(),
        roster = PromptCardManager.promptCards.toList(),
        randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
        randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
        width = genWidth, height = genHeight, steps = genSteps,
        sampler = genSampler, batchCount = 1,
        cfgScale = genCfgScale, seed = genSeedLock, baseNegativePrompt = genBaseNegativePrompt
    )
    val prepared = GeneratedImageTagBinding.buildPreparedImages(
        snapshot, chance = { Random.nextInt(100) }, pickIndex = { Random.nextInt(it) }
    )
    ImageGenerationCoordinator.start(this, LiveBatchCoordinator.requestsFromPrepared(prepared))
}


internal fun MainActivity.scheduleBuilderSelectionUiRefresh() {
    if (builderSelectionUiRefreshPosted || !isRecyclerViewPromptCardsReady) return
    builderSelectionUiRefreshPosted = true
    recyclerViewPromptCards.postOnAnimation {
        builderSelectionUiRefreshPosted = false
        if (isFinishing || isDestroyed) return@postOnAnimation
        PromptCardManager.saveInteractiveState(this)
        promptCardAdapter.notifyHeadersChanged()
        updateSelectedCardStrip()
        commitBuilderState()
    }
}

internal fun MainActivity.updateSelectedCardStrip() {
    if (isPromptBuilderAppleUiReady) promptBuilderAppleUi.refreshState()
    val selected = promptCardAdapter.getSelectedCardsWithLevels()
    // カテゴリーの並び順(categoryOrder)に準じてソート。
    // カテゴリーを移動させたら、その中のカードも一緒に移動する。
    val catIdx = PromptCardManager.categoryOrder.withIndex().associate { it.value to it.index }
    val cardIdx = PromptCardManager.promptCards.withIndex().associate { it.value.id to it.index }
    val sorted = selected.sortedWith(
        compareBy(
            { catIdx[it.first.category] ?: Int.MAX_VALUE },
            { cardIdx[it.first.id] ?: Int.MAX_VALUE }
        )
    )
    selectedStripAdapter.update(sorted)
    centerSelectedStrip()
    if (isSelectedStripReady) selectedStrip.refreshPeek()
    if (isBtnGenerateConcatenatedTopReady) {
        val hasSelection = sorted.isNotEmpty() || PromptCardManager.randomEnabledCategories.isNotEmpty()
        btnGenerateConcatenatedTop.isEnabled = hasSelection
        btnGenerateConcatenatedTop.alpha = if (hasSelection) 1.0f else 0.5f
    }
}

/**
 * 下部の選択中カードストリップを中央寄せする。
 * カード幅は固定(80dp)で隣接マージン6dp。コンテンツ幅が画面幅未満のときは
 * 左右に均等なパディングを入れて中央に寄せる。1枚ならど真ん中。
 * 画面幅を超えるときはパディング0（通常の左詰めスクロール）。
 */
internal fun MainActivity.centerSelectedStrip() {
    val rv = recyclerSelectedCards
    val viewport = rv.width
    if (viewport <= 0) return
    val count = selectedStripAdapter.itemCount
    val density = resources.displayMetrics.density
    val contentWidth = (count * 80 + (count - 1).coerceAtLeast(0) * 6) * density
    val pad = if (count == 0 || contentWidth >= viewport) 0 else ((viewport - contentWidth) / 2).toInt()
    if (pad != lastStripPad) {
        lastStripPad = pad
        rv.setPadding(pad, 0, pad, 0)
        rv.clipToPadding = false
    }
}

/**
 * 選択中カードストリップの長押し：プロンプトビルダー内のそのカードの場所まで
 * アニメーション付きでスクロールする。カードのカテゴリーが折りたたまれていれば
 * 先に展開する。
 */
internal fun MainActivity.scrollToCardInBuilder(card: PromptCard) {
    val category = card.category
    if (PromptCardManager.collapsedCategories.contains(category)) {
        PromptCardManager.toggleCollapsed(this, category)
        promptCardAdapter.updateList(PromptCardManager.promptCards)
    }
    recyclerViewPromptCards.post { tryScrollToCard(card.id, 0) }
}

internal fun MainActivity.tryScrollToCard(cardId: String, attempts: Int) {
    val rv = recyclerViewPromptCards
    val pos = promptCardAdapter.findPositionOfCard(cardId)
    if (pos < 0) return
    val lm = rv.layoutManager as? LinearLayoutManager ?: return
    val itemView = lm.findViewByPosition(pos)
    if (itemView == null) {
        // カテゴリー展開直後などレイアウト前なら次フレームで再試行（無限ループ防止）
        if (attempts < 8) rv.post { tryScrollToCard(cardId, attempts + 1) }
        return
    }
    // ストリップのオーバーレイに隠れないよう、ビューポート上から1/4の位置に来るようスクロール
    val viewport = builderScroll.height
    val offset = (viewport / 4).coerceAtLeast(0)
    val target = (rv.top + itemView.top - offset).coerceAtLeast(0)
    builderScroll.smoothScrollTo(0, target)
}

// ===== プロンプトビルダーの undo/redo 実装 =====

/** 現在のビルダー状態（選択・ランダム・生成設定）のスナップショットを撮る。 */
internal fun MainActivity.captureBuilderSnapshot(): BuilderSnapshot = BuilderSnapshot(
    selectionLevels = PromptCardManager.selectionLevels.toMap(),
    randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
    randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
    genWidth = genWidth,
    genHeight = genHeight,
    genSteps = genSteps,
    genBatchCount = genBatchCount,
    genSampler = genSampler,
    genCfgScale = genCfgScale,
    genSeedLock = genSeedLock,
    genBaseNegativePrompt = genBaseNegativePrompt
)

/**
 * 現在の状態を履歴に確定する。各種操作の完了時に呼ぶ。
 * redo 可能な分は破棄し、上限を超えた古い履歴は切り捨てる。
 */

internal fun MainActivity.commitBuilderState() {
    if (suspendBuilderHistory) return
    if (builderHistoryCursor < builderHistory.size - 1) {
        builderHistory.subList(builderHistoryCursor + 1, builderHistory.size).clear()
    }
    builderHistory.add(captureBuilderSnapshot())
    builderHistoryCursor = builderHistory.size - 1
    while (builderHistory.size > 100) {
        builderHistory.removeAt(0)
        builderHistoryCursor--
    }
    updateUndoRedoButtons()
    refreshPresetMatchHighlight()
    notifyLiveBatchBuilderChanged()
}

/** スナップショットの状態をビルダーに復元する（履歴への追記はしない）。 */
internal fun MainActivity.applyBuilderSnapshot(s: BuilderSnapshot) {
    suspendBuilderHistory = true
    try {
        PromptCardManager.selectionLevels.clear()
        PromptCardManager.selectionLevels.putAll(s.selectionLevels)
        PromptCardManager.randomEnabledCategories.clear()
        PromptCardManager.randomEnabledCategories.addAll(s.randomEnabledCategories)
        PromptCardManager.randomizerIncludedIds.clear()
        PromptCardManager.randomizerIncludedIds.addAll(s.randomizerIncludedIds)
        genWidth = s.genWidth
        genHeight = s.genHeight
        genSteps = s.genSteps
        genBatchCount = s.genBatchCount
        genSampler = s.genSampler
        genCfgScale = s.genCfgScale
        genSeedLock = s.genSeedLock
        genBaseNegativePrompt = s.genBaseNegativePrompt
        PromptCardManager.saveInteractiveState(this)
        saveGenSettings()
        promptCardAdapter.updateList(PromptCardManager.promptCards)
        updateSelectedCardStrip()
    } finally {
        suspendBuilderHistory = false
    }
    updateUndoRedoButtons()
    refreshPresetMatchHighlight()
    notifyLiveBatchBuilderChanged()
}

internal fun MainActivity.liveBuilderSnapshot(batchCount: Int): GeneratedImageTagBinding.Snapshot {
    val selected = if (isPromptCardAdapterReady) {
        promptCardAdapter.getSelectedCardsWithLevels()
    } else {
        emptyList()
    }
    return GeneratedImageTagBinding.snapshotAtStart(
        selected = selected,
        roster = PromptCardManager.promptCards.toList(),
        randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
        randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
        width = genWidth,
        height = genHeight,
        steps = genSteps,
        sampler = genSampler,
        batchCount = batchCount,
        cfgScale = genCfgScale,
        seed = genSeedLock,
        baseNegativePrompt = genBaseNegativePrompt
    )
}

internal fun MainActivity.notifyLiveBatchBuilderChanged() {
    LiveBatchCoordinator.scheduleFromBuilder(this) { pending -> liveBuilderSnapshot(pending) }
}

internal fun MainActivity.undoBuilder() {
    if (builderHistoryCursor <= 0) return
    builderHistoryCursor--
    applyBuilderSnapshot(builderHistory[builderHistoryCursor])
    Toast.makeText(this, "元に戻しました", Toast.LENGTH_SHORT).show()
}

internal fun MainActivity.redoBuilder() {
    if (builderHistoryCursor >= builderHistory.size - 1) return
    builderHistoryCursor++
    applyBuilderSnapshot(builderHistory[builderHistoryCursor])
    Toast.makeText(this, "やり直しました", Toast.LENGTH_SHORT).show()
}

internal fun MainActivity.updateColumnSwitchButton() {
    if (!isBtnSwitchColumnsReady) return
    btnSwitchColumns.contentDescription = "カードの列数（いま ${promptCardColumnCount} 列）"
}

internal fun MainActivity.updateUndoRedoButtons() {
    if (!isUndoRedoReady) return
    val canUndo = builderHistoryCursor > 0
    val canRedo = builderHistoryCursor in 0..(builderHistory.size - 2)
    btnUndo.isEnabled = canUndo
    btnUndo.alpha = if (canUndo) 1f else 0.35f
    btnRedo.isEnabled = canRedo
    btnRedo.alpha = if (canRedo) 1f else 0.35f
}

internal fun MainActivity.syncGenerationRing() {
    if (!isGenerationRingsReady) return
    val btn = btnGenerateConcatenatedTop
    if (btn.width == 0 || btn.height == 0) {
        btn.post { if (btn.width > 0 && btn.height > 0) syncGenerationRing() }
        return
    }
    if (btn.isInLayout || generationRing.isInLayout || generationOverallRing.isInLayout) {
        btn.post { syncGenerationRing() }
        return
    }
    val density = resources.displayMetrics.density
    val stroke = GenerationRingProgressPolicy.STROKE_DP * density
    val nested = GenerationRingLayoutPolicy.nested(
        buttonWidth = btn.width,
        buttonHeight = btn.height,
        insetLeft = 0,
        insetTop = btn.insetTop,
        insetRight = 0,
        insetBottom = btn.insetBottom,
        buttonCornerRadius = btn.cornerRadius.toFloat(),
        strokeWidth = stroke,
        gap = GenerationRingProgressPolicy.GAP_DP * density
    )
    applyRingSpec(generationRing, nested.inner, stroke)
    applyRingSpec(generationOverallRing, nested.outer, stroke)
}

internal fun MainActivity.applyRingSpec(
    ring: ProgressRingView,
    spec: GenerationRingLayoutPolicy.Spec,
    stroke: Float
) {
    ring.setStrokeWidth(stroke)
    ring.setCornerRadius(spec.cornerRadius)
    val lp = ring.layoutParams
    if (lp is FrameLayout.LayoutParams) {
        val changed = lp.width != spec.width ||
            lp.height != spec.height ||
            lp.leftMargin != spec.left ||
            lp.topMargin != spec.top ||
            lp.gravity != android.view.Gravity.NO_GRAVITY
        if (changed) {
            lp.width = spec.width
            lp.height = spec.height
            lp.leftMargin = spec.left
            lp.topMargin = spec.top
            lp.gravity = android.view.Gravity.NO_GRAVITY
            ring.layoutParams = lp
        }
    } else {
        ring.layoutParams = FrameLayout.LayoutParams(spec.width, spec.height).apply {
            leftMargin = spec.left
            topMargin = spec.top
        }
    }
}


internal fun MainActivity.syncBuilderRestorePipButton() {
    if (!isBtnRestorePipReady) return
    val state = GenerationProgressManager.state.value
    btnRestorePip.visibility = if (
        GenerationPipExpandPolicy.shouldShowBuilderRestorePip(
            isGenerating = state.isGenerating,
            silent = state.silent,
            pipActive = GenerationPipPresence.isActive
        )
    ) {
        View.VISIBLE
    } else {
        View.GONE
    }
}


internal fun MainActivity.updateGenSettingsUI() {
    tvSettingResolution.text = previewOf(BuilderGenSettingPolicy.Kind.RESOLUTION)
    tvSettingSteps.text = previewOf(BuilderGenSettingPolicy.Kind.STEPS)
    tvSettingBatch.text = previewOf(BuilderGenSettingPolicy.Kind.BATCH)
    tvSettingSampler.text = previewOf(BuilderGenSettingPolicy.Kind.SAMPLER)
}

internal fun MainActivity.previewOf(kind: BuilderGenSettingPolicy.Kind): String =
    BuilderGenSettingPolicy.preview(kind, builderGenSettings())

internal fun MainActivity.saveGenSettings() {
    getSharedPreferences("settings", Context.MODE_PRIVATE).edit().apply {
        putInt("gen_width", genWidth)
        putInt("gen_height", genHeight)
        putInt("gen_steps", genSteps)
        putInt("gen_batch_count", genBatchCount)
        putString("gen_sampler", genSampler)
        putFloat(BuilderGenSettingPolicy.KEY_CFG_SCALE, BuilderGenSettingPolicy.sanitizeCfgScale(genCfgScale))
        putLong(BuilderGenSettingPolicy.KEY_SEED_LOCK, genSeedLock ?: -1L)
        putString(BuilderGenSettingPolicy.KEY_BASE_NEGATIVE, genBaseNegativePrompt.trim())
    }.apply()
    updateGenSettingsUI()
    // ユーザーによる設定変更なら履歴へ。復元/プリセット適用/リセット中は suspend されており無視される。
    commitBuilderState()
}

/** Builder 上部4ボタン共通のポップアップ。スワイプと数値入力を同じ画面で扱う。 */
internal fun MainActivity.showGenSettingDialog(kind: BuilderGenSettingPolicy.Kind) {
    GenSettingDialog.show(this, kind, builderGenSettings()) { settings ->
        genWidth = settings.width
        genHeight = settings.height
        genSteps = settings.steps
        genBatchCount = settings.batch
        genSampler = settings.sampler
        saveGenSettings()
    }
}

internal fun MainActivity.builderGenSettings(): BuilderGenSettingPolicy.Settings =
    BuilderGenSettingPolicy.Settings(genWidth, genHeight, genSteps, genBatchCount, genSampler)


internal fun MainActivity.showGenerationErrorDialog() {
    val errorText = StabilityManager.lastErrorText()
    // 自動でクリップボードにもコピー
    val clipboard = getSystemService(android.content.ClipboardManager::class.java)
    clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("gen_error", errorText))
    val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
        .setTitle("画像生成エラー")
        .setMessage(errorText)
        .setPositiveButton("閉じる", null)
        .setNegativeButton("コピー") { _, _ ->
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("gen_error", errorText))
            Toast.makeText(this, "エラー文をコピーしました", Toast.LENGTH_SHORT).show()
        }
        .create()
    dialog.show()
    // メッセージ部分をスクロール＆選択可能に
    dialog.findViewById<android.widget.TextView>(android.R.id.message)?.apply {
        setTextIsSelectable(true)
        textSize = 12f
    }
}

internal fun MainActivity.loadBuilderGenSettingsFromPrefs() {
    val sp = getSharedPreferences("settings", Context.MODE_PRIVATE)
    genWidth = sp.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH)
    genHeight = sp.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT)
    genSteps = sp.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS)
    genBatchCount = sp.getInt("gen_batch_count", BuilderGenSettingPolicy.DEFAULT_BATCH)
    genSampler = sp.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
        ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
    genCfgScale = BuilderGenSettingPolicy.sanitizeCfgScale(
        sp.getFloat(BuilderGenSettingPolicy.KEY_CFG_SCALE, BuilderGenSettingPolicy.DEFAULT_CFG_SCALE)
    )
    genSeedLock = sp.getLong(BuilderGenSettingPolicy.KEY_SEED_LOCK, -1L).takeIf { it >= 0L }
    genBaseNegativePrompt = sp.getString(BuilderGenSettingPolicy.KEY_BASE_NEGATIVE, "") ?: ""
}
