package com.example.kennys_dokidoki_wallpaper

/**
 * 生成文末尾のサジェストブロックを本文から切り離す。
 * ストリーム中はタグ以降を画面に出さず、完了時に A/B/C ボタンへ載せる。
 * モデルによるタグ表記揺れ（<SUGGESTIONS> / <<SUGGESTIONS>> / [SUGGESTIONS] / **A:** / ① など）も柔軟に吸収する。
 */
object ChatSuggestionParser {
    data class Result(
        val cleanText: String,
        val suggestionA: String? = null,
        val suggestionB: String? = null,
        val suggestionC: String? = null
    ) {
        val hasSuggestions: Boolean
            get() = !suggestionA.isNullOrBlank() || !suggestionB.isNullOrBlank() || !suggestionC.isNullOrBlank()
    }

    private val openMarkerRegex = Regex(
        """(?:<{1,3}\s*SUGGESTIONS\s*>{1,3}|\[\s*SUGGESTIONS\s*])""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val closedBlockRegex = Regex(
        """<{1,3}\s*SUGGESTIONS\s*>{1,3}\s*(.*?)\s*<{1,3}\s*/\s*SUGGESTIONS\s*>{1,3}""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val bracketBlockRegex = Regex(
        """\[\s*SUGGESTIONS\s*]\s*(.*?)\s*\[\s*/\s*SUGGESTIONS\s*]""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val closingTagRegex = Regex(
        """(?:<{1,3}\s*/\s*SUGGESTIONS\s*>{1,3}|\[\s*/\s*SUGGESTIONS\s*])""",
        setOf(RegexOption.IGNORE_CASE)
    )

    // A: / **A:** / [A] / （A） / 案A: / 1. / ① などを広く認識
    private val lineA = Regex("""^[\s*\-•・]*\**\s*(?:案\s*)?(?:[\[(（]?\s*[aA1]\s*[\])）]?|①)\s*[:：.\-)\s]*\**\s*[:：.\-)]*\s*(.+)$""")
    private val lineB = Regex("""^[\s*\-•・]*\**\s*(?:案\s*)?(?:[\[(（]?\s*[bB2]\s*[\])）]?|②)\s*[:：.\-)\s]*\**\s*[:：.\-)]*\s*(.+)$""")
    private val lineC = Regex("""^[\s*\-•・]*\**\s*(?:案\s*)?(?:[\[(（]?\s*[cC3]\s*[\])）]?|③)\s*[:：.\-)\s]*\**\s*[:：.\-)]*\s*(.+)$""")

    fun markerIndex(raw: String): Int {
        return openMarkerRegex.find(raw)?.range?.first ?: -1
    }

    /** 生成中の吹き出し用。思考ブロックやタグ以降（未完了ブロック含む）は出さない。 */
    fun visibleText(raw: String): String {
        val cleaned = ChatReasoningPolicy.stripThinkBlocks(raw)
        val cut = markerIndex(cleaned)
        return if (cut >= 0) {
            cleaned.substring(0, cut).trimEnd()
        } else {
            cleaned
        }
    }

    fun parse(raw: String): Result {
        val cleaned = ChatReasoningPolicy.stripThinkBlocks(raw)
        if (cleaned.isEmpty()) {
            return Result(cleaned)
        }

        closedBlockRegex.find(cleaned)?.let { match ->
            val parsed = parseBlock(match.groupValues[1])
            val clean = cleaned.replace(closedBlockRegex, "").trim()
            return Result(clean, parsed.first, parsed.second, parsed.third)
        }
        bracketBlockRegex.find(cleaned)?.let { match ->
            val parsed = parseBlock(match.groupValues[1])
            val clean = cleaned.replace(bracketBlockRegex, "").trim()
            return Result(clean, parsed.first, parsed.second, parsed.third)
        }

        val openMatch = openMarkerRegex.find(cleaned)
        if (openMatch != null) {
            val head = cleaned.substring(0, openMatch.range.first).trimEnd()
            val afterOpen = cleaned.substring(openMatch.range.last + 1)
            val body = closingTagRegex.replace(afterOpen, "").trim()
            val parsed = parseBlock(body)
            return Result(head.trim(), parsed.first, parsed.second, parsed.third)
        }

        return Result(cleaned)
    }

    fun applyTo(node: ChatNode) {
        val parsed = parse(node.text)
        node.text = parsed.cleanText
        if (parsed.hasSuggestions) {
            node.suggestionA = parsed.suggestionA
            node.suggestionB = parsed.suggestionB
            node.suggestionC = parsed.suggestionC
        }
    }

    // 改行なしで "A: ...B: ...C: ..." と1行に繋がって返ってきた場合に B:/C: の直前で分割する
    private val inlineSplitB = Regex(
        """(?<=\S)\s*(?=(?:\*\*\s*)?(?:案\s*)?(?:[\[(（]?\s*[bB]\s*[\])）]?\s*[:：]|②\s*[:：]?))"""
    )
    private val inlineSplitC = Regex(
        """(?<=\S)\s*(?=(?:\*\*\s*)?(?:案\s*)?(?:[\[(（]?\s*[cC]\s*[\])）]?\s*[:：]|③\s*[:：]?))"""
    )

    internal fun parseBlock(block: String): Triple<String?, String?, String?> {
        val direct = parseBlockLines(block)
        if (direct.first != null && direct.second != null && direct.third != null) {
            return direct
        }
        // B または C が欠けている場合、1行に結合された inline B:/C: を改行分割して再解析する
        val splitB = if (direct.second == null) inlineSplitB.replace(block, "\n") else block
        val splitBC = if (direct.third == null) inlineSplitC.replace(splitB, "\n") else splitB
        if (splitBC == block) return direct
        val retried = parseBlockLines(splitBC)
        return Triple(
            retried.first ?: direct.first,
            retried.second ?: direct.second,
            retried.third ?: direct.third
        )
    }

    private fun parseBlockLines(block: String): Triple<String?, String?, String?> {
        var a: String? = null
        var b: String? = null
        var c: String? = null
        for (line in block.lineSequence()) {
            val trimmed = line.trim().trim('`').trim()
            if (trimmed.isEmpty() || trimmed == "```") continue
            when {
                a == null && lineA.find(trimmed) != null ->
                    a = cleanChoice(lineA.find(trimmed)!!.groupValues[1])
                b == null && lineB.find(trimmed) != null ->
                    b = cleanChoice(lineB.find(trimmed)!!.groupValues[1])
                c == null && lineC.find(trimmed) != null ->
                    c = cleanChoice(lineC.find(trimmed)!!.groupValues[1])
            }
        }
        return Triple(a, b, c)
    }

    private fun cleanChoice(value: String): String {
        return value
            .trim()
            .removePrefix("**")
            .removeSuffix("**")
            .trim()
            .trim('"')
            .trim('「', '」')
            .trim()
    }
}
