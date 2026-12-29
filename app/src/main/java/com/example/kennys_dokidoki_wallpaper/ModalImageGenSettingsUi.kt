package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Modal サーバーレス GPU (L40S) 画像生成の設定画面。
 * - 総合設定ハブからは Full-Screen（fullScreen = true）
 * - プロンプトビルダーからは Apple Music 風ポップアップ（fullScreen = false）
 */
internal object ModalImageGenSettingsUi {

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    fun showSettingsDialog(
        activity: AppCompatActivity,
        fullScreen: Boolean = true,
        onUpdated: () -> Unit = {}
    ) {
        val initial = ModalImageGenStore.load(activity)
        var selectedBackend = initial.backend
        var selectedCheckpoint = initial.selectedCheckpoint
        var selectedLoras = initial.selectedLoras.toMutableList()
        var autoSave = initial.autoSaveToGallery
        var cachedCatalog = ModalImageGenStore.loadCachedCatalog(activity)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 12))
        }

        // 1. 生成バックエンド切替
        container.addView(AppleMusicSettingsUi.sectionHeader(activity, "生成バックエンド", topMarginDp = 4))
        val backendGroup = AppleMusicSettingsUi.cardGroup(activity)
        lateinit var backendValueView: TextView
        val backendRow = AppleMusicSettingsUi.actionRow(
            context = activity,
            title = "使用する生成エンジン",
            subtitle = "プロンプトビルダーの生成ボタンの送信先を切り替え",
            trailingValue = selectedBackend.displayLabel
        ) {
            val labels = ImageGenBackend.entries.map { it.displayLabel }.toTypedArray()
            val curIdx = ImageGenBackend.entries.indexOf(selectedBackend)
            AppleMusicSettingsUi.showChoicePopup(
                context = activity,
                title = "生成エンジンを選択",
                items = labels,
                selectedIndex = curIdx
            ) { idx ->
                selectedBackend = ImageGenBackend.entries[idx]
                backendValueView.text = selectedBackend.displayLabel
            }
        }
        backendValueView = findTrailingTextView(backendRow)
        AppleMusicSettingsUi.addCardRow(activity, backendGroup, backendRow, showDivider = false)
        container.addView(backendGroup)

        // 2. Modal エンドポイント接続設定
        container.addView(AppleMusicSettingsUi.sectionHeader(activity, "Modal エンドポイント接続"))
        val urlInput = AppleMusicSettingsUi.inputField(
            context = activity,
            hint = "https://<workspace>--lunar-sd-worker-web.modal.run",
            initialText = initial.baseUrl,
            singleLine = true,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 10) }
        }
        val tokenInput = AppleMusicSettingsUi.inputField(
            context = activity,
            hint = "Bearer API トークン（任意・Secret 設定時のみ）",
            initialText = initial.apiToken,
            singleLine = true,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 10) }
        }
        val timeoutInput = AppleMusicSettingsUi.inputField(
            context = activity,
            hint = "タイムアウト秒数（デフォルト 180 秒）",
            initialText = initial.timeoutSeconds.toString(),
            singleLine = true,
            inputType = InputType.TYPE_CLASS_NUMBER
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 10) }
        }

        val statusLabel = TextView(activity).apply {
            text = if (cachedCatalog.checkpoints.isNotEmpty() || cachedCatalog.loras.isNotEmpty()) {
                "キャッシュ済みカタログ: Checkpoint ${cachedCatalog.checkpoints.size}件 / LoRA ${cachedCatalog.loras.size}件"
            } else {
                "URL を入力して「接続テスト」または「モデル一覧を取得」を押してください"
            }
            textSize = 12f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setPadding(dp(activity, 4), dp(activity, 2), dp(activity, 4), dp(activity, 10))
        }

        container.addView(urlInput)
        container.addView(tokenInput)
        container.addView(timeoutInput)
        container.addView(statusLabel)

        fun persistCurrentDraft() {
            val timeoutSec = timeoutInput.text?.toString()?.trim()?.toIntOrNull()
                ?: ModalImageGenSettings.DEFAULT_TIMEOUT_SECONDS
            ModalImageGenStore.save(
                activity,
                ModalImageGenSettings(
                    backend = selectedBackend,
                    baseUrl = urlInput.text?.toString().orEmpty(),
                    apiToken = tokenInput.text?.toString().orEmpty(),
                    selectedCheckpoint = selectedCheckpoint,
                    selectedLoras = selectedLoras.toList(),
                    timeoutSeconds = timeoutSec,
                    autoSaveToGallery = autoSave
                )
            )
        }

        val testBtn = AppleMusicSettingsUi.secondaryButton(activity, "接続テスト (GET /health)") {
            persistCurrentDraft()
            statusLabel.text = "Modal へ接続テスト中…"
            statusLabel.setTextColor(AppleMusicSettingsUi.COLOR_AMBER)
            activity.lifecycleScope.launch {
                val res = ModalImageGenClient.probe(activity)
                if (res.ok) {
                    statusLabel.text = "✓ ${res.message}（Ckpt ${res.checkpointCount} / LoRA ${res.loraCount}）"
                    statusLabel.setTextColor(AppleMusicSettingsUi.COLOR_GREEN)
                    Toast.makeText(activity, "Modal 接続OK: ${res.gpu}", Toast.LENGTH_SHORT).show()
                } else {
                    statusLabel.text = "✕ 接続失敗: ${res.message}"
                    statusLabel.setTextColor(AppleMusicSettingsUi.COLOR_DESTRUCTIVE)
                    Toast.makeText(activity, "Modal 接続失敗: ${res.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 8) }
        }
        container.addView(testBtn)

        // 3. Modal Volume モデル & LoRA 選択
        container.addView(AppleMusicSettingsUi.sectionHeader(activity, "Modal Volume モデル / LoRA"))
        val modelGroup = AppleMusicSettingsUi.cardGroup(activity)

        lateinit var ckptSummaryView: TextView
        lateinit var loraSummaryView: TextView

        fun refreshModelSummaries() {
            ckptSummaryView.text = selectedCheckpoint.ifBlank { "未選択（ワーカー既定）" }
            val active = selectedLoras.filter { it.enabled && it.name.isNotBlank() }
            loraSummaryView.text = if (active.isEmpty()) {
                "なし"
            } else {
                active.joinToString(", ") { "${it.name.substringBeforeLast('.')}:${String.format(Locale.US, "%.2f", it.weight)}" }
            }
        }

        val fetchModelsRow = AppleMusicSettingsUi.actionRow(
            context = activity,
            title = "Volume からモデル / LoRA 一覧を取得",
            subtitle = "GET /models を実行して最新カタログを同期",
            trailingValue = "同期"
        ) {
            persistCurrentDraft()
            statusLabel.text = "Modal Volume からカタログを取得中…"
            statusLabel.setTextColor(AppleMusicSettingsUi.COLOR_AMBER)
            activity.lifecycleScope.launch {
                val result = ModalImageGenClient.fetchCatalog(activity)
                result.onSuccess { cat ->
                    cachedCatalog = cat
                    if (selectedCheckpoint.isBlank() && cat.checkpoints.isNotEmpty()) {
                        selectedCheckpoint = cat.checkpoints.first()
                    }
                    refreshModelSummaries()
                    statusLabel.text = "✓ カタログ取得完了: Checkpoint ${cat.checkpoints.size}件 / LoRA ${cat.loras.size}件 (${cat.gpu})"
                    statusLabel.setTextColor(AppleMusicSettingsUi.COLOR_GREEN)
                    Toast.makeText(activity, "Modal カタログを更新しました", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    statusLabel.text = "✕ カタログ取得失敗: ${err.message}"
                    statusLabel.setTextColor(AppleMusicSettingsUi.COLOR_DESTRUCTIVE)
                    Toast.makeText(activity, "取得失敗: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        val ckptRow = AppleMusicSettingsUi.actionRow(
            context = activity,
            title = "ベースモデル (Checkpoint)",
            subtitle = "Modal Volume (/models/checkpoints) のモデルを選択",
            trailingValue = selectedCheckpoint.ifBlank { "未選択" }
        ) {
            val candidates = cachedCatalog.checkpoints
            if (candidates.isNotEmpty()) {
                val items = (listOf("（ワーカー既定を使用）") + candidates + listOf("手動でファイル名を入力…")).toTypedArray()
                val curIdx = if (selectedCheckpoint.isBlank()) 0 else {
                    val found = candidates.indexOf(selectedCheckpoint)
                    if (found >= 0) found + 1 else -1
                }
                AppleMusicSettingsUi.showChoicePopup(
                    context = activity,
                    title = "Checkpoint を選択",
                    items = items,
                    selectedIndex = curIdx
                ) { idx ->
                    when {
                        idx == 0 -> {
                            selectedCheckpoint = ""
                            refreshModelSummaries()
                        }
                        idx in 1..candidates.size -> {
                            selectedCheckpoint = candidates[idx - 1]
                            refreshModelSummaries()
                        }
                        else -> showManualCheckpointInput(activity, selectedCheckpoint) { entered ->
                            selectedCheckpoint = entered
                            refreshModelSummaries()
                        }
                    }
                }
            } else {
                showManualCheckpointInput(activity, selectedCheckpoint) { entered ->
                    selectedCheckpoint = entered
                    refreshModelSummaries()
                }
            }
        }
        ckptSummaryView = findTrailingTextView(ckptRow)

        val loraRow = AppleMusicSettingsUi.actionRow(
            context = activity,
            title = "使用する LoRA と重み",
            subtitle = "複数 LoRA の ON/OFF と重み（0.3〜1.2）を管理",
            trailingValue = "なし"
        ) {
            showLoraManagerPopup(
                activity = activity,
                catalogLoras = cachedCatalog.loras,
                currentLoras = selectedLoras
            ) { updated ->
                selectedLoras = updated.toMutableList()
                refreshModelSummaries()
            }
        }
        loraSummaryView = findTrailingTextView(loraRow)
        refreshModelSummaries()

        AppleMusicSettingsUi.addCardRow(activity, modelGroup, fetchModelsRow, showDivider = false)
        AppleMusicSettingsUi.addCardRow(activity, modelGroup, ckptRow, showDivider = true)
        AppleMusicSettingsUi.addCardRow(activity, modelGroup, loraRow, showDivider = true)
        container.addView(modelGroup)

        // 4. 保存設定
        container.addView(AppleMusicSettingsUi.sectionHeader(activity, "出力・保存オプション"))
        val saveGroup = AppleMusicSettingsUi.cardGroup(activity)
        val (autoSaveRow, _) = AppleMusicSettingsUi.toggleRow(
            context = activity,
            title = "生成画像をギャラリーへ自動保存",
            subtitle = "受信した PNG を管理フォルダへ保存し、タグ紐づけとクラウド同期を実行",
            initialChecked = autoSave
        ) { checked ->
            autoSave = checked
        }
        AppleMusicSettingsUi.addCardRow(activity, saveGroup, autoSaveRow, showDivider = false)
        container.addView(saveGroup)

        val onSave: (android.app.Dialog) -> Unit = {
            persistCurrentDraft()
            Toast.makeText(
                activity,
                "Modal 生成設定を保存しました（現在: ${selectedBackend.displayLabel}）",
                Toast.LENGTH_SHORT
            ).show()
            onUpdated()
        }

        if (fullScreen) {
            AppleMusicSettingsUi.showFullScreen(
                context = activity,
                title = "Modal クラウドGPU生成設定",
                subtitle = "サーバーレス L40S / Volume モデル・LoRA 連携",
                contentView = container,
                positiveLabel = "保存",
                negativeLabel = "キャンセル",
                onPositive = onSave
            )
        } else {
            AppleMusicSettingsUi.showPopup(
                context = activity,
                title = "Modal クラウドGPU設定",
                subtitle = "エンドポイント・モデル・LoRA",
                contentView = container,
                positiveLabel = "保存",
                negativeLabel = "閉じる",
                onPositive = onSave
            )
        }
    }

    private fun showManualCheckpointInput(
        activity: AppCompatActivity,
        current: String,
        onSaved: (String) -> Unit
    ) {
        AppleMusicSettingsUi.showTextInputPopup(
            context = activity,
            title = "Checkpoint ファイル名を入力",
            subtitle = "例: illustriousXL_v10.safetensors",
            hint = "model.safetensors",
            initialText = current,
            positiveLabel = "決定"
        ) { text ->
            onSaved(text.trim())
        }
    }

    private fun showLoraManagerPopup(
        activity: AppCompatActivity,
        catalogLoras: List<String>,
        currentLoras: List<ModalLoraSpec>,
        onUpdated: (List<ModalLoraSpec>) -> Unit
    ) {
        val working = currentLoras.map { it.normalized() }.toMutableList()
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun rebuild() {
            root.removeAllViews()
            if (working.isEmpty()) {
                root.addView(TextView(activity).apply {
                    text = "現在選択されている LoRA はありません。下のボタンから追加してください。"
                    textSize = 13f
                    setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                    setPadding(dp(activity, 4), dp(activity, 8), dp(activity, 4), dp(activity, 12))
                })
            } else {
                val group = AppleMusicSettingsUi.cardGroup(activity)
                working.forEachIndexed { idx, spec ->
                    val row = AppleMusicSettingsUi.actionRow(
                        context = activity,
                        title = spec.name,
                        subtitle = if (spec.triggerWords.isNotBlank()) {
                            "重み: ${String.format(Locale.US, "%.2f", spec.weight)} · Trigger: ${spec.triggerWords}"
                        } else {
                            "重み: ${String.format(Locale.US, "%.2f", spec.weight)}（タップで重み変更・削除）"
                        },
                        trailingValue = if (spec.enabled) "ON" else "OFF"
                    ) {
                        val actions = arrayOf(
                            if (spec.enabled) "一時的に OFF にする" else "ON に戻す",
                            "重みを 0.60 に設定",
                            "重みを 0.80 に設定",
                            "重みを 1.00 に設定",
                            "トリガーワードを編集",
                            "この LoRA を削除"
                        )
                        AppleMusicSettingsUi.showChoicePopup(
                            context = activity,
                            title = spec.name,
                            items = actions
                        ) { choice ->
                            when (choice) {
                                0 -> working[idx] = spec.copy(enabled = !spec.enabled)
                                1 -> working[idx] = spec.copy(weight = 0.60f)
                                2 -> working[idx] = spec.copy(weight = 0.80f)
                                3 -> working[idx] = spec.copy(weight = 1.00f)
                                4 -> {
                                    AppleMusicSettingsUi.showTextInputPopup(
                                        context = activity,
                                        title = "トリガーワードを編集",
                                        subtitle = "カンマ区切りで複数指定できます",
                                        hint = "例: hitori gotoh, pink hair",
                                        initialText = spec.triggerWords,
                                        positiveLabel = "保存"
                                    ) { entered ->
                                        working[idx] = spec.copy(triggerWords = entered.trim())
                                        rebuild()
                                    }
                                    return@showChoicePopup
                                }
                                5 -> working.removeAt(idx)
                            }
                            rebuild()
                        }
                    }
                    AppleMusicSettingsUi.addCardRow(activity, group, row, showDivider = idx > 0)
                }
                root.addView(group)
            }

            val addFromCatalogBtn = AppleMusicSettingsUi.secondaryButton(
                activity,
                if (catalogLoras.isNotEmpty()) "Volume カタログから LoRA を追加 (${catalogLoras.size}件)" else "LoRA ファイル名を手動追加"
            ) {
                if (catalogLoras.isNotEmpty()) {
                    val items = (catalogLoras + listOf("手動でファイル名を入力…")).toTypedArray()
                    AppleMusicSettingsUi.showChoicePopup(
                        context = activity,
                        title = "追加する LoRA を選択",
                        items = items
                    ) { idx ->
                        if (idx in catalogLoras.indices) {
                            val picked = catalogLoras[idx]
                            if (working.none { it.name.equals(picked, ignoreCase = true) }) {
                                working.add(ModalLoraSpec(name = picked, weight = 0.8f, enabled = true))
                                rebuild()
                            }
                        } else {
                            AppleMusicSettingsUi.showTextInputPopup(
                                context = activity,
                                title = "LoRA ファイル名を入力",
                                hint = "example_lora.safetensors",
                                positiveLabel = "追加"
                            ) { entered ->
                                val clean = entered.trim()
                                if (clean.isNotEmpty() && working.none { it.name.equals(clean, ignoreCase = true) }) {
                                    working.add(ModalLoraSpec(name = clean, weight = 0.8f, enabled = true))
                                    rebuild()
                                }
                            }
                        }
                    }
                } else {
                    AppleMusicSettingsUi.showTextInputPopup(
                        context = activity,
                        title = "LoRA ファイル名を入力",
                        hint = "example_lora.safetensors",
                        positiveLabel = "追加"
                    ) { entered ->
                        val clean = entered.trim()
                        if (clean.isNotEmpty() && working.none { it.name.equals(clean, ignoreCase = true) }) {
                            working.add(ModalLoraSpec(name = clean, weight = 0.8f, enabled = true))
                            rebuild()
                        }
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(activity, 12) }
            }
            root.addView(addFromCatalogBtn)
        }

        rebuild()

        AppleMusicSettingsUi.showPopup(
            context = activity,
            title = "Modal LoRA 管理",
            subtitle = "選択した LoRA は /generate 時に動的ロードされます",
            contentView = root,
            positiveLabel = "適用",
            negativeLabel = "キャンセル"
        ) {
            onUpdated(working.toList())
        }
    }

    /** actionRow 内の右端 trailingValue TextView を安全に取得するヘルパー。 */
    private fun findTrailingTextView(row: LinearLayout): TextView {
        for (i in row.childCount - 1 downTo 0) {
            val child = row.getChildAt(i)
            if (child is TextView && child.text?.toString() != "›") {
                return child
            }
        }
        return TextView(row.context).apply {
            gravity = Gravity.END
            setTextColor(Color.LTGRAY)
            setTypeface(Typeface.DEFAULT)
        }
    }
}
