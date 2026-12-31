package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Telegram TinyASR 音声入力モデル管理＆設定 UI。
 * - 総合設定（AI・モデル）からは Full-Screen（fullScreen = true）
 * - AIキャラチャットからは Apple Music 風ポップアップ（fullScreen = false）
 */
internal object TinyAsrSettingsUi {

    private const val REQ_CODE_TINYASR_MIC = 4109

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    fun showSettingsDialog(
        context: Context,
        fullScreen: Boolean = true,
        onUpdated: () -> Unit = {}
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var downloadJob: Job? = null
        var activeCancelFlag: AtomicBoolean? = null
        var activeTestSession: VoiceInputSession? = null
        var isTestingMic = false

        var draft = TinyAsrModelManager.loadSettings(context)

        val rootContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 16))
        }

        val statusSummaryView = TextView(context).apply {
            textSize = 13f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setPadding(dp(context, 6), dp(context, 4), dp(context, 6), dp(context, 10))
        }
        rootContainer.addView(statusSummaryView)

        val modelCardsHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        rootContainer.addView(AppleMusicSettingsUi.sectionHeader(context, "音声認識モデル（Hugging Face から取得）", topMarginDp = 4))
        rootContainer.addView(modelCardsHost)

        // 動作テストカード
        rootContainer.addView(AppleMusicSettingsUi.sectionHeader(context, "動作テスト"))
        val testCard = AppleMusicSettingsUi.cardGroup(context).apply {
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        }
        val testResultView = TextView(context).apply {
            text = "モデル導入後、ここでそのまま音声認識の精度を試せます"
            textSize = 13.5f
            setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
            setPadding(0, 0, 0, dp(context, 10))
        }
        lateinit var testBtn: TextView
        testBtn = AppleMusicSettingsUi.secondaryButton(context, "🎙 マイクで認識テストを開始") {
            if (isTestingMic) {
                activeTestSession?.stopAndFinish()
                testBtn.text = "⏳ 確定中…"
                return@secondaryButton
            }
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                val act = context as? Activity
                if (act != null) {
                    ActivityCompat.requestPermissions(
                        act,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        REQ_CODE_TINYASR_MIC
                    )
                    Toast.makeText(context, "マイク権限を許可したあと、もう一度タップしてください。", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "マイク権限が許可されていません。端末のアプリ設定からマイク権限を許可してください。", Toast.LENGTH_LONG).show()
                }
                return@secondaryButton
            }
            if (!TinyAsrModelManager.isReadyForRecognition(context)) {
                Toast.makeText(context, "先に日本語モデル（または英語モデル）をダウンロードしてください。", Toast.LENGTH_SHORT).show()
                return@secondaryButton
            }
            TinyAsrModelManager.saveSettings(context, draft)
            isTestingMic = true
            testBtn.text = "■ 録音を停止して確定"
            testResultView.setTextColor(AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
            testResultView.text = "準備中…"

            val session = VoiceInputSession(
                context = context,
                contextTitle = "TinyASR テスト",
                callbacks = object : VoiceInputSession.Callbacks {
                    override fun onStatusChanged(status: String) {
                        if (testResultView.text.isNullOrBlank() || testResultView.text == "準備中…") {
                            testResultView.text = status
                        }
                    }

                    override fun onPartialText(text: String) {
                        if (text.isNotBlank()) {
                            testResultView.text = text
                        }
                    }

                    override fun onFinalText(text: String) {
                        isTestingMic = false
                        activeTestSession = null
                        testBtn.text = "🎙 マイクで認識テストを開始"
                        testResultView.text = if (text.isNotBlank()) {
                            "認識結果: $text"
                        } else {
                            "（音声が認識されませんでした）"
                        }
                    }

                    override fun onAutoStopTriggered(reason: String) {
                        testBtn.text = "⏳ 確定中…"
                    }

                    override fun onError(message: String) {
                        isTestingMic = false
                        activeTestSession = null
                        testBtn.text = "🎙 マイクで認識テストを開始"
                        testResultView.setTextColor(AppleMusicSettingsUi.COLOR_DESTRUCTIVE)
                        testResultView.text = "エラー: $message"
                    }
                }
            )
            activeTestSession = session
            session.start()
        }
        testCard.addView(testResultView)
        testCard.addView(testBtn)
        rootContainer.addView(testCard)

        // 認識・挙動設定
        rootContainer.addView(AppleMusicSettingsUi.sectionHeader(context, "認識・動作設定"))
        val settingsGroup = AppleMusicSettingsUi.cardGroup(context)

        // 認識精度 (Beam)
        lateinit var beamRow: LinearLayout
        fun beamLabel(beam: Int): String = if (beam <= 1) "高速・省電力 (Beam 1)" else "高精度・標準 (Beam $beam)"
        beamRow = AppleMusicSettingsUi.actionRow(
            context = context,
            title = "認識精度モード",
            subtitle = "通常は高精度 (Beam 4) がおすすめ（Xperia 1 II でも十分高速）",
            trailingValue = beamLabel(draft.beamSize)
        ) {
            val options = arrayOf("高精度・標準 (Beam 4)", "高速・省電力 (Beam 1)")
            val curIdx = if (draft.beamSize <= 1) 1 else 0
            AppleMusicSettingsUi.showChoicePopup(context, "認識精度モード", options, curIdx) { idx ->
                draft = draft.copy(beamSize = if (idx == 1) 1 else 4)
                updateTrailingText(beamRow, beamLabel(draft.beamSize))
            }
        }
        AppleMusicSettingsUi.addCardRow(context, settingsGroup, beamRow, showDivider = true)

        // 発話終了自動停止 (VAD/EOU)
        val (eouRow, _) = AppleMusicSettingsUi.toggleRow(
            context = context,
            title = "話し終えたら自動で確定 (VAD/EOU)",
            subtitle = "沈黙や発話終了を検知して自動で録音を止めます",
            initialChecked = draft.autoStopOnEou
        ) { checked ->
            draft = draft.copy(autoStopOnEou = checked)
        }
        AppleMusicSettingsUi.addCardRow(context, settingsGroup, eouRow, showDivider = true)

        // 無音タイムアウト秒数
        lateinit var silenceRow: LinearLayout
        silenceRow = AppleMusicSettingsUi.actionRow(
            context = context,
            title = "無音自動停止までの秒数",
            subtitle = "声が入らない状態がこの秒数続くと自動確定",
            trailingValue = "${draft.silenceTimeoutSec}秒"
        ) {
            val secs = intArrayOf(4, 6, 8, 10, 15)
            val labels = secs.map { "${it}秒" }.toTypedArray()
            val curIdx = secs.indexOf(draft.silenceTimeoutSec).coerceAtLeast(1)
            AppleMusicSettingsUi.showChoicePopup(context, "無音自動停止までの秒数", labels, curIdx) { idx ->
                draft = draft.copy(silenceTimeoutSec = secs[idx])
                updateTrailingText(silenceRow, "${draft.silenceTimeoutSec}秒")
            }
        }
        AppleMusicSettingsUi.addCardRow(context, settingsGroup, silenceRow, showDivider = true)

        // アイドル時メモリ自動解放
        lateinit var idleRow: LinearLayout
        fun idleLabel(min: Int): String = if (min <= 0) "使い終わったら即解放" else "${min}分後に自動解放"
        idleRow = AppleMusicSettingsUi.actionRow(
            context = context,
            title = "メモリ自動解放タイマー",
            subtitle = "一定時間使わないとモデルをメモリから解放して RAM を節約します",
            trailingValue = idleLabel(draft.idleUnloadMinutes)
        ) {
            val mins = intArrayOf(0, 1, 3, 5, 10)
            val labels = mins.map { idleLabel(it) }.toTypedArray()
            val curIdx = mins.indexOf(draft.idleUnloadMinutes).coerceAtLeast(2)
            AppleMusicSettingsUi.showChoicePopup(context, "メモリ自動解放タイマー", labels, curIdx) { idx ->
                draft = draft.copy(idleUnloadMinutes = mins[idx])
                updateTrailingText(idleRow, idleLabel(draft.idleUnloadMinutes))
            }
        }
        AppleMusicSettingsUi.addCardRow(context, settingsGroup, idleRow, showDivider = true)

        // AIキャラチャット自動送信
        val (autoSendRow, _) = AppleMusicSettingsUi.toggleRow(
            context = context,
            title = "AIキャラチャットで確定後に自動送信",
            subtitle = "オンにすると認識確定と同時にそのままメッセージ送信します",
            initialChecked = draft.chatAutoSend
        ) { checked ->
            draft = draft.copy(chatAutoSend = checked)
        }
        AppleMusicSettingsUi.addCardRow(context, settingsGroup, autoSendRow, showDivider = true)

        // クイックメニュー入力方式
        lateinit var insertModeRow: LinearLayout
        insertModeRow = AppleMusicSettingsUi.actionRow(
            context = context,
            title = "クイックメニューからの入力方式",
            subtitle = "通知バー2回タップの音声入力で確定した文字の扱い",
            trailingValue = draft.quickMenuInsertMode.label
        ) {
            val modes = TinyAsrModelManager.QuickMenuInsertMode.entries
            val labels = modes.map { it.label }.toTypedArray()
            val curIdx = modes.indexOf(draft.quickMenuInsertMode).coerceAtLeast(0)
            AppleMusicSettingsUi.showChoicePopup(context, "クイックメニュー入力方式", labels, curIdx) { idx ->
                draft = draft.copy(quickMenuInsertMode = modes[idx])
                updateTrailingText(insertModeRow, draft.quickMenuInsertMode.label)
            }
        }
        AppleMusicSettingsUi.addCardRow(context, settingsGroup, insertModeRow, showDivider = false)
        rootContainer.addView(settingsGroup)

        // コンテキスト強調ワード
        rootContainer.addView(AppleMusicSettingsUi.sectionHeader(context, "固有名詞・辞書ヒント（任意）"))
        val vocabInput = AppleMusicSettingsUi.inputField(
            context = context,
            hint = "例: 喜多郁代, 後藤ひとり, LunarTerminal（カンマ区切り）",
            initialText = draft.customVocabulary,
            singleLine = false,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        ).apply {
            minLines = 2
        }
        rootContainer.addView(vocabInput)

        // メモリ解放ボタン
        val memoryBtnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 12) }
        }
        val unloadBtn = AppleMusicSettingsUi.secondaryButton(context, "メモリ常駐モデルを今すぐ解放") {
            TinyAsrEngine.unloadNow()
            Toast.makeText(context, "メモリ上の音声モデルを解放しました", Toast.LENGTH_SHORT).show()
            statusSummaryView.postDelayed({
                refreshModelCards(
                    context = context,
                    statusSummaryView = statusSummaryView,
                    modelCardsHost = modelCardsHost,
                    getDraft = { draft },
                    onDraftChange = { draft = it },
                    scope = scope,
                    getDownloadJob = { downloadJob },
                    setDownloadJob = { downloadJob = it },
                    getCancelFlag = { activeCancelFlag },
                    setCancelFlag = { activeCancelFlag = it },
                    onUpdated = onUpdated
                )
            }, 250L)
        }
        memoryBtnRow.addView(unloadBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rootContainer.addView(memoryBtnRow)

        refreshModelCards(
            context = context,
            statusSummaryView = statusSummaryView,
            modelCardsHost = modelCardsHost,
            getDraft = { draft },
            onDraftChange = { draft = it },
            scope = scope,
            getDownloadJob = { downloadJob },
            setDownloadJob = { downloadJob = it },
            getCancelFlag = { activeCancelFlag },
            setCancelFlag = { activeCancelFlag = it },
            onUpdated = onUpdated
        )

        val saveAction: (Dialog) -> Unit = {
            draft = draft.copy(customVocabulary = vocabInput.text?.toString().orEmpty().trim())
            TinyAsrModelManager.saveSettings(context, draft)
            Toast.makeText(context, "TinyASR 音声入力設定を保存しました", Toast.LENGTH_SHORT).show()
            onUpdated()
        }

        val dialog: Dialog = if (fullScreen) {
            AppleMusicSettingsUi.showFullScreen(
                context = context,
                title = "音声入力モデル（TinyASR）",
                subtitle = "Telegram 製オンデバイス音声認識・外部モデル管理",
                contentView = rootContainer,
                positiveLabel = "保存",
                negativeLabel = "閉じる",
                onPositive = saveAction
            )
        } else {
            AppleMusicSettingsUi.showPopup(
                context = context,
                title = "音声入力設定（TinyASR）",
                subtitle = "オフライン高精度・API不要",
                contentView = rootContainer,
                positiveLabel = "保存",
                negativeLabel = "閉じる",
                onPositive = saveAction
            )
        }

        dialog.setOnDismissListener {
            activeCancelFlag?.set(true)
            TinyAsrModelManager.cancelActiveDownloadCall()
            downloadJob?.cancel()
            activeTestSession?.cancel()
            activeTestSession = null
            scope.cancel()
        }
    }

    private fun refreshModelCards(
        context: Context,
        statusSummaryView: TextView,
        modelCardsHost: LinearLayout,
        getDraft: () -> TinyAsrModelManager.Settings,
        onDraftChange: (TinyAsrModelManager.Settings) -> Unit,
        scope: CoroutineScope,
        getDownloadJob: () -> Job?,
        setDownloadJob: (Job?) -> Unit,
        getCancelFlag: () -> AtomicBoolean?,
        setCancelFlag: (AtomicBoolean?) -> Unit,
        onUpdated: () -> Unit
    ) {
        val nativeState = if (TinyAsrNative.isLibraryAvailable()) {
            "ネイティブエンジン: 組み込み済 (API v${runCatching { TinyAsrNative.nativeVersion() }.getOrDefault(0)})"
        } else {
            "ネイティブエンジン: 未組込（GitHub Actions ビルド版 APK が必要）"
        }
        val vadState = if (TinyAsrModelManager.isInstalled(context, TinyAsrModelManager.MODEL_VAD)) {
            "Silero VAD: 導入済 (${TinyAsrModelManager.formatSize(TinyAsrModelManager.installedSizeBytes(context, TinyAsrModelManager.MODEL_VAD))})"
        } else {
            "Silero VAD: 未導入（言語モデル取得時に自動で同時取得）"
        }
        val ramState = TinyAsrEngine.loadedModelDisplayName()?.let { "メモリ展開中: $it" } ?: "メモリ展開中: なし（待機時 0 MB）"
        val totalDisk = TinyAsrModelManager.formatSize(TinyAsrModelManager.totalInstalledSizeBytes(context))
        statusSummaryView.text = "$nativeState\n$vadState · 合計容量: $totalDisk\n$ramState"

        modelCardsHost.removeAllViews()
        val snapshotDraft = getDraft()

        for (spec in TinyAsrModelManager.USER_MANAGEABLE_MODELS) {
            val installed = TinyAsrModelManager.isInstalled(context, spec)
            val isActiveLang = spec.kind == TinyAsrModelManager.ModelKind.LANGUAGE && snapshotDraft.activeModelId == spec.id
            val sizeText = if (installed) {
                "導入済 · ${TinyAsrModelManager.formatSize(TinyAsrModelManager.installedSizeBytes(context, spec))}"
            } else {
                "未導入 · 約 ${spec.approxDownloadMb} MB（圧縮）"
            }

            val card = AppleMusicSettingsUi.cardGroup(context).apply {
                setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(context, 10) }
            }

            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleCol.addView(TextView(context).apply {
                text = if (isActiveLang && installed) "✓ ${spec.displayName}（使用中）" else spec.displayName
                textSize = 15.5f
                setTextColor(if (isActiveLang && installed) AppleMusicSettingsUi.COLOR_GREEN else AppleMusicSettingsUi.COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            })
            titleCol.addView(TextView(context).apply {
                text = spec.description
                textSize = 12f
                setTextColor(AppleMusicSettingsUi.COLOR_TEXT_SECONDARY)
                setPadding(0, dp(context, 2), 0, 0)
            })
            titleCol.addView(TextView(context).apply {
                text = sizeText
                textSize = 12f
                setTextColor(if (installed) AppleMusicSettingsUi.COLOR_BLUE else AppleMusicSettingsUi.COLOR_TEXT_TERTIARY)
                setPadding(0, dp(context, 4), 0, 0)
            })
            headerRow.addView(titleCol)
            card.addView(headerRow)

            val progressLabel = TextView(context).apply {
                textSize = 12f
                setTextColor(AppleMusicSettingsUi.COLOR_BLUE)
                visibility = View.GONE
                setPadding(0, dp(context, 8), 0, dp(context, 4))
            }
            val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(context, 6)
                ).apply { bottomMargin = dp(context, 8) }
            }
            card.addView(progressLabel)
            card.addView(progressBar)

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(context, 10) }
            }

            if (!installed) {
                lateinit var dlBtn: TextView
                dlBtn = AppleMusicSettingsUi.primaryButton(context, "ダウンロード") {
                    if (getDownloadJob()?.isActive == true) {
                        Toast.makeText(context, "別のモデルをダウンロード中です…", Toast.LENGTH_SHORT).show()
                        return@primaryButton
                    }
                    val cancelFlag = AtomicBoolean(false)
                    setCancelFlag(cancelFlag)
                    progressLabel.visibility = View.VISIBLE
                    progressBar.visibility = View.VISIBLE
                    progressLabel.text = "接続中…"
                    progressBar.progress = 0
                    dlBtn.text = "キャンセル"
                    dlBtn.setOnClickListener {
                        cancelFlag.set(true)
                        TinyAsrModelManager.cancelActiveDownloadCall()
                        progressLabel.text = "キャンセル中…"
                    }

                    val job = scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                TinyAsrModelManager.downloadModelBlocking(
                                    context = context,
                                    spec = spec,
                                    cancelFlag = cancelFlag
                                ) { phase, pct ->
                                    scope.launch(Dispatchers.Main) {
                                        progressLabel.text = "$phase ($pct%)"
                                        progressBar.progress = pct
                                    }
                                }
                            }
                        }
                        setDownloadJob(null)
                        setCancelFlag(null)
                        result.onSuccess {
                            if (spec.kind == TinyAsrModelManager.ModelKind.LANGUAGE) {
                                val updated = getDraft().copy(activeModelId = spec.id)
                                onDraftChange(updated)
                                TinyAsrModelManager.saveSettings(context, updated)
                            }
                            Toast.makeText(context, "${spec.displayName} を導入しました", Toast.LENGTH_SHORT).show()
                            onUpdated()
                        }.onFailure { err ->
                            Toast.makeText(context, err.message ?: "ダウンロードに失敗しました", Toast.LENGTH_LONG).show()
                        }
                        refreshModelCards(
                            context = context,
                            statusSummaryView = statusSummaryView,
                            modelCardsHost = modelCardsHost,
                            getDraft = getDraft,
                            onDraftChange = onDraftChange,
                            scope = scope,
                            getDownloadJob = getDownloadJob,
                            setDownloadJob = setDownloadJob,
                            getCancelFlag = getCancelFlag,
                            setCancelFlag = setCancelFlag,
                            onUpdated = onUpdated
                        )
                    }
                    setDownloadJob(job)
                }
                btnRow.addView(dlBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            } else {
                if (spec.kind == TinyAsrModelManager.ModelKind.LANGUAGE && !isActiveLang) {
                    val useBtn = AppleMusicSettingsUi.primaryButton(context, "この言語を使う") {
                        val updated = getDraft().copy(activeModelId = spec.id)
                        onDraftChange(updated)
                        TinyAsrModelManager.saveSettings(context, updated)
                        TinyAsrEngine.unloadNow()
                        Toast.makeText(context, "${spec.displayName} を選択しました", Toast.LENGTH_SHORT).show()
                        onUpdated()
                        refreshModelCards(
                            context = context,
                            statusSummaryView = statusSummaryView,
                            modelCardsHost = modelCardsHost,
                            getDraft = getDraft,
                            onDraftChange = onDraftChange,
                            scope = scope,
                            getDownloadJob = getDownloadJob,
                            setDownloadJob = setDownloadJob,
                            getCancelFlag = getCancelFlag,
                            setCancelFlag = setCancelFlag,
                            onUpdated = onUpdated
                        )
                    }
                    btnRow.addView(useBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(context, 8)
                    })
                }
                val delBtn = AppleMusicSettingsUi.destructiveButton(context, "削除") {
                    AppleMusicSettingsUi.showConfirmPopup(
                        context = context,
                        title = "モデルを削除",
                        message = "「${spec.displayName}」を端末から削除しますか？（必要になればいつでも再ダウンロードできます）",
                        positiveLabel = "削除する",
                        destructive = true
                    ) {
                        TinyAsrModelManager.deleteModel(context, spec)
                        Toast.makeText(context, "${spec.displayName} を削除しました", Toast.LENGTH_SHORT).show()
                        onUpdated()
                        refreshModelCards(
                            context = context,
                            statusSummaryView = statusSummaryView,
                            modelCardsHost = modelCardsHost,
                            getDraft = getDraft,
                            onDraftChange = onDraftChange,
                            scope = scope,
                            getDownloadJob = getDownloadJob,
                            setDownloadJob = setDownloadJob,
                            getCancelFlag = getCancelFlag,
                            setCancelFlag = setCancelFlag,
                            onUpdated = onUpdated
                        )
                    }
                }
                btnRow.addView(delBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }

            card.addView(btnRow)
            modelCardsHost.addView(card)
        }
    }

    private fun updateTrailingText(row: LinearLayout, newValue: String) {
        for (i in row.childCount - 1 downTo 0) {
            val child = row.getChildAt(i)
            if (child is TextView && child.text != "›") {
                child.text = newValue
                return
            }
        }
    }
}
