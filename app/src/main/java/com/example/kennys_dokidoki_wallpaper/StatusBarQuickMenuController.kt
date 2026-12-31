package com.example.kennys_dokidoki_wallpaper

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 画面最上部（ステータスバー）および画面最下部（ジェスチャーバー）に完全透明な
 * TYPE_ACCESSIBILITY_OVERLAY タッチ帯を配置し、ダブルタップで LunarTerminal の
 * 簡易クイックメニューを表示するコントローラ。
 *
 * 【競合回避の仕組み】
 * - 上バー：下方向へのスワイプは GLOBAL_ACTION_NOTIFICATIONS へ橋渡しし、通知シェード操作を保持。
 * - 下バー：画面中央の白いジェスチャーバー幅（画面幅の約44%、140〜220dp）× 最小限の高さ（20〜28dp）に
 *   限定配置することで、左右端の「戻る」ジェスチャー・角のアシスタント・アプリ下部タブとの衝突を回避。
 * - 下バーの上方向スワイプは即座に GLOBAL_ACTION_HOME へ、上スワイプ＋約220ms保持は
 *   GLOBAL_ACTION_RECENTS（アプリ履歴）へ橋渡し。
 * - ソフトキーボード（IME）表示中は AccessibilityWindowInfo.TYPE_INPUT_METHOD を検知し、
 *   下バーのみ自動で一時非表示にして文字入力を妨げない。
 * - 画面録画中にダブルタップした場合は、メニューを出さずに即座に録画停止＆保存する。
 */
internal class StatusBarQuickMenuController(
    private val service: AccessibilityService,
    private val mainHandler: Handler
) {

    companion object {
        private const val DOUBLE_TAP_WINDOW_MS = 400L
        private const val TAP_MAX_DURATION_MS = 350L
        private const val SWIPE_DOWN_THRESHOLD_DP = 18f
        private const val SWIPE_UP_THRESHOLD_DP = 16f
        private const val HORIZONTAL_SWIPE_THRESHOLD_DP = 24f
        private const val RECENTS_HOLD_DELAY_MS = 220L
        private const val TAP_SLOP_DP = 20f
        private const val DOUBLE_TAP_SLOP_DP = 64f

        private const val COLOR_SCRIM = 0x66000000
        private const val COLOR_CARD_BG = 0xF218181B.toInt()
        private const val COLOR_CARD_BORDER = 0xFF34343B.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFF9E9EA6.toInt()
        private const val COLOR_ACCENT = 0xFF5AC8FA.toInt()
        private const val COLOR_BUTTON_BG = 0xFF2563EB.toInt()
        private const val COLOR_VOICE_BG = 0xFF7C3AED.toInt()
        private const val COLOR_RECORD_BG = 0xFFE11D48.toInt()
    }

    private var topStripView: View? = null
    private var bottomStripView: View? = null
    private var popupView: View? = null

    private val screenRecordOverlay = StatusBarScreenRecordOverlay(
        service = service,
        mainHandler = mainHandler,
        onStateChanged = { syncStripVisibility() }
    )

    private val voiceInputOverlay = StatusBarVoiceInputOverlay(
        service = service,
        mainHandler = mainHandler,
        onStateChanged = { syncStripVisibility() }
    )

    // 上バー用タッチ状態
    private var topDownRawX = 0f
    private var topDownRawY = 0f
    private var topDownTimeMs = 0L
    private var topSwipedDown = false
    private var topLastTapUpTimeMs = 0L
    private var topLastTapUpX = 0f
    private var topLastTapUpY = 0f

    // 下バー用タッチ状態
    private var bottomDownRawX = 0f
    private var bottomDownRawY = 0f
    private var bottomDownTimeMs = 0L
    private var bottomSwipedUp = false
    private var bottomGestureConsumed = false
    private var bottomRecentsTriggered = false
    private var bottomLastTapUpTimeMs = 0L
    private var bottomLastTapUpX = 0f
    private var bottomLastTapUpY = 0f
    private var bottomRecentsHoldRunnable: Runnable? = null

    fun syncStripVisibility() {
        val enabled = StatusBarQuickMenuStore.isEnabled(service)
        val zone = StatusBarQuickMenuStore.getTriggerZone(service)
        val pm = service.getSystemService(PowerManager::class.java)
        val km = service.getSystemService(KeyguardManager::class.java)
        val interactive = pm?.isInteractive == true
        val locked = km?.isKeyguardLocked == true
        val detoxActive = FocusDetoxStore.isDetoxActive(service)

        if (!enabled || !interactive || locked || detoxActive) {
            dismissQuickMenuPopup()
            screenRecordOverlay.dismissCropSelector(notifyState = false)
            voiceInputOverlay.destroy()
            removeAllStrips()
            return
        }

        if (popupView != null || screenRecordOverlay.isCropSelectorVisible() || voiceInputOverlay.isVisible()) {
            removeAllStrips()
            return
        }

        val wantTop = zone == StatusBarQuickMenuStore.TriggerZone.TOP_ONLY ||
            zone == StatusBarQuickMenuStore.TriggerZone.BOTH
        val imeVisible = isImeVisible()
        val wantBottom = (zone == StatusBarQuickMenuStore.TriggerZone.BOTTOM_ONLY ||
            zone == StatusBarQuickMenuStore.TriggerZone.BOTH) && !imeVisible

        if (wantTop) {
            ensureTopStripAttached()
        } else {
            removeTopStrip()
        }

        if (wantBottom) {
            ensureBottomStripAttached()
        } else {
            removeBottomStrip()
        }
    }

    fun onConfigurationChanged() {
        if (screenRecordOverlay.isCropSelectorVisible()) {
            screenRecordOverlay.dismissCropSelector(notifyState = false)
        }
        if (topStripView != null || bottomStripView != null) {
            removeAllStrips()
            syncStripVisibility()
        }
    }

    fun destroy() {
        cancelBottomRecentsHold()
        dismissQuickMenuPopup()
        screenRecordOverlay.destroy()
        voiceInputOverlay.destroy()
        removeAllStrips()
    }

    private fun isImeVisible(): Boolean {
        return runCatching {
            service.windows?.any { window ->
                window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            } == true
        }.getOrDefault(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureTopStripAttached() {
        if (topStripView != null) return
        val wm = service.getSystemService(WindowManager::class.java) ?: return

        val stripHeight = resolveStatusBarHeightPx()
        val swipeDownThresholdPx = dpFloat(SWIPE_DOWN_THRESHOLD_DP)
        val tapSlopPx = dpFloat(TAP_SLOP_DP)
        val doubleTapSlopPx = dpFloat(DOUBLE_TAP_SLOP_DP)

        val view = View(service).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        topDownRawX = event.rawX
                        topDownRawY = event.rawY
                        topDownTimeMs = SystemClock.uptimeMillis()
                        topSwipedDown = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = event.rawY - topDownRawY
                        val dx = event.rawX - topDownRawX
                        if (!topSwipedDown && dy > swipeDownThresholdPx && abs(dy) > abs(dx)) {
                            topSwipedDown = true
                            topLastTapUpTimeMs = 0L
                            runCatching {
                                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val now = SystemClock.uptimeMillis()
                        val elapsed = now - topDownTimeMs
                        val dist = hypot(
                            (event.rawX - topDownRawX).toDouble(),
                            (event.rawY - topDownRawY).toDouble()
                        ).toFloat()
                        if (!topSwipedDown && elapsed <= TAP_MAX_DURATION_MS && dist <= tapSlopPx) {
                            val sinceLast = now - topLastTapUpTimeMs
                            val doubleTapDist = hypot(
                                (event.rawX - topLastTapUpX).toDouble(),
                                (event.rawY - topLastTapUpY).toDouble()
                            ).toFloat()
                            if (topLastTapUpTimeMs > 0L && sinceLast <= DOUBLE_TAP_WINDOW_MS && doubleTapDist <= doubleTapSlopPx) {
                                topLastTapUpTimeMs = 0L
                                runCatching {
                                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                }
                                mainHandler.post { handleQuickMenuDoubleTap(fromBottom = false) }
                            } else {
                                topLastTapUpTimeMs = now
                                topLastTapUpX = event.rawX
                                topLastTapUpY = event.rawY
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        topSwipedDown = false
                        true
                    }
                    else -> false
                }
            }
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            stripHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        runCatching {
            wm.addView(view, params)
            topStripView = view
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureBottomStripAttached() {
        if (bottomStripView != null) return
        val wm = service.getSystemService(WindowManager::class.java) ?: return

        val screenWidth = service.resources.displayMetrics.widthPixels
        // 中央の白いジェスチャーバー付近のみに限定し、左右端の戻るジェスチャーやアプリ下部タブと干渉しないようにする
        val stripWidth = (screenWidth * 0.44f).toInt().coerceIn(dpPx(140), dpPx(220))
        val stripHeight = resolveBottomGestureStripHeightPx()
        val swipeUpThresholdPx = dpFloat(SWIPE_UP_THRESHOLD_DP)
        val horizontalSwipeThresholdPx = dpFloat(HORIZONTAL_SWIPE_THRESHOLD_DP)
        val tapSlopPx = dpFloat(TAP_SLOP_DP)
        val doubleTapSlopPx = dpFloat(DOUBLE_TAP_SLOP_DP)

        val view = View(service).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        bottomDownRawX = event.rawX
                        bottomDownRawY = event.rawY
                        bottomDownTimeMs = SystemClock.uptimeMillis()
                        bottomSwipedUp = false
                        bottomGestureConsumed = false
                        bottomRecentsTriggered = false
                        cancelBottomRecentsHold()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = event.rawY - bottomDownRawY
                        val dx = event.rawX - bottomDownRawX
                        if (dy < -swipeUpThresholdPx && abs(dy) > abs(dx)) {
                            bottomSwipedUp = true
                            bottomGestureConsumed = true
                            bottomLastTapUpTimeMs = 0L
                            if (!bottomRecentsTriggered && bottomRecentsHoldRunnable == null) {
                                val runnable = Runnable {
                                    bottomRecentsHoldRunnable = null
                                    if (bottomSwipedUp && !bottomRecentsTriggered) {
                                        bottomRecentsTriggered = true
                                        runCatching {
                                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        }
                                        runCatching {
                                            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                                        }
                                    }
                                }
                                bottomRecentsHoldRunnable = runnable
                                mainHandler.postDelayed(runnable, RECENTS_HOLD_DELAY_MS)
                            }
                        } else if (bottomSwipedUp && dy > -swipeUpThresholdPx * 0.5f) {
                            // 指を下に戻した場合はアプリ履歴の長押しタイマーを取り消す
                            bottomSwipedUp = false
                            cancelBottomRecentsHold()
                        } else if (!bottomGestureConsumed && abs(dx) > horizontalSwipeThresholdPx && abs(dx) > abs(dy)) {
                            // 横スワイプはタップ誤爆を防ぐためジェスチャー消費扱いとする
                            bottomGestureConsumed = true
                            bottomLastTapUpTimeMs = 0L
                            cancelBottomRecentsHold()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        cancelBottomRecentsHold()
                        val dy = event.rawY - bottomDownRawY
                        val dx = event.rawX - bottomDownRawX

                        if (bottomGestureConsumed) {
                            if (!bottomRecentsTriggered && dy < -swipeUpThresholdPx && abs(dy) > abs(dx)) {
                                runCatching {
                                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                                }
                            }
                            bottomSwipedUp = false
                            bottomGestureConsumed = false
                            bottomRecentsTriggered = false
                            return@setOnTouchListener true
                        }

                        val now = SystemClock.uptimeMillis()
                        val elapsed = now - bottomDownTimeMs
                        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        if (elapsed <= TAP_MAX_DURATION_MS && dist <= tapSlopPx) {
                            val sinceLast = now - bottomLastTapUpTimeMs
                            val doubleTapDist = hypot(
                                (event.rawX - bottomLastTapUpX).toDouble(),
                                (event.rawY - bottomLastTapUpY).toDouble()
                            ).toFloat()
                            if (bottomLastTapUpTimeMs > 0L && sinceLast <= DOUBLE_TAP_WINDOW_MS && doubleTapDist <= doubleTapSlopPx) {
                                bottomLastTapUpTimeMs = 0L
                                runCatching {
                                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                }
                                mainHandler.post { handleQuickMenuDoubleTap(fromBottom = true) }
                            } else {
                                bottomLastTapUpTimeMs = now
                                bottomLastTapUpX = event.rawX
                                bottomLastTapUpY = event.rawY
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        cancelBottomRecentsHold()
                        bottomSwipedUp = false
                        bottomGestureConsumed = false
                        bottomRecentsTriggered = false
                        true
                    }
                    else -> false
                }
            }
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val params = WindowManager.LayoutParams(
            stripWidth,
            stripHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        runCatching {
            wm.addView(view, params)
            bottomStripView = view
        }
    }

    private fun cancelBottomRecentsHold() {
        val runnable = bottomRecentsHoldRunnable ?: return
        bottomRecentsHoldRunnable = null
        mainHandler.removeCallbacks(runnable)
    }

    private fun handleQuickMenuDoubleTap(fromBottom: Boolean) {
        if (voiceInputOverlay.isVisible()) {
            voiceInputOverlay.startVoiceInput()
            return
        }
        if (FocusVideoRecordService.isRecording) {
            screenRecordOverlay.dismissRecordingPill()
            FocusVideoRecordService.requestStop(
                service,
                "バー操作で録画を停止して保存しました"
            )
            return
        }
        showQuickMenuPopup(fromBottom = fromBottom)
    }

    private fun removeTopStrip() {
        val view = topStripView ?: return
        topStripView = null
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
    }

    private fun removeBottomStrip() {
        cancelBottomRecentsHold()
        val view = bottomStripView ?: return
        bottomStripView = null
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
    }

    private fun removeAllStrips() {
        removeTopStrip()
        removeBottomStrip()
    }

    private fun showQuickMenuPopup(fromBottom: Boolean) {
        if (popupView != null) return
        val wm = service.getSystemService(WindowManager::class.java) ?: return

        removeAllStrips()

        val statusBarHeight = resolveStatusBarHeightPx()
        val bottomStripHeight = resolveBottomGestureStripHeightPx()
        val scrim = object : FrameLayout(service) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissQuickMenuPopup()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(COLOR_SCRIM)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { dismissQuickMenuPopup() }
        }

        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_CARD_BG)
                cornerRadius = dpFloat(22f)
                setStroke(dpPx(1).coerceAtLeast(1), COLOR_CARD_BORDER)
            }
            setPadding(dpPx(18), dpPx(16), dpPx(18), dpPx(18))
            isClickable = true
            isFocusable = true
        }

        val headerRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpPx(14)
            }
        }

        val titleCol = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(service).apply {
            text = "LunarTerminal"
            textSize = 11.5f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        titleCol.addView(TextView(service).apply {
            text = "クイックメニュー"
            textSize = 16f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        headerRow.addView(titleCol)

        headerRow.addView(TextView(service).apply {
            text = "✕"
            textSize = 16f
            setTextColor(COLOR_TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(dpPx(10), dpPx(6), dpPx(6), dpPx(6))
            setOnClickListener { dismissQuickMenuPopup() }
        })
        card.addView(headerRow)

        val openMenuButton = TextView(service).apply {
            text = "アプリのメニュー画面を開く"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_BUTTON_BG)
                cornerRadius = dpFloat(14f)
            }
            setPadding(dpPx(18), dpPx(14), dpPx(18), dpPx(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                dismissQuickMenuPopup()
                launchLunarTerminalMenu()
            }
        }
        card.addView(openMenuButton)

        val voiceButton = TextView(service).apply {
            text = "🎙 音声入力（TinyASR）"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_VOICE_BG)
                cornerRadius = dpFloat(14f)
            }
            setPadding(dpPx(18), dpPx(14), dpPx(18), dpPx(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpPx(10)
            }
            setOnClickListener {
                dismissQuickMenuPopup()
                mainHandler.postDelayed({ voiceInputOverlay.startVoiceInput() }, 80L)
            }
        }
        card.addView(voiceButton)

        val recordButton = TextView(service).apply {
            text = "● 画面録画（範囲指定）"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_RECORD_BG)
                cornerRadius = dpFloat(14f)
            }
            setPadding(dpPx(18), dpPx(14), dpPx(18), dpPx(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpPx(10)
            }
            setOnClickListener {
                dismissQuickMenuPopup()
                if (FocusVideoRecordService.isFinalizing) {
                    Toast.makeText(service.applicationContext, "前回の録画を保存中です…", Toast.LENGTH_SHORT).show()
                } else {
                    mainHandler.post { screenRecordOverlay.showCropSelector() }
                }
            }
        }
        card.addView(recordButton)

        val maxCardWidth = dpPx(320)
        val screenWidth = service.resources.displayMetrics.widthPixels
        val cardWidth = (screenWidth - dpPx(32)).coerceAtMost(maxCardWidth)
        val cardLp = FrameLayout.LayoutParams(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (fromBottom) {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = bottomStripHeight + dpPx(20)
            } else {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = statusBarHeight + dpPx(14)
            }
        }
        scrim.addView(card, cardLp)

        val popupParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        runCatching {
            wm.addView(scrim, popupParams)
            popupView = scrim
            scrim.requestFocus()
        }.onFailure {
            syncStripVisibility()
        }
    }

    private fun dismissQuickMenuPopup() {
        val view = popupView ?: return
        popupView = null
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
        mainHandler.post { syncStripVisibility() }
    }

    private fun launchLunarTerminalMenu() {
        runCatching {
            val intent = Intent(service, HomeCarouselActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            service.startActivity(intent)
        }
    }

    private fun resolveStatusBarHeightPx(): Int {
        val res = service.resources
        val resId = res.getIdentifier("status_bar_height", "dimen", "android")
        val raw = if (resId > 0) res.getDimensionPixelSize(resId) else 0
        val minHeight = dpPx(26)
        val maxHeight = dpPx(64)
        return if (raw > 0) raw.coerceIn(minHeight, maxHeight) else dpPx(32)
    }

    private fun resolveBottomGestureStripHeightPx(): Int {
        val res = service.resources
        val resId = res.getIdentifier("navigation_bar_height", "dimen", "android")
        val raw = if (resId > 0) res.getDimensionPixelSize(resId) else 0
        // ジェスチャーバー周辺の最小帯域に収め、アプリ下部タブやボタンと重ならないように上限を抑える
        val minHeight = dpPx(20)
        val maxHeight = dpPx(28)
        return if (raw > 0) raw.coerceIn(minHeight, maxHeight) else dpPx(24)
    }

    private fun dpFloat(dp: Float): Float = dp * service.resources.displayMetrics.density

    private fun dpPx(dp: Int): Int = (dp * service.resources.displayMetrics.density).toInt()
}
