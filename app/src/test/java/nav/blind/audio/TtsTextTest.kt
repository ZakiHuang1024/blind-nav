package nav.blind.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsTextTest {

    @Test
    fun shortSentenceStaysWhole() {
        val parts = TtsText.split("前方五米右转", max = 100)
        assertEquals(listOf("前方五米右转"), parts)
    }

    @Test
    fun splitsAtHardPunctuationAndKeepsIt() {
        val parts = TtsText.split("前方有台阶。请停下！好。", max = 5)
        assertEquals(listOf("前方有台阶。", "请停下！", "好。"), parts)
    }

    @Test
    fun commaOnlyBreaksWhenSegmentAlreadyLong() {
        val text = "一二三四，五六，七八九十，十一"
        val parts = TtsText.split(text, max = 6)
        // 不因为逗号而无脑切碎：每段不超过 2*max，且拼回去和原文一致
        assertTrue(parts.all { it.length <= 12 })
        assertEquals(text, parts.joinToString(""))
        // 第一段确实在标点处收尾
        assertTrue(parts.first().last() in "，,、：:")
    }

    @Test
    fun neverExceedsDoubleMax() {
        val text = "啊".repeat(250)
        val parts = TtsText.split(text, max = 50)
        assertTrue(parts.all { it.length <= 100 })
        assertEquals(250, parts.sumOf { it.length })
    }

    @Test
    fun blankReturnsEmpty() {
        assertTrue(TtsText.split("   ").isEmpty())
    }

    @Test
    fun keepsNewlineBoundary() {
        val parts = TtsText.split("第一行\n第二行", max = 3)
        assertEquals(listOf("第一行", "第二行"), parts)
    }
}
