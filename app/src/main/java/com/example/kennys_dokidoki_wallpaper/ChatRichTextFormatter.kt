package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.ClickableSpan
import android.view.View
import android.widget.TextView
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import android.text.style.UpdateAppearance

/**
 * Formats AI character chat text with role-based colors, typography, inner-thought bars,
 * heart/emotion highlights, and lightweight markup (**bold/emphasis**, ~whisper~, ==marker==).
 */
/**
 * Lightweight on-device diagnostic logger & cross-component gesture suppression coordinator
 * shared between ChatOverlayActivity and MyWallpaperService.
 */
object GestureDebugLog {
    private const val MAX_LINES = 160
    private const val LOG_FILE_NAME = "gesture_debug.log"
    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES + 8)
    private val timeFmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    @Volatile
    var isChatForeground: Boolean = false

    @Volatile
    var suppressWallpaperGesturesUntilMs: Long = 0L

    fun extendWallpaperGestureSuppression(windowMs: Long) {
        val target = android.os.SystemClock.uptimeMillis() + windowMs
        if (target > suppressWallpaperGesturesUntilMs) {
            suppressWallpaperGesturesUntilMs = target
        }
    }

    fun clearWallpaperGestureSuppression() {
        suppressWallpaperGesturesUntilMs = 0L
    }

    fun remainingSuppressionMs(): Long {
        return (suppressWallpaperGesturesUntilMs - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L)
    }

    fun isWallpaperGestureBlockedAction(action: String): Boolean {
        return action == "NEXT_IMAGE" || action == "NEXT_SET" || action.startsWith("SPECIFIC_SET:")
    }

    fun log(context: Context?, tag: String, message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(java.util.Date()) }
        val entry = "$ts [$tag] $message"
        var snapshotForDisk: List<String>? = null
        synchronized(lock) {
            lines.addLast(entry)
            while (lines.size > MAX_LINES) {
                lines.removeFirst()
            }
            if (context != null) {
                snapshotForDisk = lines.toList()
            }
        }
        val ctx = context?.applicationContext ?: return
        val dump = snapshotForDisk ?: return
        try {
            val file = java.io.File(ctx.filesDir, LOG_FILE_NAME)
            file.writeText(dump.joinToString("\n"))
        } catch (_: Throwable) {}
    }

    fun dump(context: Context): String {
        synchronized(lock) {
            if (lines.isNotEmpty()) {
                return lines.joinToString("\n")
            }
        }
        return try {
            val file = java.io.File(context.applicationContext.filesDir, LOG_FILE_NAME)
            if (file.exists()) file.readText() else ""
        } catch (_: Throwable) {
            ""
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            lines.clear()
        }
        try {
            val file = java.io.File(context.applicationContext.filesDir, LOG_FILE_NAME)
            if (file.exists()) file.delete()
        } catch (_: Throwable) {}
    }
}

object ChatRichTextFormatter {

    const val PREF_PRESET_KEY = "chat_text_style_preset"
    const val PREF_MARKUP_PROMPT_KEY = "chat_rich_markup_prompt_enabled"
    const val PREF_LIGHTWEIGHT_RENDER_KEY = "chat_lightweight_render_mode"

    /** タブレット・廉価端末向けの軽量描画モード（広域ぼかし・パーティクル・高頻度再描画をカット） */
    @Volatile
    var lightweightMode: Boolean = false

    fun loadLightweightMode(context: Context): Boolean {
        val enabled = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean(PREF_LIGHTWEIGHT_RENDER_KEY, false)
        lightweightMode = enabled
        return enabled
    }

    fun isLightweightMode(context: Context): Boolean = loadLightweightMode(context)

    fun setLightweightMode(context: Context, enabled: Boolean) {
        lightweightMode = enabled
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_LIGHTWEIGHT_RENDER_KEY, enabled)
            .apply()
    }

    /** Shared 0f..1f animation phase updated by ChatOverlayActivity when an animated preset is active. */
    @Volatile
    var animationPhase: Float = 0f

    /** Active Drive-synced UI preset loaded by ChatUiPresetManager (null = built-in preset). */
    @Volatile
    var activeDrivePreset: ChatUiPresetManager.ChatUiPreset? = null

    fun loadActiveUiPreset(context: Context): ChatUiPresetManager.ChatUiPreset? {
        val preset = ChatUiPresetManager.getActivePreset(context)
        activeDrivePreset = preset
        return preset
    }

    /** Tracks tap hit counts for Pachinko frosted-glass seals; default 3 hits shatters & reveals. */
    private val sealHitCounts = mutableMapOf<String, Int>()
    const val PACHINKO_SEAL_MAX_HITS = 3

    fun effectiveSealMaxHits(): Int =
        activeDrivePreset?.effects?.sealMaxHits?.coerceIn(1, 5) ?: PACHINKO_SEAL_MAX_HITS

    fun getSealHitCount(nodeId: String?): Int = if (nodeId == null) 0 else (sealHitCounts[nodeId] ?: 0)

    fun isSealRevealed(nodeId: String?): Boolean = getSealHitCount(nodeId) >= effectiveSealMaxHits()

    fun markSealRevealed(nodeId: String) {
        sealHitCounts[nodeId] = effectiveSealMaxHits()
    }

    fun registerSealHit(nodeId: String): Int {
        val maxHits = effectiveSealMaxHits()
        val next = ((sealHitCounts[nodeId] ?: 0) + 1).coerceAtMost(maxHits)
        sealHitCounts[nodeId] = next
        return next
    }

    /** Resets all shattered/cracked seals so revisiting the image or returning from home re-applies the exact same seals. */
    fun resetAllSeals() {
        sealHitCounts.clear()
    }

    /** Marker span attached to active Pachinko frosted-glass seal ranges for reliable full-width hit-testing. */
    private class PachinkoSealMetaSpan(val nodeId: String)

    /** Result of hit-testing a touch against an active Pachinko frosted-glass seal in a TextView. */
    data class SealHitTarget(
        val nodeId: String,
        val rectInWindow: RectF
    )

    /**
     * Checks whether screen coordinates (rawX, rawY) land inside an active (unrevealed) Pachinko seal
     * within [textView] (using full bubble width + generous vertical padding so taps never miss or leak
     * to wallpaper multi-tap gestures).
     */
    fun findActiveSealAt(textView: TextView, rawX: Float, rawY: Float): SealHitTarget? {
        val spanned = textView.text as? android.text.Spanned ?: return null
        val metaSpans = spanned.getSpans(0, spanned.length, PachinkoSealMetaSpan::class.java)
        if (metaSpans.isEmpty()) return null
        val layout = textView.layout ?: return null

        val screenLoc = IntArray(2)
        textView.getLocationOnScreen(screenLoc)
        val winLoc = IntArray(2)
        textView.getLocationInWindow(winLoc)
        val density = textView.resources.displayMetrics.density
        val padY = 14f * density
        val padX = 12f * density

        for (meta in metaSpans) {
            if (isSealRevealed(meta.nodeId)) continue
            val s = spanned.getSpanStart(meta)
            val e = spanned.getSpanEnd(meta)
            if (s < 0 || e <= s) continue
            val startLine = layout.getLineForOffset(s.coerceIn(0, spanned.length))
            val endLine = layout.getLineForOffset((e - 1).coerceIn(0, spanned.length))

            val contentLeft = textView.totalPaddingLeft.toFloat() - textView.scrollX
            val contentRight = (textView.width - textView.totalPaddingRight).toFloat() - textView.scrollX
            val contentTop = textView.totalPaddingTop + layout.getLineTop(startLine).toFloat() - textView.scrollY
            val contentBottom = textView.totalPaddingTop + layout.getLineBottom(endLine).toFloat() - textView.scrollY

            val hitLeft = screenLoc[0] + contentLeft - padX
            val hitRight = screenLoc[0] + contentRight + padX
            val hitTop = screenLoc[1] + contentTop - padY
            val hitBottom = screenLoc[1] + contentBottom + padY

            if (rawX in hitLeft..hitRight && rawY in hitTop..hitBottom) {
                val rectInWindow = RectF(
                    winLoc[0] + contentLeft,
                    winLoc[1] + contentTop,
                    winLoc[0] + contentRight,
                    winLoc[1] + contentBottom
                )
                return SealHitTarget(meta.nodeId, rectInWindow)
            }
        }
        return null
    }

    /** Screen-space & window-space bounds of an active (unrevealed) Pachinko frosted-glass seal. */
    data class ActiveSealBounds(
        val target: SealHitTarget,
        val rectOnScreen: RectF
    )

    /**
     * Returns the first active (unrevealed) Pachinko frosted-glass seal inside [textView]
     * along with both its window-space rect (for shatter animation) and screen-space rect
     * (for 80% visible sweet-spot detection).
     */
    fun findFirstActiveSealBounds(textView: TextView): ActiveSealBounds? {
        val spanned = textView.text as? android.text.Spanned ?: return null
        val metaSpans = spanned.getSpans(0, spanned.length, PachinkoSealMetaSpan::class.java)
        if (metaSpans.isEmpty()) return null
        val layout = textView.layout ?: return null

        val screenLoc = IntArray(2)
        textView.getLocationOnScreen(screenLoc)
        val winLoc = IntArray(2)
        textView.getLocationInWindow(winLoc)

        for (meta in metaSpans) {
            if (isSealRevealed(meta.nodeId)) continue
            val s = spanned.getSpanStart(meta)
            val e = spanned.getSpanEnd(meta)
            if (s < 0 || e <= s) continue
            val startLine = layout.getLineForOffset(s.coerceIn(0, spanned.length))
            val endLine = layout.getLineForOffset((e - 1).coerceIn(0, spanned.length))

            val contentLeft = textView.totalPaddingLeft.toFloat() - textView.scrollX
            val contentRight = (textView.width - textView.totalPaddingRight).toFloat() - textView.scrollX
            val contentTop = textView.totalPaddingTop + layout.getLineTop(startLine).toFloat() - textView.scrollY
            val contentBottom = textView.totalPaddingTop + layout.getLineBottom(endLine).toFloat() - textView.scrollY
            if (contentBottom <= contentTop) continue

            val rectOnScreen = RectF(
                screenLoc[0] + contentLeft,
                screenLoc[1] + contentTop,
                screenLoc[0] + contentRight,
                screenLoc[1] + contentBottom
            )
            val rectInWindow = RectF(
                winLoc[0] + contentLeft,
                winLoc[1] + contentTop,
                winLoc[0] + contentRight,
                winLoc[1] + contentBottom
            )
            return ActiveSealBounds(SealHitTarget(meta.nodeId, rectInWindow), rectOnScreen)
        }
        return null
    }

    /** Returns true if [textView] currently contains any unrevealed Pachinko frosted-glass seal. */
    fun hasActiveSealInTextView(textView: TextView): Boolean {
        val spanned = textView.text as? android.text.Spanned ?: return false
        val metaSpans = spanned.getSpans(0, spanned.length, PachinkoSealMetaSpan::class.java)
        return metaSpans.any { !isSealRevealed(it.nodeId) }
    }

    /** Compact diagnostic string explaining why findActiveSealAt matched or missed on [textView]. */
    fun diagnoseSealHitAt(textView: TextView, rawX: Float, rawY: Float): String {
        val spanned = textView.text as? android.text.Spanned ?: return "notSpanned"
        val metaSpans = spanned.getSpans(0, spanned.length, PachinkoSealMetaSpan::class.java)
        if (metaSpans.isEmpty()) return "noMeta"
        val active = metaSpans.filter { !isSealRevealed(it.nodeId) }
        if (active.isEmpty()) return "allRevealed(${metaSpans.size})"
        val layout = textView.layout ?: return "layoutNull(active=${active.size})"
        val screenLoc = IntArray(2)
        textView.getLocationOnScreen(screenLoc)
        val density = textView.resources.displayMetrics.density
        val padY = 14f * density
        val padX = 12f * density
        val meta = active.first()
        val s = spanned.getSpanStart(meta)
        val e = spanned.getSpanEnd(meta)
        val startLine = layout.getLineForOffset(s.coerceIn(0, spanned.length))
        val endLine = layout.getLineForOffset((e - 1).coerceIn(0, spanned.length))
        val hitLeft = (screenLoc[0] + textView.totalPaddingLeft - textView.scrollX - padX).toInt()
        val hitRight = (screenLoc[0] + textView.width - textView.totalPaddingRight - textView.scrollX + padX).toInt()
        val hitTop = (screenLoc[1] + textView.totalPaddingTop + layout.getLineTop(startLine) - textView.scrollY - padY).toInt()
        val hitBottom = (screenLoc[1] + textView.totalPaddingTop + layout.getLineBottom(endLine) - textView.scrollY + padY).toInt()
        return "missRect(raw=${rawX.toInt()},${rawY.toInt()} box=$hitLeft..$hitRight,$hitTop..$hitBottom)"
    }

    const val PACHINKO_COLOR_RAINBOW_KEY = "RAINBOW"

    /** Customizable text color slots for the PACHINKO_FEVER preset. */
    enum class PachinkoColorSlot(
        val prefKey: String,
        val label: String,
        val sampleText: String,
        val defaultHex: String,
        val defaultRainbow: Boolean = false
    ) {
        UNLOCKED_TEXT("pachinko_color_unlocked", "3回タップ解放文字", "超激アツ!! 封印解放クライマックス!!", "#FFFFFF", defaultRainbow = true),
        CHAR_DIALOGUE("pachinko_color_char_dialogue", "キャラのセリフ", "「ねえ、もっとこっち見てよ！」", "#FFFFFF"),
        THOUGHT("pachinko_color_thought", "キャラの心の声", "（ドキドキして止まらない…！）", "#FF00E6"),
        NARRATION("pachinko_color_narration", "地の文・描写", "光が弾けて距離が一気に縮まる。", "#FFF04D"),
        USER_DIALOGUE("pachinko_color_user_dialogue", "ユーザーのセリフ", "ケニー「わかった、任せろ」", "#00FFFF"),
        EMPHASIS("pachinko_color_emphasis", "強調（**太字**）", "超激アツ確定!!", "#FFFF00", defaultRainbow = true),
        WHISPER("pachinko_color_whisper", "ささやき（~小声~）", "…二人だけの秘密だよ", "#00FF66"),
        QUOTE_ACCENT("pachinko_color_quote", "キャラ名・括弧アクセント", "キャラ名「…」", "#FFFF00"),
        HEART("pachinko_color_heart", "ハート（❤♡）", "❤❤♡", "#FF0033")
    }

    private val pachinkoColorOverrides = mutableMapOf<PachinkoColorSlot, Int>()
    private val pachinkoRainbowOverrides = mutableMapOf<PachinkoColorSlot, Boolean>()
    private var pachinkoColorsLoaded: Boolean = false

    fun loadPachinkoColors(context: Context) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        pachinkoColorOverrides.clear()
        pachinkoRainbowOverrides.clear()
        for (slot in PachinkoColorSlot.entries) {
            val raw = prefs.getString(slot.prefKey, null)?.trim()
            if (!raw.isNullOrEmpty()) {
                if (raw.equals(PACHINKO_COLOR_RAINBOW_KEY, ignoreCase = true)) {
                    pachinkoRainbowOverrides[slot] = true
                } else {
                    runCatching { Color.parseColor(raw) }.getOrNull()?.let { colorInt ->
                        pachinkoColorOverrides[slot] = (colorInt or (0xFF shl 24))
                        pachinkoRainbowOverrides[slot] = false
                    }
                }
            }
        }
        pachinkoColorsLoaded = true
    }

    private fun isSlotRainbowInternal(slot: PachinkoColorSlot): Boolean {
        activeDrivePreset?.colors?.isSlotRainbow(slot)?.let { return it }
        return pachinkoRainbowOverrides[slot] ?: slot.defaultRainbow
    }

    fun isPachinkoColorRainbow(context: Context, slot: PachinkoColorSlot): Boolean {
        if (!pachinkoColorsLoaded) loadPachinkoColors(context)
        return isSlotRainbowInternal(slot)
    }

    fun getPachinkoColor(context: Context, slot: PachinkoColorSlot): Int {
        if (!pachinkoColorsLoaded) loadPachinkoColors(context)
        return pachinkoColorOverrides[slot] ?: Color.parseColor(slot.defaultHex)
    }

    fun setPachinkoColor(context: Context, slot: PachinkoColorSlot, colorInt: Int) {
        val hex = String.format("#%06X", 0xFFFFFF and colorInt)
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putString(slot.prefKey, hex)
            .apply()
        pachinkoColorOverrides[slot] = (colorInt or (0xFF shl 24))
        pachinkoRainbowOverrides[slot] = false
        pachinkoColorsLoaded = true
    }

    fun setPachinkoColorRainbow(context: Context, slot: PachinkoColorSlot) {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putString(slot.prefKey, PACHINKO_COLOR_RAINBOW_KEY)
            .apply()
        pachinkoColorOverrides.remove(slot)
        pachinkoRainbowOverrides[slot] = true
        pachinkoColorsLoaded = true
    }

    fun resetPachinkoColors(context: Context) {
        val editor = context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
        for (slot in PachinkoColorSlot.entries) {
            editor.remove(slot.prefKey)
        }
        editor.apply()
        pachinkoColorOverrides.clear()
        pachinkoRainbowOverrides.clear()
        pachinkoColorsLoaded = true
    }

    enum class Preset(val code: String, val label: String) {
        NOVEL("novel", "ノベル風"),
        POP_SWEET("pop_sweet", "ポップ＆甘々"),
        HIGH_CONTRAST("high_contrast", "くっきり"),
        PLAIN("plain", "シンプル白"),
        CASINO_FEVER("casino_fever", "🎰 カジノ＆虹演出"),
        PACHINKO_FEVER("pachinko_fever", "⚡ パチンコ激アツ");

        companion object {
            fun fromCode(code: String?): Preset =
                entries.firstOrNull { it.code == code } ?: NOVEL
        }
    }

    fun needsAnimation(preset: Preset): Boolean =
        preset == Preset.CASINO_FEVER || preset == Preset.PACHINKO_FEVER

    /**
     * Evaluates how "hot" an AI reply is for Pachinko pre-alert / RUSH combo scoring.
     * 0 = normal, 1 = 熱い(赤), 2 = 激アツ(金), 3 = 超激アツ(虹確定)
     */
    private val REGEX_SENSORY_CLIMAX = Regex("(?:ドキ|熱く|濡れ|震え|吐息|密着|唇|胸|腰|指|触れ|好き|ダメ|やば|あっ|んっ|ふぁ|艶|とろ|脈打)")

    fun scoreHeatLevel(rawText: String): Int {
        if (rawText.isBlank()) return 0
        var pts = 0
        if (REGEX_SEAL.containsMatchIn(rawText)) pts += 4
        pts += REGEX_EMPHASIS.findAll(rawText).count() * 2
        pts += REGEX_HEART.findAll(rawText).count() * 2
        pts += REGEX_MARKER.findAll(rawText).count()
        if (rawText.contains("！！") || rawText.contains("っ！") || rawText.contains("ッ！")) pts += 2
        else if (rawText.contains("！")) pts += 1
        pts += REGEX_SENSORY_CLIMAX.findAll(rawText).count().coerceAtMost(3)
        return when {
            pts >= 4 -> 3
            pts >= 2 -> 2
            pts >= 1 -> 1
            else -> 0
        }
    }

    /** Formats the 3 reply suggestion buttons with Casino / Pachinko glittering styles when active. */
    fun formatSuggestionText(
        prefix: String,
        body: String,
        index: Int,
        preset: Preset,
        density: Float
    ): CharSequence {
        if (body.isBlank()) return ""
        return when (preset) {
            Preset.CASINO_FEVER -> {
                val badge = "✦ $prefix ✦ "
                val ssb = SpannableStringBuilder(badge).append(body)
                ssb.setSpan(CasinoGoldShimmerTextSpan(density), 0, badge.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(StyleSpan(Typeface.BOLD), 0, badge.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(ForegroundColorSpan(Color.parseColor("#FFFDF4")), badge.length, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(StyleSpan(Typeface.BOLD), badge.length, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb
            }
            Preset.PACHINKO_FEVER -> {
                val ssb = SpannableStringBuilder()
                when (index) {
                    0 -> {
                        val tag = "🔴 $prefix・チャンス "
                        ssb.append(tag).append(body)
                        ssb.setSpan(GlowTextSpan(Color.parseColor("#FFFF00"), Color.parseColor("#FFFF0000"), 10f), 0, tag.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(StyleSpan(Typeface.BOLD), 0, tag.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(ForegroundColorSpan(Color.parseColor("#FFFFFF")), tag.length, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(StyleSpan(Typeface.BOLD), tag.length, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    1 -> {
                        val tag = "⚡ $prefix・激アツ "
                        ssb.append(tag).append(" ").append(body)
                        ssb.setSpan(TigerStripeSparkleSpan(density), 0, tag.length - 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(ForegroundColorSpan(Color.parseColor("#FFFF00")), tag.length + 1, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(StyleSpan(Typeface.BOLD), tag.length + 1, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    else -> {
                        val tag = "🌈 $prefix・超激アツ "
                        ssb.append(tag).append(body)
                        ssb.setSpan(RainbowNeonSpan(density), 0, tag.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(StyleSpan(Typeface.BOLD), 0, tag.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(ForegroundColorSpan(Color.parseColor("#FFFFFF")), tag.length, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(StyleSpan(Typeface.BOLD), tag.length, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                ssb
            }
            else -> "$prefix: $body"
        }
    }

    private data class Palette(
        val charDialogueColor: Int,
        val charDialogueScale: Float,
        val quoteAccentColor: Int,
        val userDialogueColor: Int,
        val userBadgeBg: Int,
        val userBadgeText: Int,
        val narrationColor: Int,
        val thoughtColor: Int,
        val thoughtBarColor: Int,
        val emphasisColor: Int,
        val emphasisGlowColor: Int,
        val emphasisGlowRadius: Float,
        val emphasisScale: Float,
        val whisperColor: Int,
        val whisperScale: Float,
        val heartColor: Int,
        val heartGlowColor: Int,
        val heartScale: Float,
        val markerBgColor: Int,
        val markerTextColor: Int
    )

    private fun paletteFor(preset: Preset): Palette {
        val base = basePaletteFor(preset)
        val c = activeDrivePreset?.colors ?: return base
        val heartCol = c.colorIntForSlot(PachinkoColorSlot.HEART) ?: base.heartColor
        return base.copy(
            charDialogueColor = c.colorIntForSlot(PachinkoColorSlot.CHAR_DIALOGUE) ?: base.charDialogueColor,
            quoteAccentColor = c.colorIntForSlot(PachinkoColorSlot.QUOTE_ACCENT) ?: base.quoteAccentColor,
            userDialogueColor = c.colorIntForSlot(PachinkoColorSlot.USER_DIALOGUE) ?: base.userDialogueColor,
            userBadgeBg = ChatUiPresetManager.parseColorOrNull(c.userBadgeBg) ?: base.userBadgeBg,
            userBadgeText = ChatUiPresetManager.parseColorOrNull(c.userBadgeText) ?: base.userBadgeText,
            narrationColor = c.colorIntForSlot(PachinkoColorSlot.NARRATION) ?: base.narrationColor,
            thoughtColor = c.colorIntForSlot(PachinkoColorSlot.THOUGHT) ?: base.thoughtColor,
            thoughtBarColor = ChatUiPresetManager.parseColorOrNull(c.thoughtBar) ?: base.thoughtBarColor,
            emphasisColor = c.colorIntForSlot(PachinkoColorSlot.EMPHASIS) ?: base.emphasisColor,
            emphasisGlowColor = ChatUiPresetManager.parseColorOrNull(c.emphasisGlow) ?: base.emphasisGlowColor,
            whisperColor = c.colorIntForSlot(PachinkoColorSlot.WHISPER) ?: base.whisperColor,
            heartColor = heartCol,
            heartGlowColor = heartCol,
            markerBgColor = ChatUiPresetManager.parseColorOrNull(c.markerBg) ?: base.markerBgColor,
            markerTextColor = ChatUiPresetManager.parseColorOrNull(c.markerText) ?: base.markerTextColor
        )
    }

    private fun basePaletteFor(preset: Preset): Palette = when (preset) {
        Preset.NOVEL -> Palette(
            charDialogueColor = Color.parseColor("#FFFFFF"),
            charDialogueScale = 1.05f,
            quoteAccentColor = Color.parseColor("#FF85A1"),
            userDialogueColor = Color.parseColor("#9AD8FF"),
            userBadgeBg = Color.parseColor("#3D58B8FF"),
            userBadgeText = Color.parseColor("#CFEFFF"),
            narrationColor = Color.parseColor("#B8B8C4"),
            thoughtColor = Color.parseColor("#D8B4FE"),
            thoughtBarColor = Color.parseColor("#B87AFF"),
            emphasisColor = Color.parseColor("#FF5C8A"),
            emphasisGlowColor = Color.parseColor("#CCFA2D48"),
            emphasisGlowRadius = 7f,
            emphasisScale = 1.18f,
            whisperColor = Color.parseColor("#E6B8D0"),
            whisperScale = 0.88f,
            heartColor = Color.parseColor("#FA2D48"),
            heartGlowColor = Color.parseColor("#BBFA2D48"),
            heartScale = 1.14f,
            markerBgColor = Color.parseColor("#40FA2D48"),
            markerTextColor = Color.parseColor("#FFD6E3")
        )
        Preset.POP_SWEET -> Palette(
            charDialogueColor = Color.parseColor("#FFF8FB"),
            charDialogueScale = 1.07f,
            quoteAccentColor = Color.parseColor("#FF4D79"),
            userDialogueColor = Color.parseColor("#8EE8FF"),
            userBadgeBg = Color.parseColor("#4D38C4FF"),
            userBadgeText = Color.parseColor("#D9F6FF"),
            narrationColor = Color.parseColor("#C2BACB"),
            thoughtColor = Color.parseColor("#F9B8D0"),
            thoughtBarColor = Color.parseColor("#FF6B9D"),
            emphasisColor = Color.parseColor("#FF3B6B"),
            emphasisGlowColor = Color.parseColor("#EEFF2D55"),
            emphasisGlowRadius = 10f,
            emphasisScale = 1.22f,
            whisperColor = Color.parseColor("#F2C2DC"),
            whisperScale = 0.88f,
            heartColor = Color.parseColor("#FF2D55"),
            heartGlowColor = Color.parseColor("#EEFF2D55"),
            heartScale = 1.18f,
            markerBgColor = Color.parseColor("#55FF2D6B"),
            markerTextColor = Color.parseColor("#FFE0EB")
        )
        Preset.HIGH_CONTRAST -> Palette(
            charDialogueColor = Color.parseColor("#FFFFFF"),
            charDialogueScale = 1.08f,
            quoteAccentColor = Color.parseColor("#FF9EB5"),
            userDialogueColor = Color.parseColor("#7CE0FF"),
            userBadgeBg = Color.parseColor("#6638B6FF"),
            userBadgeText = Color.parseColor("#FFFFFF"),
            narrationColor = Color.parseColor("#D8D8E2"),
            thoughtColor = Color.parseColor("#E4C8FF"),
            thoughtBarColor = Color.parseColor("#D09EFF"),
            emphasisColor = Color.parseColor("#FF6B8B"),
            emphasisGlowColor = Color.parseColor("#CCFF3B6B"),
            emphasisGlowRadius = 6f,
            emphasisScale = 1.20f,
            whisperColor = Color.parseColor("#EBD0E0"),
            whisperScale = 0.90f,
            heartColor = Color.parseColor("#FF4568"),
            heartGlowColor = Color.parseColor("#CCFF2D55"),
            heartScale = 1.16f,
            markerBgColor = Color.parseColor("#55FA2D48"),
            markerTextColor = Color.parseColor("#FFFFFF")
        )
        Preset.PLAIN -> Palette(
            charDialogueColor = Color.WHITE,
            charDialogueScale = 1.0f,
            quoteAccentColor = Color.WHITE,
            userDialogueColor = Color.WHITE,
            userBadgeBg = Color.TRANSPARENT,
            userBadgeText = Color.WHITE,
            narrationColor = Color.WHITE,
            thoughtColor = Color.WHITE,
            thoughtBarColor = Color.TRANSPARENT,
            emphasisColor = Color.WHITE,
            emphasisGlowColor = Color.TRANSPARENT,
            emphasisGlowRadius = 0f,
            emphasisScale = 1.0f,
            whisperColor = Color.WHITE,
            whisperScale = 1.0f,
            heartColor = Color.WHITE,
            heartGlowColor = Color.TRANSPARENT,
            heartScale = 1.0f,
            markerBgColor = Color.TRANSPARENT,
            markerTextColor = Color.WHITE
        )
        Preset.CASINO_FEVER -> Palette(
            charDialogueColor = Color.parseColor("#FFFDF4"),
            charDialogueScale = 1.08f,
            quoteAccentColor = Color.parseColor("#FFD700"),
            userDialogueColor = Color.parseColor("#7BF2FF"),
            userBadgeBg = Color.parseColor("#5500D4FF"),
            userBadgeText = Color.parseColor("#E8FCFF"),
            narrationColor = Color.parseColor("#CFC8DC"),
            thoughtColor = Color.parseColor("#F8C8FF"),
            thoughtBarColor = Color.parseColor("#FFD700"),
            emphasisColor = Color.parseColor("#FFD700"),
            emphasisGlowColor = Color.parseColor("#FFFF2A85"),
            emphasisGlowRadius = 12f,
            emphasisScale = 1.26f,
            whisperColor = Color.parseColor("#FFB8E0"),
            whisperScale = 0.88f,
            heartColor = Color.parseColor("#FF2A85"),
            heartGlowColor = Color.parseColor("#FFFF2A85"),
            heartScale = 1.22f,
            markerBgColor = Color.parseColor("#66FFD700"),
            markerTextColor = Color.parseColor("#FFFBE6")
        )
        Preset.PACHINKO_FEVER -> {
            fun pColor(slot: PachinkoColorSlot): Int =
                pachinkoColorOverrides[slot] ?: Color.parseColor(slot.defaultHex)
            val heartCol = pColor(PachinkoColorSlot.HEART)
            Palette(
                charDialogueColor = pColor(PachinkoColorSlot.CHAR_DIALOGUE),
                charDialogueScale = 1.10f,
                quoteAccentColor = pColor(PachinkoColorSlot.QUOTE_ACCENT),
                userDialogueColor = pColor(PachinkoColorSlot.USER_DIALOGUE),
                userBadgeBg = Color.parseColor("#CC0066FF"),
                userBadgeText = Color.parseColor("#FFFFFF"),
                narrationColor = pColor(PachinkoColorSlot.NARRATION),
                thoughtColor = pColor(PachinkoColorSlot.THOUGHT),
                thoughtBarColor = Color.parseColor("#FF0000"),
                emphasisColor = pColor(PachinkoColorSlot.EMPHASIS),
                emphasisGlowColor = Color.parseColor("#FFFF0000"),
                emphasisGlowRadius = 16f,
                emphasisScale = 1.32f,
                whisperColor = pColor(PachinkoColorSlot.WHISPER),
                whisperScale = 0.90f,
                heartColor = heartCol,
                heartGlowColor = heartCol,
                heartScale = 1.28f,
                markerBgColor = Color.parseColor("#CCFF0000"),
                markerTextColor = pColor(PachinkoColorSlot.EMPHASIS)
            )
        }
    }

    fun currentPreset(context: Context): Preset {
        val drivePreset = ChatUiPresetManager.getActivePreset(context)
        if (drivePreset != null) {
            activeDrivePreset = drivePreset
            return Preset.fromCode(drivePreset.basePresetCode)
        }
        val code = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString(PREF_PRESET_KEY, Preset.NOVEL.code)
        return Preset.fromCode(code)
    }

    fun isMarkupPromptEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (currentPreset(context) == Preset.PLAIN) return false
        return prefs.getBoolean(PREF_MARKUP_PROMPT_KEY, true)
    }

    /** KVキャッシュ維持用の固定マークアップ基本ルール（ターンごとの封印可否を含めない） */
    fun markupPromptBaseInstruction(): String = buildString {
        append("\n\n【テキスト演出マークアップ（自然な範囲で使用可）】\n")
        append("・全てのセリフ（「...」や『...』）の直前には、キャラクターでもユーザー（ケニー）でも必ず話者名を明記すること（例：タマモクロス「…」、ケニー「…」）。名前を省略して「…」だけにしないこと。\n")
        append("・感情が強くこもった決めゼリフやドキッとする強調部分は **テキスト** で囲むと光って大きく表示される。\n")
        append("・耳元の囁きや小さな吐息・小声は ~テキスト~ で囲むと小さく斜体で表示される。\n")
        append("・特に視線を惹きつけたい艶めかしい単語は ==単語== で囲むとハイライト表示される。\n")
        append("・キャラクターの心の声（モノローグ）は独立した行で（...）のように丸括弧で囲むと見やすく演出される。")
    }

    /** ターンごとに切り替わる封印シール可否（KVキャッシュを守るため最新ターン末尾へ注入する） */
    fun sealTurnDirective(allowSeal: Boolean): String = if (allowSeal) {
        "■【今回の封印シール演出】物語の核心や特に官能的なクライマックスの1段落だけ ||テキスト|| で囲むと、封印シールで焦らした後にタップで激アツ解放演出が発動する（1返信につき最大1箇所まで）。"
    } else {
        "■【今回の封印シール禁止】このターンでは封印シール（||...||）は絶対に使わないこと（通常テキストのみで描写する）。"
    }

    fun markupPromptInstruction(allowSeal: Boolean = true): String =
        markupPromptBaseInstruction() + "\n" + sealTurnDirective(allowSeal)

    const val PREF_PACHINKO_CLIMAX_PROMPT_ENABLED = "pachinko_climax_prompt_enabled"
    const val PREF_PACHINKO_CLIMAX_PROMPT_TEXT = "pachinko_climax_prompt_text"

    /** Drive (chat_config_latest.json) と双方向同期するパチンコ＆テキストスタイル関連のStringキー一覧 */
    val PACHINKO_SYNC_STRING_KEYS: List<String> = listOf(
        PREF_PRESET_KEY,
        PREF_PACHINKO_CLIMAX_PROMPT_TEXT
    ) + PachinkoColorSlot.entries.map { it.prefKey }

    /** Drive (chat_config_latest.json) と双方向同期するパチンコ＆テキストスタイル関連のBooleanキー一覧 */
    val PACHINKO_SYNC_BOOLEAN_KEYS: List<String> = listOf(
        PREF_MARKUP_PROMPT_KEY,
        PREF_PACHINKO_CLIMAX_PROMPT_ENABLED
    )

    fun isPachinkoClimaxPromptEnabled(context: Context): Boolean {
        return context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean(PREF_PACHINKO_CLIMAX_PROMPT_ENABLED, true)
    }

    fun setPachinkoClimaxPromptEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_PACHINKO_CLIMAX_PROMPT_ENABLED, enabled)
            .apply()
    }

    fun defaultPachinkoClimaxPrompt(): String = buildString {
        append("・この返信は「パチンコ激アツ演出」モード用の構成で書くこと。\n")
        append("・文章全体を【前兆 → 焦らし（リーチ） → 激アツ解放（封印クライマックス）】の明確なメリハリで組み立てること。\n")
        append("・前半は地の文・キャラのセリフ・（心の声）でじわじわ距離を詰め、期待感を高めること。\n")
        append("・クライマックス直前には、~耳元のささやき~ や視線・吐息などの短い「タメの1行」を置いて焦らすこと。\n")
        append("・最も濃密で艶めかしいクライマックスの核心（決めゼリフ＋描写）だけを2〜3行に凝縮して ||...|| で囲み、その中の決定的な一言を **...** で強調すること（1返信につき1箇所のみ）。")
    }

    fun getPachinkoClimaxPromptText(context: Context): String {
        val saved = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString(PREF_PACHINKO_CLIMAX_PROMPT_TEXT, null)
        return if (saved.isNullOrBlank()) defaultPachinkoClimaxPrompt() else saved
    }

    fun setPachinkoClimaxPromptText(context: Context, text: String) {
        val trimmed = text.trim()
        val editor = context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
        if (trimmed.isEmpty() || trimmed == defaultPachinkoClimaxPrompt().trim()) {
            editor.remove(PREF_PACHINKO_CLIMAX_PROMPT_TEXT)
        } else {
            editor.putString(PREF_PACHINKO_CLIMAX_PROMPT_TEXT, text)
        }
        editor.apply()
    }

    fun resetPachinkoClimaxPromptText(context: Context) {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_PACHINKO_CLIMAX_PROMPT_TEXT)
            .apply()
    }

    /**
     * パチンコ激アツプリセット選択中かつ専用プロンプトONのときだけシステムプロンプトへ自動注入する指示文。
     * 他プリセット選択時は空文字を返すためペルソナ本体に影響しない。
     */
    /** KVキャッシュ維持用の固定 Drive UIプリセット演出指示（systemPrompt へ配置） */
    fun driveUiPresetAddonInstruction(context: Context): String {
        val drivePreset = ChatUiPresetManager.getActivePreset(context)
        val addon = drivePreset?.promptAddon?.trim().orEmpty()
        if (addon.isEmpty()) return ""
        return "\n\n【UIプリセット演出指示（${drivePreset?.name ?: "Drive"}）】\n$addon"
    }

    /** ターン変動するパチンコ激アツ演出・クライマックス構成指示（最新ユーザー発言末尾へ配置） */
    fun pachinkoClimaxTurnDirective(context: Context, allowSeal: Boolean = true): String {
        val drivePreset = ChatUiPresetManager.getActivePreset(context)
        val sealAllowedByPreset = drivePreset?.effects?.enableFrostedSeal ?: true
        if (allowSeal && sealAllowedByPreset && currentPreset(context) == Preset.PACHINKO_FEVER && isPachinkoClimaxPromptEnabled(context)) {
            val body = getPachinkoClimaxPromptText(context).trim()
            if (body.isNotEmpty()) {
                return "【パチンコ激アツ演出・クライマックス構成指示】\n$body"
            }
        }
        return ""
    }

    fun pachinkoClimaxPromptInstruction(context: Context, allowSeal: Boolean = true): String {
        val climax = pachinkoClimaxTurnDirective(context, allowSeal)
        val addon = driveUiPresetAddonInstruction(context)
        return buildString {
            if (climax.isNotEmpty()) append("\n\n").append(climax)
            if (addon.isNotEmpty()) append(addon)
        }
    }

    /** Strips lightweight markup symbols so copied plain text stays clean. */
    fun stripMarkup(raw: String): String {
        return raw
            .replace(REGEX_SEAL) { it.groupValues[1] }
            .replace(REGEX_EMPHASIS) { it.groupValues[1] }
            .replace(REGEX_MARKER) { it.groupValues[1].ifEmpty { it.groupValues[2].ifEmpty { it.groupValues[3] } } }
            .replace(REGEX_WHISPER) { it.groupValues[1] }
            .replace(REGEX_ITALIC) { it.groupValues[1] }
    }

    private enum class LineKind {
        CHAR_DIALOGUE,
        USER_DIALOGUE,
        THOUGHT,
        NARRATION,
        BLANK
    }

    private val REGEX_SEAL = Regex("""\|\|([^\n|]+?)\|\|""")
    private val REGEX_EMPHASIS = Regex("""\*\*([^\n*]+?)\*\*""")
    private val REGEX_MARKER = Regex("""==([^\n=]+?)==|(?<![=\s])=([^\n=\s][^\n=]{0,24}?)=|`([^\n`]{1,30}?)`""")
    private val REGEX_WHISPER = Regex("""~~?([^\n~]+?)~~?""")
    private val REGEX_ITALIC = Regex("""(?<!\*)\*([^\n*]+?)\*(?!\*)""")
    private val REGEX_INLINE_QUOTE = Regex("""[「『]([^「」『』\n]+)[」』]""")
    private val REGEX_HEART = Regex("""[❤♥♡💕💗💓💖💘💝]+""")
    private val REGEX_SPEAKER_QUOTE = Regex("""^([^\n「」『』：:]{1,22}?)(?:[：:]\s*)?([「『].*[」』])\s*$""")
    private val REGEX_THOUGHT_LINE = Regex("""^[（(].+[）)]\s*$""")
    private val REGEX_WHISPER_HINT = Regex("""(?:小声|ささや|囁|ボソッ|ぼそっ|吐息)""")

    fun format(
        rawText: String,
        preset: Preset,
        density: Float,
        userNames: List<String> = listOf("ケニー"),
        nodeId: String? = null,
        onRevealSeal: ((String, Int, RectF?) -> Unit)? = null,
        allowSeal: Boolean = true,
        allowAutoSealFallback: Boolean = true
    ): CharSequence {
        if (rawText.isEmpty() || preset == Preset.PLAIN) {
            return stripMarkup(rawText)
        }
        val palette = paletteFor(preset)
        val normalizedUserNames = userNames
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf("ケニー") }

        val lines = rawText.replace("\r\n", "\n").split("\n")

        // For PACHINKO_FEVER, pick a contiguous multi-line block (excluding Kenny/user dialogue)
        // Before 3 taps: sealed behind white frosted glass. After 3 taps: SUPER UNLOCKED rainbow-ruler sparkle climax!
        val targetSealRange: IntRange? = if (allowSeal && preset == Preset.PACHINKO_FEVER && nodeId != null) {
            pickPachinkoSealRange(lines, normalizedUserNames, allowAutoFallback = allowAutoSealFallback)
        } else {
            null
        }
        val sealedRange: IntRange? = if (targetSealRange != null && nodeId != null && !isSealRevealed(nodeId)) {
            targetSealRange
        } else {
            null
        }
        val unlockedRange: IntRange? = if (targetSealRange != null && nodeId != null && isSealRevealed(nodeId)) {
            targetSealRange
        } else {
            null
        }

        val result = SpannableStringBuilder()
        var prevKind = LineKind.BLANK
        var blockSealStart = -1

        for (index in lines.indices) {
            val rawLineOriginal = lines[index]
            val rawLine = rawLineOriginal.replace(REGEX_SEAL) { it.groupValues[1] }
            val trimmed = rawLine.trim()
            val kind = classifyLine(trimmed, normalizedUserNames)
            val inSealedBlock = (sealedRange != null && nodeId != null && index in sealedRange)

            if (index > 0) {
                val sepStart = result.length
                result.append("\n")
                // Add identical breathing room whether sealed or unlocked so shattering never shifts layout
                if (prevKind != LineKind.BLANK && kind != LineKind.BLANK && prevKind != kind) {
                    result.append("\n")
                    result.setSpan(
                        RelativeSizeSpan(0.42f),
                        sepStart + 1,
                        result.length,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }

            if (inSealedBlock && sealedRange != null && nodeId != null) {
                val hitCount = getSealHitCount(nodeId).coerceIn(0, PACHINKO_SEAL_MAX_HITS - 1)
                if (index == sealedRange.first) {
                    blockSealStart = result.length
                }

                if (kind != LineKind.BLANK) {
                    val lineStart = result.length
                    // Render with the EXACT same styled text, 1.26f BOLD scale, and margins as unlocked state
                    // so breaking the seal produces zero layout jump (0px height/wrap shift).
                    appendStyledLine(result, rawLine, trimmed, kind, preset, palette, density, normalizedUserNames)
                    val lineEnd = result.length
                    if (lineEnd > lineStart) {
                        result.setSpan(RelativeSizeSpan(1.26f), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        result.setSpan(StyleSpan(Typeface.BOLD), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (kind == LineKind.THOUGHT) {
                            val marginPx = (5.0f * density).coerceAtLeast(4f).toInt() + (10f * density).toInt()
                            result.setSpan(
                                LeadingMarginSpan.Standard(marginPx),
                                lineStart,
                                lineEnd,
                                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                        }
                        // Strip ALL visual/spoiler spans (rainbow shake ReplacementSpan, gold marker backgrounds,
                        // neon shaders, colored hearts, thought bands) while sealed, keeping ONLY pure layout-metric
                        // spans (RelativeSizeSpan / StyleSpan / LeadingMarginSpan) so there is zero spoiler leak
                        // AND zero layout jump when shattering.
                        result.getSpans(lineStart, lineEnd, Any::class.java).forEach { sp ->
                            val keepForLayout = sp is RelativeSizeSpan ||
                                sp is StyleSpan ||
                                sp is LeadingMarginSpan
                            if (!keepForLayout) {
                                result.removeSpan(sp)
                            }
                        }
                        // Apply frosted-glass blur/white conceal LAST so it overrides text colors/shaders
                        // without changing any font size or character metrics.
                        result.setSpan(
                            PachinkoFrostedGlassTextSpan(density, hitCount),
                            lineStart,
                            lineEnd,
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }

                if (index == sealedRange.last && blockSealStart >= 0) {
                    val sealStart = blockSealStart
                    val sealEnd = result.length
                    val remaining = (PACHINKO_SEAL_MAX_HITS - hitCount).coerceAtLeast(1)
                    val badge = when (hitCount) {
                        0 -> "🔒 タップで砕く(あと${remaining}回)"
                        1 -> "⚡ ヒビ割れ！(あと${remaining}回)"
                        else -> "💥 もう一撃で粉砕！(あと1回)"
                    }
                    result.setSpan(
                        PachinkoSealMetaSpan(nodeId),
                        sealStart,
                        sealEnd,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    result.setSpan(
                        PachinkoFrostedGlassLineBgSpan(
                            density = density,
                            hitCount = hitCount,
                            badgeText = badge,
                            badgeAnchorOffset = sealStart
                        ),
                        sealStart,
                        sealEnd,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    result.setSpan(
                        object : ClickableSpan() {
                            override fun onClick(widget: View) {
                                val rectInWin = computeSealScreenRect(widget, sealStart, sealEnd)
                                val newHits = registerSealHit(nodeId)
                                onRevealSeal?.invoke(nodeId, newHits, rectInWin)
                            }
                            override fun updateDrawState(ds: TextPaint) {
                                ds.isUnderlineText = false
                            }
                        },
                        sealStart,
                        sealEnd,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                prevKind = kind
                continue
            }

            if (kind == LineKind.BLANK) {
                prevKind = LineKind.BLANK
                continue
            }

            val lineStart = result.length
            appendStyledLine(result, rawLine, trimmed, kind, preset, palette, density, normalizedUserNames)
            val lineEnd = result.length

            if (unlockedRange != null && index in unlockedRange && lineEnd > lineStart) {
                // 3回タップで解放された特別ブロック：特大サイズ＋キラキラ（虹色または選択色）＋右へ流れる定規直線レインボー下線
                result.setSpan(RelativeSizeSpan(1.26f), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                result.setSpan(StyleSpan(Typeface.BOLD), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (isSlotRainbowInternal(PachinkoColorSlot.UNLOCKED_TEXT)) {
                    result.setSpan(PachinkoUnlockedSparkleTextSpan(density), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    val customUnlockedColor = pachinkoColorOverrides[PachinkoColorSlot.UNLOCKED_TEXT]
                        ?: Color.parseColor(PachinkoColorSlot.UNLOCKED_TEXT.defaultHex)
                    result.setSpan(PachinkoUnlockedSolidGlowSpan(density, customUnlockedColor), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                result.setSpan(PachinkoUnlockedRainbowRuleSpan(density), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            if (kind == LineKind.THOUGHT && lineEnd > lineStart) {
                val barSpan: LeadingMarginSpan = if (preset == Preset.CASINO_FEVER || preset == Preset.PACHINKO_FEVER) {
                    CasinoThoughtBarSpan(
                        barWidthPx = ((if (preset == Preset.PACHINKO_FEVER) 5.0f else 3.5f) * density).coerceAtLeast(4f),
                        gapPx = (10f * density).toInt(),
                        density = density,
                        vividPrimary = (preset == Preset.PACHINKO_FEVER)
                    )
                } else {
                    ThoughtBarSpan(
                        barColor = palette.thoughtBarColor,
                        barWidthPx = (2.5f * density).coerceAtLeast(3f),
                        gapPx = (8f * density).toInt()
                    )
                }
                result.setSpan(
                    barSpan,
                    lineStart,
                    lineEnd,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                if (preset == Preset.PACHINKO_FEVER) {
                    result.setSpan(
                        PachinkoThoughtGlassSpan(density),
                        lineStart,
                        lineEnd,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }

            prevKind = kind
        }

        return result
    }

    /** Returns true if the line belongs to the user (e.g. Kenny's dialogue/action) so we never seal Kenny-only lines. */
    private fun isUserOrKennyLine(trimmed: String, userNames: List<String>): Boolean {
        if (trimmed.isEmpty()) return false
        if (classifyLine(trimmed, userNames) == LineKind.USER_DIALOGUE) return true
        for (u in userNames) {
            if (u.isNotBlank() && trimmed.startsWith(u, ignoreCase = true)) {
                val after = trimmed.substring(u.length).trimStart()
                if (after.startsWith("「") || after.startsWith("『") ||
                    after.startsWith("：") || after.startsWith(":") ||
                    after.startsWith("（") || after.startsWith("(")
                ) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Picks a contiguous multi-line block (typically 2-3 adjacent lines) around the most dramatic
     * non-user/non-Kenny line to conceal behind the white frosted-glass PUSH seal.
     * Deterministic for identical text so re-opening the same image seals the exact same lines.
     */
    private fun pickPachinkoSealRange(
        lines: List<String>,
        userNames: List<String>,
        allowAutoFallback: Boolean = true
    ): IntRange? {
        val nonBlankIndices = lines.indices.filter { lines[it].trim().isNotEmpty() }
        if (nonBlankIndices.isEmpty()) return null

        // Priority 1: explicit ||...|| spoiler/climax markup from AI (skip if user/Kenny line)
        var anchorIdx = lines.indexOfFirst {
            val t = it.trim()
            REGEX_SEAL.containsMatchIn(t) && !isUserOrKennyLine(t, userNames)
        }

        // Priority 2: auto-pick the hottest non-user/non-Kenny line (disabled on non-seal Pachinko S-game turns)
        if (anchorIdx < 0 && allowAutoFallback) {
            var bestIdx = -1
            var bestScore = 0
            var lastCharDialogueIdx = -1
            var lastNonUserIdx = -1
            val substantialCount = lines.count { it.trim().length >= 6 }

            for (i in lines.indices) {
                val t = lines[i].trim()
                if (t.length < 6) continue
                if (isUserOrKennyLine(t, userNames)) continue
                val kind = classifyLine(t, userNames)
                lastNonUserIdx = i
                if (kind == LineKind.CHAR_DIALOGUE) lastCharDialogueIdx = i

                var score = 0
                if (REGEX_EMPHASIS.containsMatchIn(t)) score += 5
                if (REGEX_HEART.containsMatchIn(t)) score += 4
                if (t.contains("！！") || t.contains("っ！") || t.contains("ッ！")) score += 4
                else if (t.contains("！")) score += 2
                if (REGEX_MARKER.containsMatchIn(t)) score += 3
                if (REGEX_SENSORY_CLIMAX.containsMatchIn(t)) score += 3
                if (kind == LineKind.CHAR_DIALOGUE) score += 2
                if (kind == LineKind.THOUGHT) score += 1
                if (score >= 3 && score >= bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            anchorIdx = when {
                bestIdx >= 0 -> bestIdx
                substantialCount >= 2 && lastCharDialogueIdx >= 0 -> lastCharDialogueIdx
                substantialCount >= 3 && lastNonUserIdx >= 0 -> lastNonUserIdx
                else -> -1
            }
        }
        if (anchorIdx < 0) return null

        // Expand around anchorIdx to lock 2-3 adjacent non-blank lines (up to ~180 chars), never crossing into Kenny's lines
        val totalNonBlank = nonBlankIndices.size
        val targetLocked = when {
            totalNonBlank >= 5 -> 3
            totalNonBlank >= 3 -> 2
            totalNonBlank == 2 -> 2
            else -> 1
        }

        var startIdx = anchorIdx
        var endIdx = anchorIdx
        var lockedNonBlank = 1
        var lockedChars = lines[anchorIdx].trim().length

        fun canIncludeLine(idx: Int): Boolean {
            if (idx !in lines.indices) return false
            val t = lines[idx].trim()
            if (t.isEmpty()) return false
            if (isUserOrKennyLine(t, userNames)) return false
            return true
        }

        fun tryExpandForward(): Boolean {
            var next = endIdx + 1
            if (next in lines.indices && lines[next].trim().isEmpty()) {
                next++
            }
            if (!canIncludeLine(next)) return false
            if (lockedChars + lines[next].trim().length > 210 && lockedNonBlank >= 2) return false
            endIdx = next
            lockedNonBlank++
            lockedChars += lines[next].trim().length
            return true
        }

        fun tryExpandBackward(): Boolean {
            var prev = startIdx - 1
            if (prev in lines.indices && lines[prev].trim().isEmpty()) {
                prev--
            }
            if (!canIncludeLine(prev)) return false
            if (lockedChars + lines[prev].trim().length > 210 && lockedNonBlank >= 2) return false
            startIdx = prev
            lockedNonBlank++
            lockedChars += lines[prev].trim().length
            return true
        }

        while (lockedNonBlank < targetLocked) {
            val grewFwd = tryExpandForward()
            if (lockedNonBlank >= targetLocked) break
            val grewBwd = tryExpandBackward()
            if (!grewFwd && !grewBwd) break
        }

        // Trim any accidental leading/trailing blanks
        while (startIdx < endIdx && lines[startIdx].trim().isEmpty()) startIdx++
        while (endIdx > startIdx && lines[endIdx].trim().isEmpty()) endIdx--

        // Final guarantee: never seal a range that consists only of user/Kenny lines
        val hasNonUser = (startIdx..endIdx).any {
            val t = lines[it].trim()
            t.isNotEmpty() && !isUserOrKennyLine(t, userNames)
        }
        return if (hasNonUser) startIdx..endIdx else null
    }

    private fun classifyLine(trimmed: String, userNames: List<String>): LineKind {
        if (trimmed.isEmpty()) return LineKind.BLANK

        // Check speaker + quote (e.g. ケニー「...」)
        val speakerMatch = REGEX_SPEAKER_QUOTE.matchEntire(trimmed)
        if (speakerMatch != null) {
            val speaker = speakerMatch.groupValues[1].trim()
            if (isUserSpeaker(speaker, userNames)) {
                return LineKind.USER_DIALOGUE
            }
            return LineKind.CHAR_DIALOGUE
        }

        // Pure dialogue line starting with 「 or 『
        if ((trimmed.startsWith("「") && trimmed.endsWith("」")) ||
            (trimmed.startsWith("『") && trimmed.endsWith("』"))
        ) {
            return LineKind.CHAR_DIALOGUE
        }

        // Inner thought line wrapped in （...） or (...)
        if (REGEX_THOUGHT_LINE.matches(trimmed)) {
            return LineKind.THOUGHT
        }

        return LineKind.NARRATION
    }

    private fun isUserSpeaker(speaker: String, userNames: List<String>): Boolean {
        val lower = speaker.lowercase()
        if (lower == "ユーザー" || lower == "user" || lower == "自分" || lower == "俺" || lower == "僕") {
            return true
        }
        return userNames.any { name ->
            val target = name.lowercase()
            lower == target || lower.startsWith(target) || target.startsWith(lower)
        }
    }

    private fun appendStyledLine(
        out: SpannableStringBuilder,
        rawLine: String,
        trimmed: String,
        kind: LineKind,
        preset: Preset,
        palette: Palette,
        density: Float,
        userNames: List<String>
    ) {
        val lineStart = out.length

        // Handle speaker prefix badge for USER_DIALOGUE or named CHAR_DIALOGUE
        val speakerMatch = REGEX_SPEAKER_QUOTE.matchEntire(trimmed)
        if (speakerMatch != null && (kind == LineKind.USER_DIALOGUE || kind == LineKind.CHAR_DIALOGUE)) {
            val speaker = speakerMatch.groupValues[1].trim()
            val quoteBody = speakerMatch.groupValues[2]
            val isUser = isUserSpeaker(speaker, userNames)

            val badgeStart = out.length
            out.append(speaker)
            val badgeEnd = out.length
            if (isUser) {
                out.setSpan(
                    RoundedBadgeSpan(
                        bgColor = palette.userBadgeBg,
                        textColor = palette.userBadgeText,
                        cornerRadiusPx = 6f * density,
                        padHPx = 5f * density
                    ),
                    badgeStart,
                    badgeEnd,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                out.setSpan(RelativeSizeSpan(0.84f), badgeStart, badgeEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else {
                if (preset == Preset.PACHINKO_FEVER && isSlotRainbowInternal(PachinkoColorSlot.QUOTE_ACCENT)) {
                    out.setSpan(RainbowNeonSpan(density), badgeStart, badgeEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    out.setSpan(ForegroundColorSpan(palette.quoteAccentColor), badgeStart, badgeEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                out.setSpan(StyleSpan(Typeface.BOLD), badgeStart, badgeEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            out.append(" ")

            val bodyStart = out.length
            val parsed = parseInlineMarkup(quoteBody)
            out.append(parsed.text)
            val bodyEnd = out.length

            applyBaseDialogueStyle(out, bodyStart, bodyEnd, isUser, preset, palette, density)
            applyParsedTokens(out, bodyStart, parsed.tokens, preset, palette, density)
            applyAutomaticEmotions(out, bodyStart, bodyEnd, preset, palette, density, isDialogue = true)
            return
        }

        // Standard line parsing
        val parsed = parseInlineMarkup(rawLine)
        out.append(parsed.text)
        val lineEnd = out.length

        when (kind) {
            LineKind.CHAR_DIALOGUE -> {
                applyBaseDialogueStyle(out, lineStart, lineEnd, isUser = false, preset = preset, palette = palette, density = density)
            }
            LineKind.USER_DIALOGUE -> {
                applyBaseDialogueStyle(out, lineStart, lineEnd, isUser = true, preset = preset, palette = palette, density = density)
            }
            LineKind.THOUGHT -> {
                if (preset == Preset.PACHINKO_FEVER) {
                    if (isSlotRainbowInternal(PachinkoColorSlot.THOUGHT)) {
                        out.setSpan(RainbowNeonSpan(density), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else {
                        val thoughtGlow = if (pachinkoColorOverrides.containsKey(PachinkoColorSlot.THOUGHT)) {
                            palette.thoughtColor
                        } else {
                            Color.parseColor("#FFFF0055")
                        }
                        out.setSpan(
                            GlowTextSpan(palette.thoughtColor, thoughtGlow, (10f * density).coerceAtMost(20f)),
                            lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    out.setSpan(StyleSpan(Typeface.BOLD_ITALIC), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(0.98f), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    out.setSpan(ForegroundColorSpan(palette.thoughtColor), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(StyleSpan(Typeface.ITALIC), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(0.95f), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            LineKind.NARRATION -> {
                if (preset == Preset.PACHINKO_FEVER && isSlotRainbowInternal(PachinkoColorSlot.NARRATION)) {
                    out.setSpan(RainbowNeonSpan(density), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    out.setSpan(ForegroundColorSpan(palette.narrationColor), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                // Highlight inline 「...」 quotes inside narration paragraphs (distinguishing user vs character speaker prefix)
                for (m in REGEX_INLINE_QUOTE.findAll(parsed.text)) {
                    val qs = lineStart + m.range.first
                    val qe = lineStart + m.range.last + 1
                    val beforeQuote = parsed.text.substring(0, m.range.first).trimEnd()
                    val inlineUserMatch = userNames.any { u ->
                        u.isNotEmpty() && (beforeQuote.endsWith(u, ignoreCase = true) || beforeQuote.endsWith("$u：", ignoreCase = true) || beforeQuote.endsWith("$u:", ignoreCase = true))
                    }
                    applyBaseDialogueStyle(out, qs, qe, isUser = inlineUserMatch, preset = preset, palette = palette, density = density)
                }
            }
            LineKind.BLANK -> Unit
        }

        applyParsedTokens(out, lineStart, parsed.tokens, preset, palette, density)
        applyAutomaticEmotions(
            out,
            lineStart,
            lineEnd,
            preset,
            palette,
            density,
            isDialogue = (kind == LineKind.CHAR_DIALOGUE || kind == LineKind.USER_DIALOGUE)
        )
    }

    private fun applyBaseDialogueStyle(
        out: SpannableStringBuilder,
        start: Int,
        end: Int,
        isUser: Boolean,
        preset: Preset,
        palette: Palette,
        density: Float
    ) {
        if (end <= start) return
        val text = out.subSequence(start, end).toString()
        val dialogueSlot = if (isUser) PachinkoColorSlot.USER_DIALOGUE else PachinkoColorSlot.CHAR_DIALOGUE
        if (preset == Preset.PACHINKO_FEVER && isSlotRainbowInternal(dialogueSlot)) {
            out.setSpan(RainbowNeonSpan(density), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            val color = if (isUser) palette.userDialogueColor else palette.charDialogueColor
            out.setSpan(ForegroundColorSpan(color), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        // Subtle whisper auto-detection for soft ellipsis-heavy or whisper-hinted lines
        val isAutoWhisper = !isUser &&
            (REGEX_WHISPER_HINT.containsMatchIn(text) ||
                (text.length <= 28 && (text.contains("……") || text.contains("...") && !text.contains("！"))))
        val isStrongPunchline = !isUser &&
            text.length in 3..26 &&
            (text.contains("！！") || text.contains("っ！") || text.contains("ッ！"))

        when {
            isAutoWhisper -> {
                if (preset == Preset.PACHINKO_FEVER && isSlotRainbowInternal(PachinkoColorSlot.WHISPER)) {
                    out.setSpan(RainbowNeonSpan(density), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    out.setSpan(ForegroundColorSpan(palette.whisperColor), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                out.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(RelativeSizeSpan(palette.whisperScale), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (preset == Preset.PACHINKO_FEVER) {
                    out.setSpan(PachinkoLetterSpacingSpan(0.14f), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            isStrongPunchline -> {
                out.setSpan(StyleSpan(Typeface.BOLD), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(RelativeSizeSpan(palette.charDialogueScale + 0.08f), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (preset == Preset.PACHINKO_FEVER && !lightweightMode && (end - start) <= 20) {
                    applyPerCharRainbowShake(out, start, end, density)
                } else if (preset == Preset.CASINO_FEVER || preset == Preset.PACHINKO_FEVER) {
                    out.setSpan(RainbowNeonSpan(density, withUnderline = (preset == Preset.PACHINKO_FEVER)), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            else -> {
                if (!isUser) {
                    out.setSpan(StyleSpan(Typeface.BOLD), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(palette.charDialogueScale), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }

        // Accent color on opening/closing Japanese quotation marks
        if (!isUser && end - start >= 2) {
            val first = out[start]
            val last = out[end - 1]
            val quoteRainbow = (preset == Preset.PACHINKO_FEVER && isSlotRainbowInternal(PachinkoColorSlot.QUOTE_ACCENT))
            val useCustomQuoteColor = (preset == Preset.PACHINKO_FEVER && pachinkoColorOverrides.containsKey(PachinkoColorSlot.QUOTE_ACCENT))
            if (first == '「' || first == '『') {
                val qSpan: Any = when {
                    quoteRainbow -> RainbowNeonSpan(density)
                    (preset == Preset.CASINO_FEVER || preset == Preset.PACHINKO_FEVER) && !useCustomQuoteColor -> CasinoGoldShimmerTextSpan(density)
                    else -> ForegroundColorSpan(palette.quoteAccentColor)
                }
                out.setSpan(qSpan, start, start + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (last == '」' || last == '』') {
                val qSpan: Any = when {
                    quoteRainbow -> RainbowNeonSpan(density)
                    (preset == Preset.CASINO_FEVER || preset == Preset.PACHINKO_FEVER) && !useCustomQuoteColor -> CasinoGoldShimmerTextSpan(density)
                    else -> ForegroundColorSpan(palette.quoteAccentColor)
                }
                out.setSpan(qSpan, end - 1, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private enum class TokenKind { EMPHASIS, WHISPER, MARKER, ITALIC }
    private data class InlineToken(val kind: TokenKind, val start: Int, val end: Int)
    private data class ParsedInline(val text: String, val tokens: List<InlineToken>)

    private fun parseInlineMarkup(input: String): ParsedInline {
        val sb = StringBuilder(input.length)
        val tokens = mutableListOf<InlineToken>()
        var i = 0
        val n = input.length

        while (i < n) {
            // **emphasis**
            if (i + 1 < n && input[i] == '*' && input[i + 1] == '*') {
                val close = input.indexOf("**", i + 2)
                if (close > i + 2) {
                    val inner = input.substring(i + 2, close)
                    val s = sb.length
                    sb.append(inner)
                    tokens.add(InlineToken(TokenKind.EMPHASIS, s, sb.length))
                    i = close + 2
                    continue
                }
            }
            // ==marker== or =marker= (single-equals tolerance for LLM outputs like =腋=)
            if (input[i] == '=') {
                val dbl = i + 1 < n && input[i + 1] == '='
                if (dbl) {
                    val close = input.indexOf("==", i + 2)
                    if (close > i + 2) {
                        val inner = input.substring(i + 2, close)
                        val s = sb.length
                        sb.append(inner)
                        tokens.add(InlineToken(TokenKind.MARKER, s, sb.length))
                        i = close + 2
                        continue
                    }
                } else {
                    val close = input.indexOf('=', i + 1)
                    if (close > i + 1 && (close - (i + 1)) <= 24) {
                        val inner = input.substring(i + 1, close)
                        if (inner.isNotBlank() && !inner.contains('\n') && !inner.startsWith(' ') && !inner.endsWith(' ')) {
                            val s = sb.length
                            sb.append(inner)
                            tokens.add(InlineToken(TokenKind.MARKER, s, sb.length))
                            i = close + 1
                            continue
                        }
                    }
                }
            }
            // `marker` (single backtick highlight tolerance for LLM outputs like `汗`)
            if (input[i] == '`') {
                val close = input.indexOf('`', i + 1)
                if (close > i + 1 && (close - (i + 1)) <= 30) {
                    val inner = input.substring(i + 1, close)
                    if (inner.isNotBlank() && !inner.contains('\n')) {
                        val s = sb.length
                        sb.append(inner)
                        tokens.add(InlineToken(TokenKind.MARKER, s, sb.length))
                        i = close + 1
                        continue
                    }
                }
            }
            // ~~whisper~~ or ~whisper~
            if (input[i] == '~') {
                val dbl = i + 1 < n && input[i + 1] == '~'
                val delim = if (dbl) "~~" else "~"
                val close = input.indexOf(delim, i + delim.length)
                if (close > i + delim.length) {
                    val inner = input.substring(i + delim.length, close)
                    val s = sb.length
                    sb.append(inner)
                    tokens.add(InlineToken(TokenKind.WHISPER, s, sb.length))
                    i = close + delim.length
                    continue
                }
            }
            // *italic* (single asterisk)
            if (input[i] == '*' && (i + 1 >= n || input[i + 1] != '*')) {
                val close = input.indexOf('*', i + 1)
                if (close > i + 1 && (close + 1 >= n || input[close + 1] != '*')) {
                    val inner = input.substring(i + 1, close)
                    val s = sb.length
                    sb.append(inner)
                    tokens.add(InlineToken(TokenKind.ITALIC, s, sb.length))
                    i = close + 1
                    continue
                }
            }
            sb.append(input[i])
            i++
        }
        return ParsedInline(sb.toString(), tokens)
    }

    private fun applyParsedTokens(
        out: SpannableStringBuilder,
        baseOffset: Int,
        tokens: List<InlineToken>,
        preset: Preset,
        palette: Palette,
        density: Float
    ) {
        val isCasino = (preset == Preset.CASINO_FEVER)
        val isPachinko = (preset == Preset.PACHINKO_FEVER)
        for (token in tokens) {
            val s = baseOffset + token.start
            val e = baseOffset + token.end
            if (s < 0 || e > out.length || e <= s) continue
            when (token.kind) {
                TokenKind.EMPHASIS -> {
                    if (isPachinko) {
                        if (isSlotRainbowInternal(PachinkoColorSlot.EMPHASIS)) {
                            if (!lightweightMode && (e - s) <= 20) {
                                applyPerCharRainbowShake(out, s, e, density)
                            } else {
                                out.setSpan(RainbowNeonSpan(density, withUnderline = true), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        } else {
                            out.setSpan(
                                GlowTextSpan(palette.emphasisColor, palette.emphasisColor, (9f * density).coerceAtMost(18f)),
                                s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                        }
                    } else if (isCasino) {
                        out.setSpan(RainbowNeonSpan(density, withUnderline = false), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else {
                        out.setSpan(
                            GlowTextSpan(palette.emphasisColor, palette.emphasisGlowColor, palette.emphasisGlowRadius),
                            s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    out.setSpan(StyleSpan(Typeface.BOLD), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(palette.emphasisScale), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                TokenKind.WHISPER -> {
                    if (isPachinko && isSlotRainbowInternal(PachinkoColorSlot.WHISPER)) {
                        out.setSpan(RainbowNeonSpan(density), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else {
                        out.setSpan(ForegroundColorSpan(palette.whisperColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    out.setSpan(StyleSpan(Typeface.ITALIC), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(palette.whisperScale), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (isPachinko) {
                        out.setSpan(PachinkoLetterSpacingSpan(0.14f), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                TokenKind.MARKER -> {
                    if (isPachinko) {
                        applyPerCharTigerStripeMarker(out, s, e, density)
                    } else if (isCasino) {
                        applyPerCharCasinoGoldMarker(out, s, e, density)
                    } else {
                        out.setSpan(BackgroundColorSpan(palette.markerBgColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(ForegroundColorSpan(palette.markerTextColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(StyleSpan(Typeface.BOLD), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                TokenKind.ITALIC -> {
                    out.setSpan(ForegroundColorSpan(palette.thoughtColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(StyleSpan(Typeface.ITALIC), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
    }

    private fun applyAutomaticEmotions(
        out: SpannableStringBuilder,
        start: Int,
        end: Int,
        preset: Preset,
        palette: Palette,
        density: Float,
        isDialogue: Boolean
    ) {
        if (end <= start) return
        val segment = out.subSequence(start, end).toString()
        val isCasino = (preset == Preset.CASINO_FEVER || preset == Preset.PACHINKO_FEVER)

        // Hearts get rose-pink glow & slight scale up (pulsing neon in CASINO_FEVER)
        for (m in REGEX_HEART.findAll(segment)) {
            val hs = start + m.range.first
            val he = start + m.range.last + 1
            if (preset == Preset.PACHINKO_FEVER && isSlotRainbowInternal(PachinkoColorSlot.HEART)) {
                out.setSpan(RainbowNeonSpan(density), hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (preset == Preset.PACHINKO_FEVER && pachinkoColorOverrides.containsKey(PachinkoColorSlot.HEART)) {
                out.setSpan(
                    GlowTextSpan(palette.heartColor, palette.heartColor, (8f * density).coerceAtMost(16f)),
                    hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            } else if (isCasino) {
                out.setSpan(PulsingHeartSpan(density), hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else {
                out.setSpan(
                    GlowTextSpan(palette.heartColor, palette.heartGlowColor, 6f),
                    hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            out.setSpan(RelativeSizeSpan(palette.heartScale), hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** Applies rose/neon text color with soft glow shadow. */
    private class GlowTextSpan(
        private val textColor: Int,
        private val glowColor: Int,
        private val glowRadius: Float
    ) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            tp.shader = null
            tp.color = textColor
            if (glowRadius > 0f && glowColor != Color.TRANSPARENT) {
                if (!lightweightMode) tp.setShadowLayer(glowRadius, 0f, 0f, glowColor) else tp.clearShadowLayer()
            }
        }
    }

    /** Draws a slim vertical accent bar on the left side of inner-thought paragraphs. */
    private class ThoughtBarSpan(
        private val barColor: Int,
        private val barWidthPx: Float,
        private val gapPx: Int
    ) : LeadingMarginSpan {
        override fun getLeadingMargin(first: Boolean): Int = (barWidthPx + gapPx).toInt()

        override fun drawLeadingMargin(
            c: Canvas,
            p: Paint,
            x: Int,
            dir: Int,
            top: Int,
            baseline: Int,
            bottom: Int,
            text: CharSequence,
            start: Int,
            end: Int,
            first: Boolean,
            layout: Layout
        ) {
            if (barColor == Color.TRANSPARENT) return
            val oldStyle = p.style
            val oldColor = p.color
            p.style = Paint.Style.FILL
            p.color = barColor
            val left = x.toFloat()
            val right = left + dir * barWidthPx
            c.drawRoundRect(
                RectF(minOf(left, right), top.toFloat(), maxOf(left, right), bottom.toFloat()),
                barWidthPx / 2f,
                barWidthPx / 2f,
                p
            )
            p.style = oldStyle
            p.color = oldColor
        }
    }

    /** Draws a compact pill badge for short speaker names (e.g. ケニー). */
    private class RoundedBadgeSpan(
        private val bgColor: Int,
        private val textColor: Int,
        private val cornerRadiusPx: Float,
        private val padHPx: Float
    ) : ReplacementSpan() {
        override fun getSize(
            paint: Paint,
            text: CharSequence,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?
        ): Int {
            val prevBold = paint.isFakeBoldText
            paint.isFakeBoldText = true
            val width = (paint.measureText(text, start, end) + padHPx * 2f).toInt()
            paint.isFakeBoldText = prevBold
            return width
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint
        ) {
            val prevColor = paint.color
            val prevBold = paint.isFakeBoldText
            paint.isFakeBoldText = true
            val textWidth = paint.measureText(text, start, end)
            val fm = paint.fontMetrics
            val rectTop = y + fm.ascent - 2f
            val rectBottom = y + fm.descent + 2f
            val rect = RectF(x, rectTop, x + textWidth + padHPx * 2f, rectBottom)

            if (bgColor != Color.TRANSPARENT) {
                paint.color = bgColor
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, paint)
            }
            paint.color = textColor
            canvas.drawText(text, start, end, x + padHPx, y.toFloat(), paint)

            paint.color = prevColor
            paint.isFakeBoldText = prevBold
        }
    }

    /**
     * Pachinko / casino fever rainbow neon text span:
     * Smoothly scrolls a multi-stop rainbow LinearGradient with a cycling neon outer glow.
     * Pre-allocates gradient/matrix/HSV buffer to avoid per-frame GC allocations.
     */
    private class RainbowNeonSpan(private val density: Float, private val withUnderline: Boolean = false) : CharacterStyle(), UpdateAppearance {
        private val cycleWidthPx = (165f * density).coerceAtLeast(180f)
        private val shader = LinearGradient(
            0f, 0f, cycleWidthPx, 0f,
            intArrayOf(
                Color.parseColor("#FF2A6D"),
                Color.parseColor("#FF9F1C"),
                Color.parseColor("#FFE600"),
                Color.parseColor("#00FF9D"),
                Color.parseColor("#00E5FF"),
                Color.parseColor("#B84DFF"),
                Color.parseColor("#FF2A6D")
            ),
            null,
            Shader.TileMode.REPEAT
        )
        private val matrix = Matrix()
        private val hsv = floatArrayOf(0f, 0.85f, 1f)

        override fun updateDrawState(tp: TextPaint) {
            val phase = animationPhase
            matrix.setTranslate(phase * cycleWidthPx, 0f)
            shader.setLocalMatrix(matrix)
            tp.shader = shader
            hsv[0] = (phase * 360f) % 360f
            val glowColor = Color.HSVToColor(235, hsv)
            val pulse = 0.85f + 0.25f * sin(phase * 2.0 * PI).toFloat()
            if (!lightweightMode) tp.setShadowLayer((10f * density * pulse).coerceAtMost(24f), 0f, 0f, glowColor) else tp.clearShadowLayer()
            if (withUnderline) {
                tp.isUnderlineText = true
            }
        }
    }

    /**
     * Shimmering metallic casino-gold text span for brackets and longer highlighted phrases.
     */
    private class CasinoGoldShimmerTextSpan(private val density: Float) : CharacterStyle(), UpdateAppearance {
        private val cycleWidthPx = (90f * density).coerceAtLeast(100f)
        private val shader = LinearGradient(
            0f, 0f, cycleWidthPx, 0f,
            intArrayOf(
                Color.parseColor("#FFB800"),
                Color.parseColor("#FFF8C9"),
                Color.parseColor("#FFD700"),
                Color.parseColor("#FF8C00"),
                Color.parseColor("#FFB800")
            ),
            null,
            Shader.TileMode.REPEAT
        )
        private val matrix = Matrix()

        override fun updateDrawState(tp: TextPaint) {
            val phase = animationPhase
            matrix.setTranslate(phase * cycleWidthPx, 0f)
            shader.setLocalMatrix(matrix)
            tp.shader = shader
            val glowAlpha = (165 + 75 * sin(phase * 4.0 * PI)).toInt().coerceIn(110, 245)
            if (!lightweightMode) tp.setShadowLayer((7f * density).coerceAtMost(18f), 0f, 0f, Color.argb(glowAlpha, 255, 215, 0)) else tp.clearShadowLayer()
        }
    }

    /**
     * Pachinko / casino glittering gold pill with animated light sweep and twinkling 4-point sparkles.
     */
    private class CasinoGoldSparkleSpan(private val density: Float) : ReplacementSpan() {
        private val padHPx = 7f * density
        private val cornerPx = 7f * density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.35f * density).coerceAtLeast(2f)
        }
        private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#FFFDF0")
        }
        private val rect = RectF()
        private val starPath = Path()

        override fun getSize(
            paint: Paint,
            text: CharSequence,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?
        ): Int {
            val prevBold = paint.isFakeBoldText
            paint.isFakeBoldText = true
            val width = (paint.measureText(text, start, end) + padHPx * 2f).toInt()
            paint.isFakeBoldText = prevBold
            return width
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint
        ) {
            val phase = animationPhase
            val prevColor = paint.color
            val prevBold = paint.isFakeBoldText
            val prevShader = paint.shader

            paint.isFakeBoldText = true
            val textWidth = paint.measureText(text, start, end)
            val fm = paint.fontMetrics
            val rectTop = y + fm.ascent - 2f * density
            val rectBottom = y + fm.descent + 2f * density
            val pillWidth = textWidth + padHPx * 2f
            rect.set(x, rectTop, x + pillWidth, rectBottom)

            // Deep casino burgundy-gold translucent backdrop
            bgPaint.color = Color.parseColor("#A6261400")
            canvas.drawRoundRect(rect, cornerPx, cornerPx, bgPaint)

            // Animated sweeping light band clipped inside the pill
            val saveCount = canvas.save()
            canvas.clipRect(rect)
            val sweepPos = x - pillWidth * 0.4f + ((phase * 1.8f) % 1.8f) * pillWidth
            val bandW = (18f * density).coerceAtLeast(20f)
            sweepPaint.color = Color.argb(95, 255, 248, 195)
            canvas.drawRect(sweepPos, rectTop, sweepPos + bandW, rectBottom, sweepPaint)
            canvas.restoreToCount(saveCount)

            // Shimmering gold neon border
            val shimmer = (0.5f + 0.5f * sin(phase * 4.0 * PI).toFloat())
            val borderG = (195 + (55 * shimmer).toInt()).coerceIn(190, 255)
            val borderB = (25 + (140 * shimmer).toInt()).coerceIn(20, 200)
            borderPaint.color = Color.rgb(255, borderG, borderB)
            canvas.drawRoundRect(rect, cornerPx, cornerPx, borderPaint)

            // Sparkling champagne-gold text
            paint.shader = null
            paint.color = Color.parseColor("#FFFBE6")
            paint.setShadowLayer((5f * density).coerceAtMost(14f), 0f, 0f, Color.argb(220, 255, 200, 0))
            canvas.drawText(text, start, end, x + padHPx, y.toFloat(), paint)

            // Two out-of-phase 4-point casino sparkles at corners
            val s1 = (0.35f + 0.65f * ((sin(phase * 4.0 * PI) + 1.0) * 0.5).toFloat())
            val s2 = (0.35f + 0.65f * ((cos(phase * 4.0 * PI) + 1.0) * 0.5).toFloat())
            drawSparkleStar(canvas, rect.left + 3f * density, rect.top + 3f * density, 4.2f * density * s1, (255 * s1).toInt())
            drawSparkleStar(canvas, rect.right - 3f * density, rect.bottom - 3f * density, 3.8f * density * s2, (255 * s2).toInt())

            paint.shader = prevShader
            paint.color = prevColor
            paint.isFakeBoldText = prevBold
            paint.clearShadowLayer()
        }

        private fun drawSparkleStar(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
            if (r <= 0.5f) return
            val inner = r * 0.28f
            starPath.reset()
            starPath.moveTo(cx, cy - r)
            starPath.lineTo(cx + inner, cy - inner)
            starPath.lineTo(cx + r, cy)
            starPath.lineTo(cx + inner, cy + inner)
            starPath.lineTo(cx, cy + r)
            starPath.lineTo(cx - inner, cy + inner)
            starPath.lineTo(cx - r, cy)
            starPath.lineTo(cx - inner, cy - inner)
            starPath.close()
            sparklePaint.alpha = alpha.coerceIn(40, 255)
            canvas.drawPath(starPath, sparklePaint)
        }
    }

    /** Pulsing neon pink/gold glow for hearts in CASINO_FEVER mode. */
    private class PulsingHeartSpan(private val density: Float) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            val pulse = ((sin(animationPhase * 4.0 * PI) + 1.0) * 0.5).toFloat()
            val g = (42 + (115 * pulse).toInt()).coerceIn(42, 175)
            val b = (133 + (75 * pulse).toInt()).coerceIn(130, 225)
            tp.color = Color.rgb(255, g, b)
            val radius = ((5.5f + 6.5f * pulse) * density).coerceAtMost(22f)
            if (!lightweightMode) tp.setShadowLayer(radius, 0f, 0f, Color.argb(235, 255, 42, 133)) else tp.clearShadowLayer()
        }
    }

    /** Scrolling rainbow-gold neon vertical bar for inner-thought paragraphs in CASINO_FEVER mode. */
    private class CasinoThoughtBarSpan(
        private val barWidthPx: Float,
        private val gapPx: Int,
        density: Float,
        vividPrimary: Boolean = false
    ) : LeadingMarginSpan {
        private val cycleHeightPx = (120f * density).coerceAtLeast(130f)
        private val shader = LinearGradient(
            0f, 0f, 0f, cycleHeightPx,
            if (vividPrimary) {
                intArrayOf(
                    Color.parseColor("#FF0000"),
                    Color.parseColor("#FFFF00"),
                    Color.parseColor("#00FF00"),
                    Color.parseColor("#00FFFF"),
                    Color.parseColor("#FF00FF"),
                    Color.parseColor("#FF0000")
                )
            } else {
                intArrayOf(
                    Color.parseColor("#FFD700"),
                    Color.parseColor("#FF2A85"),
                    Color.parseColor("#00E5FF"),
                    Color.parseColor("#B84DFF"),
                    Color.parseColor("#FFD700")
                )
            },
            null,
            Shader.TileMode.REPEAT
        )
        private val matrix = Matrix()
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = this@CasinoThoughtBarSpan.shader
        }
        private val barRect = RectF()

        override fun getLeadingMargin(first: Boolean): Int = (barWidthPx + gapPx).toInt()

        override fun drawLeadingMargin(
            c: Canvas,
            p: Paint,
            x: Int,
            dir: Int,
            top: Int,
            baseline: Int,
            bottom: Int,
            text: CharSequence,
            start: Int,
            end: Int,
            first: Boolean,
            layout: Layout
        ) {
            matrix.setTranslate(0f, animationPhase * cycleHeightPx)
            shader.setLocalMatrix(matrix)
            val left = x.toFloat()
            val right = left + dir * barWidthPx
            barRect.set(minOf(left, right), top.toFloat(), maxOf(left, right), bottom.toFloat())
            c.drawRoundRect(barRect, barWidthPx / 2f, barWidthPx / 2f, barPaint)
        }
    }

    /**
     * Pachinko fever rainbow text with subtle live wave/tremble vibration for short emphasis spans.
     */
    /**
     * 1文字ずつ PachinkoRainbowShakeSpan を付与することで、行末での自然な折り返し改行を維持しながら
     * 滑らかな波打ち虹シェイク演出を実現する（ReplacementSpanの1行はみ出し防止）。
     */
    /**
     * 虎柄マーカーを1文字（コードポイント）単位で連続リボン描画する。
     * 行末で自然に折り返され右端はみ出しを防ぎつつ、黒縁＋純白文字＋暗めスクリムで曇りなくくっきり読める。
     */
    private fun applyPerCharTigerStripeMarker(out: SpannableStringBuilder, start: Int, end: Int, density: Float) {
        var idx = start
        while (idx < end) {
            val step = Character.charCount(Character.codePointAt(out, idx)).coerceAtLeast(1)
            val next = (idx + step).coerceAtMost(end)
            out.setSpan(
                TigerStripeCharSpan(density, isFirst = (idx == start), isLast = (next == end)),
                idx,
                next,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            idx = next
        }
    }

    /**
     * カジノゴールドマーカーを1文字（コードポイント）単位で連続リボン描画する。
     * 深いダークゴールド背景＋金上下ライン＋黒縁純白文字で曇りを排除し、行末折り返しにも対応する。
     */
    private fun applyPerCharCasinoGoldMarker(out: SpannableStringBuilder, start: Int, end: Int, density: Float) {
        var idx = start
        while (idx < end) {
            val step = Character.charCount(Character.codePointAt(out, idx)).coerceAtLeast(1)
            val next = (idx + step).coerceAtMost(end)
            out.setSpan(
                CasinoGoldCharSpan(density, isFirst = (idx == start), isLast = (next == end)),
                idx,
                next,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            idx = next
        }
    }

    private class TigerStripeCharSpan(
        private val density: Float,
        private val isFirst: Boolean,
        private val isLast: Boolean
    ) : ReplacementSpan() {
        private val padSide = 4.5f * density
        private val stripeCyclePx = (24f * density).coerceAtLeast(24f)
        private val stripeShader = LinearGradient(
            0f, 0f, stripeCyclePx, stripeCyclePx,
            intArrayOf(
                Color.parseColor("#E6141008"),
                Color.parseColor("#E6141008"),
                Color.parseColor("#E8FFB800"),
                Color.parseColor("#E8FFE066"),
                Color.parseColor("#E6141008")
            ),
            floatArrayOf(0f, 0.36f, 0.42f, 0.78f, 0.84f),
            Shader.TileMode.REPEAT
        )
        private val matrix = Matrix()
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = this@TigerStripeCharSpan.stripeShader
        }
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#85080604")
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.5f * density).coerceAtLeast(2f)
        }
        private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#FFFDF0")
        }
        private val starPath = Path()

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val prevBold = paint.isFakeBoldText
            paint.isFakeBoldText = true
            val textW = kotlin.math.ceil(paint.measureText(text, start, end).toDouble()).toInt()
            paint.isFakeBoldText = prevBold
            val leftP = if (isFirst) kotlin.math.ceil(padSide.toDouble()).toInt() else 0
            val rightP = if (isLast) kotlin.math.ceil(padSide.toDouble()).toInt() else 0
            return textW + leftP + rightP
        }

        override fun draw(
            canvas: Canvas, text: CharSequence, start: Int, end: Int,
            x: Float, top: Int, y: Int, bottom: Int, paint: Paint
        ) {
            val prevColor = paint.color
            val prevBold = paint.isFakeBoldText
            val prevShader = paint.shader
            val prevStyle = paint.style
            val prevStroke = paint.strokeWidth

            paint.isFakeBoldText = true
            val textW = kotlin.math.ceil(paint.measureText(text, start, end).toDouble()).toFloat()
            val leftPad = if (isFirst) padSide else 0f
            val rightPad = if (isLast) padSide else 0f
            val cellW = textW + leftPad + rightPad

            val fm = paint.fontMetrics
            val rectTop = y + fm.ascent - 1.5f * density
            val rectBottom = y + fm.descent + 1.5f * density
            val bgLeft = if (isFirst) x else x - 0.75f
            val bgRight = if (isLast) x + cellW else x + cellW + 0.75f

            val phase = if (lightweightMode) 0f else animationPhase
            matrix.setTranslate(phase * stripeCyclePx * 2f, 0f)
            stripeShader.setLocalMatrix(matrix)

            // 1. 連続虎柄ストライプ背景 + 暗めスクリム（文字の背後に曇りが出ない高コントラスト下地）
            canvas.drawRect(bgLeft, rectTop, bgRight, rectBottom, bgPaint)
            canvas.drawRect(bgLeft, rectTop, bgRight, rectBottom, scrimPaint)

            // 2. 上下のゴールド枠ライン（端文字のみ左右ラインも描画）
            val shimmer = if (lightweightMode) 0f else (0.5f + 0.5f * sin(phase * 6.0 * PI).toFloat())
            borderPaint.color = if (shimmer > 0.65f) Color.parseColor("#FFFFF0A0") else Color.parseColor("#FFFFB800")
            canvas.drawLine(bgLeft, rectTop, bgRight, rectTop, borderPaint)
            canvas.drawLine(bgLeft, rectBottom, bgRight, rectBottom, borderPaint)
            if (isFirst) canvas.drawLine(x, rectTop, x, rectBottom, borderPaint)
            if (isLast) canvas.drawLine(x + cellW, rectTop, x + cellW, rectBottom, borderPaint)

            // 3. 文字本体: くっきり黒縁アウトライン + 曇りゼロの純白フィル
            val textX = x + leftPad
            paint.shader = null
            paint.clearShadowLayer()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (2.2f * density).coerceAtLeast(2.4f)
            paint.color = Color.argb(242, 8, 6, 12)
            canvas.drawText(text, start, end, textX, y.toFloat(), paint)

            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#FFFFFF")
            canvas.drawText(text, start, end, textX, y.toFloat(), paint)

            // 4. 通常モード時は先頭・末尾の角に小さなキラ星
            if (!lightweightMode && isFirst) {
                val s1 = (0.45f + 0.55f * ((sin(phase * 6.0 * PI) + 1.0) * 0.5).toFloat())
                drawCornerStar(canvas, x + 2f * density, rectTop + 2f * density, 3.8f * density * s1, (240 * s1).toInt())
            }
            if (!lightweightMode && isLast) {
                val s2 = (0.45f + 0.55f * ((cos(phase * 6.0 * PI) + 1.0) * 0.5).toFloat())
                drawCornerStar(canvas, x + cellW - 2f * density, rectTop + 2f * density, 3.6f * density * s2, (240 * s2).toInt())
            }

            paint.style = prevStyle
            paint.strokeWidth = prevStroke
            paint.shader = prevShader
            paint.color = prevColor
            paint.isFakeBoldText = prevBold
        }

        private fun drawCornerStar(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
            if (r <= 0.5f || alpha <= 5) return
            sparklePaint.alpha = alpha.coerceIn(0, 255)
            starPath.reset()
            starPath.moveTo(cx, cy - r)
            starPath.lineTo(cx + r * 0.25f, cy - r * 0.25f)
            starPath.lineTo(cx + r, cy)
            starPath.lineTo(cx + r * 0.25f, cy + r * 0.25f)
            starPath.lineTo(cx, cy + r)
            starPath.lineTo(cx - r * 0.25f, cy + r * 0.25f)
            starPath.lineTo(cx - r, cy)
            starPath.lineTo(cx - r * 0.25f, cy - r * 0.25f)
            starPath.close()
            canvas.drawPath(starPath, sparklePaint)
        }
    }

    private class CasinoGoldCharSpan(
        private val density: Float,
        private val isFirst: Boolean,
        private val isLast: Boolean
    ) : ReplacementSpan() {
        private val padSide = 4.5f * density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#BD241200")
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.35f * density).coerceAtLeast(1.8f)
        }

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val prevBold = paint.isFakeBoldText
            paint.isFakeBoldText = true
            val textW = kotlin.math.ceil(paint.measureText(text, start, end).toDouble()).toInt()
            paint.isFakeBoldText = prevBold
            val leftP = if (isFirst) kotlin.math.ceil(padSide.toDouble()).toInt() else 0
            val rightP = if (isLast) kotlin.math.ceil(padSide.toDouble()).toInt() else 0
            return textW + leftP + rightP
        }

        override fun draw(
            canvas: Canvas, text: CharSequence, start: Int, end: Int,
            x: Float, top: Int, y: Int, bottom: Int, paint: Paint
        ) {
            val prevColor = paint.color
            val prevBold = paint.isFakeBoldText
            val prevShader = paint.shader
            val prevStyle = paint.style
            val prevStroke = paint.strokeWidth

            paint.isFakeBoldText = true
            val textW = kotlin.math.ceil(paint.measureText(text, start, end).toDouble()).toFloat()
            val leftPad = if (isFirst) padSide else 0f
            val rightPad = if (isLast) padSide else 0f
            val cellW = textW + leftPad + rightPad

            val fm = paint.fontMetrics
            val rectTop = y + fm.ascent - 1.5f * density
            val rectBottom = y + fm.descent + 1.5f * density
            val bgLeft = if (isFirst) x else x - 0.75f
            val bgRight = if (isLast) x + cellW else x + cellW + 0.75f

            canvas.drawRect(bgLeft, rectTop, bgRight, rectBottom, bgPaint)

            val phase = if (lightweightMode) 0f else animationPhase
            val shimmer = (0.5f + 0.5f * sin(phase * 4.0 * PI).toFloat())
            val borderG = (195 + (55 * shimmer).toInt()).coerceIn(190, 255)
            val borderB = (25 + (140 * shimmer).toInt()).coerceIn(20, 200)
            borderPaint.color = Color.argb(235, 255, borderG, borderB)
            canvas.drawLine(bgLeft, rectTop, bgRight, rectTop, borderPaint)
            canvas.drawLine(bgLeft, rectBottom, bgRight, rectBottom, borderPaint)
            if (isFirst) canvas.drawLine(x, rectTop, x, rectBottom, borderPaint)
            if (isLast) canvas.drawLine(x + cellW, rectTop, x + cellW, rectBottom, borderPaint)

            val textX = x + leftPad
            paint.shader = null
            paint.clearShadowLayer()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (2.0f * density).coerceAtLeast(2.2f)
            paint.color = Color.argb(235, 14, 8, 4)
            canvas.drawText(text, start, end, textX, y.toFloat(), paint)

            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#FFFDF5")
            canvas.drawText(text, start, end, textX, y.toFloat(), paint)

            paint.style = prevStyle
            paint.strokeWidth = prevStroke
            paint.shader = prevShader
            paint.color = prevColor
            paint.isFakeBoldText = prevBold
        }
    }

    private fun applyPerCharRainbowShake(out: SpannableStringBuilder, start: Int, end: Int, density: Float) {
        var idx = start
        var charIndex = 0
        while (idx < end) {
            val step = Character.charCount(Character.codePointAt(out, idx)).coerceAtLeast(1)
            val next = (idx + step).coerceAtMost(end)
            out.setSpan(
                PachinkoRainbowShakeSpan(density, charIndex),
                idx,
                next,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            idx = next
            charIndex++
        }
    }

    private class PachinkoRainbowShakeSpan(
        private val density: Float,
        private val charPhaseIndex: Int = 0
    ) : ReplacementSpan() {
        private val cycleWidthPx = (150f * density).coerceAtLeast(160f)
        private val shader = LinearGradient(
            0f, 0f, cycleWidthPx, 0f,
            intArrayOf(
                Color.parseColor("#FF1744"),
                Color.parseColor("#FF9100"),
                Color.parseColor("#FFEE00"),
                Color.parseColor("#00E676"),
                Color.parseColor("#00E5FF"),
                Color.parseColor("#D500F9"),
                Color.parseColor("#FF1744")
            ),
            null,
            Shader.TileMode.REPEAT
        )
        private val matrix = Matrix()
        private val hsv = floatArrayOf(0f, 0.9f, 1f)

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val prevBold = paint.isFakeBoldText
            paint.isFakeBoldText = true
            val w = paint.measureText(text, start, end).toInt()
            paint.isFakeBoldText = prevBold
            return w
        }

        override fun draw(
            canvas: Canvas, text: CharSequence, start: Int, end: Int,
            x: Float, top: Int, y: Int, bottom: Int, paint: Paint
        ) {
            val phase = animationPhase
            val prevShader = paint.shader
            val prevColor = paint.color
            val prevBold = paint.isFakeBoldText

            paint.isFakeBoldText = true
            matrix.setTranslate(phase * cycleWidthPx, 0f)
            shader.setLocalMatrix(matrix)
            paint.shader = shader

            hsv[0] = (phase * 360f) % 360f
            val glowColor = Color.HSVToColor(240, hsv)
            paint.setShadowLayer((11f * density).coerceAtMost(24f), 0f, 0f, glowColor)

            // Feature 1: Crisp black stroke outline + outer rainbow neon glow for ultra-legibility over any wallpaper
            val prevStyle = paint.style
            val prevStroke = paint.strokeWidth
            var cx = x
            for (i in start until end) {
                // 虹色グラデーション・ネオン発光のみ維持し、文字の揺れ（上下波・横振動）は撤廃
                val drawX = cx
                val drawY = y.toFloat()

                // Pass 1: crisp dark outline behind glyph
                paint.shader = null
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = (2.6f * density).coerceAtLeast(3f)
                paint.color = Color.argb(235, 10, 8, 18)
                paint.clearShadowLayer()
                canvas.drawText(text, i, i + 1, drawX, drawY, paint)

                // Pass 2: rainbow gradient fill + outer neon glow
                paint.style = Paint.Style.FILL
                paint.shader = shader
                paint.setShadowLayer((11f * density).coerceAtMost(24f), 0f, 0f, glowColor)
                canvas.drawText(text, i, i + 1, drawX, drawY, paint)

                cx += paint.measureText(text, i, i + 1)
            }
            // Rightward-flowing rainbow guided underline below the emphasized phrase
            val underlineTop = y + 3.2f * density
            val underlineBottom = underlineTop + (2.6f * density).coerceAtLeast(3f)
            paint.style = Paint.Style.FILL
            paint.shader = shader
            paint.setShadowLayer((6f * density).coerceAtMost(14f), 0f, 0f, glowColor)
            canvas.drawRoundRect(
                x,
                underlineTop,
                cx,
                underlineBottom,
                1.5f * density,
                1.5f * density,
                paint
            )

            paint.style = prevStyle
            paint.strokeWidth = prevStroke

            paint.shader = prevShader
            paint.color = prevColor
            paint.isFakeBoldText = prevBold
            paint.clearShadowLayer()
        }
    }

    /**
     * Pachinko "激アツ 虎柄 (Tiger-Stripe)" animated badge with scrolling gold-black stripes and sparkles.
     */
    private class TigerStripeSparkleSpan(private val density: Float) : ReplacementSpan() {
        private val padHPx = 8f * density
        private val cornerPx = 7f * density
        private val stripeCyclePx = (24f * density).coerceAtLeast(24f)
        private val stripeShader = LinearGradient(
            0f, 0f, stripeCyclePx, stripeCyclePx,
            intArrayOf(
                Color.parseColor("#E6141008"),
                Color.parseColor("#E6141008"),
                Color.parseColor("#F0FFB800"),
                Color.parseColor("#F0FFE066"),
                Color.parseColor("#E6141008")
            ),
            floatArrayOf(0f, 0.36f, 0.42f, 0.78f, 0.84f),
            Shader.TileMode.REPEAT
        )
        private val matrix = Matrix()
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = this@TigerStripeSparkleSpan.stripeShader
        }
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#66000000")
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.6f * density).coerceAtLeast(2.2f)
        }
        private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#FFFDF0")
        }
        private val rect = RectF()
        private val starPath = Path()

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val prevBold = paint.isFakeBoldText
            paint.isFakeBoldText = true
            val w = (paint.measureText(text, start, end) + padHPx * 2f).toInt()
            paint.isFakeBoldText = prevBold
            return w
        }

        override fun draw(
            canvas: Canvas, text: CharSequence, start: Int, end: Int,
            x: Float, top: Int, y: Int, bottom: Int, paint: Paint
        ) {
            val phase = animationPhase
            val prevColor = paint.color
            val prevBold = paint.isFakeBoldText
            val prevShader = paint.shader

            paint.isFakeBoldText = true
            val textWidth = paint.measureText(text, start, end)
            val fm = paint.fontMetrics
            val rectTop = y + fm.ascent - 2.5f * density
            val rectBottom = y + fm.descent + 2.5f * density
            val pillWidth = textWidth + padHPx * 2f
            rect.set(x, rectTop, x + pillWidth, rectBottom)

            // Scrolling tiger stripe backdrop
            matrix.setTranslate(phase * stripeCyclePx * 2f, 0f)
            stripeShader.setLocalMatrix(matrix)
            canvas.drawRoundRect(rect, cornerPx, cornerPx, bgPaint)
            // Dark center scrim so white-gold text remains crisp & readable
            canvas.drawRoundRect(rect, cornerPx, cornerPx, scrimPaint)

            // Flashing red-gold border
            val shimmer = (0.5f + 0.5f * sin(phase * 6.0 * PI).toFloat())
            borderPaint.color = if (shimmer > 0.65f) Color.parseColor("#FFFFF0A0") else Color.parseColor("#FFFFB800")
            canvas.drawRoundRect(rect, cornerPx, cornerPx, borderPaint)

            // Feature 2: Intermittent holographic sheen (rests 62% of cycle, then flashes across cleanly)
            if (phase >= 0.62f && phase <= 0.94f) {
                val t = (phase - 0.62f) / 0.32f
                val save = canvas.save()
                canvas.clipRect(rect)
                val glintX = x - pillWidth * 0.25f + t * pillWidth * 1.4f
                sparklePaint.alpha = 115
                canvas.drawRect(glintX, rectTop, glintX + 16f * density, rectBottom, sparklePaint)
                canvas.restoreToCount(save)
            }

            // Feature 1: Crisp black stroke outline + pure white-gold core
            val prevStyle = paint.style
            val prevStroke = paint.strokeWidth
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (2.2f * density).coerceAtLeast(2.5f)
            paint.color = Color.argb(240, 8, 6, 12)
            paint.clearShadowLayer()
            canvas.drawText(text, start, end, x + padHPx, y.toFloat(), paint)

            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#FFFFFF")
            paint.setShadowLayer((4.5f * density).coerceAtMost(12f), 0f, 0f, Color.argb(220, 255, 215, 0))
            canvas.drawText(text, start, end, x + padHPx, y.toFloat(), paint)
            paint.style = prevStyle
            paint.strokeWidth = prevStroke

            // Twinkling corner stars
            val s1 = (0.4f + 0.6f * ((sin(phase * 6.0 * PI) + 1.0) * 0.5).toFloat())
            val s2 = (0.4f + 0.6f * ((cos(phase * 6.0 * PI) + 1.0) * 0.5).toFloat())
            drawStar(canvas, rect.left + 3f * density, rect.top + 3f * density, 4.4f * density * s1, (255 * s1).toInt())
            drawStar(canvas, rect.right - 3f * density, rect.bottom - 3f * density, 4.0f * density * s2, (255 * s2).toInt())

            paint.shader = prevShader
            paint.color = prevColor
            paint.isFakeBoldText = prevBold
            paint.clearShadowLayer()
        }

        private fun drawStar(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
            if (r <= 0.5f) return
            val inner = r * 0.28f
            starPath.reset()
            starPath.moveTo(cx, cy - r)
            starPath.lineTo(cx + inner, cy - inner)
            starPath.lineTo(cx + r, cy)
            starPath.lineTo(cx + inner, cy + inner)
            starPath.lineTo(cx, cy + r)
            starPath.lineTo(cx - inner, cy + inner)
            starPath.lineTo(cx - r, cy)
            starPath.lineTo(cx - inner, cy - inner)
            starPath.close()
            sparklePaint.alpha = alpha.coerceIn(50, 255)
            canvas.drawPath(starPath, sparklePaint)
        }
    }

    /** Computes the exact window-space RectF of a sealed line inside a TextView for glass-shatter effects. */
    private fun computeSealScreenRect(widget: View, sealStart: Int, sealEnd: Int): RectF? {
        val loc = IntArray(2)
        widget.getLocationInWindow(loc)
        val tv = widget as? TextView
        val layout = tv?.layout
        if (tv != null && layout != null && tv.text.isNotEmpty()) {
            val safeStart = sealStart.coerceIn(0, tv.text.length - 1)
            val safeEnd = (sealEnd - 1).coerceIn(safeStart, tv.text.length - 1)
            val startLine = layout.getLineForOffset(safeStart)
            val endLine = layout.getLineForOffset(safeEnd)
            val top = loc[1] + tv.totalPaddingTop + layout.getLineTop(startLine) - tv.scrollY
            val bottom = loc[1] + tv.totalPaddingTop + layout.getLineBottom(endLine) - tv.scrollY
            val left = loc[0] + tv.totalPaddingLeft
            val right = loc[0] + tv.width - tv.totalPaddingRight
            if (right > left && bottom > top) {
                return RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
            }
        }
        return RectF(
            loc[0].toFloat(),
            loc[1].toFloat(),
            (loc[0] + widget.width).toFloat(),
            (loc[1] + widget.height).toFloat()
        )
    }

    /**
     * Interactive Pachinko PUSH seal banner concealing a climax/sensual paragraph until tapped 3 times.
     * Escalates visual heat across hitCount 0 -> 1 -> 2.
     */
    private class PachinkoSealPushSpan(
        private val density: Float,
        private val hitCount: Int = 0
    ) : ReplacementSpan() {
        private val padHPx = 11f * density
        private val padVPx = 5.5f * density
        private val cornerPx = 10f * density
        private val cyclePx = (220f * density).coerceAtLeast(240f)
        private val bgShader = LinearGradient(
            0f, 0f, cyclePx, 0f,
            when (hitCount) {
                0 -> intArrayOf(
                    Color.parseColor("#F0B80000"),
                    Color.parseColor("#F0FF0066"),
                    Color.parseColor("#F0FFAA00"),
                    Color.parseColor("#F0CC00FF"),
                    Color.parseColor("#F0B80000")
                )
                1 -> intArrayOf(
                    Color.parseColor("#F5FF0000"),
                    Color.parseColor("#F5FF8800"),
                    Color.parseColor("#F5FFFF00"),
                    Color.parseColor("#F5FF00CC"),
                    Color.parseColor("#F5FF0000")
                )
                else -> intArrayOf(
                    Color.parseColor("#FFFF0000"),
                    Color.parseColor("#FFFFFF00"),
                    Color.parseColor("#FF00FF00"),
                    Color.parseColor("#FF00FFFF"),
                    Color.parseColor("#FFFF00FF"),
                    Color.parseColor("#FFFF0000")
                )
            },
            null,
            Shader.TileMode.REPEAT
        )
        private val borderShader = LinearGradient(
            0f, 0f, cyclePx, 0f,
            when (hitCount) {
                0 -> intArrayOf(
                    Color.parseColor("#FFFF00"),
                    Color.parseColor("#FF0000"),
                    Color.parseColor("#00FFFF"),
                    Color.parseColor("#FFFF00")
                )
                1 -> intArrayOf(
                    Color.parseColor("#FFFF00"),
                    Color.parseColor("#FF0000"),
                    Color.parseColor("#FF00FF"),
                    Color.parseColor("#FFFF00")
                )
                else -> intArrayOf(
                    Color.parseColor("#FFFFFF"),
                    Color.parseColor("#FFFF00"),
                    Color.parseColor("#FF0000"),
                    Color.parseColor("#00FF00"),
                    Color.parseColor("#00FFFF"),
                    Color.parseColor("#FFFFFF")
                )
            },
            null,
            Shader.TileMode.REPEAT
        )
        private val matrix = Matrix()
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = this@PachinkoSealPushSpan.bgShader
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (2.2f * density).coerceAtLeast(3f)
            shader = this@PachinkoSealPushSpan.borderShader
        }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(95, 255, 250, 210)
        }
        private val rect = RectF()

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val prevBold = paint.isFakeBoldText
            paint.isFakeBoldText = true
            val w = (paint.measureText(text, start, end) + padHPx * 2f).toInt()
            if (fm != null) {
                val extra = padVPx.toInt()
                fm.ascent -= extra
                fm.top -= extra
                fm.descent += extra
                fm.bottom += extra
            }
            paint.isFakeBoldText = prevBold
            return w
        }

        override fun draw(
            canvas: Canvas, text: CharSequence, start: Int, end: Int,
            x: Float, top: Int, y: Int, bottom: Int, paint: Paint
        ) {
            val phase = animationPhase
            val prevColor = paint.color
            val prevBold = paint.isFakeBoldText
            val prevShader = paint.shader

            paint.isFakeBoldText = true
            val textWidth = paint.measureText(text, start, end)
            val fm = paint.fontMetrics
            val pulseFreq = when (hitCount) { 0 -> 4.0; 1 -> 8.0; else -> 14.0 }
            val pulse = 0.84f + 0.16f * sin(phase * pulseFreq * PI).toFloat()
            val rectTop = y + fm.ascent - padVPx * 0.7f
            val rectBottom = y + fm.descent + padVPx * 0.7f
            val pillW = textWidth + padHPx * 2f
            rect.set(x, rectTop, x + pillW, rectBottom)

            val speedMul = 1f + hitCount * 0.65f
            matrix.setTranslate((phase * speedMul) * cyclePx, 0f)
            bgShader.setLocalMatrix(matrix)
            borderShader.setLocalMatrix(matrix)

            canvas.drawRoundRect(rect, cornerPx, cornerPx, bgPaint)

            if (phase >= 0.55f && phase <= 0.92f) {
                val t = (phase - 0.55f) / 0.37f
                val save = canvas.save()
                canvas.clipRect(rect)
                val sweepX = x - pillW * 0.25f + t * pillW * 1.4f
                canvas.drawRect(sweepX, rectTop, sweepX + 26f * density, rectBottom, sheenPaint)
                canvas.restoreToCount(save)
            }

            borderPaint.strokeWidth = (1.9f + hitCount * 0.5f + 1.0f * pulse) * density
            canvas.drawRoundRect(rect, cornerPx, cornerPx, borderPaint)

            paint.shader = null
            paint.color = if (hitCount >= 2) Color.parseColor("#FFFFFF") else Color.parseColor("#FFF8C4")
            paint.setShadowLayer((7f * density * pulse).coerceAtMost(18f), 0f, 0f, Color.argb(235, 255, 190, 0))
            canvas.drawText(text, start, end, x + padHPx, y.toFloat(), paint)

            paint.shader = prevShader
            paint.color = prevColor
            paint.isFakeBoldText = prevBold
            paint.clearShadowLayer()
        }
    }

    /**
     * Adjusts letter spacing for breathy whispers / tight punchlines in PACHINKO_FEVER mode.
     * MetricAffectingSpan として実装することで、StaticLayout の行幅計測にも letterSpacing を反映し、
     * 右端の句読点や文字が見切れるのを防ぐ。
     */
    private class PachinkoLetterSpacingSpan(private val spacing: Float) : android.text.style.MetricAffectingSpan() {
        override fun updateMeasureState(tp: TextPaint) {
            tp.letterSpacing = spacing
        }

        override fun updateDrawState(tp: TextPaint) {
            tp.letterSpacing = spacing
        }
    }

    /** Draws a vivid neon crimson-magenta backing band behind inner-thought paragraphs in PACHINKO_FEVER mode. */
    private class PachinkoThoughtGlassSpan(private val density: Float) : LineBackgroundSpan {
        private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#8852002E")
        }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.2f * density).coerceAtLeast(1.5f)
            color = Color.parseColor("#CCFF00CC")
        }
        private val bgRect = RectF()

        override fun drawBackground(
            canvas: Canvas,
            paint: Paint,
            left: Int,
            right: Int,
            top: Int,
            baseline: Int,
            bottom: Int,
            text: CharSequence,
            start: Int,
            end: Int,
            lineNumber: Int
        ) {
            bgRect.set(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
            canvas.drawRoundRect(bgRect, 5f * density, 5f * density, glassPaint)
            canvas.drawRoundRect(bgRect, 5f * density, 5f * density, rimPaint)
        }
    }

    /**
     * Renders concealed climax text as a tantalizing frosted-glass silhouette
     * that gradually sharpens slightly as the glass cracks (hitCount 0 -> 1 -> 2).
     */
    private class PachinkoFrostedGlassTextSpan(
        private val density: Float,
        private val hitCount: Int = 0
    ) : CharacterStyle(), UpdateAppearance {
        // CPU負荷の高いBlurMaskFilterを廃止し、封印中は完全透明（ネタバレ防止＆超軽量）にする
        override fun updateDrawState(tp: TextPaint) {
            tp.shader = null
            tp.maskFilter = null
            tp.clearShadowLayer()
            tp.color = Color.TRANSPARENT
        }
    }

    /**
     * Draws a thick crystal/frosted-glass pane behind concealed lines,
     * with progressive spiderweb glass & rock-like fracture cracks at hitCount 1 and 2.
     */
    private class PachinkoFrostedGlassLineBgSpan(
        private val density: Float,
        private val hitCount: Int = 0,
        private val badgeText: String = "",
        private val badgeAnchorOffset: Int = -1
    ) : LineBackgroundSpan {
        private val badgeCyclePx = (220f * density).coerceAtLeast(240f)
        private val badgeBgShader = LinearGradient(
            0f, 0f, badgeCyclePx, 0f,
            when (hitCount) {
                0 -> intArrayOf(
                    Color.parseColor("#F0B80000"),
                    Color.parseColor("#F0FF0066"),
                    Color.parseColor("#F0FFAA00"),
                    Color.parseColor("#F0CC00FF"),
                    Color.parseColor("#F0B80000")
                )
                1 -> intArrayOf(
                    Color.parseColor("#F5FF0000"),
                    Color.parseColor("#F5FF8800"),
                    Color.parseColor("#F5FFFF00"),
                    Color.parseColor("#F5FF00CC"),
                    Color.parseColor("#F5FF0000")
                )
                else -> intArrayOf(
                    Color.parseColor("#FFFF0000"),
                    Color.parseColor("#FFFFFF00"),
                    Color.parseColor("#FF00FF00"),
                    Color.parseColor("#FF00FFFF"),
                    Color.parseColor("#FFFF00FF"),
                    Color.parseColor("#FFFF0000")
                )
            },
            null,
            Shader.TileMode.REPEAT
        )
        private val badgeBorderShader = LinearGradient(
            0f, 0f, badgeCyclePx, 0f,
            intArrayOf(
                Color.parseColor("#FFFFFF"),
                Color.parseColor("#FFFF00"),
                Color.parseColor("#FF0000"),
                Color.parseColor("#00FFFF"),
                Color.parseColor("#FFFFFF")
            ),
            null,
            Shader.TileMode.REPEAT
        )
        private val badgeMatrix = Matrix()
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = this@PachinkoFrostedGlassLineBgSpan.badgeBgShader
        }
        private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (2.0f * density).coerceAtLeast(2.5f)
            shader = this@PachinkoFrostedGlassLineBgSpan.badgeBorderShader
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12.5f * density
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
            setShadowLayer(4f * density, 0f, 1f * density, Color.argb(220, 0, 0, 0))
        }
        private val badgeRect = RectF()
        private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = when (hitCount) {
                0 -> Color.argb(148, 255, 255, 255)
                1 -> Color.argb(126, 255, 255, 255)
                else -> Color.argb(104, 255, 255, 255)
            }
        }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ((1.8f + hitCount * 0.45f) * density).coerceAtLeast(2.2f)
            color = when (hitCount) {
                0 -> Color.argb(225, 255, 255, 255)
                1 -> Color.argb(242, 255, 255, 255)
                else -> Color.argb(255, 255, 255, 255)
            }
        }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(105, 255, 255, 255)
        }
        private val crackShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.BEVEL
            color = Color.argb(180, 24, 26, 30)
        }
        private val crackGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.BEVEL
            color = Color.argb(215, 255, 255, 255)
        }
        private val crackHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.BEVEL
            color = Color.argb(250, 255, 255, 255)
        }
        private val chipFacetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val bgRect = RectF()
        private val crackPath = Path()
        private val facetPath = Path()

        override fun drawBackground(
            canvas: Canvas,
            paint: Paint,
            left: Int,
            right: Int,
            top: Int,
            baseline: Int,
            bottom: Int,
            text: CharSequence,
            start: Int,
            end: Int,
            lineNumber: Int
        ) {
            val l = left.toFloat()
            val r = right.toFloat()
            val t = top.toFloat()
            val b = bottom.toFloat()
            val w = (r - l).coerceAtLeast(1f)
            val h = (b - t).coerceAtLeast(1f)
            bgRect.set(l, t, r, b)

            canvas.drawRoundRect(bgRect, 8f * density, 8f * density, glassPaint)

            // Intermittent holographic glass glint sweeping left-to-right
            val phase = animationPhase
            if (phase >= 0.55f && phase <= 0.92f) {
                val prog = (phase - 0.55f) / 0.37f
                val save = canvas.save()
                canvas.clipRect(bgRect)
                val glintX = l - w * 0.2f + prog * w * 1.35f
                canvas.drawRect(glintX, t, glintX + 32f * density, b, sheenPaint)
                canvas.restoreToCount(save)
            }

            if (hitCount >= 1) {
                val save = canvas.save()
                canvas.clipRect(bgRect)
                drawGlassCracks(canvas, l, t, w, h, lineNumber, hitCount)
                canvas.restoreToCount(save)
            }

            canvas.drawRoundRect(bgRect, 8f * density, 8f * density, rimPaint)

            // Draw the "タップで砕く" pill badge overlaid on the first sealed line without adding an extra line
            if (badgeText.isNotEmpty() && badgeAnchorOffset in start until end) {
                val shift = animationPhase * badgeCyclePx
                badgeMatrix.setTranslate(shift, 0f)
                badgeBgShader.setLocalMatrix(badgeMatrix)
                badgeBorderShader.setLocalMatrix(badgeMatrix)
                val padH = 11f * density
                val padV = 4f * density
                val textW = badgeTextPaint.measureText(badgeText)
                val fm = badgeTextPaint.fontMetrics
                val pillW = (textW + padH * 2f).coerceAtMost(w - 8f * density)
                val pillH = (fm.descent - fm.ascent) + padV * 2f
                val cx = (l + r) * 0.5f
                val cy = (t + b) * 0.5f
                badgeRect.set(cx - pillW * 0.5f, cy - pillH * 0.5f, cx + pillW * 0.5f, cy + pillH * 0.5f)
                val corner = 9f * density
                canvas.drawRoundRect(badgeRect, corner, corner, badgeBgPaint)
                canvas.drawRoundRect(badgeRect, corner, corner, badgeBorderPaint)
                val textBaseline = cy - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(badgeText, cx, textBaseline, badgeTextPaint)
            }
        }

        private fun drawGlassCracks(
            canvas: Canvas,
            l: Float,
            t: Float,
            w: Float,
            h: Float,
            lineNumber: Int,
            stage: Int
        ) {
            // Deterministic impact epicenter per line so cracks feel anchored to the physical glass
            val seed = (lineNumber * 37 + 13) % 100
            val cx = l + w * (0.34f + (seed % 32) / 100f)
            val cy = t + h * (0.42f + ((seed / 7) % 20) / 100f)

            // Stage 2: chipped dark & bright crystal facets around epicenter (like struck rock/glass)
            if (stage >= 2) {
                val facetR = (h * 0.34f).coerceAtLeast(8f * density)
                val facetOffsets = arrayOf(
                    floatArrayOf(-0.2f, -0.1f, -0.95f, -0.65f, -0.35f, -0.92f),
                    floatArrayOf(0.15f, 0.05f, 1.05f, -0.45f, 0.72f, 0.62f),
                    floatArrayOf(-0.1f, 0.2f, -0.78f, 0.85f, 0.22f, 0.95f),
                    floatArrayOf(0.25f, -0.2f, 0.82f, -0.88f, 1.25f, -0.18f)
                )
                for (fi in facetOffsets.indices) {
                    val f = facetOffsets[fi]
                    facetPath.reset()
                    facetPath.moveTo(cx + f[0] * facetR, cy + f[1] * facetR)
                    facetPath.lineTo(cx + f[2] * facetR, cy + f[3] * facetR)
                    facetPath.lineTo(cx + f[4] * facetR, cy + f[5] * facetR)
                    facetPath.close()
                    chipFacetPaint.color = if (fi % 2 == 0) {
                        Color.argb(95, 32, 36, 42)
                    } else {
                        Color.argb(125, 255, 255, 255)
                    }
                    canvas.drawPath(facetPath, chipFacetPaint)
                }
            }

            // Build branching jagged fracture network
            val rayAnglesDeg = if (stage == 1) {
                floatArrayOf(-158f, -112f, -42f, 14f, 68f, 142f)
            } else {
                floatArrayOf(-172f, -145f, -115f, -78f, -42f, -12f, 16f, 48f, 82f, 118f, 152f)
            }
            val maxReach = (w * (if (stage == 1) 0.28f else 0.48f)).coerceAtLeast(h * 1.4f)

            crackPath.reset()
            for (idx in rayAnglesDeg.indices) {
                val baseAngle = (rayAnglesDeg[idx] + ((seed + idx * 19) % 14 - 7)) * (PI / 180.0)
                val segs = if (stage == 1) 3 else 4
                var px = cx
                var py = cy
                crackPath.moveTo(px, py)
                for (s in 1..segs) {
                    val stepLen = (maxReach / segs) * (0.72f + ((seed + idx * 11 + s * 23) % 45) / 100f)
                    val jitter = (((seed + idx * 7 + s * 31) % 28) - 14) * (PI / 180.0)
                    val nx = px + kotlin.math.cos(baseAngle + jitter).toFloat() * stepLen
                    val ny = py + kotlin.math.sin(baseAngle + jitter).toFloat() * stepLen * 0.42f
                    crackPath.lineTo(nx, ny)

                    // Secondary forked splinter on mid-segments
                    if ((stage >= 2 && s == 2) || (stage == 1 && s == 2 && idx % 2 == 0)) {
                        val forkDir = if ((idx + s) % 2 == 0) 0.52 else -0.52
                        val forkLen = stepLen * 0.62f
                        val fx = nx + kotlin.math.cos(baseAngle + forkDir).toFloat() * forkLen
                        val fy = ny + kotlin.math.sin(baseAngle + forkDir).toFloat() * forkLen * 0.45f
                        crackPath.moveTo(nx, ny)
                        crackPath.lineTo(fx, fy)
                        crackPath.moveTo(nx, ny)
                    }
                    px = nx
                    py = ny
                }
            }

            // Concentric stress ring fracture connecting rays (spiderweb look)
            val ringCount = if (stage == 1) 1 else 2
            for (ring in 1..ringCount) {
                val rx = h * (0.28f * ring) + (if (ring == 2) w * 0.08f else 0f)
                val ry = h * (0.22f * ring)
                val steps = 8
                for (k in 0 until steps) {
                    val a1 = (k.toDouble() / steps) * 2.0 * PI
                    val a2 = ((k + 1).toDouble() / steps) * 2.0 * PI
                    val rJ1 = 0.85f + ((seed + k * 13 + ring * 7) % 30) / 100f
                    val rJ2 = 0.85f + ((seed + (k + 1) * 13 + ring * 7) % 30) / 100f
                    crackPath.moveTo(
                        cx + kotlin.math.cos(a1).toFloat() * rx * rJ1,
                        cy + kotlin.math.sin(a1).toFloat() * ry * rJ1
                    )
                    crackPath.lineTo(
                        cx + kotlin.math.cos(a2).toFloat() * rx * rJ2,
                        cy + kotlin.math.sin(a2).toFloat() * ry * rJ2
                    )
                }
            }

            // Layer 1: deep shadow under-crack for thick 3D rock/glass depth
            crackShadowPaint.strokeWidth = ((if (stage == 1) 2.3f else 3.2f) * density)
            canvas.save()
            canvas.translate(0.9f * density, 1.1f * density)
            canvas.drawPath(crackPath, crackShadowPaint)
            canvas.restore()

            // Layer 2 (Stage 2): golden energy light bleeding through the deep fissures!
            if (stage >= 2) {
                val pulse = 0.72f + 0.28f * sin(animationPhase * 10.0 * PI).toFloat()
                crackGlowPaint.alpha = (210 * pulse).toInt().coerceIn(90, 235)
                crackGlowPaint.strokeWidth = 2.6f * density
                canvas.drawPath(crackPath, crackGlowPaint)
            }

            // Layer 3: razor-sharp specular white glass fracture line
            crackHighlightPaint.strokeWidth = ((if (stage == 1) 1.15f else 1.45f) * density)
            canvas.drawPath(crackPath, crackHighlightPaint)

            // Impact epicenter white star
            chipFacetPaint.color = Color.argb(if (stage == 1) 190 else 240, 255, 255, 255)
            canvas.drawCircle(cx, cy, (if (stage == 1) 2.4f else 3.8f) * density, chipFacetPaint)
        }
    }

    /**
     * Ultra-dazzling unlocked climax text span: sweeping bright gold-white-rainbow iridescent shimmer
     * gliding left-to-right + intense pulsing neon glow.
     */
    private class PachinkoUnlockedSparkleTextSpan(private val density: Float) : CharacterStyle(), UpdateAppearance {
        private val cycleWidthPx = (240f * density).coerceAtLeast(240f)
        private val shader = LinearGradient(
            0f, 0f, cycleWidthPx, 0f,
            intArrayOf(
                Color.parseColor("#FFFFFF"),
                Color.parseColor("#FFFF00"),
                Color.parseColor("#FFFFFF"),
                Color.parseColor("#00FFFF"),
                Color.parseColor("#FF00FF"),
                Color.parseColor("#FFFF00"),
                Color.parseColor("#FFFFFF")
            ),
            null,
            Shader.TileMode.REPEAT
        )
        private val matrix = Matrix()
        private val hsv = floatArrayOf(0f, 1.0f, 1.0f)

        override fun updateDrawState(tp: TextPaint) {
            val phase = animationPhase
            // Positive translation glides the iridescent shimmer strictly to the right
            matrix.setTranslate(phase * cycleWidthPx, 0f)
            shader.setLocalMatrix(matrix)
            tp.shader = shader
            hsv[0] = ((1f - phase) * 360f) % 360f
            val glowColor = Color.HSVToColor(245, hsv)
            val pulse = 0.85f + 0.30f * sin(phase * 6.0 * PI).toFloat()
            if (!lightweightMode) tp.setShadowLayer((13f * density * pulse).coerceAtMost(25f), 0f, 0f, glowColor) else tp.clearShadowLayer()
        }
    }

    /**
     * Custom solid-color sparkling glow for 3-tap unlocked climax text when the user picks a
     * specific solid color instead of Rainbow in Pachinko color settings.
     */
    private class PachinkoUnlockedSolidGlowSpan(
        private val density: Float,
        private val textColor: Int
    ) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            val phase = animationPhase
            tp.shader = null
            tp.color = textColor
            val pulse = 0.85f + 0.30f * sin(phase * 6.0 * PI).toFloat()
            if (!lightweightMode) tp.setShadowLayer((13f * density * pulse).coerceAtMost(25f), 0f, 0f, textColor) else tp.clearShadowLayer()
        }
    }

    /**
     * Draws a ruler-straight rainbow underline beneath every character of the unlocked climax text,
     * with a vivid rainbow beam & bright comet gliding left-to-right for eye guidance,
     * plus extravagant twinkling 4-point sparkle stars!
     */
    private class PachinkoUnlockedRainbowRuleSpan(private val density: Float) : LineBackgroundSpan {
        private val cycleWidthPx = (220f * density).coerceAtLeast(220f)
        private val rainbowShader = LinearGradient(
            0f, 0f, cycleWidthPx, 0f,
            intArrayOf(
                Color.parseColor("#FF0000"),
                Color.parseColor("#FF8800"),
                Color.parseColor("#FFFF00"),
                Color.parseColor("#00FF00"),
                Color.parseColor("#00FFFF"),
                Color.parseColor("#0066FF"),
                Color.parseColor("#FF00FF"),
                Color.parseColor("#FF0000")
            ),
            null,
            Shader.TileMode.REPEAT
        )
        private val shaderMatrix = Matrix()

        private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(38, 255, 230, 80)
        }
        private val ruleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.BUTT
            strokeWidth = (6.8f * density).coerceAtLeast(7f)
            alpha = 115
        }
        private val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.BUTT
            strokeWidth = (3.2f * density).coerceAtLeast(3.5f)
        }
        private val cometPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val starPath = Path()
        private val auraRect = RectF()
        private val starColors = intArrayOf(
            Color.parseColor("#FFFFFF"),
            Color.parseColor("#FFFF00"),
            Color.parseColor("#00FFFF"),
            Color.parseColor("#FF00FF"),
            Color.parseColor("#00FF66"),
            Color.parseColor("#FF0033")
        )

        override fun drawBackground(
            canvas: Canvas,
            paint: Paint,
            left: Int,
            right: Int,
            top: Int,
            baseline: Int,
            bottom: Int,
            text: CharSequence,
            start: Int,
            end: Int,
            lineNumber: Int
        ) {
            var trimEnd = end
            while (trimEnd > start && (text[trimEnd - 1] == '\n' || text[trimEnd - 1] == ' ')) {
                trimEnd--
            }
            if (trimEnd <= start) return

            val l = left.toFloat()
            val r = right.toFloat()
            val maxW = (r - l).coerceAtLeast(1f)
            val isWrappedLine = end < text.length && text[end - 1] != '\n'
            val lineEndX = if (isWrappedLine) {
                r
            } else {
                val measured = runCatching { paint.measureText(text, start, trimEnd) }.getOrDefault(maxW) * 1.28f
                (l + measured).coerceIn(l + (20f * density).coerceAtMost(maxW), r)
            }
            val lineW = (lineEndX - l).coerceAtLeast(1f)

            // Subtle golden celebration aura behind the unlocked line
            auraRect.set(l, top.toFloat(), lineEndX, bottom.toFloat())
            canvas.drawRoundRect(auraRect, 5f * density, 5f * density, auraPaint)

            // Ruler-straight rainbow underline gliding strictly to the RIGHT (+dx) for eye guidance
            val phase = animationPhase
            shaderMatrix.setTranslate(phase * cycleWidthPx * 1.35f, 0f)
            rainbowShader.setLocalMatrix(shaderMatrix)
            ruleGlowPaint.shader = rainbowShader
            rulePaint.shader = rainbowShader

            val lineY = (baseline + 4.5f * density).coerceAtMost(bottom.toFloat() - 1.5f * density)
            canvas.drawLine(l, lineY, lineEndX, lineY, ruleGlowPaint)
            canvas.drawLine(l, lineY, lineEndX, lineY, rulePaint)

            // Bright white-gold comet gliding left -> right along the ruler line to guide the reader's gaze
            val cometProg = (phase * 1.45f + (lineNumber * 0.21f)) % 1f
            val cometX = l + lineW * cometProg
            val cometHalf = (14f * density).coerceAtMost(lineW * 0.25f)
            cometPaint.alpha = 230
            canvas.drawRoundRect(
                (cometX - cometHalf).coerceAtLeast(l),
                lineY - 2.2f * density,
                (cometX + cometHalf).coerceAtMost(lineEndX),
                lineY + 2.2f * density,
                2.2f * density,
                2.2f * density,
                cometPaint
            )

            // Extravagant twinkling 4-point sparkle stars across the line & underline
            val h = (bottom - top).toFloat().coerceAtLeast(1f)
            val starCount = 7
            for (i in 0 until starCount) {
                val seed = (lineNumber * 53 + i * 29 + 11) % 100
                val xFrac = ((seed / 100f) + phase * 0.18f) % 1f
                val sx = l + lineW * xFrac
                val sy = when (i % 3) {
                    0 -> lineY
                    1 -> top.toFloat() + h * (0.14f + (seed % 22) / 100f)
                    else -> top.toFloat() + h * (0.52f + (seed % 28) / 100f)
                }
                val twinkle = (0.25f + 0.75f * ((sin((phase * 8.0 + i * 1.3 + lineNumber * 0.7) * PI) + 1.0) * 0.5).toFloat())
                val radius = ((if (i % 2 == 0) 5.8f else 4.2f) * density * twinkle)
                val color = starColors[(i + lineNumber) % starColors.size]
                drawSparkleStar(canvas, sx, sy, radius, color, (150 + (105 * twinkle).toInt()).coerceIn(120, 255))
            }
        }

        private fun drawSparkleStar(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
            if (r <= 0.6f) return
            val inner = r * 0.24f
            starPath.reset()
            starPath.moveTo(cx, cy - r)
            starPath.lineTo(cx + inner, cy - inner)
            starPath.lineTo(cx + r, cy)
            starPath.lineTo(cx + inner, cy + inner)
            starPath.lineTo(cx, cy + r)
            starPath.lineTo(cx - inner, cy + inner)
            starPath.lineTo(cx - r, cy)
            starPath.lineTo(cx - inner, cy - inner)
            starPath.close()
            starPaint.color = color
            starPaint.alpha = alpha
            canvas.drawPath(starPath, starPaint)
        }
    }
}
