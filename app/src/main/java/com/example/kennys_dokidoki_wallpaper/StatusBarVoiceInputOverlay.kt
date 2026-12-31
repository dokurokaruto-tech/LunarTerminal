package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Windows の Win+H 音声入力バーのような、ドラッグ＆ドロップで画面内の好きな位置へ移動できる
 * フローティング TinyASR 音声入力オーバーレイ。
 *
 * - 中央の大きな丸型マイクボタンで「マイク ON（録音中）」と「マイク OFF（待機）」を直感的に切替可能。
 * - 1回の発話確定後もバーを閉じずに「マイク OFF（待機）」へ戻るため、別アプリの入力枠へ移動して
 *   何度でも連続で音声入力でき、終わったら右上の「✕」でいつでも閉じられる。
 * - FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL のため、バーを表示したまま背後アプリの入力枠を
 *   自由にタップでき、リアルタイム反映・クラウドAI誤字校正の両方に対応。
 */
internal class StatusBarVoiceInputOverlay(
    private val service: AccessibilityService,
    private val mainHandler: Handler,
    private val onStateChanged: () -> Unit
) {
    companion object {
        private const val PREFS_NAME = "settings"
        private const val KEY_PILL_X = "tinyasr_voice_pill_x"
        private const val KEY_PILL_Y = "tinyasr_voice_pill_y"

        private const val COLOR_CARD_BG = 0xF518181D.toInt()
        private const val COLOR_CARD_BORDER = 0xFF3E3E4A.toInt()
        private const val COLOR_HANDLE = 0xFF636370.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFFA1A1AA.toInt()

        private const val COLOR_MIC_ON_BG = 0xFFEF4444.toInt()
        private const val COLOR_MIC_ON_RING = 0x55EF4444
        private const val COLOR_MIC_OFF_BG = 0xFF2563EB.toInt()
        private const val COLOR_MIC_OFF_RING = 0x332563EB
        private const val COLOR_MIC_BUSY_BG = 0xFF7C3AED.toInt()
        private const val COLOR_MIC_BUSY_RING = 0x337C3AED

        private const val COLOR_CHIP_ON_BG = 0xFF1E3A5F.toInt()
        private const val COLOR_CHIP_ON_TEXT = 0xFF7DD3FC.toInt()
        private const val COLOR_CHIP_OFF_BG = 0xFF27272E.toInt()
        private const val COLOR_CHIP_OFF_TEXT = 0xFFA1A1AA.toInt()
        private const val COLOR_SUB_BTN_BG = 0xFF2C2C35.toInt()

        private const val POST_DISMISS_INSERT_DELAY_MS = 100L
        private const val LIVE_STREAM_THROTTLE_MS = 110L
    }

    private enum class MicUiState {
        OFF,
        LISTENING,
        PROCESSING
    }

    private val styleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var activeSession: VoiceInputSession? = null
    private var micState: MicUiState = MicUiState.OFF
    private var lastFinalText: String = ""

    // UI 参照（マイク ON/OFF や状態遷移の即時更新用）
    private var statusLabelView: TextView? = null
    private var previewTextView: TextView? = null
    private var micButtonView: TextView? = null
    private var micPulseRingView: View? = null
    private var micBadgeView: TextView? = null
    private var secondaryActionBtn: TextView? = null

    private var cloudProofreadEnabled: Boolean = false
    private var liveStreamEnabled: Boolean = true
    private var softKeyboardHiddenByUs: Boolean = false
    private var previousSoftKeyboardShowMode: Int = AccessibilityService.SHOW_MODE_AUTO

    // リアルタイム入力用セッション状態
    private var liveTargetKey: String? = null
    private var liveBaseText: String = ""
    private var lastLiveInjectedText: String = ""
    private var lastWrittenFullText: String = ""
    private var lastLiveStreamAtMs: Long = 0L
    private var liveInjectedAny: Boolean = false

    fun isVisible(): Boolean = overlayView != null

    fun destroy() {
        closeAndDismiss()
        restoreSoftKeyboardMode()
    }

    /**
     * 音声入力バーの表示中（およびクイックメニューから音声入力を選択した直後）に
     * 端末のバーチャルキーボード（IME）が自動で立ち上がらないよう OS レベルで抑止する。
     */
    fun suppressSoftKeyboardForVoiceInput() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        runCatching {
            val controller = service.softKeyboardController
            if (!softKeyboardHiddenByUs) {
                previousSoftKeyboardShowMode = controller.showMode
            }
            if (controller.setShowMode(AccessibilityService.SHOW_MODE_HIDDEN)) {
                softKeyboardHiddenByUs = true
            }
        }
    }

    private fun restoreSoftKeyboardMode() {
        if (!softKeyboardHiddenByUs) return
        softKeyboardHiddenByUs = false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        runCatching {
            val targetMode = previousSoftKeyboardShowMode.takeIf {
                it != AccessibilityService.SHOW_MODE_HIDDEN
            } ?: AccessibilityService.SHOW_MODE_AUTO
            service.softKeyboardController.setShowMode(targetMode)
        }
    }

    fun startVoiceInput() {
        if (overlayView != null) {
            toggleMic()
            return
        }

        if (ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            restoreSoftKeyboardMode()
            Toast.makeText(
                service.applicationContext,
                "マイク権限が未許可です。LunarTerminal の設定からマイク権限を許可してください。",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (!TinyAsrNative.isLibraryAvailable()) {
            restoreSoftKeyboardMode()
            Toast.makeText(
                service.applicationContext,
                "TinyASR ネイティブエンジンが未組込です。最新ビルド APK をインストールしてください。",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (!TinyAsrModelManager.isReadyForRecognition(service)) {
            restoreSoftKeyboardMode()
            Toast.makeText(
                service.applicationContext,
                "音声モデルが未導入です。LunarTerminal の「総合設定 → AI・モデル → 音声入力モデル」から取得してください。",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        showFloatingVoiceBar(autoStartMic = true)
    }

    private fun resetLiveStreamState() {
        liveTargetKey = null
        liveBaseText = ""
        lastLiveInjectedText = ""
        lastWrittenFullText = ""
        lastLiveStreamAtMs = 0L
        liveInjectedAny = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showFloatingVoiceBar(autoStartMic: Boolean) {
        val wm = service.getSystemService(WindowManager::class.java) ?: run {
            restoreSoftKeyboardMode()
            return
        }
        suppressSoftKeyboardForVoiceInput()
        resetLiveStreamState()
        lastFinalText = ""

        val initialSettings = TinyAsrModelManager.loadSettings(service)
        cloudProofreadEnabled = initialSettings.quickMenuCloudProofread
        liveStreamEnabled = initialSettings.quickMenuLiveStreamInput

        // 1) 上部ドラッグハンドル（Win+H 風のつまみ）
        val dragHandleBar = View(service).apply {
            background = GradientDrawable().apply {
                setColor(COLOR_HANDLE)
                cornerRadius = dpFloat(3f)
            }
            layoutParams = LinearLayout.LayoutParams(dpPx(42), dpPx(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dpPx(8)
            }
        }

        // 2) メイン行：[大きな丸型マイクON/OFFボタン] [状態＆プレビュー] [補助ボタン＆閉じる✕]
        val micPulseRing = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_MIC_OFF_RING)
            }
            layoutParams = FrameLayout.LayoutParams(dpPx(58), dpPx(58), Gravity.CENTER)
        }
        micPulseRingView = micPulseRing

        val micBtn = TextView(service).apply {
            text = "🎙"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_MIC_OFF_BG)
            }
            layoutParams = FrameLayout.LayoutParams(dpPx(48), dpPx(48), Gravity.CENTER)
            setOnClickListener { v ->
                runCatching { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
                toggleMic()
            }
        }
        micButtonView = micBtn

        val micHost = FrameLayout(service).apply {
            layoutParams = LinearLayout.LayoutParams(dpPx(60), dpPx(60)).apply {
                marginEnd = dpPx(10)
            }
            addView(micPulseRing)
            addView(micBtn)
        }

        val micBadge = TextView(service).apply {
            text = "OFF"
            textSize = 10.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(Color.WHITE)
            setPadding(dpPx(7), dpPx(2), dpPx(7), dpPx(2))
            background = GradientDrawable().apply {
                setColor(COLOR_CHIP_OFF_BG)
                cornerRadius = dpFloat(8f)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpPx(6)
            }
        }
        micBadgeView = micBadge

        val statusLabel = TextView(service).apply {
            text = "待機中（マイクをタップで開始）"
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusLabelView = statusLabel

        val statusHeaderRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(micBadge)
            addView(statusLabel)
        }

        val previewText = TextView(service).apply {
            text = "ドラッグで移動できます"
            textSize = 14f
            setTextColor(COLOR_TEXT_PRIMARY)
            maxLines = 2
            setPadding(0, dpPx(3), 0, 0)
        }
        previewTextView = previewText

        val centerCol = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(statusHeaderRow)
            addView(previewText)
        }

        val closeBtn = TextView(service).apply {
            text = "✕"
            textSize = 15f
            setTextColor(COLOR_TEXT_SECONDARY)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_SUB_BTN_BG)
            }
            layoutParams = LinearLayout.LayoutParams(dpPx(32), dpPx(32)).apply {
                marginStart = dpPx(8)
            }
            setOnClickListener { closeAndDismiss() }
        }

        val mainRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(micHost)
            addView(centerCol)
            addView(closeBtn)
        }

        // 3) 下部コンパクトコントロール行（リアルタイム入力 / AI校正 / 取消・コピー）
        fun styleChip(view: TextView, on: Boolean, textOn: String, textOff: String) {
            view.text = if (on) textOn else textOff
            view.setTextColor(if (on) COLOR_CHIP_ON_TEXT else COLOR_CHIP_OFF_TEXT)
            view.background = GradientDrawable().apply {
                setColor(if (on) COLOR_CHIP_ON_BG else COLOR_CHIP_OFF_BG)
                cornerRadius = dpFloat(10f)
            }
        }

        val liveChip = TextView(service).apply {
            textSize = 10.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(dpPx(8), dpPx(4), dpPx(8), dpPx(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpPx(6)
            }
            styleChip(this, liveStreamEnabled, "⚡ リアルタイム: ON", "⚡ リアルタイム: OFF")
            setOnClickListener {
                liveStreamEnabled = !liveStreamEnabled
                TinyAsrModelManager.setQuickMenuLiveStreamInput(service, liveStreamEnabled)
                styleChip(this, liveStreamEnabled, "⚡ リアルタイム: ON", "⚡ リアルタイム: OFF")
            }
        }

        val proofreadChip = TextView(service).apply {
            textSize = 10.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(dpPx(8), dpPx(4), dpPx(8), dpPx(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            styleChip(this, cloudProofreadEnabled, "✨ AI校正: ON", "✨ AI校正: OFF")
            setOnClickListener {
                cloudProofreadEnabled = !cloudProofreadEnabled
                TinyAsrModelManager.setQuickMenuCloudProofread(service, cloudProofreadEnabled)
                styleChip(this, cloudProofreadEnabled, "✨ AI校正: ON", "✨ AI校正: OFF")
            }
        }

        val spacer = View(service).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val secBtn = TextView(service).apply {
            text = "コピー"
            textSize = 10.5f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setTextColor(COLOR_TEXT_PRIMARY)
            setPadding(dpPx(9), dpPx(4), dpPx(9), dpPx(4))
            background = GradientDrawable().apply {
                setColor(COLOR_SUB_BTN_BG)
                cornerRadius = dpFloat(10f)
            }
            setOnClickListener {
                when (micState) {
                    MicUiState.LISTENING -> cancelCurrentRecording()
                    MicUiState.OFF -> {
                        if (lastFinalText.isNotBlank()) {
                            copyToClipboard(lastFinalText)
                            Toast.makeText(service.applicationContext, "直前の文字をコピーしました", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(service.applicationContext, "まだ確定した文字がありません", Toast.LENGTH_SHORT).show()
                        }
                    }
                    MicUiState.PROCESSING -> Unit
                }
            }
        }
        secondaryActionBtn = secBtn

        val bottomRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpPx(10)
            }
            addView(liveChip)
            addView(proofreadChip)
            addView(spacer)
            addView(secBtn)
        }

        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_CARD_BG)
                cornerRadius = dpFloat(26f)
                setStroke(dpPx(1).coerceAtLeast(1), COLOR_CARD_BORDER)
            }
            setPadding(dpPx(14), dpPx(8), dpPx(14), dpPx(12))
            addView(dragHandleBar)
            addView(mainRow)
            addView(bottomRow)
        }

        val dm = service.resources.displayMetrics
        val screenWidth = dm.widthPixels
        val screenHeight = dm.heightPixels
        val maxCardWidth = dpPx(344)
        val cardWidth = (screenWidth - dpPx(24)).coerceAtMost(maxCardWidth)

        val prefs = service.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val defaultX = ((screenWidth - cardWidth) / 2).coerceAtLeast(0)
        val defaultY = resolveStatusBarHeightPx() + dpPx(18)
        val savedX = prefs.getInt(KEY_PILL_X, defaultX)
        val savedY = prefs.getInt(KEY_PILL_Y, defaultY)

        val maxX = (screenWidth - cardWidth).coerceAtLeast(0)
        val maxY = (screenHeight - dpPx(140)).coerceAtLeast(defaultY)

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX.coerceIn(0, maxX)
            y = savedY.coerceIn(resolveStatusBarHeightPx(), maxY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        // カード全体のドラッグ＆ドロップ移動（ボタン以外の領域を掴んで自由に移動可能）
        val dragSlopPx = dpFloat(5f)
        var dragStartRawX = 0f
        var dragStartRawY = 0f
        var dragStartParamX = 0
        var dragStartParamY = 0
        var dragging = false

        card.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    dragStartParamX = params.x
                    dragStartParamY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragStartRawX
                    val dy = event.rawY - dragStartRawY
                    if (!dragging && (abs(dx) > dragSlopPx || abs(dy) > dragSlopPx)) {
                        dragging = true
                    }
                    if (dragging) {
                        val curDm = service.resources.displayMetrics
                        val curW = v.width.takeIf { it > 0 } ?: cardWidth
                        val curH = v.height.takeIf { it > 0 } ?: dpPx(130)
                        val boundMaxX = (curDm.widthPixels - curW).coerceAtLeast(0)
                        val boundMaxY = (curDm.heightPixels - curH - dpPx(12)).coerceAtLeast(0)
                        params.x = (dragStartParamX + dx.toInt()).coerceIn(0, boundMaxX)
                        params.y = (dragStartParamY + dy.toInt()).coerceIn(resolveStatusBarHeightPx(), boundMaxY)
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        prefs.edit()
                            .putInt(KEY_PILL_X, params.x)
                            .putInt(KEY_PILL_Y, params.y)
                            .apply()
                    }
                    true
                }
                else -> false
            }
        }

        val attached = runCatching {
            wm.addView(card, params)
            overlayView = card
            overlayParams = params
            onStateChanged()
            true
        }.getOrDefault(false)

        if (!attached) {
            restoreSoftKeyboardMode()
            onStateChanged()
            return
        }

        updateMicUiState(MicUiState.OFF)
        if (autoStartMic) {
            startListeningSession()
        }
    }

    private fun toggleMic() {
        when (micState) {
            MicUiState.OFF -> startListeningSession()
            MicUiState.LISTENING -> {
                updateMicUiState(MicUiState.PROCESSING, "認識を確定中…")
                activeSession?.stopAndFinish()
            }
            MicUiState.PROCESSING -> Unit
        }
    }

    private fun startListeningSession() {
        if (overlayView == null) return
        if (activeSession != null) return
        resetLiveStreamState()
        updateMicUiState(MicUiState.LISTENING, "準備中…")
        previewTextView?.text = "入力枠をタップしたまま話しかけてください…"

        val session = VoiceInputSession(
            context = service.applicationContext,
            useMicrophoneForegroundService = true,
            callbacks = object : VoiceInputSession.Callbacks {
                override fun onStatusChanged(status: String) {
                    if (micState == MicUiState.LISTENING) {
                        statusLabelView?.text = status
                    }
                }

                override fun onAudioLevel(level: Float) {
                    if (micState == MicUiState.LISTENING) {
                        val scale = 0.88f + (level * 0.34f).coerceIn(0f, 0.34f)
                        micPulseRingView?.scaleX = scale
                        micPulseRingView?.scaleY = scale
                    }
                }

                override fun onPartialText(text: String) {
                    if (text.isNotBlank()) {
                        previewTextView?.text = text
                        val currentSettings = TinyAsrModelManager.loadSettings(service)
                        if (liveStreamEnabled &&
                            currentSettings.quickMenuInsertMode == TinyAsrModelManager.QuickMenuInsertMode.DIRECT_OR_CLIPBOARD
                        ) {
                            val now = SystemClock.uptimeMillis()
                            if (now - lastLiveStreamAtMs >= LIVE_STREAM_THROTTLE_MS) {
                                lastLiveStreamAtMs = now
                                if (tryLiveStreamIntoFocusedEditable(text)) {
                                    statusLabelView?.text = "リアルタイム入力中"
                                }
                            }
                        }
                    }
                }

                override fun onAutoStopTriggered(reason: String) {
                    updateMicUiState(MicUiState.PROCESSING, "確定中…")
                }

                override fun onFinalText(text: String) {
                    activeSession = null
                    if (text.isBlank()) {
                        restoreLiveFieldIfNeeded()
                        resetLiveStreamState()
                        updateMicUiState(MicUiState.OFF, "音声なし（タップで再開）")
                        return
                    }

                    val settings = TinyAsrModelManager.loadSettings(service)
                    val usePersonality = settings.personalityApplyToQuickMenu &&
                        settings.personalityMode != TinyAsrModelManager.PersonalityMode.OFF

                    if (usePersonality) {
                        if (settings.personalityMode == TinyAsrModelManager.PersonalityMode.RULE) {
                            val styled = TinyAsrPersonalityStylist.applyRuleStyle(text, settings)
                            finishAndReturnToStandby(styled)
                        } else {
                            updateMicUiState(MicUiState.PROCESSING, "口調を整形中…")
                            styleScope.launch {
                                val styled = withContext(Dispatchers.IO) {
                                    TinyAsrPersonalityStylist.styleForDelivery(
                                        context = service.applicationContext,
                                        rawText = text,
                                        settings = settings,
                                        isQuickMenu = true
                                    )
                                }
                                finishAndReturnToStandby(styled)
                            }
                        }
                    } else if (cloudProofreadEnabled) {
                        updateMicUiState(MicUiState.PROCESSING, "AI校正中…")
                        styleScope.launch {
                            val (corrected, _, _) = withContext(Dispatchers.IO) {
                                TinyAsrPersonalityStylist.proofreadAsrText(
                                    context = service.applicationContext,
                                    rawText = text,
                                    settings = settings
                                )
                            }
                            val finalOut = corrected?.takeIf { it.isNotBlank() } ?: text
                            finishAndReturnToStandby(finalOut)
                        }
                    } else {
                        finishAndReturnToStandby(text)
                    }
                }

                override fun onError(message: String) {
                    activeSession = null
                    restoreLiveFieldIfNeeded()
                    resetLiveStreamState()
                    updateMicUiState(MicUiState.OFF, "エラー（タップで再試行）")
                    Toast.makeText(service.applicationContext, message, Toast.LENGTH_LONG).show()
                }
            }
        )
        activeSession = session
        session.start()
    }

    private fun cancelCurrentRecording() {
        activeSession?.cancel()
        activeSession = null
        restoreLiveFieldIfNeeded()
        resetLiveStreamState()
        updateMicUiState(MicUiState.OFF, "取り消しました（タップで再開）")
    }

    private fun finishAndReturnToStandby(finalText: String) {
        lastFinalText = finalText
        previewTextView?.text = finalText

        val wasLiveInjected = liveInjectedAny
        val mode = TinyAsrModelManager.loadSettings(service).quickMenuInsertMode

        if (wasLiveInjected && mode == TinyAsrModelManager.QuickMenuInsertMode.DIRECT_OR_CLIPBOARD) {
            val updated = tryFinalizeLiveField(finalText)
            resetLiveStreamState()
            if (updated) {
                updateMicUiState(MicUiState.OFF, "入力完了（マイクで続けて録音）")
                return
            }
            mainHandler.postDelayed({
                deliverRecognizedText(finalText, forceClipboardOnly = false)
            }, POST_DISMISS_INSERT_DELAY_MS)
            updateMicUiState(MicUiState.OFF, "完了（マイクで続けて録音）")
            return
        }

        resetLiveStreamState()
        mainHandler.postDelayed({
            deliverRecognizedText(finalText, forceClipboardOnly = false)
        }, POST_DISMISS_INSERT_DELAY_MS)
        updateMicUiState(MicUiState.OFF, "完了（マイクで続けて録音）")
    }

    private fun updateMicUiState(state: MicUiState, customStatus: String? = null) {
        micState = state
        val btnBg = (micButtonView?.background as? GradientDrawable)
        val ringBg = (micPulseRingView?.background as? GradientDrawable)
        val badgeBg = (micBadgeView?.background as? GradientDrawable)

        when (state) {
            MicUiState.OFF -> {
                micButtonView?.text = "🎙"
                btnBg?.setColor(COLOR_MIC_OFF_BG)
                ringBg?.setColor(COLOR_MIC_OFF_RING)
                micPulseRingView?.scaleX = 0.92f
                micPulseRingView?.scaleY = 0.92f
                micBadgeView?.text = "マイク OFF"
                badgeBg?.setColor(COLOR_CHIP_OFF_BG)
                micBadgeView?.setTextColor(COLOR_TEXT_SECONDARY)
                statusLabelView?.text = customStatus ?: "タップで録音開始"
                secondaryActionBtn?.text = "コピー"
                secondaryActionBtn?.alpha = 1f
            }
            MicUiState.LISTENING -> {
                micButtonView?.text = "■"
                btnBg?.setColor(COLOR_MIC_ON_BG)
                ringBg?.setColor(COLOR_MIC_ON_RING)
                micPulseRingView?.scaleX = 1.0f
                micPulseRingView?.scaleY = 1.0f
                micBadgeView?.text = "● マイク ON"
                badgeBg?.setColor(COLOR_MIC_ON_BG)
                micBadgeView?.setTextColor(Color.WHITE)
                statusLabelView?.text = customStatus ?: "聞き取り中…"
                secondaryActionBtn?.text = "取消"
                secondaryActionBtn?.alpha = 1f
            }
            MicUiState.PROCESSING -> {
                micButtonView?.text = "…"
                btnBg?.setColor(COLOR_MIC_BUSY_BG)
                ringBg?.setColor(COLOR_MIC_BUSY_RING)
                micPulseRingView?.scaleX = 0.95f
                micPulseRingView?.scaleY = 0.95f
                micBadgeView?.text = "処理中"
                badgeBg?.setColor(COLOR_MIC_BUSY_BG)
                micBadgeView?.setTextColor(Color.WHITE)
                statusLabelView?.text = customStatus ?: "確定中…"
                secondaryActionBtn?.alpha = 0.45f
            }
        }
    }

    private fun closeAndDismiss() {
        activeSession?.cancel()
        activeSession = null
        restoreLiveFieldIfNeeded()
        dismissOverlayOnly()
    }

    private fun dismissOverlayOnly() {
        val v = overlayView ?: run {
            restoreSoftKeyboardMode()
            return
        }
        overlayView = null
        overlayParams = null
        statusLabelView = null
        previewTextView = null
        micButtonView = null
        micPulseRingView = null
        micBadgeView = null
        secondaryActionBtn = null
        micState = MicUiState.OFF
        resetLiveStreamState()
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(v)
        }
        restoreSoftKeyboardMode()
        mainHandler.post { onStateChanged() }
    }

    private fun tryLiveStreamIntoFocusedEditable(partialText: String): Boolean {
        return runCatching {
            val target = findFocusedEditableNode() ?: return false
            try {
                if (target.isPassword) return false
                val key = buildNodeKey(target)
                if (key != liveTargetKey) {
                    val cleanExisting = readCleanExistingText(target)
                    liveBaseText = if (lastLiveInjectedText.isNotEmpty() && cleanExisting.endsWith(lastLiveInjectedText)) {
                        cleanExisting.removeSuffix(lastLiveInjectedText)
                    } else {
                        cleanExisting
                    }
                    liveTargetKey = key
                }

                val merged = if (liveBaseText.isEmpty()) partialText else "$liveBaseText$partialText"
                if (merged == lastWrittenFullText) {
                    return true
                }

                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    moveCursorToEnd(target, merged.length)
                    liveInjectedAny = true
                    lastLiveInjectedText = partialText
                    lastWrittenFullText = merged
                    return true
                }
                false
            } finally {
                @Suppress("DEPRECATION")
                runCatching { target.recycle() }
            }
        }.getOrDefault(false)
    }

    private fun tryFinalizeLiveField(finalText: String): Boolean {
        return runCatching {
            val target = findFocusedEditableNode() ?: return false
            try {
                if (target.isPassword) return false
                val merged = if (liveBaseText.isEmpty()) finalText else "$liveBaseText$finalText"
                if (merged == lastWrittenFullText) {
                    moveCursorToEnd(target, merged.length)
                    return true
                }
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    moveCursorToEnd(target, merged.length)
                    lastWrittenFullText = merged
                    lastLiveInjectedText = finalText
                    return true
                }
                false
            } finally {
                @Suppress("DEPRECATION")
                runCatching { target.recycle() }
            }
        }.getOrDefault(false)
    }

    private fun restoreLiveFieldIfNeeded() {
        if (!liveInjectedAny) return
        val baseToRestore = liveBaseText
        runCatching {
            val target = findFocusedEditableNode() ?: return
            try {
                if (target.isPassword) return
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, baseToRestore)
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    moveCursorToEnd(target, baseToRestore.length)
                }
            } finally {
                @Suppress("DEPRECATION")
                runCatching { target.recycle() }
            }
        }
    }

    private fun buildNodeKey(node: AccessibilityNodeInfo): String {
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        val resName = node.viewIdResourceName.orEmpty()
        val cls = node.className?.toString().orEmpty()
        return "${node.windowId}|$resName|$cls|${rect.left},${rect.top}"
    }

    private fun readCleanExistingText(node: AccessibilityNodeInfo): String {
        val existing = node.text?.toString().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString().orEmpty()
        } else {
            ""
        }
        return if (existing == hint) "" else existing
    }

    private fun moveCursorToEnd(node: AccessibilityNodeInfo, length: Int) {
        runCatching {
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, length)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        }
    }

    private fun deliverRecognizedText(text: String, forceClipboardOnly: Boolean = false) {
        val mode = TinyAsrModelManager.loadSettings(service).quickMenuInsertMode
        if (forceClipboardOnly || mode == TinyAsrModelManager.QuickMenuInsertMode.CLIPBOARD_ONLY) {
            copyToClipboard(text)
            Toast.makeText(service.applicationContext, "クリップボードにコピーしました", Toast.LENGTH_SHORT).show()
            return
        }

        val inserted = tryInsertIntoFocusedEditable(text)
        if (inserted) {
            Toast.makeText(service.applicationContext, "音声テキストを入力しました", Toast.LENGTH_SHORT).show()
        } else {
            copyToClipboard(text)
            Toast.makeText(
                service.applicationContext,
                "入力欄が見つからなかったためクリップボードにコピーしました",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun tryInsertIntoFocusedEditable(text: String): Boolean {
        return runCatching {
            val target = findFocusedEditableNode() ?: return false
            try {
                if (target.isPassword) return false

                // 標準 EditText 向け: ACTION_SET_TEXT（カーソル末尾追記）
                val cleanExisting = readCleanExistingText(target)
                val merged = if (cleanExisting.isEmpty()) text else "$cleanExisting$text"
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    moveCursorToEnd(target, merged.length)
                    return true
                }

                // WebView (Chrome / Brave 等) や独自エディタ向けフォールバック
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                copyToClipboard(text)
                target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } finally {
                @Suppress("DEPRECATION")
                runCatching { target.recycle() }
            }
        }.getOrDefault(false)
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow
        if (root != null) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable && !focused.isPassword) {
                return focused
            }
            @Suppress("DEPRECATION")
            runCatching { focused?.recycle() }
        }
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        for (win in windows) {
            val winRoot = win.root ?: continue
            val focused = winRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable && !focused.isPassword) {
                return focused
            }
            @Suppress("DEPRECATION")
            runCatching { focused?.recycle() }
        }
        return null
    }

    private fun copyToClipboard(text: String) {
        val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("TinyASR", text))
    }

    private fun resolveStatusBarHeightPx(): Int {
        val res = service.resources
        val resId = res.getIdentifier("status_bar_height", "dimen", "android")
        val raw = if (resId > 0) res.getDimensionPixelSize(resId) else 0
        return if (raw > 0) raw.coerceIn(dpPx(26), dpPx(64)) else dpPx(32)
    }

    private fun dpFloat(dp: Float): Float = dp * service.resources.displayMetrics.density
    private fun dpPx(dp: Int): Int = (dp * service.resources.displayMetrics.density).toInt()
}
