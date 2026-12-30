package com.example.kennys_dokidoki_wallpaper

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.util.DisplayMetrics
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
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * ステータスバーのクイックメニューから起動する画面録画オーバーレイ。
 *
 * 1. 録画前: 全画面を初期選択とし、4辺・4隅をドラッグして直感的に録画範囲を調整できる枠UIを表示。
 * 2. 録画中:
 *    - 範囲指定で枠外に余白がある場合 → 録画領域の「外側」に極小の録画タイマー＆停止ピルを自動配置（録画映像には一切映らない）。
 *    - 全画面録画で枠外に余白がない場合 → 画面上にUIを一切出さず（映像への映り込みゼロ）、ステータスバー2回タップまたは通知から即停止。
 */
internal class StatusBarScreenRecordOverlay(
    private val service: AccessibilityService,
    private val mainHandler: Handler,
    private val onStateChanged: () -> Unit
) {

    companion object {
        private const val MIN_CROP_SIZE_DP = 120f
        private const val HANDLE_HIT_SLOP_DP = 34f
        private const val PILL_POLL_MS = 400L

        private const val COLOR_MASK = 0x8C000000.toInt()
        private const val COLOR_FRAME = 0xFF5AC8FA.toInt()
        private const val COLOR_BAR_BG = 0xF018181B.toInt()
        private const val COLOR_BAR_BORDER = 0xFF3A3A44.toInt()
        private const val COLOR_RECORD_RED = 0xFFE11D48.toInt()
        private const val COLOR_CHIP_BG = 0xFF27272E.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFFA1A1AA.toInt()
    }

    private enum class DragMode {
        NONE, MOVE, LEFT, RIGHT, TOP, BOTTOM, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private var cropOverlayRoot: FrameLayout? = null
    private var recordingPillView: View? = null
    private var postRecordPromptView: View? = null

    init {
        FocusVideoRecordService.onQuickRecordCompleted = { filePath, displayLabel ->
            mainHandler.post {
                showPostRecordPromptOverlay(filePath, displayLabel)
            }
        }
    }
    private var recordingPillParams: WindowManager.LayoutParams? = null
    private var pillTimerText: TextView? = null
    private var pillDotView: View? = null
    private var pillDotBright = true
    private var pillAttachedAtMs = 0L
    private var pillSawRecordingActive = false

    private var activeCropRect = Rect()
    private var activeScreenW = 1080
    private var activeScreenH = 1920

    private val pillTicker = object : Runnable {
        override fun run() {
            if (recordingPillView == null) return
            if (FocusVideoRecordService.isRecording) {
                pillSawRecordingActive = true
            } else {
                val waitedMs = System.currentTimeMillis() - pillAttachedAtMs
                if (pillSawRecordingActive || waitedMs >= 4_000L) {
                    dismissRecordingPill()
                    onStateChanged()
                    return
                }
            }
            val sec = FocusVideoRecordService.elapsedSeconds()
            val mm = sec / 60
            val ss = sec % 60
            pillTimerText?.text = String.format(Locale.US, "%02d:%02d", mm, ss)
            pillDotBright = !pillDotBright
            pillDotView?.alpha = if (pillDotBright) 1f else 0.35f
            mainHandler.postDelayed(this, PILL_POLL_MS)
        }
    }

    fun isCropSelectorVisible(): Boolean = cropOverlayRoot != null

    fun isRecordingPillVisible(): Boolean = recordingPillView != null

    fun destroy() {
        FocusVideoRecordService.onQuickRecordCompleted = null
        dismissCropSelector(notifyState = false)
        dismissRecordingPill()
        dismissPostRecordPrompt()
    }

    fun showCropSelector() {
        if (cropOverlayRoot != null) return
        dismissRecordingPill()

        val wm = service.getSystemService(WindowManager::class.java) ?: return
        val (screenW, screenH, screenDpi) = resolveRealScreenMetrics(wm)
        activeScreenW = screenW
        activeScreenH = screenH

        val cropRectF = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())
        val minSizePx = dpFloat(MIN_CROP_SIZE_DP)
        val statusBarH = resolveStatusBarHeightPx()
        val navBarH = resolveNavBarHeightPx()

        lateinit var cropCanvasView: CropSelectionView
        lateinit var controlBar: LinearLayout
        lateinit var sizeBadge: TextView
        lateinit var hintText: TextView
        lateinit var fullScreenBtn: TextView

        fun isNearlyFullScreen(r: RectF): Boolean {
            val eps = dpFloat(10f)
            return r.left <= eps &&
                r.top <= eps &&
                r.right >= screenW - eps &&
                r.bottom >= screenH - eps
        }

        fun updateControlBarStateAndPosition() {
            val full = isNearlyFullScreen(cropRectF)
            val w = cropRectF.width().roundToInt().coerceAtLeast(1)
            val h = cropRectF.height().roundToInt().coerceAtLeast(1)
            sizeBadge.text = if (full) {
                "全画面 (${w}×${h})"
            } else {
                "範囲指定 (${w}×${h})"
            }
            hintText.text = if (full) {
                "端をドラッグして縮小 / 録画中はステータスバー2回タップで停止"
            } else {
                "録画中は枠外に停止ボタンを自動配置（映像には映りません）"
            }
            fullScreenBtn.visibility = if (full) View.GONE else View.VISIBLE

            val barLp = controlBar.layoutParams as FrameLayout.LayoutParams
            val barEstimatedH = controlBar.height.takeIf { it > 0 } ?: dpPx(96)
            val gap = dpPx(12)
            val spaceBelow = screenH - cropRectF.bottom.roundToInt() - navBarH
            val spaceAbove = cropRectF.top.roundToInt() - statusBarH

            val targetTop = when {
                spaceBelow >= barEstimatedH + gap -> {
                    (cropRectF.bottom.roundToInt() + gap)
                        .coerceAtMost(screenH - navBarH - barEstimatedH - dpPx(8))
                }
                spaceAbove >= barEstimatedH + gap -> {
                    (cropRectF.top.roundToInt() - barEstimatedH - gap)
                        .coerceAtLeast(statusBarH + dpPx(8))
                }
                else -> {
                    (screenH - navBarH - barEstimatedH - dpPx(24))
                        .coerceAtLeast(statusBarH + dpPx(12))
                }
            }
            if (barLp.topMargin != targetTop) {
                barLp.topMargin = targetTop
                controlBar.layoutParams = barLp
            }
        }

        val root = object : FrameLayout(service) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissCropSelector(notifyState = true)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        cropCanvasView = CropSelectionView(
            context = service,
            cropRect = cropRectF,
            screenW = screenW,
            screenH = screenH,
            minSizePx = minSizePx,
            hitSlopPx = dpFloat(HANDLE_HIT_SLOP_DP),
            onRectChanged = { updateControlBarStateAndPosition() }
        )
        root.addView(
            cropCanvasView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        controlBar = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_BAR_BG)
                cornerRadius = dpFloat(18f)
                setStroke(dpPx(1).coerceAtLeast(1), COLOR_BAR_BORDER)
            }
            setPadding(dpPx(14), dpPx(10), dpPx(14), dpPx(12))
            elevation = dpFloat(8f)
            isClickable = true
        }

        val infoCol = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpPx(8)
            }
        }
        sizeBadge = TextView(service).apply {
            textSize = 12.5f
            setTextColor(COLOR_FRAME)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        hintText = TextView(service).apply {
            textSize = 11f
            setTextColor(COLOR_TEXT_SECONDARY)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        infoCol.addView(sizeBadge)
        infoCol.addView(hintText)
        controlBar.addView(infoCol)

        val btnRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val startBtn = TextView(service).apply {
            text = "● 録画開始"
            textSize = 14.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_RECORD_RED)
                cornerRadius = dpFloat(12f)
            }
            setPadding(dpPx(16), dpPx(10), dpPx(16), dpPx(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                runCatching { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
                val finalRect = Rect(
                    cropRectF.left.roundToInt().coerceIn(0, screenW - 64),
                    cropRectF.top.roundToInt().coerceIn(0, screenH - 64),
                    cropRectF.right.roundToInt().coerceIn(64, screenW),
                    cropRectF.bottom.roundToInt().coerceIn(64, screenH)
                )
                if (finalRect.width() < 64) finalRect.right = (finalRect.left + 64).coerceAtMost(screenW)
                if (finalRect.height() < 64) finalRect.bottom = (finalRect.top + 64).coerceAtMost(screenH)

                activeCropRect = finalRect
                dismissCropSelector(notifyState = true)

                QuickScreenRecordPermissionActivity.launch(
                    context = service,
                    cropLeft = finalRect.left,
                    cropTop = finalRect.top,
                    cropWidth = finalRect.width(),
                    cropHeight = finalRect.height(),
                    screenWidth = screenW,
                    screenHeight = screenH,
                    screenDpi = screenDpi
                ) { granted ->
                    mainHandler.post {
                        if (granted) {
                            attachOutsideCropPillIfRoom(finalRect, screenW, screenH)
                        }
                        onStateChanged()
                    }
                }
            }
        }
        btnRow.addView(startBtn)

        fullScreenBtn = TextView(service).apply {
            text = "全画面"
            textSize = 13f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_CHIP_BG)
                cornerRadius = dpFloat(12f)
            }
            setPadding(dpPx(12), dpPx(10), dpPx(12), dpPx(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpPx(8)
            }
            setOnClickListener {
                cropRectF.set(0f, 0f, screenW.toFloat(), screenH.toFloat())
                cropCanvasView.invalidate()
                updateControlBarStateAndPosition()
            }
        }
        btnRow.addView(fullScreenBtn)

        val cancelBtn = TextView(service).apply {
            text = "✕"
            textSize = 15f
            setTextColor(COLOR_TEXT_SECONDARY)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_CHIP_BG)
                cornerRadius = dpFloat(12f)
            }
            setPadding(dpPx(13), dpPx(10), dpPx(13), dpPx(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpPx(8)
            }
            setOnClickListener {
                dismissCropSelector(notifyState = true)
            }
        }
        btnRow.addView(cancelBtn)
        controlBar.addView(btnRow)

        val barWidth = (screenW - dpPx(28)).coerceAtMost(dpPx(340))
        val barLp = FrameLayout.LayoutParams(barWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = (screenH - navBarH - dpPx(124)).coerceAtLeast(statusBarH + dpPx(16))
        }
        root.addView(controlBar, barLp)

        val params = WindowManager.LayoutParams(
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
            wm.addView(root, params)
            cropOverlayRoot = root
            root.requestFocus()
            root.post {
                updateControlBarStateAndPosition()
                applyGestureExclusion(root, screenW, screenH)
            }
            onStateChanged()
        }.onFailure {
            onStateChanged()
        }
    }

    fun dismissCropSelector(notifyState: Boolean) {
        val view = cropOverlayRoot ?: return
        cropOverlayRoot = null
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
        if (notifyState) {
            mainHandler.post { onStateChanged() }
        }
    }

    /**
     * 録画領域の外側に十分な余白がある場合のみ、枠外に極小の録画停止ピルを配置する。
     * 録画領域（OpenGLクロップ）の外側に置かれるため、録画された動画には一切映り込まない。
     * 全画面録画など枠外余白が無い場合は何も表示せず、ステータスバー2回タップ／通知で停止させる。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachOutsideCropPillIfRoom(cropRect: Rect, screenW: Int, screenH: Int) {
        dismissRecordingPill()
        val wm = service.getSystemService(WindowManager::class.java) ?: return

        val statusBarH = resolveStatusBarHeightPx()
        val navBarH = resolveNavBarHeightPx()
        val pillH = dpPx(42)
        val margin = dpPx(10)
        val minBand = pillH + margin * 2

        val spaceBelow = screenH - cropRect.bottom - navBarH
        val spaceAbove = cropRect.top - statusBarH

        val (bandMinY, bandMaxY, initialY) = when {
            spaceBelow >= minBand -> {
                val minY = cropRect.bottom + margin
                val maxY = (screenH - navBarH - pillH - margin).coerceAtLeast(minY)
                Triple(minY, maxY, minY)
            }
            spaceAbove >= minBand -> {
                val minY = statusBarH + margin
                val maxY = (cropRect.top - pillH - margin).coerceAtLeast(minY)
                Triple(minY, maxY, maxY)
            }
            else -> {
                // 全画面または上下の枠外余白が不十分 → 映像への映り込みを避けるためUIを出さない
                return
            }
        }

        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xE818181B.toInt())
                cornerRadius = dpFloat(21f)
                setStroke(dpPx(1).coerceAtLeast(1), 0x66E11D48)
            }
            setPadding(dpPx(12), dpPx(6), dpPx(8), dpPx(6))
            elevation = dpFloat(6f)
        }

        val dot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_RECORD_RED)
            }
            layoutParams = LinearLayout.LayoutParams(dpPx(9), dpPx(9)).apply {
                marginEnd = dpPx(7)
            }
        }
        pillDotView = dot
        pill.addView(dot)

        val timer = TextView(service).apply {
            text = "00:00"
            textSize = 13f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpPx(10)
            }
        }
        pillTimerText = timer
        pill.addView(timer)

        val stopBtn = TextView(service).apply {
            text = "■ 停止"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = GradientDrawable().apply {
                setColor(COLOR_RECORD_RED)
                cornerRadius = dpFloat(14f)
            }
            setPadding(dpPx(11), dpPx(5), dpPx(11), dpPx(5))
            setOnClickListener {
                runCatching { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
                dismissRecordingPill()
                FocusVideoRecordService.requestStop(
                    service,
                    "画面録画を停止して保存しました"
                )
            }
        }
        pill.addView(stopBtn)

        val pillParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenW - dpPx(150)) / 2).coerceAtLeast(dpPx(12))
            y = initialY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        // ピルの余白部分をドラッグすると、録画枠外の安全帯の中で自由に位置を動かせる
        var dragStartX = 0f
        var dragStartY = 0f
        var origX = 0
        var origY = 0
        pill.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    dragStartY = event.rawY
                    origX = pillParams.x
                    origY = pillParams.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (screenW - v.width - dpPx(8)).coerceAtLeast(dpPx(8))
                    pillParams.x = (origX + (event.rawX - dragStartX).roundToInt()).coerceIn(dpPx(8), maxX)
                    pillParams.y = (origY + (event.rawY - dragStartY).roundToInt()).coerceIn(bandMinY, bandMaxY)
                    runCatching { wm.updateViewLayout(v, pillParams) }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(pill, pillParams)
            recordingPillView = pill
            recordingPillParams = pillParams
            pillAttachedAtMs = System.currentTimeMillis()
            pillSawRecordingActive = FocusVideoRecordService.isRecording
            mainHandler.removeCallbacks(pillTicker)
            mainHandler.postDelayed(pillTicker, PILL_POLL_MS)
        }
    }

    fun dismissRecordingPill() {
        mainHandler.removeCallbacks(pillTicker)
        val view = recordingPillView ?: return
        recordingPillView = null
        recordingPillParams = null
        pillTimerText = null
        pillDotView = null
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
    }

    fun showPostRecordPromptOverlay(filePath: String, displayLabel: String) {
        dismissPostRecordPrompt()
        val file = File(filePath)
        if (!file.exists()) return
        val wm = service.getSystemService(WindowManager::class.java) ?: return

        val sizeMb = file.length().toDouble() / (1024.0 * 1024.0)
        val sizeText = if (sizeMb >= 1.0) {
            String.format(Locale.US, "%.1f MB", sizeMb)
        } else {
            String.format(Locale.US, "%.0f KB", file.length().toDouble() / 1024.0)
        }

        val backdrop = object : FrameLayout(service) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissPostRecordPrompt()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.argb(165, 7, 10, 18))
            isFocusableInTouchMode = true
            setOnClickListener { dismissPostRecordPrompt() }
        }

        val cardWidth = (service.resources.displayMetrics.widthPixels * 0.90f).toInt().coerceAtMost(dpPx(380))
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpFloat(22f)
                setColor(Color.parseColor("#141926"))
                setStroke(dpPx(1), Color.parseColor("#2E3B59"))
            }
            setPadding(dpPx(20), dpPx(20), dpPx(20), dpPx(16))
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                cardWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        card.addView(TextView(service).apply {
            text = "RECORDING SAVED"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.1f
        })
        card.addView(TextView(service).apply {
            text = "録画が完了しました"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dpPx(4), 0, dpPx(6))
        })

        val infoBox = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dpFloat(12f)
                setColor(Color.parseColor("#0D121D"))
                setStroke(dpPx(1), Color.parseColor("#232D45"))
            }
            setPadding(dpPx(12), dpPx(10), dpPx(12), dpPx(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpPx(4)
                bottomMargin = dpPx(12)
            }
        }
        infoBox.addView(TextView(service).apply {
            text = file.name
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        infoBox.addView(TextView(service).apply {
            text = if (displayLabel.isNotBlank()) "$sizeText  •  $displayLabel" else sizeText
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            setPadding(0, dpPx(2), 0, 0)
        })
        card.addView(infoBox)

        card.addView(TextView(service).apply {
            text = "エクスプローラーで開いて、尺の切り取りやアスペクト比の調整を行いますか？"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            setLineSpacing(dpFloat(3f), 1f)
            setPadding(0, 0, 0, dpPx(14))
        })

        fun addBtn(label: String, bg: Int, stroke: Int, fg: Int, topDp: Int, action: () -> Unit) {
            card.addView(TextView(service).apply {
                text = label
                setTextColor(fg)
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = dpFloat(14f)
                    setColor(bg)
                    setStroke(dpPx(1), stroke)
                }
                setPadding(dpPx(12), dpPx(12), dpPx(12), dpPx(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpPx(topDp) }
                setOnClickListener { action() }
            })
        }

        addBtn(
            "✂️ 編集する（エクスプローラーを開く）",
            Color.parseColor("#2563EB"),
            Color.parseColor("#60A5FA"),
            Color.WHITE,
            0
        ) {
            dismissPostRecordPrompt()
            runCatching {
                val intent = StorageExplorerActivity.createIntent(
                    context = service,
                    initialFilePath = file.absolutePath,
                    autoOpenEditor = true
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                service.startActivity(intent)
            }
        }

        addBtn(
            "✨ このまま Gemini へ送る",
            Color.parseColor("#1E293B"),
            Color.parseColor("#38BDF8"),
            Color.parseColor("#E0F2FE"),
            10
        ) {
            dismissPostRecordPrompt()
            GeminiVideoShareHelper.shareToGemini(service, file)
        }

        addBtn(
            "編集せずそのまま終了",
            Color.TRANSPARENT,
            Color.parseColor("#334155"),
            Color.parseColor("#94A3B8"),
            10
        ) {
            dismissPostRecordPrompt()
        }

        backdrop.addView(card)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        runCatching {
            wm.addView(backdrop, params)
            postRecordPromptView = backdrop
            backdrop.requestFocus()
        }
    }

    fun dismissPostRecordPrompt() {
        val view = postRecordPromptView ?: return
        postRecordPromptView = null
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
    }

    private fun applyGestureExclusion(view: View, screenW: Int, screenH: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android の戻るジェスチャーと競合しにくいよう、中央寄りの左右端帯をシステムジェスチャー除外に登録
            val bandW = dpPx(28)
            val centerY = screenH / 2
            val halfBandH = dpPx(96)
            val top = (centerY - halfBandH).coerceAtLeast(0)
            val bottom = (centerY + halfBandH).coerceAtMost(screenH)
            view.systemGestureExclusionRects = listOf(
                Rect(0, top, bandW, bottom),
                Rect((screenW - bandW).coerceAtLeast(0), top, screenW, bottom)
            )
        }
    }

    private fun resolveRealScreenMetrics(wm: WindowManager): Triple<Int, Int, Int> {
        val dpi = service.resources.displayMetrics.densityDpi
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return Triple(bounds.width(), bounds.height(), dpi)
            }
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay?.getRealMetrics(dm)
        val w = if (dm.widthPixels > 0) dm.widthPixels else service.resources.displayMetrics.widthPixels
        val h = if (dm.heightPixels > 0) dm.heightPixels else service.resources.displayMetrics.heightPixels
        return Triple(w, h, dpi)
    }

    private fun resolveStatusBarHeightPx(): Int {
        val res = service.resources
        val resId = res.getIdentifier("status_bar_height", "dimen", "android")
        val raw = if (resId > 0) res.getDimensionPixelSize(resId) else 0
        return if (raw > 0) raw.coerceIn(dpPx(24), dpPx(64)) else dpPx(32)
    }

    private fun resolveNavBarHeightPx(): Int {
        val res = service.resources
        val resId = res.getIdentifier("navigation_bar_height", "dimen", "android")
        val raw = if (resId > 0) res.getDimensionPixelSize(resId) else 0
        return if (raw > 0) raw.coerceIn(dpPx(16), dpPx(72)) else dpPx(28)
    }

    private fun dpFloat(dp: Float): Float = dp * service.resources.displayMetrics.density

    private fun dpPx(dp: Int): Int = (dp * service.resources.displayMetrics.density).toInt()

    /**
     * 4辺・4隅をドラッグして録画範囲をリサイズできるカスタム選択枠ビュー。
     */
    private class CropSelectionView(
        context: Context,
        private val cropRect: RectF,
        private val screenW: Int,
        private val screenH: Int,
        private val minSizePx: Float,
        private val hitSlopPx: Float,
        private val onRectChanged: () -> Unit
    ) : View(context) {

        private val density = context.resources.displayMetrics.density
        private val maskPaint = Paint().apply {
            color = COLOR_MASK
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_FRAME
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }
        private val innerHairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xAAFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4.2f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x44FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }

        private var dragMode = DragMode.NONE
        private var lastX = 0f
        private var lastY = 0f

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val l = cropRect.left
            val t = cropRect.top
            val r = cropRect.right
            val b = cropRect.bottom

            // 選択枠の外側を暗くマスク
            if (t > 0f) canvas.drawRect(0f, 0f, width.toFloat(), t, maskPaint)
            if (b < height) canvas.drawRect(0f, b, width.toFloat(), height.toFloat(), maskPaint)
            if (l > 0f) canvas.drawRect(0f, t, l, b, maskPaint)
            if (r < width) canvas.drawRect(r, t, width.toFloat(), b, maskPaint)

            // ドラッグ中のみ3分割ガイド線を表示
            if (dragMode != DragMode.NONE) {
                val thirdW = (r - l) / 3f
                val thirdH = (b - t) / 3f
                canvas.drawLine(l + thirdW, t, l + thirdW, b, gridPaint)
                canvas.drawLine(l + thirdW * 2f, t, l + thirdW * 2f, b, gridPaint)
                canvas.drawLine(l, t + thirdH, r, t + thirdH, gridPaint)
                canvas.drawLine(l, t + thirdH * 2f, r, t + thirdH * 2f, gridPaint)
            }

            // メイン枠線（画面端に重なっても視認できるよう内側にオフセット）
            val inset = borderPaint.strokeWidth / 2f
            canvas.drawRect(l + inset, t + inset, r - inset, b - inset, borderPaint)
            canvas.drawRect(l + inset * 2.2f, t + inset * 2.2f, r - inset * 2.2f, b - inset * 2.2f, innerHairlinePaint)

            // 4隅のL字ハンドル
            val cornerLen = (22f * density).coerceAtMost((r - l) * 0.25f).coerceAtMost((b - t) * 0.25f)
            val hOff = 3.5f * density
            // Top-Left
            canvas.drawLine(l + hOff, t + hOff, l + hOff + cornerLen, t + hOff, handlePaint)
            canvas.drawLine(l + hOff, t + hOff, l + hOff, t + hOff + cornerLen, handlePaint)
            // Top-Right
            canvas.drawLine(r - hOff, t + hOff, r - hOff - cornerLen, t + hOff, handlePaint)
            canvas.drawLine(r - hOff, t + hOff, r - hOff, t + hOff + cornerLen, handlePaint)
            // Bottom-Left
            canvas.drawLine(l + hOff, b - hOff, l + hOff + cornerLen, b - hOff, handlePaint)
            canvas.drawLine(l + hOff, b - hOff, l + hOff, b - hOff - cornerLen, handlePaint)
            // Bottom-Right
            canvas.drawLine(r - hOff, b - hOff, r - hOff - cornerLen, b - hOff, handlePaint)
            canvas.drawLine(r - hOff, b - hOff, r - hOff, b - hOff - cornerLen, handlePaint)

            // 4辺中央のグリップバー
            val edgeLen = (28f * density).coerceAtMost((r - l) * 0.25f)
            val edgeLenV = (28f * density).coerceAtMost((b - t) * 0.25f)
            val midX = (l + r) / 2f
            val midY = (t + b) / 2f
            canvas.drawLine(midX - edgeLen / 2f, t + hOff, midX + edgeLen / 2f, t + hOff, handlePaint)
            canvas.drawLine(midX - edgeLen / 2f, b - hOff, midX + edgeLen / 2f, b - hOff, handlePaint)
            canvas.drawLine(l + hOff, midY - edgeLenV / 2f, l + hOff, midY + edgeLenV / 2f, handlePaint)
            canvas.drawLine(r - hOff, midY - edgeLenV / 2f, r - hOff, midY + edgeLenV / 2f, handlePaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    dragMode = detectDragMode(event.x, event.y)
                    invalidate()
                    return dragMode != DragMode.NONE
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragMode == DragMode.NONE) return false
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    applyDrag(dx, dy)
                    invalidate()
                    onRectChanged()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragMode = DragMode.NONE
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun detectDragMode(x: Float, y: Float): DragMode {
            val l = cropRect.left
            val t = cropRect.top
            val r = cropRect.right
            val b = cropRect.bottom

            val nearLeft = abs(x - l) <= hitSlopPx
            val nearRight = abs(x - r) <= hitSlopPx
            val nearTop = abs(y - t) <= hitSlopPx
            val nearBottom = abs(y - b) <= hitSlopPx
            val inX = x in (l - hitSlopPx)..(r + hitSlopPx)
            val inY = y in (t - hitSlopPx)..(b + hitSlopPx)

            return when {
                nearLeft && nearTop -> DragMode.TOP_LEFT
                nearRight && nearTop -> DragMode.TOP_RIGHT
                nearLeft && nearBottom -> DragMode.BOTTOM_LEFT
                nearRight && nearBottom -> DragMode.BOTTOM_RIGHT
                nearLeft && inY -> DragMode.LEFT
                nearRight && inY -> DragMode.RIGHT
                nearTop && inX -> DragMode.TOP
                nearBottom && inX -> DragMode.BOTTOM
                x in l..r && y in t..b -> DragMode.MOVE
                else -> DragMode.NONE
            }
        }

        private fun applyDrag(dx: Float, dy: Float) {
            val maxW = screenW.toFloat()
            val maxH = screenH.toFloat()
            when (dragMode) {
                DragMode.MOVE -> {
                    val w = cropRect.width()
                    val h = cropRect.height()
                    val newL = (cropRect.left + dx).coerceIn(0f, (maxW - w).coerceAtLeast(0f))
                    val newT = (cropRect.top + dy).coerceIn(0f, (maxH - h).coerceAtLeast(0f))
                    cropRect.set(newL, newT, newL + w, newT + h)
                }
                DragMode.LEFT -> {
                    cropRect.left = (cropRect.left + dx).coerceIn(0f, cropRect.right - minSizePx)
                }
                DragMode.RIGHT -> {
                    cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minSizePx, maxW)
                }
                DragMode.TOP -> {
                    cropRect.top = (cropRect.top + dy).coerceIn(0f, cropRect.bottom - minSizePx)
                }
                DragMode.BOTTOM -> {
                    cropRect.bottom = (cropRect.bottom + dy).coerceIn(cropRect.top + minSizePx, maxH)
                }
                DragMode.TOP_LEFT -> {
                    cropRect.left = (cropRect.left + dx).coerceIn(0f, cropRect.right - minSizePx)
                    cropRect.top = (cropRect.top + dy).coerceIn(0f, cropRect.bottom - minSizePx)
                }
                DragMode.TOP_RIGHT -> {
                    cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minSizePx, maxW)
                    cropRect.top = (cropRect.top + dy).coerceIn(0f, cropRect.bottom - minSizePx)
                }
                DragMode.BOTTOM_LEFT -> {
                    cropRect.left = (cropRect.left + dx).coerceIn(0f, cropRect.right - minSizePx)
                    cropRect.bottom = (cropRect.bottom + dy).coerceIn(cropRect.top + minSizePx, maxH)
                }
                DragMode.BOTTOM_RIGHT -> {
                    cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minSizePx, maxW)
                    cropRect.bottom = (cropRect.bottom + dy).coerceIn(cropRect.top + minSizePx, maxH)
                }
                DragMode.NONE -> Unit
            }
        }
    }
}
