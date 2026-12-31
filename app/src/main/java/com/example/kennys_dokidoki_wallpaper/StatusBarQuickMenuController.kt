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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 画面最上部のステータスバー領域に完全透明な TYPE_ACCESSIBILITY_OVERLAY タッチ帯を配置し、
 * ダブルタップで LunarTerminal の簡易クイックメニューを表示するコントローラ。
 *
 * 下方向へのスワイプは GLOBAL_ACTION_NOTIFICATIONS へ橋渡しするため、
 * 通知シェードを引き下ろす通常の操作感を損なわない。
 * また、画面録画中にステータスバーをダブルタップした場合は、メニューを出さずに即座に録画停止＆保存する。
 */
internal class StatusBarQuickMenuController(
    private val service: AccessibilityService,
    private val mainHandler: Handler
) {

    companion object {
        private const val DOUBLE_TAP_WINDOW_MS = 400L
        private const val TAP_MAX_DURATION_MS = 350L
        private const val SWIPE_DOWN_THRESHOLD_DP = 18f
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

    private var stripView: View? = null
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

    private var downRawX = 0f
    private var downRawY = 0f
    private var downTimeMs = 0L
    private var swipedDown = false

    private var lastTapUpTimeMs = 0L
    private var lastTapUpX = 0f
    private var lastTapUpY = 0f

    fun syncStripVisibility() {
        val enabled = StatusBarQuickMenuStore.isEnabled(service)
        val pm = service.getSystemService(PowerManager::class.java)
        val km = service.getSystemService(KeyguardManager::class.java)
        val interactive = pm?.isInteractive == true
        val locked = km?.isKeyguardLocked == true
        val detoxActive = FocusDetoxStore.isDetoxActive(service)

        if (!enabled || !interactive || locked || detoxActive) {
            dismissQuickMenuPopup()
            screenRecordOverlay.dismissCropSelector(notifyState = false)
            voiceInputOverlay.destroy()
            removeStrip()
            return
        }

        if (popupView != null || screenRecordOverlay.isCropSelectorVisible() || voiceInputOverlay.isVisible()) {
            removeStrip()
            return
        }

        ensureStripAttached()
    }

    fun onConfigurationChanged() {
        if (screenRecordOverlay.isCropSelectorVisible()) {
            screenRecordOverlay.dismissCropSelector(notifyState = false)
        }
        if (stripView != null) {
            removeStrip()
            syncStripVisibility()
        }
    }

    fun destroy() {
        dismissQuickMenuPopup()
        screenRecordOverlay.destroy()
        voiceInputOverlay.destroy()
        removeStrip()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureStripAttached() {
        if (stripView != null) return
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
                        downRawX = event.rawX
                        downRawY = event.rawY
                        downTimeMs = SystemClock.uptimeMillis()
                        swipedDown = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = event.rawY - downRawY
                        val dx = event.rawX - downRawX
                        if (!swipedDown && dy > swipeDownThresholdPx && abs(dy) > abs(dx)) {
                            swipedDown = true
                            lastTapUpTimeMs = 0L
                            runCatching {
                                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val now = SystemClock.uptimeMillis()
                        val elapsed = now - downTimeMs
                        val dist = hypot(
                            (event.rawX - downRawX).toDouble(),
                            (event.rawY - downRawY).toDouble()
                        ).toFloat()
                        if (!swipedDown && elapsed <= TAP_MAX_DURATION_MS && dist <= tapSlopPx) {
                            val sinceLast = now - lastTapUpTimeMs
                            val doubleTapDist = hypot(
                                (event.rawX - lastTapUpX).toDouble(),
                                (event.rawY - lastTapUpY).toDouble()
                            ).toFloat()
                            if (lastTapUpTimeMs > 0L && sinceLast <= DOUBLE_TAP_WINDOW_MS && doubleTapDist <= doubleTapSlopPx) {
                                lastTapUpTimeMs = 0L
                                runCatching {
                                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                }
                                mainHandler.post { handleStatusBarDoubleTap() }
                            } else {
                                lastTapUpTimeMs = now
                                lastTapUpX = event.rawX
                                lastTapUpY = event.rawY
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        swipedDown = false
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
            stripView = view
        }
    }

    private fun handleStatusBarDoubleTap() {
        if (voiceInputOverlay.isVisible()) {
            voiceInputOverlay.startVoiceInput()
            return
        }
        if (FocusVideoRecordService.isRecording) {
            screenRecordOverlay.dismissRecordingPill()
            FocusVideoRecordService.requestStop(
                service,
                "ステータスバー操作で録画を停止して保存しました"
            )
            return
        }
        showQuickMenuPopup()
    }

    private fun removeStrip() {
        val view = stripView ?: return
        stripView = null
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
    }

    private fun showQuickMenuPopup() {
        if (popupView != null) return
        val wm = service.getSystemService(WindowManager::class.java) ?: return

        removeStrip()

        val statusBarHeight = resolveStatusBarHeightPx()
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
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = statusBarHeight + dpPx(14)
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

    private fun dpFloat(dp: Float): Float = dp * service.resources.displayMetrics.density

    private fun dpPx(dp: Int): Int = (dp * service.resources.displayMetrics.density).toInt()
}
