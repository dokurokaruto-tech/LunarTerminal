package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReplyLengthPolicyTest {
    @Test
    fun openRouterMaxTokensIs16384() {
        assertEquals(16384, ChatReplyLengthPolicy.OPENROUTER_MAX_TOKENS)
    }

    @Test
    fun normalizeAndSliderMappingWorkCorrectly() {
        assertEquals(0, ChatReplyLengthPolicy.normalize(0))
        assertEquals(0, ChatReplyLengthPolicy.normalize(-100))
        assertEquals(500, ChatReplyLengthPolicy.normalize(300))
        assertEquals(3000, ChatReplyLengthPolicy.normalize(3000))
        assertEquals(6000, ChatReplyLengthPolicy.normalize(9000))

        assertEquals(6, ChatReplyLengthPolicy.progressFromChars(3000))
        assertEquals(3000, ChatReplyLengthPolicy.charsFromProgress(6))
        assertEquals(6, ChatReplyLengthPolicy.partCountFor(3000))
        assertEquals(10, ChatReplyLengthPolicy.partCountFor(6000))
    }

    @Test
    fun directiveDisabledReturnsOriginalUserText() {
        assertEquals("こんにちは", ChatReplyLengthPolicy.applyToUserText("こんにちは", 0))
    }

    @Test
    fun directiveFor3000CharsIncludesSixParts() {
        val result = ChatReplyLengthPolicy.applyToUserText("続きをお願い", 3000)
        assertTrue(result.contains("最低3000文字以上"))
        assertTrue(result.contains("<part1>...</part1>"))
        assertTrue(result.contains("<part6>...</part6>"))
        assertFalse(result.contains("<part7>"))
    }

    @Test
    fun stripPartTagsRemovesTagsAndStreamingFragments() {
        val streaming = "<part1>\n最初の段落です。\n</part1>\n\n<part2>\n次の段落</pa"
        assertEquals("最初の段落です。\n\n次の段落", ChatReplyLengthPolicy.stripPartTags(streaming, isStreaming = true))

        val completed = "<part1>\n最初の段落です。\n</part1>\n\n<part2>\n次の段落です。\n</part2>\n<<<SUGGESTIONS>>>\nA: はい\n<<</SUGGESTIONS>>>"
        assertEquals(
            "最初の段落です。\n\n次の段落です。\n\n<<<SUGGESTIONS>>>\nA: はい\n<<</SUGGESTIONS>>>",
            ChatReplyLengthPolicy.stripPartTags(completed, isStreaming = false)
        )
    }
}
