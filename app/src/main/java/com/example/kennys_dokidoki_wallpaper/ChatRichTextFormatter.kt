package com.example.kennys_dokidoki_wallpaper

import android.content.Context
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
object ChatRichTextFormatter {

    const val PREF_PRESET_KEY = "chat_text_style_preset"
    const val PREF_MARKUP_PROMPT_KEY = "chat_rich_markup_prompt_enabled"

    /** Shared 0f..1f animation phase updated by ChatOverlayActivity when an animated preset is active. */
    @Volatile
    var animationPhase: Float = 0f

    enum class Preset(val code: String, val label: String) {
        NOVEL("novel", "ノベル風"),
        POP_SWEET("pop_sweet", "ポップ＆甘々"),
        HIGH_CONTRAST("high_contrast", "くっきり"),
        PLAIN("plain", "シンプル白"),
        CASINO_FEVER("casino_fever", "🎰 カジノ＆虹演出");

        companion object {
            fun fromCode(code: String?): Preset =
                entries.firstOrNull { it.code == code } ?: NOVEL
        }
    }

    fun needsAnimation(preset: Preset): Boolean = preset == Preset.CASINO_FEVER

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

    private val REGEX_EMPHASIS = Regex("""\*\*([^\n*]+?)\*\*""")
    private val REGEX_MARKER = Regex("""==([^\n=]+?)==|(?<![=\s])=([^\n=\s][^\n=]{0,24}?)=|`([^\n`]{1,30}?)`""")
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
            appendStyledLine(result, rawLine, trimmed, kind, preset, palette, density, normalizedUserNames)
            val lineEnd = result.length

            if (kind == LineKind.THOUGHT && lineEnd > lineStart) {
                val barSpan: LeadingMarginSpan = if (preset == Preset.CASINO_FEVER) {
                    CasinoThoughtBarSpan(
                        barWidthPx = (3.5f * density).coerceAtLeast(4f),
                        gapPx = (9f * density).toInt(),
                        density = density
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
                out.setSpan(ForegroundColorSpan(palette.quoteAccentColor), badgeStart, badgeEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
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
                    applyBaseDialogueStyle(out, qs, qe, isUser = false, preset = preset, palette = palette, density = density)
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
                if (preset == Preset.CASINO_FEVER) {
                    out.setSpan(RainbowNeonSpan(density), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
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
            if (first == '「' || first == '『') {
                val qSpan: Any = if (preset == Preset.CASINO_FEVER) {
                    CasinoGoldShimmerTextSpan(density)
                } else {
                    ForegroundColorSpan(palette.quoteAccentColor)
                }
                out.setSpan(qSpan, start, start + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (last == '」' || last == '』') {
                val qSpan: Any = if (preset == Preset.CASINO_FEVER) {
                    CasinoGoldShimmerTextSpan(density)
                } else {
                    ForegroundColorSpan(palette.quoteAccentColor)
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
        for (token in tokens) {
            val s = baseOffset + token.start
            val e = baseOffset + token.end
            if (s < 0 || e > out.length || e <= s) continue
            when (token.kind) {
                TokenKind.EMPHASIS -> {
                    if (isCasino) {
                        out.setSpan(RainbowNeonSpan(density), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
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
                    out.setSpan(ForegroundColorSpan(palette.whisperColor), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(StyleSpan(Typeface.ITALIC), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(palette.whisperScale), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                TokenKind.MARKER -> {
                    if (isCasino && (e - s) <= 18) {
                        out.setSpan(CasinoGoldSparkleSpan(density), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else if (isCasino) {
                        out.setSpan(BackgroundColorSpan(Color.parseColor("#40FFD700")), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(CasinoGoldShimmerTextSpan(density), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(StyleSpan(Typeface.BOLD), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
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
        val isCasino = (preset == Preset.CASINO_FEVER)

        // Hearts get rose-pink glow & slight scale up (pulsing neon in CASINO_FEVER)
        for (m in REGEX_HEART.findAll(segment)) {
            val hs = start + m.range.first
            val he = start + m.range.last + 1
            if (isCasino) {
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

    /**
     * Pachinko / casino fever rainbow neon text span:
     * Smoothly scrolls a multi-stop rainbow LinearGradient with a cycling neon outer glow.
     * Pre-allocates gradient/matrix/HSV buffer to avoid per-frame GC allocations.
     */
    private class RainbowNeonSpan(private val density: Float) : CharacterStyle(), UpdateAppearance {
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
            tp.setShadowLayer((10f * density * pulse).coerceAtMost(24f), 0f, 0f, glowColor)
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
            tp.setShadowLayer((7f * density).coerceAtMost(18f), 0f, 0f, Color.argb(glowAlpha, 255, 215, 0))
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
            tp.setShadowLayer(radius, 0f, 0f, Color.argb(235, 255, 42, 133))
        }
    }

    /** Scrolling rainbow-gold neon vertical bar for inner-thought paragraphs in CASINO_FEVER mode. */
    private class CasinoThoughtBarSpan(
        private val barWidthPx: Float,
        private val gapPx: Int,
        density: Float
    ) : LeadingMarginSpan {
        private val cycleHeightPx = (120f * density).coerceAtLeast(130f)
        private val shader = LinearGradient(
            0f, 0f, 0f, cycleHeightPx,
            intArrayOf(
                Color.parseColor("#FFD700"),
                Color.parseColor("#FF2A85"),
                Color.parseColor("#00E5FF"),
                Color.parseColor("#B84DFF"),
                Color.parseColor("#FFD700")
            ),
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
}
