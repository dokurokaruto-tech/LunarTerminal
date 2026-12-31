package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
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
 * ステータスバーのダブルタップクイックメニューから起動する、
 * 他アプリ上でも使える一時的な TinyASR 音声入力オーバーレイ。
 *
 * - FLAG_NOT_FOCUSABLE で表示するため、背後で開いているアプリのテキスト入力欄のフォーカスを奪わない。
 * - Android 11〜15 のバックグラウンド録音ミュート回避のため、microphone 型 Foreground Service を併用する。
 * - 認識終了またはキャンセルと同時にオーバーレイを即座に破棄し、120ms 後にフォーカス復帰を確認してから入力する。
 * - 確定テキストは ACTION_SET_TEXT → WebView/特殊エディタ向け ACTION_FOCUS + ACTION_PASTE → クリップボードの順でフォールバックする。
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
        private const val POST_DISMISS_INSERT_DELAY_MS = 120L
    }

    private val styleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlayView: View? = null
    private var activeSession: VoiceInputSession? = null
    private var forceClipboardOnFinish = false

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

    private fun showRecordingPanel() {
        val wm = service.getSystemService(WindowManager::class.java) ?: return
        forceClipboardOnFinish = false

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

        val previewText = TextView(service).apply {
            text = "話しかけてください…"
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
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.95f).apply {
                marginEnd = dpPx(6)
            }
            setOnClickListener { cancelAndDismiss() }
        }

        copyBtn = TextView(service).apply {
            text = "コピー"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(COLOR_COPY_BG)
                cornerRadius = dpFloat(12f)
            }
            setPadding(dpPx(8), dpPx(10), dpPx(8), dpPx(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f).apply {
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
            text = "完了して入力"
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
                        dismissOverlayOnly()
                        Toast.makeText(service.applicationContext, "音声が認識されませんでした", Toast.LENGTH_SHORT).show()
                        return
                    }
                    val settings = TinyAsrModelManager.loadSettings(service)
                    if (settings.personalityApplyToQuickMenu &&
                        settings.personalityMode != TinyAsrModelManager.PersonalityMode.OFF
                    ) {
                        if (settings.personalityMode == TinyAsrModelManager.PersonalityMode.RULE) {
                            val styled = TinyAsrPersonalityStylist.applyRuleStyle(text, settings)
                            dismissOverlayOnly()
                            mainHandler.postDelayed({
                                deliverRecognizedText(styled, forceClipboardOnly = copyOnlyRequested)
                            }, POST_DISMISS_INSERT_DELAY_MS)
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
                                dismissOverlayOnly()
                                mainHandler.postDelayed({
                                    deliverRecognizedText(styled, forceClipboardOnly = copyOnlyRequested)
                                }, POST_DISMISS_INSERT_DELAY_MS)
                            }
                        }
                    } else {
                        dismissOverlayOnly()
                        mainHandler.postDelayed({
                            deliverRecognizedText(text, forceClipboardOnly = copyOnlyRequested)
                        }, POST_DISMISS_INSERT_DELAY_MS)
                    }
                }

                override fun onError(message: String) {
                    activeSession = null
                    dismissOverlayOnly()
                    Toast.makeText(service.applicationContext, message, Toast.LENGTH_LONG).show()
                }
            }
        )
        activeSession = session
        session.start()
    }

    private fun cancelAndDismiss() {
        forceClipboardOnFinish = false
        activeSession?.cancel()
        activeSession = null
        dismissOverlayOnly()
    }

    private fun dismissOverlayOnly() {
        val v = overlayView ?: return
        overlayView = null
        runCatching {
            service.getSystemService(WindowManager::class.java)?.removeViewImmediate(v)
        }
        mainHandler.post { onStateChanged() }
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
                val existing = target.text?.toString().orEmpty()
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    target.hintText?.toString().orEmpty()
                } else {
                    ""
                }
                val cleanExisting = if (existing == hint) "" else existing
                val merged = if (cleanExisting.isEmpty()) text else "$cleanExisting$text"
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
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
