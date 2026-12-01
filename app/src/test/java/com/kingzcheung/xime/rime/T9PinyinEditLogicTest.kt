package com.kingzcheung.xime.rime

import com.kingzcheung.xime.ui.keyboard.PreeditTapArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class T9PinyinEditLogicTest {

    @Test
    fun `wen le me dynamically re-segments whole string to zen me le without locking wen`() {
        // 对应真实场景：输入 9365363 首选 "问了么" ("wen le me")，点在 "le" 后 (boundary = 6)
        var state = T9PinyinEditLogic.beginFromDisplay(
            partials = emptyList(),
            displayPreedit = "wen le me",
            tappedCharCell = 5,
            tappedBoundary = 6,
            rawRimeInput = "9365363",
        )
        assertTrue(state.active)
        // 1. 进入编辑态即展示带分词撇号的 "wen'le'me"，光标位于 slot 5 ("wen'le|'me" = 索引 6)
        assertEquals("9365363", state.slots)
        assertEquals("wen'le'me", state.displayPinyin)
        assertEquals(5, state.caret)
        assertEquals(6, state.displayCaretIndex)

        // 2. 连续按两次退格删掉 "le" (53)：自动分词符 `'` 不占槽位，两次退格直接删完 2 个字母不卡手
        state = T9PinyinEditLogic.backspace(state).nextState
        assertEquals(4, state.caret)
        state = T9PinyinEditLogic.backspace(state).nextState
        assertEquals(3, state.caret)
        assertEquals("93663", state.slots)
        assertEquals("93663", state.rimeQueryInput)

        // 3. 引擎对 93663 返回首选 "怎么" ("zen me") → 首音节自动从 wen 实时重算为 zen！
        state = T9PinyinEditLogic.applyRimeTopComment(state, "zen me")
        assertEquals("zen'me", state.displayPinyin)
        assertEquals(3, state.displayCaretIndex) // "zen|'me"

        // 4. 移到末尾追加 53 ("le") → 9366353 → 引擎返回 "zen me le" → 展示 "zen'me'le"
        state = T9PinyinEditLogic.moveCaret(state, 2)
        assertEquals(5, state.caret)
        state = T9PinyinEditLogic.pressDigit(state, '5')
        state = T9PinyinEditLogic.pressDigit(state, '3')
        assertEquals("9366353", state.rimeQueryInput)
        state = T9PinyinEditLogic.applyRimeTopComment(state, "zen me le")
        assertEquals("zen'me'le", state.displayPinyin)
        assertEquals(7, state.caret)
        assertEquals(9, state.displayCaretIndex)
    }

    @Test
    fun `left rail shows wen zen ye ze at wen and tapping zen auto-advances to next syllable`() {
        var state = T9PinyinEditLogic.beginFromDisplay(
            partials = emptyList(),
            displayPreedit = "wen le me",
            tappedCharCell = 2,
            tappedBoundary = 3, // "wen|'le'me"
            rawRimeInput = "9365363",
        )
        assertEquals(3, state.caret)
        val top4 = state.leftOptions.take(4).map { it.label }
        assertEquals(listOf("wen", "zen", "ye", "ze"), top4)

        // 点击左栏 "zen"：锁定首音节为 "zen"，光标自动跳到第二个音节 "le" 前，左栏立即可继续选第二个音节
        state = T9PinyinEditLogic.selectLeftOption(state, "zen")
        assertEquals("zen'5363", state.rimeQueryInput)
        state = T9PinyinEditLogic.applyRimeTopComment(state, "zen le me")
        assertEquals("zen'le'me", state.displayPinyin)
        assertEquals(4, state.displayCaretIndex) // "zen'|le'me"
        val nextLeft = state.leftOptions.map { it.label }
        assertTrue(nextLeft.contains("le"))
        assertTrue(nextLeft.contains("ke"))

        // 无需手滑光标，直接继续左选第二个音节 "ke" → 自动跳到第三个音节 "me"
        state = T9PinyinEditLogic.selectLeftOption(state, "ke")
        assertEquals("zen'ke'63", state.rimeQueryInput)
        state = T9PinyinEditLogic.applyRimeTopComment(state, "zen ke me")
        assertEquals("zen'ke'me", state.displayPinyin)
        assertEquals(7, state.displayCaretIndex) // "zen'ke'|me"
        assertTrue(state.leftOptions.map { it.label }.contains("me"))

        // 左选最后一个音节 "ne"：后方无更多音节，高亮停留在 "ne"
        state = T9PinyinEditLogic.selectLeftOption(state, "ne")
        assertEquals("zen'ke'ne", state.rimeQueryInput)
        assertEquals("ne", state.selectedLeftLabel)
    }

    @Test
    fun `horizontal swipe moves across auto apostrophes in single steps without sticking`() {
        var state = T9PinyinEditLogic.beginFromDisplay(
            partials = emptyList(),
            displayPreedit = "wen le me",
            tappedCharCell = 6,
            tappedBoundary = 9, // 末尾 slot 7
            rawRimeInput = "9365363",
        )
        assertEquals(7, state.caret)
        // 从末尾左移 2 步直达 "me" 前 (slot 5 = "wen'le|'me")，不会被中间的 `'` 多卡一步
        state = T9PinyinEditLogic.moveCaret(state, -1)
        assertEquals(6, state.caret)
        state = T9PinyinEditLogic.moveCaret(state, -1)
        assertEquals(5, state.caret)
        assertEquals(6, state.displayCaretIndex)
    }

    @Test
    fun `digit 1 inserts manual apostrophe and backspace deletes it cleanly`() {
        var state = T9PinyinEditLogic.beginFromDisplay(
            partials = emptyList(),
            displayPreedit = "xian",
            tappedCharCell = 1,
            tappedBoundary = 2, // "xi|an"
            rawRimeInput = "9426",
        )
        state = T9PinyinEditLogic.pressDigit(state, '1')
        assertEquals("94'26", state.rimeQueryInput)
        state = T9PinyinEditLogic.applyRimeTopComment(state, "xi an")
        assertEquals("xi'an", state.displayPinyin)
        assertEquals(3, state.caret)

        // 按一次退格删掉刚手动插入的 `'`，恢复 "9426"
        state = T9PinyinEditLogic.backspace(state).nextState
        assertEquals("9426", state.rimeQueryInput)
        assertEquals(2, state.caret)
    }

    @Test
    fun `tapping partial Chinese word highlights it and backspace unfolds it to live digits`() {
        val partials = listOf(
            T9EditPartialWord("你好", "ni hao"),
            T9EditPartialWord("世", "shi"),
        )
        val state = T9PinyinEditLogic.beginFromDisplay(
            partials = partials,
            displayPreedit = "你好世jie",
            tappedCharCell = 1,
            tappedBoundary = 2,
            rawRimeInput = "543",
        )
        assertTrue(state.active)
        assertEquals(0, state.selectedPartialIndex)
        assertEquals(0 until 2, state.selectedPartialCharRange)

        val outcome = T9PinyinEditLogic.backspace(state)
        assertEquals(partials, outcome.unfoldedPartials)
        assertTrue(outcome.nextState.partials.isEmpty())
        assertEquals("64426744543", outcome.nextState.rimeQueryInput)
        assertEquals("ni'hao'shi'jie", outcome.nextState.displayPinyin)
        assertEquals(5, outcome.nextState.caret) // 停在 "ni'hao|" 处
        assertNull(outcome.nextState.selectedPartialCharRange)
    }

    @Test
    fun `PreeditTapArea detects right-side return button hit and character cells accurately`() {
        val area = PreeditTapArea(
            left = 0,
            top = 0,
            right = 400,
            bottom = 48,
            lineStarts = intArrayOf(0),
            lineCharBoundsX = arrayOf(floatArrayOf(12f, 32f, 52f, 64f, 76f)),
            lineCenterY = floatArrayOf(20f),
            returnButtonLeft = 356,
        )
        assertFalse(area.isReturnButtonHit(50f, 20f))
        assertTrue(area.isReturnButtonHit(375f, 24f))
        assertEquals(1, area.charCellAt(48f, 20f))
        assertEquals(2, area.charCellAt(55f, 20f))
    }
}
