package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.text.InputType
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

/**
 * Apple Music 思想のプロンプトビルダーUIコントローラ（PC Forge 専用・自動接続対応）。
 *
 * - 漆黒キャンバス（#000000）＋ Apple Music レッド（#FA2D48）＋ すりガラス調サーフェス
 * - プロンプトビルダー表示時に PC 生成エージェントへ自動接続
 * - カテゴリジャンプ＆🎲ランダム切替ピルバー
 * - 下部フローティングレシピバーから開く「生成スタジオ」ボトムシート
 */
class PromptBuilderAppleUi(
    private val activity: AppCompatActivity,
    private val builderRoot: View,
    private val builderScroll: NestedScrollView,
    private val recyclerPromptCards: RecyclerView,
    private val selectedStrip: View,
    private val stripHeader: FrameLayout,
    private val onRefreshModels: () -> Unit,
    private val onGenSettingsChanged: () -> Unit,
    private val onRequestGenerate: () -> Unit,
    private val onRequestReset: () -> Unit,
    private val onCardListChanged: () -> Unit
) {
    private val density: Float = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dpf(v: Float): Float = v * density

    private val colorBg = Color.parseColor("#000000")
    private val colorSurface = Color.parseColor("#141418")
    private val colorSurfaceRaised = Color.parseColor("#1E1E24")
    private val colorCrimson = Color.parseColor("#FA2D48")
    private val colorCrimsonSoft = Color.parseColor("#2EFA2D48")
    private val colorBorder = Color.parseColor("#24FFFFFF")
    private val colorBorderCrimson = Color.parseColor("#4DFA2D48")
    private val colorTextPrimary = Color.parseColor("#FFFFFF")
    private val colorTextSecondary = Color.parseColor("#A1A1AA")
    private val colorOnline = Color.parseColor("#30D158")
    private val colorOffline = Color.parseColor("#FF453A")
    private val colorAmber = Color.parseColor("#FF9F0A")

    private var statusDotView: View? = null
    private var statusLabelView: TextView? = null
    private var categoryPillsRow: LinearLayout? = null
    private var studioMiniPill: TextView? = null

    private var lastEngineReachable: Boolean? = null
    private var isProbing: Boolean = false
    private var lastAutoProbeMs: Long = 0L
    private var wasBuilderVisible: Boolean = false
    private var visibilityListenerAttached: Boolean = false
    private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    fun attach() {
        GenerationAgentClient.clearLegacyColabData(activity)
        styleExistingChrome()
        buildEngineBar()
        buildCategoryPillsBar()
        buildMiniStudioPill()
        refreshState()
        attachAutoConnectObserver()
        if (builderRoot.visibility == View.VISIBLE) {
            wasBuilderVisible = true
            autoConnectIfNeeded()
        }
    }

    private fun attachAutoConnectObserver() {
        if (visibilityListenerAttached) return
        visibilityListenerAttached = true
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            val isNowVisible = builderRoot.visibility == View.VISIBLE && builderRoot.isShown
            if (isNowVisible && !wasBuilderVisible) {
                autoConnectIfNeeded()
            }
            wasBuilderVisible = isNowVisible
        }
        globalLayoutListener = listener
        builderRoot.viewTreeObserver.addOnGlobalLayoutListener(listener)
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                globalLayoutListener?.let { l ->
                    if (builderRoot.viewTreeObserver.isAlive) {
                        builderRoot.viewTreeObserver.removeOnGlobalLayoutListener(l)
                    }
                }
                globalLayoutListener = null
                visibilityListenerAttached = false
            }
        })
    }

    private fun autoConnectIfNeeded() {
        val now = System.currentTimeMillis()
        if (isProbing) return
        if (lastEngineReachable == true && now - lastAutoProbeMs < 15_000L) return
        if (now - lastAutoProbeMs < 3_000L) return
        lastAutoProbeMs = now
        probeActiveEngine(showToast = false)
    }

    private fun styleExistingChrome() {
        builderRoot.setBackgroundColor(colorBg)

        // スクロール領域が上部ヘッダーを覆わないようにZ順とクリッピングを固定
        builderRoot.findViewById<View>(R.id.card_builder_header)?.apply {
            elevation = dpf(12f)
            translationZ = dpf(12f)
        }
        builderScroll.apply {
            clipChildren = true
            clipToPadding = true
            elevation = 0f
            translationZ = 0f
        }

        // フローティング選択ストリップを Apple Music すりガラス調に統一
        selectedStrip.background = GradientDrawable().apply {
            setColor(Color.parseColor("#EC131318"))
            cornerRadii = floatArrayOf(
                dpf(22f), dpf(22f),
                dpf(22f), dpf(22f),
                0f, 0f,
                0f, 0f
            )
            setStroke(dp(1).coerceAtLeast(1), colorBorderCrimson)
        }

        // 上部の設定チップをダークピル調に統一
        val settingIds = listOf(
            R.id.btn_setting_resolution,
            R.id.btn_setting_steps,
            R.id.btn_setting_batch,
            R.id.btn_setting_sampler
        )
        settingIds.forEach { id ->
            builderRoot.findViewById<MaterialButton>(id)?.apply {
                backgroundTintList = ColorStateList.valueOf(colorSurfaceRaised)
                strokeColor = ColorStateList.valueOf(colorBorder)
                strokeWidth = dp(1).coerceAtLeast(1)
                setTextColor(colorTextPrimary)
            }
        }

        // 生成ボタンを Apple Music レッドに
        builderRoot.findViewById<MaterialButton>(R.id.btn_generate_concatenated_top)?.apply {
            backgroundTintList = ColorStateList.valueOf(colorCrimson)
            setTextColor(Color.WHITE)
            iconTint = ColorStateList.valueOf(Color.WHITE)
            cornerRadius = dp(20)
        }
    }

    private fun buildEngineBar() {
        val host = builderRoot.findViewById<LinearLayout>(R.id.ll_builder_engine_host) ?: return
        host.removeAllViews()
        host.orientation = LinearLayout.HORIZONTAL
        host.gravity = Gravity.CENTER_VERTICAL
        host.setPadding(dp(16), dp(2), dp(16), dp(8))

        // PC Forge 接続ステータス表示（自動接続＋タップで手動再診断）
        val statusWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(colorSurfaceRaised)
                cornerRadius = dpf(16f)
                setStroke(dp(1).coerceAtLeast(1), colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { probeActiveEngine(showToast = true) }
        }
        val dot = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(7)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorAmber)
            }
        }
        val statusText = TextView(activity).apply {
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorTextSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusDotView = dot
        statusLabelView = statusText
        statusWrap.addView(dot)
        statusWrap.addView(statusText)
        host.addView(statusWrap)
    }

    private fun buildCategoryPillsBar() {
        val hsv = builderRoot.findViewById<HorizontalScrollView>(R.id.hsv_builder_category_pills) ?: return
        hsv.removeAllViews()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(4))
        }
        categoryPillsRow = row
        hsv.addView(row)
    }

    private fun buildMiniStudioPill() {
        val existing = stripHeader.findViewWithTag<View>("apple_studio_mini_pill")
        if (existing != null) stripHeader.removeView(existing)

        val pill = TextView(activity).apply {
            tag = "apple_studio_mini_pill"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(colorCrimsonSoft)
                cornerRadius = dpf(16f)
                setStroke(dp(1).coerceAtLeast(1), colorCrimson)
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL or Gravity.START
            ).apply {
                marginStart = dp(10)
            }
            setOnClickListener { showStudioSheet() }
        }
        studioMiniPill = pill
        stripHeader.addView(pill)
    }

    fun refreshState() {
        refreshEngineBar()
        refreshCategoryPills()
        refreshMiniStudioPill()
    }

    private fun refreshEngineBar() {
        val modalActive = ModalImageGenStore.isModalActive(activity)
        val modalSettings = if (modalActive) ModalImageGenStore.load(activity) else null

        val dotColor = when {
            modalActive && modalSettings?.isConfigured == false -> colorAmber
            isProbing -> colorAmber
            lastEngineReachable == true -> colorOnline
            lastEngineReachable == false -> colorOffline
            else -> colorTextSecondary
        }
        (statusDotView?.background as? GradientDrawable)?.setColor(dotColor)

        statusLabelView?.text = if (modalActive) {
            when {
                modalSettings?.isConfigured == false -> "Modal 未設定（タップで設定）"
                isProbing -> "Modal L40S 接続確認中…"
                lastEngineReachable == true -> {
                    val loraCount = modalSettings?.activeLoras?.size ?: 0
                    if (loraCount > 0) "Modal L40S 接続OK · LoRA ${loraCount}" else "Modal L40S 接続OK"
                }
                lastEngineReachable == false -> "Modal オフライン（タップで再診断）"
                else -> "Modal L40S 待機中（タップで接続確認）"
            }
        } else {
            when {
                isProbing -> "PC 接続中…"
                lastEngineReachable == true -> "PC 接続OK"
                lastEngineReachable == false -> "PC オフライン（タップで再接続）"
                else -> "PC 接続準備中…"
            }
        }
        statusLabelView?.setTextColor(
            when {
                modalActive && modalSettings?.isConfigured == false -> colorAmber
                isProbing -> colorAmber
                lastEngineReachable == true -> colorTextPrimary
                lastEngineReachable == false -> colorOffline
                else -> colorTextSecondary
            }
        )
    }

    private fun refreshCategoryPills() {
        val row = categoryPillsRow ?: return
        row.removeAllViews()

        val categories = PromptCardManager.categoryOrder.toList()
        if (categories.isEmpty()) return

        categories.forEach { cat ->
            val isRand = PromptCardManager.randomEnabledCategories.contains(cat)
            val selectedInCat = PromptCardManager.promptCards.count {
                it.category == cat && (PromptCardManager.selectionLevels[it.id] ?: 0) > 0
            }

            val chip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                background = GradientDrawable().apply {
                    setColor(if (selectedInCat > 0 || isRand) colorCrimsonSoft else colorSurfaceRaised)
                    cornerRadius = dpf(16f)
                    setStroke(
                        dp(1).coerceAtLeast(1),
                        if (selectedInCat > 0 || isRand) colorCrimson else colorBorder
                    )
                }
            }

            val labelTv = TextView(activity).apply {
                text = if (selectedInCat > 0) "$cat ($selectedInCat)" else cat
                textSize = 12f
                setTypeface(null, if (selectedInCat > 0 || isRand) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selectedInCat > 0 || isRand) Color.WHITE else colorTextSecondary)
                setOnClickListener {
                    if (PromptCardManager.collapsedCategories.contains(cat)) {
                        PromptCardManager.toggleCollapsed(activity, cat)
                        onCardListChanged()
                    }
                    scrollToCategory(cat)
                }
            }

            val diceTv = TextView(activity).apply {
                text = "🎲"
                textSize = 12f
                alpha = if (isRand) 1.0f else 0.45f
                setPadding(dp(6), 0, dp(2), 0)
                setOnClickListener {
                    PromptCardManager.toggleRandom(activity, cat)
                    onCardListChanged()
                    refreshState()
                }
            }

            chip.addView(labelTv)
            chip.addView(diceTv)
            row.addView(chip)
        }
    }

    private fun scrollToCategory(category: String, attempts: Int = 0) {
        val adapter = recyclerPromptCards.adapter as? PromptCardAdapter
        val pos = adapter?.findPositionOfHeader(category) ?: -1
        if (pos < 0) {
            builderScroll.post { builderScroll.smoothScrollTo(0, recyclerPromptCards.top) }
            return
        }
        val lm = recyclerPromptCards.layoutManager as? LinearLayoutManager
        val itemView = lm?.findViewByPosition(pos)
        if (itemView == null) {
            if (attempts < 8) {
                recyclerPromptCards.post { scrollToCategory(category, attempts + 1) }
            } else {
                builderScroll.post { builderScroll.smoothScrollTo(0, recyclerPromptCards.top) }
            }
            return
        }
        val target = (recyclerPromptCards.top + itemView.top - dp(12)).coerceAtLeast(0)
        builderScroll.smoothScrollTo(0, target)
    }

    private fun refreshMiniStudioPill() {
        val selCount = PromptCardManager.selectionLevels.count { it.value > 0 }
        val randCount = PromptCardManager.randomEnabledCategories.size
        studioMiniPill?.text = when {
            selCount == 0 && randCount == 0 -> "✦ スタジオ"
            randCount > 0 -> "✦ 選択$selCount · 🎲$randCount"
            else -> "✦ 選択$selCount · スタジオ"
        }
    }

    fun probeActiveEngine(showToast: Boolean) {
        if (isProbing && !showToast) return
        if (ModalImageGenStore.isModalActive(activity)) {
            val modalSettings = ModalImageGenStore.load(activity)
            if (!modalSettings.isConfigured) {
                lastEngineReachable = null
                refreshEngineBar()
                if (showToast) {
                    ModalImageGenSettingsUi.showSettingsDialog(activity, fullScreen = false) {
                        refreshEngineBar()
                    }
                }
                return
            }
            isProbing = true
            lastAutoProbeMs = System.currentTimeMillis()
            refreshEngineBar()
            activity.lifecycleScope.launch {
                try {
                    val res = ModalImageGenClient.probe(activity)
                    lastEngineReachable = res.ok
                    if (showToast) {
                        val msg = if (res.ok) "Modal (${res.gpu}) に接続しました" else "Modal 接続失敗: ${res.message}"
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                    }
                } finally {
                    isProbing = false
                    refreshEngineBar()
                }
            }
            return
        }

        isProbing = true
        lastAutoProbeMs = System.currentTimeMillis()
        refreshEngineBar()
        activity.lifecycleScope.launch {
            try {
                val diag = GenerationAgentClient.probe(activity, action = "PC自動接続")
                val ok = diag.code == AgentConnectionClassifier.OK
                lastEngineReachable = ok
                if (showToast) {
                    if (ok) {
                        Toast.makeText(activity, "PC Forge に接続しました", Toast.LENGTH_SHORT).show()
                    } else {
                        AgentConnectionUi.showDiagnosis(activity, diag, "PC Forge に接続できない")
                    }
                }
                if (ok) onRefreshModels()
            } finally {
                isProbing = false
                refreshEngineBar()
            }
        }
    }

    /** Apple Music「再生中」風の生成スタジオ・ボトムシート */
    fun showStudioSheet() {
        val dialog = BottomSheetDialog(activity)
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(colorSurface)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(28))
        }
        scroll.addView(root)

        fun renderContent() {
            root.removeAllViews()

            // ハンドル
            root.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#44FFFFFF"))
                    cornerRadius = dpf(2f)
                }
            })

            // タイトル行
            val headRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(16)
                }
            }
            headRow.addView(TextView(activity).apply {
                text = "Generation Studio"
                textSize = 20f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            headRow.addView(makeChip("閉じる", active = false) { dialog.dismiss() })
            root.addView(headRow)

            // 1. 生成エンジン（PC Forge / Modal GPU 切替）
            val modalActive = ModalImageGenStore.isModalActive(activity)
            val modalSettings = ModalImageGenStore.load(activity)
            root.addView(makeSectionTitle("接続先・生成エンジン"))
            val engineRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            engineRow.addView(makeChip("PC Forge", active = !modalActive) {
                if (modalActive) {
                    ModalImageGenStore.setBackend(activity, ImageGenBackend.PC_FORGE)
                    lastEngineReachable = null
                    refreshEngineBar()
                    renderContent()
                } else {
                    dialog.dismiss()
                    probeActiveEngine(showToast = true)
                }
            })
            engineRow.addView(makeChip("Modal GPU (L40S)", active = modalActive) {
                if (!modalActive) {
                    ModalImageGenStore.setBackend(activity, ImageGenBackend.MODAL_SERVERLESS)
                    lastEngineReachable = null
                    refreshEngineBar()
                    renderContent()
                } else {
                    dialog.dismiss()
                    probeActiveEngine(showToast = true)
                }
            })
            engineRow.addView(makeChip("Modal 設定", active = false) {
                dialog.dismiss()
                ModalImageGenSettingsUi.showSettingsDialog(activity, fullScreen = false) {
                    lastEngineReachable = null
                    refreshEngineBar()
                }
            })
            root.addView(engineRow)
            if (modalActive) {
                val ckptLabel = modalSettings.selectedCheckpoint.ifBlank { "ワーカー既定モデル" }
                val loraLabel = if (modalSettings.activeLoras.isEmpty()) {
                    "LoRA なし"
                } else {
                    "LoRA ${modalSettings.activeLoras.size}件"
                }
                root.addView(TextView(activity).apply {
                    text = if (modalSettings.isConfigured) {
                        "Modal 選択中: $ckptLabel · $loraLabel"
                    } else {
                        "Modal エンドポイント未設定（「Modal 設定」から URL を登録してください）"
                    }
                    textSize = 11.5f
                    setTextColor(if (modalSettings.isConfigured) colorTextSecondary else colorAmber)
                    setPadding(dp(2), 0, dp(2), dp(14))
                })
            }

            // 2. 解像度プリセット
            val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val curW = prefs.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH)
            val curH = prefs.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT)
            val curSteps = prefs.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS)
            val curBatch = prefs.getInt("gen_batch_count", BuilderGenSettingPolicy.DEFAULT_BATCH)
            val curSampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
            val curCfg = BuilderGenSettingPolicy.sanitizeCfgScale(
                prefs.getFloat(BuilderGenSettingPolicy.KEY_CFG_SCALE, BuilderGenSettingPolicy.DEFAULT_CFG_SCALE)
            )
            val curSeedLock = prefs.getLong(BuilderGenSettingPolicy.KEY_SEED_LOCK, -1L).takeIf { it >= 0L }
            val curBaseNegative = prefs.getString(BuilderGenSettingPolicy.KEY_BASE_NEGATIVE, "") ?: ""

            root.addView(makeSectionTitle("解像度 ($curW × $curH)"))
            root.addView(makeHorizontalChipRow(
                BuilderGenSettingPolicy.SIZE_PRESETS.map { sp ->
                    "${sp.label} (${sp.width}×${sp.height})" to (sp.width == curW && sp.height == curH)
                }
            ) { idx ->
                val sp = BuilderGenSettingPolicy.SIZE_PRESETS[idx]
                prefs.edit().putInt("gen_width", sp.width).putInt("gen_height", sp.height).apply()
                onGenSettingsChanged()
                renderContent()
            })

            // 3. バッチ枚数
            val batchChoices = listOf(1, 2, 4, 8, 12)
            root.addView(makeSectionTitle("生成枚数 ($curBatch 枚)"))
            root.addView(makeHorizontalChipRow(
                batchChoices.map { b -> "${b}枚" to (b == curBatch) }
            ) { idx ->
                prefs.edit().putInt("gen_batch_count", batchChoices[idx]).apply()
                onGenSettingsChanged()
                renderContent()
            })

            // 4. Steps
            val stepChoices = listOf(15, 20, 25, 28, 35)
            root.addView(makeSectionTitle("Steps ($curSteps)"))
            root.addView(makeHorizontalChipRow(
                stepChoices.map { s -> "$s" to (s == curSteps) }
            ) { idx ->
                prefs.edit().putInt("gen_steps", stepChoices[idx]).apply()
                onGenSettingsChanged()
                renderContent()
            })

            // 5. Sampler（BuilderGenSettingPolicy と完全統一）
            val samplerChoices = BuilderGenSettingPolicy.SAMPLERS
            root.addView(makeSectionTitle("Sampler ($curSampler)"))
            root.addView(makeHorizontalChipRow(
                samplerChoices.map { s -> s to (s == curSampler) }
            ) { idx ->
                prefs.edit().putString("gen_sampler", samplerChoices[idx]).apply()
                onGenSettingsChanged()
                renderContent()
            })

            // 6. CFG Scale（プロンプト忠実度）
            val cfgPresets = BuilderGenSettingPolicy.CFG_PRESETS
            root.addView(makeSectionTitle("CFG Scale (${BuilderGenSettingPolicy.formatCfgScale(curCfg)})"))
            root.addView(makeHorizontalChipRow(
                cfgPresets.map { v ->
                    BuilderGenSettingPolicy.formatCfgScale(v) to (kotlin.math.abs(v - curCfg) < 0.05f)
                }
            ) { idx ->
                prefs.edit().putFloat(BuilderGenSettingPolicy.KEY_CFG_SCALE, cfgPresets[idx]).apply()
                onGenSettingsChanged()
                renderContent()
            })

            // 7. Seed 固定
            val seedTitle = if (curSeedLock != null) "Seed（固定: $curSeedLock）" else "Seed（毎回ランダム）"
            root.addView(makeSectionTitle(seedTitle))
            val seedRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(14)
                }
            }
            seedRow.addView(makeChip("ランダム", active = curSeedLock == null) {
                prefs.edit().putLong(BuilderGenSettingPolicy.KEY_SEED_LOCK, -1L).apply()
                onGenSettingsChanged()
                renderContent()
            })
            seedRow.addView(makeChip(if (curSeedLock != null) "シード変更…" else "シードを固定…", active = curSeedLock != null) {
                showSeedInputDialog(curSeedLock) { newSeed ->
                    prefs.edit().putLong(BuilderGenSettingPolicy.KEY_SEED_LOCK, newSeed ?: -1L).apply()
                    onGenSettingsChanged()
                    renderContent()
                }
            })
            root.addView(seedRow)

            // 8. 共通ベースネガティブプロンプト
            val baseNegLabel = if (curBaseNegative.isBlank()) "共通ネガティブプロンプト（未設定）" else "共通ネガティブプロンプト（設定中）"
            root.addView(makeSectionTitle(baseNegLabel))
            root.addView(TextView(activity).apply {
                text = curBaseNegative.ifBlank { "タップして全生成に共通適用するネガティブプロンプトを編集…" }
                textSize = 12f
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(if (curBaseNegative.isBlank()) Color.parseColor("#6E6E76") else colorTextPrimary)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    setColor(colorSurfaceRaised)
                    cornerRadius = dpf(14f)
                    setStroke(dp(1).coerceAtLeast(1), if (curBaseNegative.isBlank()) colorBorder else colorCrimson)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(16)
                }
                setOnClickListener {
                    showBaseNegativeEditDialog(curBaseNegative) { updated ->
                        prefs.edit().putString(BuilderGenSettingPolicy.KEY_BASE_NEGATIVE, updated.trim()).apply()
                        onGenSettingsChanged()
                        renderContent()
                    }
                }
            })

            // 9. 現在のプロンプトプレビュー（categoryOrder 順・実生成と同一の重み 1.2 / 1.6）
            val catIdx = PromptCardManager.categoryOrder.withIndex().associate { it.value to it.index }
            val cardIdx = PromptCardManager.promptCards.withIndex().associate { it.value.id to it.index }
            val selectedCards = PromptCardManager.promptCards.mapNotNull { card ->
                val lv = PromptCardManager.selectionLevels[card.id] ?: 0
                if (lv > 0) card to lv else null
            }.sortedWith(
                compareBy(
                    { catIdx[it.first.category] ?: Int.MAX_VALUE },
                    { cardIdx[it.first.id] ?: Int.MAX_VALUE }
                )
            )
            val randomCats = PromptCardManager.categoryOrder.filter {
                PromptCardManager.randomEnabledCategories.contains(it)
            }
            val positivePreview = selectedCards.joinToString(", ") { (c, lv) ->
                val p = c.mainPrompt.trim()
                when (lv) {
                    2 -> "($p:1.2)"
                    3 -> "($p:1.6)"
                    else -> p
                }
            }
            val cardNegativePreview = selectedCards.map { it.first.negativePrompt.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(", ")
            val negativePreview = BuilderGenSettingPolicy.mergeNegativePrompt(curBaseNegative, cardNegativePreview)
            val previewText = buildString {
                if (positivePreview.isEmpty() && randomCats.isEmpty()) {
                    append("（選択中のカードがありません）")
                } else {
                    if (positivePreview.isNotEmpty()) append(positivePreview)
                    if (randomCats.isNotEmpty()) {
                        if (isNotEmpty()) append("\n")
                        append("🎲 ランダム抽選: ${randomCats.joinToString(" / ")}")
                    }
                    if (negativePreview.isNotEmpty()) {
                        append("\nNegative: $negativePreview")
                    }
                }
            }
            root.addView(makeSectionTitle("組み立てプロンプト（選択 ${selectedCards.size}件）"))
            root.addView(TextView(activity).apply {
                text = previewText
                textSize = 12f
                setTextColor(colorTextSecondary)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(colorSurfaceRaised)
                    cornerRadius = dpf(14f)
                    setStroke(dp(1).coerceAtLeast(1), colorBorder)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(18)
                }
            })

            // 7. 下部アクション（リセット ＋ 大型赤生成ボタン）
            val actionRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val resetBtn = TextView(activity).apply {
                text = "リセット"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorTextPrimary)
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(14), dp(18), dp(14))
                background = GradientDrawable().apply {
                    setColor(colorSurfaceRaised)
                    cornerRadius = dpf(16f)
                    setStroke(dp(1).coerceAtLeast(1), colorBorder)
                }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(10)
                }
                setOnClickListener {
                    dialog.dismiss()
                    onRequestReset()
                }
            }
            val genBtn = TextView(activity).apply {
                text = if (modalActive) "✦ Modalで生成 ($curBatch 枚)" else "✦ PCで生成 ($curBatch 枚)"
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(14), dp(18), dp(14))
                background = GradientDrawable().apply {
                    setColor(colorCrimson)
                    cornerRadius = dpf(16f)
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    dialog.dismiss()
                    onRequestGenerate()
                }
            }
            actionRow.addView(resetBtn)
            actionRow.addView(genBtn)
            root.addView(actionRow)
        }

        renderContent()

        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun makeSectionTitle(title: String): TextView {
        return TextView(activity).apply {
            text = title
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorTextSecondary)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
    }

    private fun makeChip(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 12.5f
            setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (active) Color.WHITE else colorTextSecondary)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(if (active) colorCrimson else colorSurfaceRaised)
                cornerRadius = dpf(16f)
                setStroke(dp(1).coerceAtLeast(1), if (active) colorCrimson else colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeHorizontalChipRow(
        items: List<Pair<String, Boolean>>,
        onSelect: (Int) -> Unit
    ): HorizontalScrollView {
        val hsv = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(14)
            }
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        items.forEachIndexed { index, (label, active) ->
            row.addView(makeChip(label, active) { onSelect(index) })
        }
        hsv.addView(row)
        return hsv
    }

    private fun showSeedInputDialog(currentSeed: Long?, onSave: (Long?) -> Unit) {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "空欄でランダム（0〜4294967295）"
            setText(currentSeed?.toString() ?: "")
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#888894"))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        input.background = AppleMusicSettingsUi.roundedBg(activity, AppleMusicSettingsUi.COLOR_CARD_ELEVATED, 12f, AppleMusicSettingsUi.COLOR_BORDER, 1f)
        AppleMusicSettingsUi.showPopup(
            context = activity,
            title = "Seed を固定",
            subtitle = "空欄でランダム（0〜4294967295）",
            contentView = input,
            positiveLabel = "適用",
            neutralLabel = "ランダム値",
            negativeLabel = "解除",
            onNeutral = { dlg ->
                dlg.dismiss()
                onSave(kotlin.random.Random.nextLong(1L, 2_147_483_647L))
            },
            onPositive = {
                onSave(BuilderGenSettingPolicy.parseSeedLock(input.text.toString()))
            }
        )
    }

    private fun showBaseNegativeEditDialog(currentText: String, onSave: (String) -> Unit) {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(4))
        }
        val input = EditText(activity).apply {
            hint = "例: lowres, bad anatomy, bad hands, worst quality..."
            setText(currentText)
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#888894"))
        }
        val quickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }
        quickRow.addView(makeChip("標準品質ガードを挿入", active = false) {
            val cur = input.text.toString().trim()
            val merged = BuilderGenSettingPolicy.mergeNegativePrompt(cur, BuilderGenSettingPolicy.DEFAULT_QUALITY_NEGATIVE)
            input.setText(merged)
        })
        quickRow.addView(makeChip("クリア", active = false) {
            input.setText("")
        })
        container.addView(input)
        container.addView(quickRow)

        input.background = AppleMusicSettingsUi.roundedBg(activity, AppleMusicSettingsUi.COLOR_CARD_ELEVATED, 12f, AppleMusicSettingsUi.COLOR_BORDER, 1f)
        AppleMusicSettingsUi.showPopup(
            context = activity,
            title = "共通ネガティブプロンプト",
            subtitle = "プロンプトビルダーの全生成に自動で付与されます",
            contentView = container,
            positiveLabel = "保存",
            negativeLabel = "キャンセル"
        ) {
            onSave(input.text.toString().trim())
        }
    }
}

