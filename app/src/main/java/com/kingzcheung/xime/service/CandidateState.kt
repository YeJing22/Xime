package com.kingzcheung.xime.service

import com.kingzcheung.xime.rime.RimeCandidate

data class CandidateState(
    val candidates: List<String> = emptyList(),
    val candidateComments: List<String> = emptyList(),
    val inputText: String = "",
    val preeditText: String = "",
    val isComposing: Boolean = false,
    val hasNextPage: Boolean = false,
    val hasPrevPage: Boolean = false,
    val associationCandidates: List<String> = emptyList(),
    val pendingEnglishText: String = "",
    val isShowingRecentClipboard: Boolean = false,
    /** 当前宿主是否支持英文候选的"回删替换"（终端等受限宿主为 false，不展示英文候选）。 */
    val englishReplaceSupported: Boolean = true,
    /** 候选词变换映射（插件 candidate_transform 能力）：与 [candidates] 平行；
     *  空列表 = 纯引擎语义（显示 index 即引擎 index）。见 CandidateAction。 */
    val candidateActions: List<CandidateAction> = emptyList(),
    /** 跨页全量候选（候选展开态或单字模式时由服务层填充，供本地分页与单字筛选）。
     *  空列表 = 未填充或引擎无候选。全局索引用于 selectCandidateByGlobalIndex。 */
    val expandedCandidates: List<RimeCandidate> = emptyList(),
    /** 与 [expandedCandidates] 平行的上屏动作（引擎引用 / 外部纠错候选）。空 = 纯引擎语义。 */
    val expandedActions: List<CandidateAction> = emptyList(),
    /** 编码显示串中的光标偏移（字符，-1 = 末尾/非编辑态）。
     *  全键盘组合态滑动编辑时由服务层从 editingCaretPos 映射（快照比对自愈），供气泡竖线与输入框光标。 */
    val preeditCaretPos: Int = -1,
    /** 包裹待选中：候选栏此刻显示的是符号对（不是引擎候选），长按菜单改走「清空使用次数」。 */
    val isPairWrap: Boolean = false,
    /** 单字过滤开关（服务层同步自 KeyboardViewModel.singleCharFilter）。 */
    val singleCharFilter: Boolean = false,
    /** 候选展开页开关（服务层同步自 KeyboardViewModel.candidatePageExpanded）。 */
    val candidatePageExpanded: Boolean = false,
    /** 计算器候选态：候选栏显示计算结果与公式，不参与单字过滤。 */
    val isCalculatorCandidates: Boolean = false,
    /** T9 RightCommit 纯半提交回显态（引擎无剩余编码，仅展示待确认的已选词本身），不参与单字过滤。 */
    val isRightCommitDisplay: Boolean = false,
) {
    /**
     * 候选栏展示投影（显示索引 ↔ 引擎索引映射）。
     * 绑定在不可变 CandidateState 构造阶段：任意 copy(...) 更新或清空候选时自动重算，
     * 保证渲染列表与上屏索引映射永远同源。
     */
    private val displayProjection: DisplayProjection = buildDisplayProjection()

    /** 候选栏唯一渲染文本列表（普通态=当前页；单字模式=全量单字子集；展开态=全量列表）。 */
    val displayCandidates: List<String> get() = displayProjection.candidates

    /** 与 [displayCandidates] 等长平行的展示注释列表。 */
    val displayComments: List<String> get() = displayProjection.comments

    /**
     * 与 [displayCandidates] 等长平行的引擎索引映射（显示索引 i → 引擎索引 displayEngineIndices[i]）：
     * - >= 0：引擎侧候选索引（[isDisplayFromGlobal] 为 true 时为跨页全局索引，false 时为当前页内索引）
     * - < 0（-1）：插件自有候选，上屏必须走 commitText，不得传给引擎
     */
    val displayEngineIndices: List<Int> get() = displayProjection.engineIndices

    /** [displayEngineIndices] 中的非负引擎索引是否属于跨页全量空间（expandedCandidates）。 */
    val isDisplayFromGlobal: Boolean get() = displayProjection.fromGlobal

    /**
     * 将显示索引 [displayIndex] 解析为上屏/长按目标；越界返回 null。
     * 所有上屏与长按路径统一通过此查表完成「显示索引 → 引擎索引」换算。
     */
    fun resolveDisplayCandidate(displayIndex: Int): ResolvedDisplayCandidate? {
        val text = displayCandidates.getOrNull(displayIndex) ?: return null
        val comment = displayComments.getOrElse(displayIndex) { "" }
        val engineIndex = displayEngineIndices.getOrElse(displayIndex) { displayIndex }
        val pluginText = if (engineIndex < 0) {
            displayProjection.pluginCommitTexts.getOrNull(displayIndex)
                ?.takeIf { it.isNotEmpty() } ?: text
        } else {
            null
        }
        return ResolvedDisplayCandidate(
            text = text,
            comment = comment,
            engineIndex = engineIndex,
            fromGlobal = isDisplayFromGlobal,
            pluginCommitText = pluginText,
        )
    }

    private fun buildDisplayProjection(): DisplayProjection {
        // 特殊非引擎候选态（包裹符号 / 剪贴板 / 计算器 / 英文待确认 / T9 RightCommit 回显）：
        // 绝不介入单字过滤，原样保留当前页候选与索引。
        val bypassFilter = isPairWrap ||
            isShowingRecentClipboard ||
            isCalculatorCandidates ||
            pendingEnglishText.isNotEmpty() ||
            isRightCommitDisplay
        if (bypassFilter) {
            return buildPageProjection()
        }
        // 空闲态（无当前页候选且无组合编码）：防御残留 expandedCandidates 泄漏显示。
        val hasActiveSession = candidates.isNotEmpty() || isComposing || inputText.isNotEmpty()
        if (!hasActiveSession) {
            return DisplayProjection.EMPTY
        }
        // 单字模式：优先从跨页全量 expandedCandidates 筛选全部单字（与展开页同源）；
        // 仅当 expandedCandidates 尚未填充且当前页非空时兜底从当前页筛选。
        if (singleCharFilter) {
            if (expandedCandidates.isNotEmpty()) {
                return buildGlobalProjection(singleCharOnly = true)
            }
            if (candidates.isNotEmpty()) {
                return buildFilteredPageSingleCharProjection()
            }
            return DisplayProjection.EMPTY
        }
        // 展开态（非单字）：候选栏与展开页共用跨页全量候选。
        if (candidatePageExpanded && expandedCandidates.isNotEmpty()) {
            return buildGlobalProjection(singleCharOnly = false)
        }
        // 普通默认态：直接复用当前页候选，关闭单字模式时行为与改动前完全一致。
        return buildPageProjection()
    }

    private fun buildPageProjection(): DisplayProjection {
        if (candidates.isEmpty()) return DisplayProjection.EMPTY
        val indices = if (candidateActions.isEmpty()) {
            List(candidates.size) { it }
        } else {
            List(candidates.size) { i -> candidateActions.getOrNull(i)?.engineIndex ?: i }
        }
        val hasPlugin = candidateActions.any { it.isPluginCandidate }
        val pluginTexts = if (hasPlugin) {
            List(candidates.size) { i ->
                val act = candidateActions.getOrNull(i)
                if (act != null && act.isPluginCandidate) act.commitText else ""
            }
        } else {
            emptyList()
        }
        return DisplayProjection(
            candidates = candidates,
            comments = candidateComments,
            engineIndices = indices,
            pluginCommitTexts = pluginTexts,
            fromGlobal = false,
        )
    }

    private fun buildFilteredPageSingleCharProjection(): DisplayProjection {
        val texts = ArrayList<String>()
        val comments = ArrayList<String>()
        val indices = ArrayList<Int>()
        val pluginTexts = ArrayList<String>()
        var hasPlugin = false
        for (i in candidates.indices) {
            val text = candidates[i]
            if (!ExpandedCandidatePager.isSingleChar(text)) continue
            texts.add(text)
            comments.add(candidateComments.getOrElse(i) { "" })
            val act = candidateActions.getOrNull(i)
            val engineIdx = act?.engineIndex ?: i
            indices.add(engineIdx)
            if (act != null && act.isPluginCandidate) {
                hasPlugin = true
                pluginTexts.add(act.commitText)
            } else {
                pluginTexts.add("")
            }
        }
        if (texts.isEmpty()) return DisplayProjection.EMPTY
        return DisplayProjection(
            candidates = texts,
            comments = comments,
            engineIndices = indices,
            pluginCommitTexts = if (hasPlugin) pluginTexts else emptyList(),
            fromGlobal = false,
        )
    }

    private fun buildGlobalProjection(singleCharOnly: Boolean): DisplayProjection {
        val texts = ArrayList<String>(expandedCandidates.size)
        val comments = ArrayList<String>(expandedCandidates.size)
        val indices = ArrayList<Int>(expandedCandidates.size)
        val pluginTexts = ArrayList<String>()
        var hasPlugin = false
        for (gi in expandedCandidates.indices) {
            val cand = expandedCandidates[gi]
            if (singleCharOnly && !ExpandedCandidatePager.isSingleChar(cand.text)) continue
            texts.add(cand.text)
            comments.add(cand.comment)
            val act = expandedActions.getOrNull(gi)
            // 显示索引 texts.lastIndex → 引擎跨页全局索引 gi（或插件候选 -1）
            val engineIdx = act?.engineIndex ?: gi
            indices.add(engineIdx)
            if (act != null && act.isPluginCandidate) {
                hasPlugin = true
                pluginTexts.add(act.commitText)
            } else {
                pluginTexts.add("")
            }
        }
        if (texts.isEmpty()) return DisplayProjection.EMPTY
        return DisplayProjection(
            candidates = texts,
            comments = comments,
            engineIndices = indices,
            pluginCommitTexts = if (hasPlugin) pluginTexts else emptyList(),
            fromGlobal = true,
        )
    }

    private class DisplayProjection(
        val candidates: List<String>,
        val comments: List<String>,
        val engineIndices: List<Int>,
        val pluginCommitTexts: List<String>,
        val fromGlobal: Boolean,
    ) {
        companion object {
            val EMPTY = DisplayProjection(
                candidates = emptyList(),
                comments = emptyList(),
                engineIndices = emptyList(),
                pluginCommitTexts = emptyList(),
                fromGlobal = false,
            )
        }
    }
}

/**
 * 经 [CandidateState.resolveDisplayCandidate] 换算后的单条候选目标。
 *
 * - [engineIndex] >= 0：引擎候选（[fromGlobal] 决定走跨页全局索引还是当前页内索引）
 * - [engineIndex] < 0：插件自有候选，直接上屏 [pluginCommitText]
 */
data class ResolvedDisplayCandidate(
    val text: String,
    val comment: String,
    val engineIndex: Int,
    val fromGlobal: Boolean,
    val pluginCommitText: String? = null,
) {
    val isPluginCandidate: Boolean get() = engineIndex < 0
}
