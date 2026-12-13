package com.example.kennys_dokidoki_wallpaper

import android.content.SharedPreferences

/**
 * キャラチャット返信の目標文字数スライダー設定、OpenRouter max_tokens、
 * および1クエリ内での動的パート分割指示・表示用タグ除去ポリシー。
 */
internal object ChatReplyLengthPolicy {
    const val OPENROUTER_MAX_TOKENS = 16384
    const val PREF_KEY = "chat_reply_target_chars"
    const val STEP_CHARS = 500
    const val MAX_CHARS = 6000
    const val MAX_PROGRESS = MAX_CHARS / STEP_CHARS

    private val fullPartTagRegex = Regex("""(?i)[ \t]*</?part\d+>[ \t]*""")
    private val trailingPartialTagRegex = Regex("""(?i)</?p(?:a(?:r(?:t\d*)?)?)?$""")
    private val trailingBareOpenBracketRegex = Regex("""</?$""")
    private val excessiveNewlinesRegex = Regex("""\n{3,}""")

    fun normalize(chars: Int): Int {
        if (chars <= 0) return 0
        val snapped = ((chars + STEP_CHARS / 2) / STEP_CHARS) * STEP_CHARS
        return snapped.coerceIn(STEP_CHARS, MAX_CHARS)
    }

    fun fromPrefs(prefs: SharedPreferences): Int = normalize(prefs.getInt(PREF_KEY, 0))

    fun save(prefs: SharedPreferences, chars: Int): Int {
        val normalized = normalize(chars)
        prefs.edit().putInt(PREF_KEY, normalized).apply()
        return normalized
    }

    fun progressFromChars(chars: Int): Int = normalize(chars) / STEP_CHARS

    fun charsFromProgress(progress: Int): Int = progress.coerceIn(0, MAX_PROGRESS) * STEP_CHARS

    fun partCountFor(chars: Int): Int {
        val normalized = normalize(chars)
        if (normalized <= 0) return 0
        return (normalized / 500).coerceIn(1, 10)
    }

    /** 目標文字数に応じた安全な max_tokens 上限を返す（OFF時は 16384）。 */
    fun maxTokensFor(targetChars: Int): Int {
        val normalized = normalize(targetChars)
        if (normalized <= 0) return OPENROUTER_MAX_TOKENS
        return ((normalized * 2.5).toInt() + 1024).coerceIn(2048, OPENROUTER_MAX_TOKENS)
    }

    fun summary(prefs: SharedPreferences): String = summaryFor(fromPrefs(prefs))

    fun summaryFor(chars: Int): String {
        val normalized = normalize(chars)
        if (normalized <= 0) return "OFF（自動）"
        val parts = partCountFor(normalized)
        return if (parts <= 1) {
            "約${normalized}文字"
        } else {
            "約${normalized}文字（${parts}パート）"
        }
    }

    fun shortLabel(prefs: SharedPreferences): String {
        val normalized = fromPrefs(prefs)
        return if (normalized <= 0) "文字数 OFF" else "● ${normalized}字"
    }

    fun buildDirective(targetChars: Int): String {
        val normalized = normalize(targetChars)
        if (normalized <= 0) return ""
        val parts = partCountFor(normalized)
        val aimChars = (normalized * 1.2).toInt()
        val minParagraphs = (normalized / 250).coerceIn(2, 24)

        if (parts <= 1) {
            return """
                ■ 今回の返信ボリューム指定（重要）：
                - 本文の目安は約${normalized}文字前後（2〜3段落程度）で、簡潔かつキャラクターらしく描写してください。
                - 返信候補タグ（<<<SUGGESTIONS>>>）は本文の直後に必ず出力し、その部分は本文の文字数に含めません。
            """.trimIndent()
        }

        val perPartMinChars = (aimChars / parts).coerceAtLeast(300)
        val partList = (1..parts).joinToString(" → ") { "<part$it>...</part$it>" }

        return """
            ■ 今回の返信ボリューム・構成指定（最優先・厳守）：
            - 今回の返信本文は、合計で最低${normalized}文字以上（目安${aimChars}文字前後・全体で${minParagraphs}段落以上）になるよう、十分に濃密かつ丁寧に描写してください。
            - 途中で話を急いで締めくくらず、必ず以下の全${parts}パートを順番にすべて出力してください：
              $partList
            - 各パートはそれぞれ${perPartMinChars}文字以上を目安に書き、場面を一気に進めすぎず、表情・仕草・視線・距離感・声のトーン・間（ま）・内面の揺れを細かく掘り下げてください。
            - パート間は物語・会話として自然につながるように書き、見出しや番号（「パート1」など）は本文中に書かないでください。
            - 返信候補タグ（<<<SUGGESTIONS>>>）は必ず </part$parts> の直後に続けて出力し、本文の文字数には含めないでください。
        """.trimIndent()
    }

    fun applyToUserText(userText: String, targetChars: Int): String {
        val directive = buildDirective(targetChars)
        if (directive.isEmpty()) return userText
        return "$userText\n\n$directive"
    }

    /**
     * 動的パート分割タグ（<part1>〜</part10>）を除去し、ユーザー表示用の自然な文章に整える。
     * ストリーミング中は末尾の未閉じタグ断片（例: "<pa", "</part"）も一時的に隠す。
     */
    fun stripPartTags(text: String, isStreaming: Boolean = false): String {
        if (text.isEmpty()) return text
        var cleaned = fullPartTagRegex.replace(text, "")
        if (isStreaming) {
            cleaned = trailingPartialTagRegex.replace(cleaned, "")
            cleaned = trailingBareOpenBracketRegex.replace(cleaned, "")
        }
        cleaned = cleaned.replace("\r\n", "\n")
        cleaned = excessiveNewlinesRegex.replace(cleaned, "\n\n")
        return if (isStreaming) {
            cleaned.trimStart('\n')
        } else {
            cleaned.trim()
        }
    }
}
