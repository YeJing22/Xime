package com.kingzcheung.xime.correction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class T9PersonalTypoBookTest {

    @Test
    fun `pinyinToT9Digits normalizes tones and umlaut`() {
        assertEquals("743663", T9PersonalTypoBook.pinyinToT9Digits("shén me"))
        assertEquals("68744", T9PersonalTypoBook.pinyinToT9Digits("nǚ shì"))
        assertEquals("5468426", T9PersonalTypoBook.pinyinToT9Digits("jīn tiān"))
    }

    @Test
    fun `retype after backspace activates on second occurrence`() {
        val book = T9PersonalTypoBook()

        // 第 1 次：输错 74363 → 退格 → 重打上屏 "什么"(743663) → 进入观察态（pending=1, active=0）
        book.onBackspaceFrom("74363", nowMs = 1000L)
        assertTrue(book.onFullCommit("743663", "什么", "shén me", false, nowMs = 3000L))
        assertEquals(T9PersonalTypoBook.Stats(activeCount = 0, pendingCount = 1), book.stats())
        assertEquals("", book.serializeActiveForNative())

        // 第 2 次再犯同一错码 → 正式激活
        book.onAbandon("74363", nowMs = 5000L)
        assertTrue(book.onFullCommit("743663", "什么", "shén me", false, nowMs = 6500L))
        assertEquals(T9PersonalTypoBook.Stats(activeCount = 1, pendingCount = 0), book.stats())
        assertTrue(book.serializeActiveForNative().contains("74363\t什么\tshén me\t2"))
    }

    @Test
    fun `code edit correction activates immediately`() {
        val book = T9PersonalTypoBook()
        book.onEnterCodeEdit("5464826", nowMs = 1000L)
        assertTrue(book.onFullCommit("5468426", "今天", "jin tian", false, nowMs = 4000L))
        assertEquals(T9PersonalTypoBook.Stats(activeCount = 1, pendingCount = 0), book.stats())
    }

    @Test
    fun `unrelated rewrite or expired window is ignored`() {
        val book = T9PersonalTypoBook()
        // 编辑距离 > 2（换了一句完全不同的话）
        book.onAbandon("234567", nowMs = 1000L)
        assertFalse(book.onFullCommit("987654", "测试", "ce shi", false, nowMs = 2000L))

        // 超过 10s 重打窗口
        book.onAbandon("74363", nowMs = 1000L)
        assertFalse(book.onFullCommit("743663", "什么", "shen me", false, nowMs = 15_000L))
        assertEquals(T9PersonalTypoBook.Stats(0, 0), book.stats())
    }

    @Test
    fun `ignoring correction candidate three times decays and deactivates`() {
        val book = T9PersonalTypoBook()
        book.onEnterCodeEdit("743636", nowMs = 1000L)
        book.onFullCommit("743663", "什么", "shen me", false, nowMs = 2000L)
        assertEquals(1, book.stats().activeCount)

        // 用户打 743636 时连续 3 次选了原本的合法词 "射门"（wasCorrectionCandidate = false）
        book.onFullCommit("743636", "射门", "she men", false, nowMs = 3000L)
        book.onFullCommit("743636", "射门", "she men", false, nowMs = 4000L)
        assertEquals(1, book.stats().activeCount)
        book.onFullCommit("743636", "射门", "she men", false, nowMs = 5000L)
        // count 从 2 降到 1，自动退出激活态，不再打扰 "射门"
        assertEquals(0, book.stats().activeCount)
        assertEquals(1, book.stats().pendingCount)
    }
}
