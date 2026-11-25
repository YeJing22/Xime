package com.kingzcheung.xime.service

import com.kingzcheung.xime.rime.RimeCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CandidateState 单一渲染数据源与「显示索引 ↔ 引擎索引」映射单测。
 *
 * 重点锁定九键单字模式的两大修复语义与所有硬约束豁免态：
 * - Bug 1：当前页有 1~2 个单字时，仍必须展示全量候选中的所有单字（与展开页数量一致）
 * - Bug 2：空格（displayIndex = 0）与点选（displayIndex = k）统一映射至真实单字索引
 * - 豁免态：符号包裹 / 剪贴板 / 计算器 / T9 RightCommit / 插件候选绝不误滤或错位
 */
class CandidateStateDisplayTest {

    private fun cand(text: String, comment: String = "") = RimeCandidate(text, comment)

    @Test
    fun `关闭单字模式时直接复用当前页候选且页内索引恒等`() {
        val state = CandidateState(
            candidates = listOf("你好", "拟好", "你"),
            candidateComments = listOf("ni hao", "ni hao", "ni"),
            inputText = "nihao",
            isComposing = true,
            singleCharFilter = false,
            candidatePageExpanded = false,
        )
        assertEquals(listOf("你好", "拟好", "你"), state.displayCandidates)
        assertEquals(listOf("ni hao", "ni hao", "ni"), state.displayComments)
        assertEquals(listOf(0, 1, 2), state.displayEngineIndices)
        assertFalse(state.isDisplayFromGlobal)

        val first = state.resolveDisplayCandidate(0)!!
        assertEquals("你好", first.text)
        assertEquals(0, first.engineIndex)
        assertFalse(first.fromGlobal)
        assertFalse(first.isPluginCandidate)
    }

    @Test
    fun `Bug1回归 - 当前页仅有1个单字时单字模式仍展示全量所有单字并与展开页数量一致`() {
        // 当前页 4 个候选里只有 1 个单字 "以"；全量跨页里有 5 个单字
        val all = listOf(
            cand("以前", "yi qian"),
            cand("意见", "yi jian"),
            cand("以", "yi"),
            cand("一起", "yi qi"),
            cand("一", "yi"),
            cand("意思", "yi si"),
            cand("已", "yi"),
            cand("意", "yi"),
            cand("义", "yi"),
        )
        val state = CandidateState(
            candidates = all.take(4).map { it.text },
            candidateComments = all.take(4).map { it.comment },
            expandedCandidates = all,
            inputText = "yiqian",
            isComposing = true,
            singleCharFilter = true,
            candidatePageExpanded = false,
        )

        val expectedGlobalIndices = ExpandedCandidatePager.filterIndices(all, singleCharOnly = true)
        assertEquals(expectedGlobalIndices.size, state.displayCandidates.size)
        assertEquals(listOf("以", "一", "已", "意", "义"), state.displayCandidates)
        assertEquals(listOf(2, 4, 6, 7, 8), state.displayEngineIndices)
        assertTrue(state.isDisplayFromGlobal)
    }

    @Test
    fun `Bug2回归 - 单字模式下显示索引0即首个单字，点选第2第3个单字精确映射全量索引`() {
        val all = listOf(
            cand("以前", "yi qian"),
            cand("一起", "yi qi"),
            cand("一", "yi1"),
            cand("已经", "yi jing"),
            cand("以", "yi2"),
            cand("已", "yi3"),
        )
        val state = CandidateState(
            candidates = listOf("以前", "一起"),
            candidateComments = listOf("yi qian", "yi qi"),
            expandedCandidates = all,
            inputText = "yiqian",
            isComposing = true,
            singleCharFilter = true,
        )

        // 空格 = displayIndex 0 → 命中全量索引 2（"一"），而不是词组索引 0（"以前"）
        val spaceTarget = state.resolveDisplayCandidate(0)!!
        assertEquals("一", spaceTarget.text)
        assertEquals("yi1", spaceTarget.comment)
        assertEquals(2, spaceTarget.engineIndex)
        assertTrue(spaceTarget.fromGlobal)

        // 点选第 2、第 3 个单字
        val second = state.resolveDisplayCandidate(1)!!
        assertEquals("以", second.text)
        assertEquals("yi2", second.comment)
        assertEquals(4, second.engineIndex)

        val third = state.resolveDisplayCandidate(2)!!
        assertEquals("已", third.text)
        assertEquals("yi3", third.comment)
        assertEquals(5, third.engineIndex)

        assertNull(state.resolveDisplayCandidate(3))
    }

    @Test
    fun `单字模式下超过20个单字不截断，数量与展开页严格一致`() {
        val singleChars = (0 until 30).map { cand(Char(0x4E00 + it).toString(), "zi$it") }
        val all = listOf(cand("词组一", "ci zu"), cand("词组二", "ci zu")) + singleChars
        val state = CandidateState(
            candidates = all.take(10).map { it.text },
            expandedCandidates = all,
            inputText = "cizu",
            isComposing = true,
            singleCharFilter = true,
        )
        val pagerIndices = ExpandedCandidatePager.filterIndices(all, singleCharOnly = true)
        assertEquals(30, pagerIndices.size)
        assertEquals(30, state.displayCandidates.size)
        assertEquals(pagerIndices, state.displayEngineIndices)
    }

    @Test
    fun `全量候选全是词组时单字模式返回空列表，与展开页一致`() {
        val all = listOf(cand("你好", "ni hao"), cand("你们", "ni men"))
        val state = CandidateState(
            candidates = all.map { it.text },
            expandedCandidates = all,
            inputText = "nihao",
            isComposing = true,
            singleCharFilter = true,
        )
        assertTrue(state.displayCandidates.isEmpty())
        assertTrue(state.displayEngineIndices.isEmpty())
        assertNull(state.resolveDisplayCandidate(0))
    }

    @Test
    fun `插件候选 engineIndex 小于 0 保留为插件提交语义不被当成引擎索引`() {
        val state = CandidateState(
            candidates = listOf("你好", "★", "拟好"),
            candidateComments = listOf("ni hao", "插件", "ni hao"),
            candidateActions = listOf(
                CandidateAction.engine(0),
                CandidateAction.plugin("★"),
                CandidateAction.engine(1),
            ),
            inputText = "nihao",
            isComposing = true,
            singleCharFilter = false,
        )
        assertEquals(listOf(0, -1, 1), state.displayEngineIndices)
        val pluginItem = state.resolveDisplayCandidate(1)!!
        assertTrue(pluginItem.isPluginCandidate)
        assertEquals(-1, pluginItem.engineIndex)
        assertEquals("★", pluginItem.pluginCommitText)
    }

    @Test
    fun `成对符号包裹态下即使开启单字模式也绝不过滤`() {
        val state = CandidateState(
            candidates = listOf("“”", "（）", "《》"),
            candidateComments = listOf("", "", ""),
            isComposing = true,
            isPairWrap = true,
            singleCharFilter = true,
        )
        assertEquals(listOf("“”", "（）", "《》"), state.displayCandidates)
        assertFalse(state.isDisplayFromGlobal)
    }

    @Test
    fun `剪贴板候选态与计算器态下即使开启单字模式也绝不过滤`() {
        val clipboardState = CandidateState(
            candidates = listOf("复制的一段话", "短词"),
            isShowingRecentClipboard = true,
            singleCharFilter = true,
        )
        assertEquals(listOf("复制的一段话", "短词"), clipboardState.displayCandidates)
        assertFalse(clipboardState.isDisplayFromGlobal)

        val calcState = CandidateState(
            candidates = listOf("2", "1+1=2"),
            isCalculatorCandidates = true,
            singleCharFilter = true,
        )
        assertEquals(listOf("2", "1+1=2"), calcState.displayCandidates)
        assertFalse(calcState.isDisplayFromGlobal)
    }

    @Test
    fun `T9 RightCommit 纯半提交回显态不被单字过滤抹掉`() {
        val state = CandidateState(
            candidates = listOf("可恨"),
            candidateComments = emptyList(),
            inputText = "可恨",
            preeditText = "可恨",
            isComposing = true,
            singleCharFilter = true,
            isRightCommitDisplay = true,
        )
        assertEquals(listOf("可恨"), state.displayCandidates)
        assertEquals(0, state.resolveDisplayCandidate(0)?.engineIndex)
    }

    @Test
    fun `copy 清空候选态时自动同步清空 displayCandidates，防御残留 expandedCandidates 泄漏`() {
        val all = listOf(cand("你", "ni"), cand("好", "hao"))
        val active = CandidateState(
            candidates = listOf("你好"),
            expandedCandidates = all,
            inputText = "nihao",
            isComposing = true,
            singleCharFilter = true,
        )
        assertEquals(listOf("你", "好"), active.displayCandidates)

        // 模拟某处清空候选时未显式清 expandedCandidates
        val cleared = active.copy(
            candidates = emptyList(),
            inputText = "",
            preeditText = "",
            isComposing = false,
        )
        assertTrue(cleared.displayCandidates.isEmpty())
        assertTrue(cleared.displayEngineIndices.isEmpty())
    }
}
