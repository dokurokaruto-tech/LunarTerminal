package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.accessibilityservice.AccessibilityService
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
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 画面端のダブルタップクイックメニューから起動する、
 * 他アプリ上でも使える一時的な TinyASR 音声入力オーバーレイ。
 *
 * - FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL で表示するため、録音開始前・録音中を問わず
 *   背後で開いている任意アプリの入力欄をタップしてフォーカスできる。
 * - 「他アプリの入力欄へリアルタイム反映」がオンの場合、フォーカス中の入力欄へ
 *   喋った内容をリアルタイムで直接流し込み、確定時にクラウドAI校正（オン時）で自然な日本語へ上書き仕上げする。
 * - WebView 等でリアルタイム ACTION_SET_TEXT が効かない入力欄は、オーバーレイ上でリアルタイム表示し、
 *   確定時に ACTION_FOCUS + ACTION_PASTE → クリップボードの順で確実に反映する。
 */
internal class StatusBarVoiceInputOverlay(
    private val service: AccessibilityService,
    private val mainHandler: Handler,
    private val onStateChanged: () -> Unit
) {
    companion object {
        private const val COLOR_CARD_BG = 0xF518181B.toInt()
        private const val COLOR_CARD_BORDER = 0xFF3A3A44.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFFA1A1AA.toInt()
        private const val COLOR_RECORD_RED = 0xFFFF3B30.toInt()
        private const val COLOR_DONE_BG = 0xFF2563EB.toInt()
        private const val COLOR_COPY_BG = 0xFF334155.toInt()
        private const val COLOR_CANCEL_BG = 0xFF2C2C32.toInt()
        private const val COLOR_CHIP_ON_BG = 0xFF1E3A5F.toInt()
        private const val COLOR_CHIP_ON_TEXT = 0xFF7DD3FC.toInt()
        private const val COLOR_CHIP_OFF_BG = 0xFF27272A.toInt()
        private const val COLOR_CHIP_OFF_TEXT = 0xFFA1A1AA.toInt()
        private const val POST_DISMISS_INSERT_DELAY_MS = 120L
        private const val LIVE_STREAM_THROTTLE_MS = 110L
    }

    private val styleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlayView: View? = null
    private var activeSession: VoiceInputSession? = null
    private var forceClipboardOnFinish = false

    // リアルタイム入力用セッション状態
    private var liveTargetKey: String? = null
    private var liveBaseText: String = ""
    private var lastLiveInjectedText: String = ""
    private var lastWrittenFullText: String = ""
    private var lastLiveStreamAtMs: Long = 0L
    private var liveInjectedAny: Boolean = false

    fun isVisible(): Boolean = overlayView != null

    fun destroy() {
        cancelAndDismiss()
    }

    fun startVoiceInput() {
        if (overlayView != null) {
            // 既に録音中なら停止して確定
            activeSession?.stopAndFinish()
            return
        }

        if (ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(
                service.applicationContext,
                "マイク権限が未許可です。LunarTerminal の設定からマイク権限を許可してください。",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (!TinyAsrNative.isLibraryAvailable()) {
            Toast.makeText(
                service.applicationContext,
                "TinyASR ネイティブエンジンが未組込です。最新ビルド APK をインストールしてください。",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (!TinyAsrModelManager.isReadyForRecognition(service)) {
            Toast.makeText(
                service.applicationContext,
                "音声モデルが未導入です。LunarTerminal の「総合設定 → AI・モデル → 音声入力モデル」から取得してください。",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        showRecordingPanel()
    }

    private fun resetLiveStreamState() {
        liveTargetKey = null
        liveBaseText = ""
        lastLiveInjectedText = ""
        lastWrittenFullText = ""
        lastLiveStreamAtMs = 0L
        liveInjectedAny = false
    }

    private fun showRecordingPanel() {
        val wm = service.getSystemService(WindowManager::class.java) ?: return
        forceClipboardOnFinish = false
        resetLiveStreamState()

        val initialSettings = TinyAsrModelManager.loadSettings(service)
        var cloudProofreadEnabled = initialSettings.quickMenuCloudProofread
        var liveStreamEnabled = initialSettings.quickMenuLiveStreamInput

        val dotView = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_RECORD_RED)
            }
            layoutParams = LinearLayout.LayoutParams(dpPx(10), dpPx(10)).apply {
                marginEnd = dpPx(8)
            }
        }

        val statusLabel = TextView(service).apply {
            text = "TinyASR 音声入力 · 準備中…"
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val levelMeter = View(service).apply {
            background = GradientDrawable().apply {
                setColor(COLOR_RECORD_RED)
                cornerRadius = dpFloat(3f)
            }
            layoutParams = LinearLayout.LayoutParams(dpPx(36), dpPx(5))
            scaleX = 0.15f
        }

        val headerRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(dotView)
            addView(statusLabel)
            addView(levelMeter)
        }

        // オンオフ即切替チップ（リアルタイム入力 / クラウドAI校正）
        fun styleChip(view: TextView, on: Boolean, textOn: String, textOff: String) {
            view.text = if (on) textOn else textOff
            view.setTextColor(if (on) COLOR_CHIP_ON_TEXT else COLOR_CHIP_OFF_TEXT)
            view.background = GradientDrawable().apply {
                setColor(if (on) COLOR_CHIP_ON_BG else COLOR_CHIP_OFF_BG)
                cornerRadius = dpFloat(10f)
            }
        }

        val liveChip = TextView(service).apply {
            textSize = 11f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(dpPx(9), dpPx(4), dpPx(9), dpPx(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpPx(6)
            }
            styleChip(this, liveStreamEnabled, "⚡ リアルタイム入力: ON", "⚡ リアルタイム入力: OFF")
            setOnClickListener {
                liveStreamEnabled = !liveStreamEnabled
                TinyAsrModelManager.setQuickMenuLiveStreamInput(service, liveStreamEnabled)
                styleChip(this, liveStreamEnabled, "⚡ リアルタイム入力: ON", "⚡ リアルタイム入力: OFF")
            }
        }

        val proofreadChip = TextView(service).apply {
            textSize = 11f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(dpPx(9), dpPx(4), dpPx(9), dpPx(4))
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

        val chipRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpPx(8)
            }
            addView(liveChip)
            addView(proofreadChip)
        }

        val previewText = TextView(service).apply {
            text = "入力枠をタップしたまま話しかけてください…"
            textSize = 15f
            setTextColor(COLOR_TEXT_PRIMARY)
            maxLines = 4
            setPadding(0, dpPx(10), 0, dpPx(12))
        }

        lateinit var copyBtn: TextView
        lateinit var doneBtn: TextView

        val cancelBtn = TextView(service).apply {
            text = "キャンセル"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_CANCEL_BG)
                cornerRadius = dpFloat(12f)
            }
            setPadding(dpPx(8), dpPx(10), dpPx(8), dpPx(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpPx(6)
            }
            setOnClickListener { cancelAndDismiss() }
        }

        copyBtn = TextView(service).apply {
            text = "コピー"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_COPY_BG)
                cornerRadius = dpFloat(12f)
            }
            setPadding(dpPx(8), dpPx(10), dpPx(8), dpPx(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpPx(6)
            }
            setOnClickListener {
                forceClipboardOnFinish = true
                text = "確定中…"
                isEnabled = false
                doneBtn.isEnabled = false
                activeSession?.stopAndFinish()
            }
        }

        doneBtn = TextView(service).apply {
            text = "確定して入力"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_DONE_BG)
                cornerRadius = dpFloat(12f)
            }
            setPadding(dpPx(8), dpPx(10), dpPx(8), dpPx(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f)
            setOnClickListener {
                forceClipboardOnFinish = false
                text = "確定中…"
                isEnabled = false
                copyBtn.isEnabled = false
                activeSession?.stopAndFinish()
            }
        }

        val btnRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelBtn)
            addView(copyBtn)
            addView(doneBtn)
        }

        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_CARD_BG)
                cornerRadius = dpFloat(20f)
                setStroke(dpPx(1).coerceAtLeast(1), COLOR_CARD_BORDER)
            }
            setPadding(dpPx(16), dpPx(14), dpPx(16), dpPx(14))
            addView(headerRow)
            addView(chipRow)
            addView(previewText)
            addView(btnRow)
        }

        val maxCardWidth = dpPx(356)
        val screenWidth = service.resources.displayMetrics.widthPixels
        val cardWidth = (screenWidth - dpPx(24)).coerceAtMost(maxCardWidth)

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = resolveStatusBarHeightPx() + dpPx(14)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val attached = runCatching {
            wm.addView(card, params)
            overlayView = card
            onStateChanged()
            true
        }.getOrDefault(false)

        if (!attached) {
            onStateChanged()
            return
        }

        val session = VoiceInputSession(
            context = service.applicationContext,
            useMicrophoneForegroundService = true,
            callbacks = object : VoiceInputSession.Callbacks {
                override fun onStatusChanged(status: String) {
                    statusLabel.text = "TinyASR · $status"
                }

                override fun onAudioLevel(level: Float) {
                    levelMeter.scaleX = (0.15f + level * 0.85f).coerceIn(0.15f, 1.0f)
                }

                override fun onPartialText(text: String) {
                    if (text.isNotBlank()) {
                        previewText.text = text
                        val currentSettings = TinyAsrModelManager.loadSettings(service)
                        if (liveStreamEnabled &&
                            !forceClipboardOnFinish &&
                            currentSettings.quickMenuInsertMode == TinyAsrModelManager.QuickMenuInsertMode.DIRECT_OR_CLIPBOARD
                        ) {
                            val now = SystemClock.uptimeMillis()
                            if (now - lastLiveStreamAtMs >= LIVE_STREAM_THROTTLE_MS) {
                                lastLiveStreamAtMs = now
                                if (tryLiveStreamIntoFocusedEditable(text)) {
                                    statusLabel.text = "TinyASR · リアルタイム入力中"
                                }
                            }
                        }
                    }
                }

                override fun onAutoStopTriggered(reason: String) {
                    statusLabel.text = "TinyASR · 確定中…"
                    doneBtn.text = "確定中…"
                    doneBtn.isEnabled = false
                    copyBtn.isEnabled = false
                }

                override fun onFinalText(text: String) {
                    val copyOnlyRequested = forceClipboardOnFinish
                    activeSession = null
                    if (text.isBlank()) {
                        restoreLiveFieldIfNeeded()
                        dismissOverlayOnly()
                        Toast.makeText(service.applicationContext, "音声が認識されませんでした", Toast.LENGTH_SHORT).show()
                        return
                    }

                    val settings = TinyAsrModelManager.loadSettings(service)
                    val usePersonality = settings.personalityApplyToQuickMenu &&
                        settings.personalityMode != TinyAsrModelManager.PersonalityMode.OFF

                    if (usePersonality) {
                        if (settings.personalityMode == TinyAsrModelManager.PersonalityMode.RULE) {
                            val styled = TinyAsrPersonalityStylist.applyRuleStyle(text, settings)
                            finishAndDeliver(styled, copyOnlyRequested)
                        } else {
                            statusLabel.text = "TinyASR · 口調を整形中…"
                            styleScope.launch {
                                val styled = withContext(Dispatchers.IO) {
                                    TinyAsrPersonalityStylist.styleForDelivery(
                                        context = service.applicationContext,
                                        rawText = text,
                                        settings = settings,
                                        isQuickMenu = true
                                    )
                                }
                                finishAndDeliver(styled, copyOnlyRequested)
                            }
                        }
                    } else if (cloudProofreadEnabled) {
                        statusLabel.text = "TinyASR · クラウドAIで校正中…"
                        styleScope.launch {
                            val (corrected, _, _) = withContext(Dispatchers.IO) {
                                TinyAsrPersonalityStylist.proofreadAsrText(
                                    context = service.applicationContext,
                                    rawText = text,
                                    settings = settings
                                )
                            }
                            val finalOut = corrected?.takeIf { it.isNotBlank() } ?: text
                            finishAndDeliver(finalOut, copyOnlyRequested)
                        }
                    } else {
                        finishAndDeliver(text, copyOnlyRequested)
                    }
                }

                override fun onError(message: String) {
                    activeSession = null
                    restoreLiveFieldIfNeeded()
                    dismissOverlayOnly()
                    Toast.makeText(service.applicationContext, message, Toast.LENGTH_LONG).show()
                }
            }
        )
        activeSession = session
        session.start()
    }

    private fun finishAndDeliver(finalText: String, copyOnlyRequested: Boolean) {
        val wasLiveInjected = liveInjectedAny
        val mode = TinyAsrModelManager.loadSettings(service).quickMenuInsertMode

        if (wasLiveInjected && !copyOnlyRequested && mode == TinyAsrModelManager.QuickMenuInsertMode.DIRECT_OR_CLIPBOARD) {
            val updated = tryFinalizeLiveField(finalText)
            dismissOverlayOnly()
            if (updated) {
                Toast.makeText(service.applicationContext, "音声テキストを確定しました", Toast.LENGTH_SHORT).show()
                return
            }
            // 途中で入力枠からフォーカスが外れていた場合は通常配送へフォールバック
            mainHandler.postDelayed({
                deliverRecognizedText(finalText, forceClipboardOnly = false)
            }, POST_DISMISS_INSERT_DELAY_MS)
            return
        }

        if (wasLiveInjected && copyOnlyRequested) {
            // 「コピー」を押した場合はリアルタイム反映分を元に戻してからクリップボードへコピー
            restoreLiveFieldIfNeeded()
        }

        dismissOverlayOnly()
        mainHandler.postDelayed({
            deliverRecognizedText(finalText, forceClipboardOnly = copyOnlyRequested)
        }, POST_DISMISS_INSERT_DELAY_MS)
    }

    private fun cancelAndDismiss() {
        forceClipboardOnFinish = false
        activeSession?.cancel()
        activeSession = null
        restoreLiveFieldIfNeeded()
        dismissOverlayOnly()
    }

    private fun dismissOverlayOnly() {
        val v = overlayView ?: return
        overlayView = null
        resetLiveStreamState()
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(v)
        }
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
                    // 複数行折り返し等で座標が微変化した場合の二重追記を防ぐ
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

                // 1) 標準 EditText 向け: ACTION_SET_TEXT（カーソル末尾追記）
                val cleanExisting = readCleanExistingText(target)
                val merged = if (cleanExisting.isEmpty()) text else "$cleanExisting$text"
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    moveCursorToEnd(target, merged.length)
                    return true
                }

                // 2) WebView (Chrome / Brave 等) や独自エディタ向けフォールバック:
                //    フォーカス再取得 + クリップボード設定 + ACTION_PASTE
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
