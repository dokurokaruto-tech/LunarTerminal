package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import android.text.style.UpdateAppearance

/**
 * Formats AI character chat text with role-based colors, typography, inner-thought bars,
 * heart/emotion highlights, and lightweight markup (**bold/emphasis**, ~whisper~, ==marker==).
 */
internal object ChatRichTextFormatter {

    const val PREF_PRESET_KEY = "chat_text_style_preset"
    const val PREF_MARKUP_PROMPT_KEY = "chat_rich_markup_prompt_enabled"

    enum class Preset(val code: String, val label: String) {
        NOVEL("novel", "ノベル風"),
        POP_SWEET("pop_sweet", "ポップ＆甘々"),
        HIGH_CONTRAST("high_contrast", "くっきり"),
        PLAIN("plain", "シンプル白");

        companion object {
            fun fromCode(code: String?): Preset =
                entries.firstOrNull { it.code == code } ?: NOVEL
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

    private fun paletteFor(preset: Preset): Palette = when (preset) {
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
    }

    fun currentPreset(context: Context): Preset {
        val code = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString(PREF_PRESET_KEY, Preset.NOVEL.code)
        return Preset.fromCode(code)
    }

    fun isMarkupPromptEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (currentPreset(context) == Preset.PLAIN) return false
        return prefs.getBoolean(PREF_MARKUP_PROMPT_KEY, true)
    }

    fun markupPromptInstruction(): String = buildString {
        append("\n\n【テキスト演出マークアップ（自然な範囲で使用可）】\n")
        append("・感情が強くこもった決めゼリフやドキッとする強調部分は **テキスト** で囲むと赤く光って大きく表示される。\n")
        append("・耳元の囁きや小さな吐息・小声は ~テキスト~ で囲むと小さく斜体で表示される。\n")
        append("・特に視線を惹きつけたい艶めかしい単語は ==単語== で囲むとハイライト表示される。\n")
        append("・キャラクターの心の声（モノローグ）は独立した行で（...）のように丸括弧で囲むと見やすく演出される。")
    }

    /** Strips lightweight markup symbols so copied plain text stays clean. */
    fun stripMarkup(raw: String): String {
        return raw
            .replace(REGEX_EMPHASIS) { it.groupValues[1] }
            .replace(REGEX_MARKER) { it.groupValues[1] }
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

    private val REGEX_EMPHASIS = Regex("""\*\*([^\n*]+?)\*\*""")
    private val REGEX_MARKER = Regex("""==([^\n=]+?)==""")
    private val REGEX_WHISPER = Regex("""~~?([^\n~]+?)~~?""")
    private val REGEX_ITALIC = Regex("""(?<!\*)\*([^\n*]+?)\*(?!\*)""")
    private val REGEX_INLINE_QUOTE = Regex("""[「『]([^「」『』\n]+)[」』]""")
    private val REGEX_HEART = Regex("""[❤♥♡💕💗💓💖💘💝]+""")
    private val REGEX_SPEAKER_QUOTE = Regex("""^([^\n「」『』：:]{1,12}?)(?:[：:]\s*)?([「『].*[」』])\s*$""")
    private val REGEX_THOUGHT_LINE = Regex("""^[（(].+[）)]\s*$""")
    private val REGEX_WHISPER_HINT = Regex("""(?:小声|ささや|囁|ボソッ|ぼそっ|吐息)""")

    fun format(
        rawText: String,
        preset: Preset,
        density: Float,
        userNames: List<String> = listOf("ケニー")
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
        val result = SpannableStringBuilder()
        var prevKind = LineKind.BLANK

        for (index in lines.indices) {
            val rawLine = lines[index]
            val trimmed = rawLine.trim()
            val kind = classifyLine(trimmed, normalizedUserNames)

            if (index > 0) {
                val sepStart = result.length
                result.append("\n")
                // Add subtle breathing room when transitioning between dialogue / narration / thought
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

            if (kind == LineKind.BLANK) {
                prevKind = LineKind.BLANK
                continue
            }

            val lineStart = result.length
            appendStyledLine(result, rawLine, trimmed, kind, palette, density, normalizedUserNames)
            val lineEnd = result.length

            if (kind == LineKind.THOUGHT && lineEnd > lineStart) {
                result.setSpan(
                    ThoughtBarSpan(
                        barColor = palette.thoughtBarColor,
                        barWidthPx = (2.5f * density).coerceAtLeast(3f),
                        gapPx = (8f * density).toInt()
                    ),
                    lineStart,
                    lineEnd,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            prevKind = kind
        }

        return result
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
                out.setSpan(ForegroundColorSpan(palette.quoteAccentColor), badgeStart, badgeEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(StyleSpan(Typeface.BOLD), badgeStart, badgeEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            out.append(" ")

            val bodyStart = out.length
            val parsed = parseInlineMarkup(quoteBody)
            out.append(parsed.text)
            val bodyEnd = out.length

            applyBaseDialogueStyle(out, bodyStart, bodyEnd, isUser, palette)
            applyParsedTokens(out, bodyStart, parsed.tokens, palette)
            applyAutomaticEmotions(out, bodyStart, bodyEnd, palette, isDialogue = true)
            return
        }

        // Standard line parsing
        val parsed = parseInlineMarkup(rawLine)
        out.append(parsed.text)
        val lineEnd = out.length

        when (kind) {
            LineKind.CHAR_DIALOGUE -> {
                applyBaseDialogueStyle(out, lineStart, lineEnd, isUser = false, palette = palette)
            }
            LineKind.USER_DIALOGUE -> {
                applyBaseDialogueStyle(out, lineStart, lineEnd, isUser = true, palette = palette)
            }
            LineKind.THOUGHT -> {
                out.setSpan(ForegroundColorSpan(palette.thoughtColor), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(StyleSpan(Typeface.ITALIC), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(RelativeSizeSpan(0.95f), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            LineKind.NARRATION -> {
                out.setSpan(ForegroundColorSpan(palette.narrationColor), lineStart, lineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                // Highlight inline 「...」 quotes inside narration paragraphs as character dialogue
                for (m in REGEX_INLINE_QUOTE.findAll(parsed.text)) {
                    val qs = lineStart + m.range.first
                    val qe = lineStart + m.range.last + 1
                    applyBaseDialogueStyle(out, qs, qe, isUser = false, palette = palette)
                }
            }
            LineKind.BLANK -> Unit
        }

        applyParsedTokens(out, lineStart, parsed.tokens, palette)
        applyAutomaticEmotions(
            out,
            lineStart,
            lineEnd,
            palette,
            isDialogue = (kind == LineKind.CHAR_DIALOGUE || kind == LineKind.USER_DIALOGUE)
        )
    }

    private fun applyBaseDialogueStyle(
        out: SpannableStringBuilder,
        start: Int,
        end: Int,
        isUser: Boolean,
        palette: Palette
    ) {
        if (end <= start) return
        val text = out.subSequence(start, end).toString()
        val color = if (isUser) palette.userDialogueColor else palette.charDialogueColor
        out.setSpan(ForegroundColorSpan(color), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)

        // Subtle whisper auto-detection for soft ellipsis-heavy or whisper-hinted lines
        val isAutoWhisper = !isUser &&
            (REGEX_WHISPER_HINT.containsMatchIn(text) ||
                (text.length <= 28 && (text.contains("……") || text.contains("...") && !text.contains("！"))))
        val isStrongPunchline = !isUser &&
            text.length in 3..26 &&
            (text.contains("！！") || text.contains("っ！") || text.contains("ッ！"))

        when {
            isAutoWhisper -> {
                out.setSpan(ForegroundColorSpan(palette.whisperColor), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(RelativeSizeSpan(palette.whisperScale), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            isStrongPunchline -> {
                out.setSpan(StyleSpan(Typeface.BOLD), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(RelativeSizeSpan(palette.charDialogueScale + 0.08f), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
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
            if (first == '「' || first == '『') {
                out.setSpan(ForegroundColorSpan(palette.quoteAccentColor), start, start + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (last == '」' || last == '』') {
                out.setSpan(ForegroundColorSpan(palette.quoteAccentColor), end - 1, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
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
            // ==marker==
            if (i + 1 < n && input[i] == '=' && input[i + 1] == '=') {
                val close = input.indexOf("==", i + 2)
                if (close > i + 2) {
                    val inner = input.substring(i + 2, close)
                    val s = sb.length
                    sb.append(inner)
                    tokens.add(InlineToken(TokenKind.MARKER, s, sb.length))
                    i = close + 2
                    continue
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
        palette: Palette
    ) {
        for (token in tokens) {
            val s = baseOffset + token.start
            val e = baseOffset + token.end
            if (s < 0 || e > out.length || e <= s) continue
            when (token.kind) {
                TokenKind.EMPHASIS -> {
                    out.setSpan(
                        GlowTextSpan(palette.emphasisColor, palette.emphasisGlowColor, palette.emphasisGlowRadius),
                        s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    out.setSpan(StyleSpan(Typeface.BOLD), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(palette.emphasisScale), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                TokenKind.WHISPER -> {
                    out.setSpan(ForegroundColorSpan(palette.whisperColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(StyleSpan(Typeface.ITALIC), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(palette.whisperScale), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                TokenKind.MARKER -> {
                    out.setSpan(BackgroundColorSpan(palette.markerBgColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(palette.markerTextColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(StyleSpan(Typeface.BOLD), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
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
        palette: Palette,
        isDialogue: Boolean
    ) {
        if (end <= start) return
        val segment = out.subSequence(start, end).toString()

        // Hearts get rose-pink glow & slight scale up
        for (m in REGEX_HEART.findAll(segment)) {
            val hs = start + m.range.first
            val he = start + m.range.last + 1
            out.setSpan(
                GlowTextSpan(palette.heartColor, palette.heartGlowColor, 6f),
                hs, he, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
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
            tp.color = textColor
            if (glowRadius > 0f && glowColor != Color.TRANSPARENT) {
                tp.setShadowLayer(glowRadius, 0f, 0f, glowColor)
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
}
