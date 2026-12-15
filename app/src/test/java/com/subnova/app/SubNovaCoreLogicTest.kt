package com.subnova.app

import com.subnova.app.ai.InstantJapaneseFastPath
import com.subnova.app.ai.JapaneseSenseVoicePostProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubNovaCoreLogicTest {

    // -------------------------------------------------------------------------
    // 1) InstantJapaneseFastPath
    // -------------------------------------------------------------------------

    @Test
    fun instantFastPath_commonPhrasesAndUnknownReturnsNull() {
        assertEquals("等一下", InstantJapaneseFastPath.lookup("ちょっと待って"))
        assertEquals("谢谢", InstantJapaneseFastPath.lookup("ありがとう！"))
        assertEquals("早安", InstantJapaneseFastPath.lookup("おはよう…"))
        assertEquals("好好吃", InstantJapaneseFastPath.lookup("おいしい。"))
        assertNull(InstantJapaneseFastPath.lookup(""))
        assertNull(InstantJapaneseFastPath.lookup("今日は東京駅で友達と晩ご飯を食べる予定です"))
    }

    @Test
    fun instantFastPath_stage2LongVowelStrippingWithQuestionPairMap() {
        val daijoubuStmt = InstantJapaneseFastPath.lookup("大丈夫ー。")
        val daijoubuQ = InstantJapaneseFastPath.lookup("大丈夫ー？")
        assertEquals("没事", daijoubuStmt)
        assertEquals("没事吧", daijoubuQ)
        assertNotEquals(daijoubuQ, daijoubuStmt)

        val hontouQ = InstantJapaneseFastPath.lookup("本当ー？")
        val hontouStmt = InstantJapaneseFastPath.lookup("本当ー。")
        assertEquals("真的吗", hontouQ)
        assertEquals("真的", hontouStmt)
        assertNotEquals(hontouQ, hontouStmt)
    }

    // -------------------------------------------------------------------------
    // 2) JapaneseSenseVoicePostProcessor
    // -------------------------------------------------------------------------

    @Test
    fun postProcessor_doesNotCollapseThreeCharLaughter() {
        assertEquals("ははは", JapaneseSenseVoicePostProcessor.clean("ははは"))
        assertEquals("ふふふ", JapaneseSenseVoicePostProcessor.clean("ふふふ"))
    }

    @Test
    fun postProcessor_cleansMetadataTagsAndNoiseHallucinations() {
        assertEquals(
            "ありがとう",
            JapaneseSenseVoicePostProcessor.clean("<|ja|><|NEUTRAL|><|Speech|>ありがとう")
        )
        assertEquals(
            "ダメダメ",
            JapaneseSenseVoicePostProcessor.clean("ダメダメダメダメ")
        )
        assertNull(JapaneseSenseVoicePostProcessor.clean("<|BGM|>"))
        assertNull(JapaneseSenseVoicePostProcessor.clean("ご視聴ありがとうございました"))
        assertNull(JapaneseSenseVoicePostProcessor.clean("<|Applause|>あ", eventTag = "<|Applause|>"))
    }

    // -------------------------------------------------------------------------
    // 3) BundledModelExtractor .partXX regex matching
    // -------------------------------------------------------------------------

    @Test
    fun bundledModelExtractor_partRegexMatchesAndSortsChunks() {
        // Matches BundledModelExtractor.PART_REGEX pattern
        val partRegex = Regex("""^(.+\.gguf)\.part(\d+)$""", RegexOption.IGNORE_CASE)

        val m0 = partRegex.matchEntire("Galtransl-v4-4B-2601-Q5_K_S.gguf.part00")
        assertNotNull(m0)
        assertEquals("Galtransl-v4-4B-2601-Q5_K_S.gguf", m0!!.groupValues[1])
        assertEquals(0, m0.groupValues[2].toInt())

        val mUpper = partRegex.matchEntire("Model.GGUF.PART12")
        assertNotNull(mUpper)
        assertEquals("Model.GGUF", mUpper!!.groupValues[1])
        assertEquals(12, mUpper.groupValues[2].toInt())

        val unsorted = listOf("a.gguf.part10", "a.gguf.part2", "a.gguf.part00", "a.gguf.part1")
        val sorted = unsorted.mapNotNull { fn ->
            partRegex.matchEntire(fn)?.let { it.groupValues[2].toInt() to fn }
        }.sortedBy { it.first }.map { it.second }
        assertEquals(listOf("a.gguf.part00", "a.gguf.part1", "a.gguf.part2", "a.gguf.part10"), sorted)

        assertTrue(partRegex.matches("model.gguf.part05"))
        assertFalse(partRegex.matches("model.onnx.part00"))
        assertFalse(partRegex.matches("model.gguf"))
        assertFalse(partRegex.matches("model.gguf.part"))
        assertFalse(partRegex.matches("model.gguf.part00.tmp"))
        assertFalse(partRegex.matches(".gguf.part00"))
    }
}
