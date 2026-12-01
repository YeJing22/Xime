package com.kingzcheung.xime.rime

/**
 * 九键局部选词段（汉字文本 + 对应拼音注释），供拼音编辑态展示与退格还原使用。
 */
data class T9EditPartialWord(
    val text: String,
    val pinyin: String,
)

/**
 * 九键编辑态左侧候选列选项：点击后将 `slots[slotStart until slotEnd]` 锁定为拼音 [label]。
 */
data class T9EditLeftOption(
    val label: String,
    val slotStart: Int,
    val slotEnd: Int,
)

/**
 * 九键原位全串实时重切分编辑态的不可变快照。
 *
 * 模型设计：
 * - [slots]：1 槽位 = 1 次按键单位（`'2'..'9'` 为自由参与全串重切分的活数字；`'a'..'z'` 为用户在左栏
 *   显式点选锁定的音节字母；`'\''` 仅代表用户显式按「1 分词」插入的手动分隔符）；
 * - [displayPinyin]：带自动分词符 `'` 的展示串（如 `"wen'le'me"`）。自动分词符**不占槽位**，因此
 *   退格与横滑移光标直接按槽位步进，绝不会被自动分词符卡手，同时整串活数字随每次增删实时重切分（如 `wen` 自动变 `zen`）；
 * - [slotDisplayOffsets]：长度 = `slots.length + 1`，记录每个槽位边界在 [displayPinyin] 中的字符偏移。
 */
data class T9CodeEditState(
    val active: Boolean = false,
    val partials: List<T9EditPartialWord> = emptyList(),
    /** 槽位序列（`'2'..'9'` 活数字 / `'a'..'z'` 左栏锁定字母 / `'\''` 手动分词符）。 */
    val slots: String = "",
    /** 左栏锁定音节在 [slots] 中的结束偏移集合（用于区分相邻两个锁定音节）。 */
    val lockedEnds: Set<Int> = emptySet(),
    /** 光标槽位索引（`0..slots.length`）；选中已选词块时为 `-1`。 */
    val caret: Int = -1,
    val selectedPartialIndex: Int = -1,
    /** 带 `'` 切分展示的拼音文本（如 `"wen'le'me"`）。 */
    val displayPinyin: String = "",
    /** 每个槽位边界在 [displayPinyin] 中的字符偏移（长度 = `slots.length + 1`）。 */
    val slotDisplayOffsets: List<Int> = listOf(0),
    /** 发给 RIME 引擎的输入串（如 `"9366353"` 或 `"zen'6353"`）。 */
    val rimeQueryInput: String = "",
    val leftOptions: List<T9EditLeftOption> = emptyList(),
    val selectedLeftLabel: String? = null,
) {
    companion object {
        val INACTIVE = T9CodeEditState()
    }

    val partialCharLength: Int
        get() = partials.sumOf { it.text.length }

    /** 编辑条完整展示文本（前缀已选汉字 + 带 `'` 分词展示的拼音串）。 */
    val displayText: String
        get() = if (!active) "" else partials.joinToString("") { it.text } + displayPinyin

    /** 竖线与游标指示器在 [displayText] 中的字符偏移；选中汉字词块或非编辑态时为 -1。 */
    val displayCaretIndex: Int
        get() {
            if (!active || selectedPartialIndex >= 0 || caret < 0) return -1
            val tailOffset = slotDisplayOffsets.getOrElse(caret.coerceIn(0, slots.length)) {
                displayPinyin.length
            }
            return partialCharLength + tailOffset
        }

    val selectedPartialCharRange: IntRange?
        get() {
            if (!active || selectedPartialIndex !in partials.indices) return null
            var start = 0
            for (i in 0 until selectedPartialIndex) {
                start += partials[i].text.length
            }
            val end = start + partials[selectedPartialIndex].text.length
            return if (end > start) start until end else null
        }

    fun joinedPartialPinyins(): String =
        partials.joinToString(";") { it.pinyin }
}

data class T9EditBackspaceOutcome(
    val nextState: T9CodeEditState,
    val unfoldedPartials: List<T9EditPartialWord> = emptyList(),
    val clearedAll: Boolean = false,
)

/**
 * 九键全串实时切分编辑纯算法逻辑（无 Android / JNI 依赖，可直接 JVM 单元测试）。
 */
object T9PinyinEditLogic {

    private val VALID_SYLLABLES: List<String> = listOf(
        "a", "ai", "an", "ang", "ao",
        "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao",
        "bie", "bin", "bing", "bo", "bu",
        "ca", "cai", "can", "cang", "cao", "ce", "cen", "ceng", "cha", "chai", "chan",
        "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua",
        "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou", "cu",
        "cuan", "cui", "cun", "cuo",
        "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia",
        "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
        "e", "ei", "en", "eng", "er",
        "fa", "fan", "fang", "fei", "fen", "feng", "fiao", "fo", "fou", "fu",
        "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou",
        "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
        "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hong", "hou",
        "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
        "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu",
        "ju", "juan", "jue", "jun",
        "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou",
        "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
        "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian",
        "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu",
        "luan", "lve", "lun", "luo", "lv",
        "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian",
        "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
        "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ni", "nian",
        "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan",
        "nve", "nun", "nuo", "nv",
        "o", "ou",
        "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao",
        "pie", "pin", "ping", "po", "pou", "pu",
        "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu",
        "qu", "quan", "que", "qun",
        "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua",
        "ruan", "rui", "run", "ruo",
        "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai", "shan",
        "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua",
        "shuai", "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su",
        "suan", "sui", "sun", "suo",
        "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao",
        "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
        "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
        "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu",
        "xu", "xuan", "xue", "xun",
        "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you",
        "yu", "yuan", "yue", "yun",
        "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai",
        "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou",
        "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong",
        "zou", "zu", "zuan", "zui", "zun", "zuo",
    )

    private val VALID_SYLLABLE_SET: Set<String> = VALID_SYLLABLES.toHashSet()

    private val DIGIT_TO_LETTERS: Map<Char, List<Char>> = mapOf(
        '2' to listOf('a', 'b', 'c'),
        '3' to listOf('d', 'e', 'f'),
        '4' to listOf('g', 'h', 'i'),
        '5' to listOf('j', 'k', 'l'),
        '6' to listOf('m', 'n', 'o'),
        '7' to listOf('p', 'q', 'r', 's'),
        '8' to listOf('t', 'u', 'v'),
        '9' to listOf('w', 'x', 'y', 'z'),
    )

    private val CODE_TO_SYLLABLES: Map<String, List<String>> = VALID_SYLLABLES.groupBy { syl ->
        buildString(syl.length) {
            for (c in syl) append(letterToDigit(c) ?: c)
        }
    }

    fun letterToDigit(ch: Char): Char? = when (ch.lowercaseChar()) {
        in 'a'..'c' -> '2'
        in 'd'..'f' -> '3'
        in 'g'..'i' -> '4'
        in 'j'..'l' -> '5'
        in 'm'..'o' -> '6'
        in 'p'..'s' -> '7'
        in 't'..'v', 'ü' -> '8'
        in 'w'..'z' -> '9'
        else -> null
    }

    fun digitsOf(pinyin: String): String = buildString(pinyin.length) {
        for (ch in pinyin) {
            ToneHelper.toAscii(ch)?.let { ascii ->
                letterToDigit(ascii)?.let { append(it) }
            }
        }
    }

    private object ToneHelper {
        fun toAscii(ch: Char): Char? = when (ch) {
            'ā', 'ǎ', 'á', 'à', 'Ā', 'Ǎ', 'Á', 'À' -> 'a'
            'ē', 'ě', 'é', 'è', 'Ē', 'Ě', 'É', 'È' -> 'e'
            'ī', 'ǐ', 'í', 'ì', 'Ī', 'Ǐ', 'Í', 'Ì' -> 'i'
            'ō', 'ǒ', 'ó', 'ò', 'Ō', 'Ǒ', 'Ó', 'Ò' -> 'o'
            'ū', 'ǔ', 'ú', 'ù', 'Ū', 'Ǔ', 'Ú', 'Ù' -> 'u'
            'ǖ', 'ǘ', 'ǚ', 'ǜ', 'ü', 'Ǖ', 'Ǘ', 'Ǚ', 'Ǜ', 'Ü' -> 'v'
            'ń', 'ň', 'ǹ', 'Ń', 'Ň', 'Ǹ' -> 'n'
            'ḿ', 'Ḿ' -> 'm'
            in 'a'..'z' -> ch
            in 'A'..'Z' -> ch.lowercaseChar()
            else -> null
        }
    }

    /**
     * 从普通打字态气泡点击进入编辑态。
     *
     * @param partials 当前局部已选词列表
     * @param rawRimeInput 当前引擎原始输入串（如 `"9365363"`、`"936'53"` 或 `"liu'7464"`）；为空时从展示串反推数字
     * @param displayPreedit 当前气泡展示文本（如 `"wen le me"` 或 `"你好wen le me"`）
     * @param tappedCharCell 点击命中的字符格索引（用于精确点选汉字词块）
     * @param tappedBoundary 点击命中的最近字符边界索引（用于定位光标）
     */
    fun beginFromDisplay(
        partials: List<T9EditPartialWord>,
        displayPreedit: String,
        tappedCharCell: Int,
        tappedBoundary: Int,
        rawRimeInput: String = "",
    ): T9CodeEditState {
        if (displayPreedit.isEmpty() && partials.isEmpty()) return T9CodeEditState.INACTIVE
        val partialPrefix = partials.joinToString("") { it.text }
        val prefixLen = if (displayPreedit.startsWith(partialPrefix)) partialPrefix.length else 0
        val effectivePartials = if (prefixLen > 0) partials else emptyList()
        val rawTailDisplay = displayPreedit.substring(prefixLen)

        val (slots, lockedEnds) = parseRawInputToSlots(rawRimeInput, rawTailDisplay)
        if (effectivePartials.isEmpty() && slots.isEmpty()) {
            return T9CodeEditState.INACTIVE
        }

        // 用打字态已有的拼音分词作为首帧注释提示，保证点开瞬间显示 "wen'le'me"
        val initialCommentHint = rawTailDisplay.replace('\'', ' ')

        if (effectivePartials.isNotEmpty() &&
            ((tappedCharCell in 0 until prefixLen) || (tappedCharCell < 0 && tappedBoundary in 0 until prefixLen))
        ) {
            val targetChar = if (tappedCharCell in 0 until prefixLen) {
                tappedCharCell
            } else {
                tappedBoundary.coerceIn(0, prefixLen - 1)
            }
            val segIdx = findPartialIndexAtChar(effectivePartials, targetChar)
            return rebuildRenderedState(
                partials = effectivePartials,
                slots = slots,
                lockedEnds = lockedEnds,
                caret = -1,
                selectedPartialIndex = segIdx,
                commentHint = initialCommentHint,
            )
        }

        val tailBoundary = (tappedBoundary - prefixLen).coerceIn(0, rawTailDisplay.length)
        val slotCaret = mapInitialTailBoundaryToSlot(rawTailDisplay, slots, tailBoundary)
        return rebuildRenderedState(
            partials = effectivePartials,
            slots = slots,
            lockedEnds = lockedEnds,
            caret = slotCaret,
            selectedPartialIndex = -1,
            commentHint = initialCommentHint,
        )
    }

    /** 编辑态内再次点击编辑条：切换已选汉字词块或按 `slotDisplayOffsets` 就近定位光标。 */
    fun tapInEditBubble(
        state: T9CodeEditState,
        tappedCharCell: Int,
        tappedBoundary: Int,
    ): T9CodeEditState {
        if (!state.active) return state
        val prefixLen = state.partialCharLength
        if (state.partials.isNotEmpty() &&
            ((tappedCharCell in 0 until prefixLen) || (tappedCharCell < 0 && tappedBoundary in 0 until prefixLen))
        ) {
            val targetChar = if (tappedCharCell in 0 until prefixLen) {
                tappedCharCell
            } else {
                tappedBoundary.coerceIn(0, prefixLen - 1)
            }
            return state.copy(
                caret = -1,
                selectedPartialIndex = findPartialIndexAtChar(state.partials, targetChar),
                leftOptions = emptyList(),
                selectedLeftLabel = null,
            )
        }
        val tailTarget = (tappedBoundary - prefixLen).coerceIn(0, state.displayPinyin.length)
        var bestSlot = 0
        var bestDist = Int.MAX_VALUE
        for (s in state.slotDisplayOffsets.indices) {
            val d = kotlin.math.abs(state.slotDisplayOffsets[s] - tailTarget)
            if (d < bestDist) {
                bestDist = d
                bestSlot = s
            }
        }
        val commentHint = state.displayPinyin.replace('\'', ' ')
        return rebuildRenderedState(
            partials = state.partials,
            slots = state.slots,
            lockedEnds = state.lockedEnds,
            caret = bestSlot.coerceIn(0, state.slots.length),
            selectedPartialIndex = -1,
            commentHint = commentHint,
        )
    }

    /**
     * 编辑态按下九键按键：
     * - `'1'`：插入手动分词符 `'`；
     * - `'2'..'9'`：插入一位活数字，所有未锁定数字全串参与实时重新切分。
     */
    fun pressDigit(state: T9CodeEditState, digit: Char): T9CodeEditState {
        if (!state.active) return state
        val pos = if (state.selectedPartialIndex >= 0) {
            0
        } else {
            state.caret.coerceIn(0, state.slots.length)
        }
        val (unlockedSlots, unlockedEnds) = unlockSpanStrictlyContaining(state.slots, state.lockedEnds, pos)

        if (digit == '1') {
            if (pos == 0 ||
                unlockedSlots.getOrNull(pos - 1) == '\'' ||
                unlockedSlots.getOrNull(pos) == '\''
            ) {
                return rebuildRenderedState(
                    partials = state.partials,
                    slots = unlockedSlots,
                    lockedEnds = unlockedEnds,
                    caret = pos,
                    selectedPartialIndex = -1,
                    commentHint = "",
                )
            }
            val nextSlots = unlockedSlots.substring(0, pos) + "'" + unlockedSlots.substring(pos)
            val shiftedEnds = unlockedEnds.map { if (it > pos) it + 1 else it }.toSet()
            return rebuildRenderedState(
                partials = state.partials,
                slots = nextSlots,
                lockedEnds = shiftedEnds,
                caret = pos + 1,
                selectedPartialIndex = -1,
                commentHint = "",
            )
        }

        if (digit !in '2'..'9') return state
        val nextSlots = unlockedSlots.substring(0, pos) + digit + unlockedSlots.substring(pos)
        val shiftedEnds = unlockedEnds.map { if (it > pos) it + 1 else it }.toSet()
        return rebuildRenderedState(
            partials = state.partials,
            slots = nextSlots,
            lockedEnds = shiftedEnds,
            caret = pos + 1,
            selectedPartialIndex = -1,
            commentHint = "",
        )
    }

    /**
     * 引擎返回最新候选列表后，用首选候选的注释（如 `"zen me le"`）刷新全串展示分词（`"zen'me'le"`）与左栏选项。
     */
    fun applyRimeTopComment(state: T9CodeEditState, topComment: String): T9CodeEditState {
        if (!state.active) return state
        return rebuildRenderedState(
            partials = state.partials,
            slots = state.slots,
            lockedEnds = state.lockedEnds,
            caret = state.caret,
            selectedPartialIndex = state.selectedPartialIndex,
            commentHint = topComment,
        )
    }

    /** 点击九键左栏音节候选：将对应数字槽位锁定为所选音节（如把 `wen` 一键锁成 `zen`）。 */
    fun selectLeftOption(state: T9CodeEditState, label: String): T9CodeEditState {
        if (!state.active) return state
        val opt = state.leftOptions.firstOrNull { it.label == label } ?: return state
        val s = opt.slotStart.coerceIn(0, state.slots.length)
        val e = opt.slotEnd.coerceIn(s, state.slots.length)
        if (e - s != opt.label.length) return state

        // 若替换区间与旧锁定音节重叠，先将重叠的旧锁定段还原为数字再写入新锁定段
        var baseSlots = state.slots
        var baseEnds = state.lockedEnds
        for (range in extractLockedRanges(baseSlots, baseEnds)) {
            val ls = range.first
            val le = range.last + 1
            if (maxOf(s, ls) < minOf(e, le)) {
                val digits = digitsOf(baseSlots.substring(ls, le))
                baseSlots = baseSlots.substring(0, ls) + digits + baseSlots.substring(le)
                baseEnds = baseEnds - le
            }
        }
        val nextSlots = baseSlots.substring(0, s) + opt.label + baseSlots.substring(e)
        val nextEnds = baseEnds + e
        // 若锁定音节后紧跟手动分词符，光标一并跨过以便直接衔接下一音节的左选
        var nextCaret = e
        while (nextCaret < nextSlots.length && nextSlots[nextCaret] == '\'') {
            nextCaret++
        }
        return rebuildRenderedState(
            partials = state.partials,
            slots = nextSlots,
            lockedEnds = nextEnds,
            caret = nextCaret,
            selectedPartialIndex = -1,
            commentHint = "",
        )
    }

    /** 编辑态退格：自动分词符不占槽位，退格直接删除前一位编码或展开已选汉字词块，绝不卡手。 */
    fun backspace(state: T9CodeEditState): T9EditBackspaceOutcome {
        if (!state.active) return T9EditBackspaceOutcome(state)

        if (state.selectedPartialIndex in state.partials.indices) {
            return unfoldFromPartialIndex(state, state.selectedPartialIndex)
        }

        val pos = state.caret.coerceIn(0, state.slots.length)
        if (pos == 0) {
            return if (state.partials.isNotEmpty()) {
                unfoldFromPartialIndex(state, state.partials.lastIndex)
            } else {
                T9EditBackspaceOutcome(state)
            }
        }

        val delIdx = pos - 1
        // 若删进某个左栏锁定音节，先将该音节解锁回活数字再删对应位，避免残留半截死字母
        var workingSlots = state.slots
        var workingEnds = state.lockedEnds
        for (range in extractLockedRanges(workingSlots, workingEnds)) {
            val ls = range.first
            val le = range.last + 1
            if (delIdx in ls until le) {
                val digits = digitsOf(workingSlots.substring(ls, le))
                workingSlots = workingSlots.substring(0, ls) + digits + workingSlots.substring(le)
                workingEnds = workingEnds - le
                break
            }
        }

        val removed = workingSlots.removeRange(delIdx, delIdx + 1)
        val shiftedEnds = workingEnds.mapNotNull { end ->
            when {
                end <= delIdx -> end
                else -> end - 1
            }
        }.toSet()
        val (cleanSlots, cleanCaret, cleanEnds) = sanitizeManualSeparators(removed, delIdx, shiftedEnds)

        if (cleanSlots.isEmpty() && state.partials.isEmpty()) {
            return T9EditBackspaceOutcome(
                nextState = T9CodeEditState.INACTIVE,
                clearedAll = true,
            )
        }
        val nextState = rebuildRenderedState(
            partials = state.partials,
            slots = cleanSlots,
            lockedEnds = cleanEnds,
            caret = cleanCaret,
            selectedPartialIndex = -1,
            commentHint = "",
        )
        return T9EditBackspaceOutcome(nextState = nextState)
    }

    /** 横向滑动移光标：按槽位步进，自动跨过展示层的自动分词符 `'`。 */
    fun moveCaret(state: T9CodeEditState, delta: Int): T9CodeEditState {
        if (!state.active || delta == 0) return state
        val commentHint = state.displayPinyin.replace('\'', ' ')
        if (state.selectedPartialIndex in state.partials.indices) {
            val targetIdx = state.selectedPartialIndex + delta
            return when {
                targetIdx < 0 -> state.copy(selectedPartialIndex = 0)
                targetIdx < state.partials.size -> state.copy(selectedPartialIndex = targetIdx)
                else -> rebuildRenderedState(
                    partials = state.partials,
                    slots = state.slots,
                    lockedEnds = state.lockedEnds,
                    caret = 0.coerceAtMost(state.slots.length),
                    selectedPartialIndex = -1,
                    commentHint = commentHint,
                )
            }
        }
        val cur = state.caret.coerceIn(0, state.slots.length)
        val rawNext = cur + delta
        if (rawNext < 0 && state.partials.isNotEmpty()) {
            return state.copy(
                caret = -1,
                selectedPartialIndex = state.partials.lastIndex,
                leftOptions = emptyList(),
                selectedLeftLabel = null,
            )
        }
        return rebuildRenderedState(
            partials = state.partials,
            slots = state.slots,
            lockedEnds = state.lockedEnds,
            caret = rawNext.coerceIn(0, state.slots.length),
            selectedPartialIndex = -1,
            commentHint = commentHint,
        )
    }

    fun splitPinyinSyllables(pinyin: String): List<String> {
        val out = ArrayList<String>()
        val chunk = StringBuilder()
        fun flush() {
            if (chunk.isEmpty()) return
            out.addAll(splitContiguousLetters(chunk.toString()))
            chunk.clear()
        }
        for (ch in pinyin) {
            if (ch == '\'' || ch == ' ') {
                flush()
            } else {
                ToneHelper.toAscii(ch)?.let { chunk.append(it) }
            }
        }
        flush()
        return out
    }

    // ── 内部渲染、RIME 输入生成与左栏计算 ──────────────────────────────────────

    private data class RenderedSyllable(
        val text: String,
        val slotStart: Int,
        val slotEnd: Int,
    )

    private fun rebuildRenderedState(
        partials: List<T9EditPartialWord>,
        slots: String,
        lockedEnds: Set<Int>,
        caret: Int,
        selectedPartialIndex: Int,
        commentHint: String,
    ): T9CodeEditState {
        val rimeInput = buildRimeInputFromSlots(slots, lockedEnds)
        val commentWords = commentHint.trim()
            .split(Regex("\\s+"))
            .map { word ->
                buildString(word.length) {
                    for (c in word) ToneHelper.toAscii(c)?.let { append(it) }
                }
            }
            .filter { it.isNotEmpty() }

        // 生成带 `'` 展示串及每个槽位边界在展示串中的精确索引
        val offsets = IntArray(slots.length + 1)
        val displaySb = StringBuilder(slots.length + 6)
        val renderedSyllables = ArrayList<RenderedSyllable>()

        var ci = 0
        var i = 0
        val lockedRanges = extractLockedRanges(slots, lockedEnds)
        val lockedByStart = lockedRanges.associateBy { it.first }

        fun appendAutoSepIfNeeded() {
            if (displaySb.isNotEmpty() && displaySb.last() != '\'') {
                displaySb.append('\'')
            }
        }

        while (i < slots.length) {
            val lockedRange = lockedByStart[i]
            if (lockedRange != null) {
                appendAutoSepIfNeeded()
                val syl = slots.substring(lockedRange.first, lockedRange.last + 1)
                for (k in syl.indices) {
                    offsets[i + k] = displaySb.length
                    displaySb.append(syl[k])
                }
                renderedSyllables.add(RenderedSyllable(syl, lockedRange.first, lockedRange.last + 1))
                if (ci < commentWords.size && digitsOf(commentWords[ci]) == digitsOf(syl)) {
                    ci++
                }
                i = lockedRange.last + 1
                continue
            }

            if (slots[i] == '\'') {
                // 用户手动按「1 分词」插入的分隔符：光标在其后时显示在 `'` 右侧，退格可直接删掉它
                offsets[i] = displaySb.length
                if (displaySb.isEmpty() || displaySb.last() != '\'') {
                    displaySb.append('\'')
                }
                i++
                continue
            }

            // 连续活数字段 [runStart, runEnd)
            val runStart = i
            while (i < slots.length && slots[i] in '2'..'9' && !lockedByStart.containsKey(i)) {
                i++
            }
            val runEnd = i
            val digitsRun = slots.substring(runStart, runEnd)
            val sylList = convertDigitRunToExactLengthSyllables(digitsRun, commentWords, ci)
            ci = sylList.second

            var localPos = 0
            for (syl in sylList.first) {
                appendAutoSepIfNeeded()
                val sSlot = runStart + localPos
                for (k in syl.indices) {
                    offsets[sSlot + k] = displaySb.length
                    displaySb.append(syl[k])
                }
                localPos += syl.length
                renderedSyllables.add(RenderedSyllable(syl, sSlot, sSlot + syl.length))
            }
        }
        offsets[slots.length] = displaySb.length

        // 为保证光标视觉紧贴左侧待删字母（如 wen|'le'me = 3），对非手动分隔符后的音节起点修正到 `'` 之前；
        // 但若前一个音节已被左栏锁定（s in lockedEnds），光标留在 `'` 之后（如 zen'|le'me = 4），
        // 明确提示前段已锁定、焦点已自动跳至下一音节。
        for (syl in renderedSyllables) {
            val s = syl.slotStart
            if (s > 0 && slots[s - 1] != '\'' && s !in lockedEnds &&
                offsets[s] > 0 && displaySb[offsets[s] - 1] == '\''
            ) {
                offsets[s] = offsets[s] - 1
            }
        }

        val (leftOpts, selectedLeft) = if (selectedPartialIndex >= 0 || slots.isEmpty()) {
            emptyList<T9EditLeftOption>() to null
        } else {
            computeLeftOptionsAtCaret(slots, lockedByStart, renderedSyllables, caret.coerceIn(0, slots.length))
        }

        return T9CodeEditState(
            active = true,
            partials = partials,
            slots = slots,
            lockedEnds = lockedEnds,
            caret = if (selectedPartialIndex >= 0) -1 else caret.coerceIn(0, slots.length),
            selectedPartialIndex = selectedPartialIndex,
            displayPinyin = displaySb.toString(),
            slotDisplayOffsets = offsets.toList(),
            rimeQueryInput = rimeInput,
            leftOptions = leftOpts,
            selectedLeftLabel = selectedLeft,
        )
    }

    /**
     * 将一段活数字 `digitsRun` 严格按 1 位数字 = 1 个字母转换为音节列表，确保位数永远守恒。
     */
    private fun convertDigitRunToExactLengthSyllables(
        digitsRun: String,
        commentWords: List<String>,
        startCommentIdx: Int,
    ): Pair<List<String>, Int> {
        val syllables = ArrayList<String>()
        var ci = startCommentIdx
        var pos = 0
        val len = digitsRun.length

        while (pos < len && ci < commentWords.size) {
            val w = commentWords[ci]
            val wCode = digitsOf(w)
            if (wCode.isEmpty()) {
                ci++
                continue
            }
            if (pos + wCode.length <= len && digitsRun.regionMatches(pos, wCode, 0, wCode.length)) {
                syllables.add(w)
                pos += wCode.length
                ci++
            } else if (wCode[0] == digitsRun[pos]) {
                // 简拼命中（如单数字 '9' 命中 "zhong"，或两数字 "94" 命中 "zhong" 的声母 "zh"）：
                // 严格按实际消耗数字位数截取等长前缀，绝不把 1 位数字扩成 2 个字母导致光标错位
                val take2 = pos + 2 == len &&
                    w.length >= 2 &&
                    (w.startsWith("zh") || w.startsWith("ch") || w.startsWith("sh")) &&
                    wCode.length >= 2 &&
                    digitsRun.regionMatches(pos, wCode, 0, 2)
                if (take2) {
                    syllables.add(w.substring(0, 2))
                    pos += 2
                } else {
                    syllables.add(w.substring(0, 1))
                    pos += 1
                }
                ci++
            } else {
                break
            }
        }

        if (pos < len) {
            syllables.addAll(greedySplitDigitsExactLength(digitsRun.substring(pos)))
        }
        return syllables to ci
    }

    private fun greedySplitDigitsExactLength(digits: String): List<String> {
        val out = ArrayList<String>()
        var pos = 0
        while (pos < digits.length) {
            val maxLen = minOf(6, digits.length - pos)
            var matched: String? = null
            for (l in maxLen downTo 1) {
                val code = digits.substring(pos, pos + l)
                val syl = CODE_TO_SYLLABLES[code]?.firstOrNull()
                if (syl != null) {
                    matched = syl
                    break
                }
                if (l == 2) {
                    matched = when (code) {
                        "94" -> "zh"
                        "24" -> "ch"
                        "74" -> "sh"
                        else -> null
                    }
                    if (matched != null) break
                }
            }
            val chosen = matched ?: (DIGIT_TO_LETTERS[digits[pos]]?.firstOrNull()?.toString() ?: "a")
            out.add(chosen)
            pos += chosen.length
        }
        return out
    }

    private fun computeLeftOptionsAtCaret(
        slots: String,
        lockedByStart: Map<Int, IntRange>,
        renderedSyllables: List<RenderedSyllable>,
        caret: Int,
    ): Pair<List<T9EditLeftOption>, String?> {
        if (renderedSyllables.isEmpty()) return emptyList<T9EditLeftOption>() to null
        // 定位光标归属音节：
        // - 若光标正好停在「已左选锁定音节」的末尾且后方还有音节，自动前进到下一个音节（连选体验，无需手滑）；
        // - 否则归属光标左侧刚结束或正处于内部的音节（如未锁定的 wen|'le'me 归属 wen）。
        val leftSyl = renderedSyllables.firstOrNull { caret in (it.slotStart + 1)..it.slotEnd }
        val nextSyl = renderedSyllables.firstOrNull { it.slotStart >= caret }
        val leftLockedAtEnd = leftSyl != null &&
            caret == leftSyl.slotEnd &&
            lockedByStart[leftSyl.slotStart]?.let { it.last + 1 == leftSyl.slotEnd } == true
        val targetSyl = when {
            leftLockedAtEnd && nextSyl != null -> nextSyl
            leftSyl != null -> leftSyl
            nextSyl != null -> nextSyl
            else -> renderedSyllables.last()
        }

        val sStart = targetSyl.slotStart
        // 从该音节起点提取可用于首音节匹配的连续数字码（上限 6 位，遇手动分词符或其它锁定段停止）
        val maxDigits = StringBuilder(6)
        var scan = sStart
        while (scan < slots.length && maxDigits.length < 6) {
            if (scan > sStart && lockedByStart.containsKey(scan)) break
            val ch = slots[scan]
            if (ch == '\'') break
            val d = if (ch in '2'..'9') ch else letterToDigit(ch)
            if (d == null) break
            maxDigits.append(d)
            scan++
        }
        if (maxDigits.isEmpty()) return emptyList<T9EditLeftOption>() to null

        // 与正常九键左栏同规则：优先从当前音节位数往下排（避免把后续音节强吞进左栏首位），
        // 同时若当前音节未被锁定且更长数字能拼成完整单音节（如 ji'an -> jian），也一并列出供合并选择
        val curLen = (targetSyl.slotEnd - targetSyl.slotStart).coerceIn(1, maxDigits.length)
        val opts = ArrayList<T9EditLeftOption>()
        val seen = HashSet<String>()

        // 先放更长可合并完整音节（如有，例如 ji'an 处提供 jian）
        for (l in maxDigits.length downTo (curLen + 1)) {
            val code = maxDigits.substring(0, l)
            CODE_TO_SYLLABLES[code]?.forEach { syl ->
                if (seen.add(syl)) opts.add(T9EditLeftOption(syl, sStart, sStart + l))
            }
        }
        // 当前音节本身置顶（如截图中的 wen / zen / ye / ze）
        val curCode = maxDigits.substring(0, curLen)
        if (targetSyl.text.length == curLen && digitsOf(targetSyl.text) == curCode &&
            (targetSyl.text in VALID_SYLLABLE_SET || curLen == 1)
        ) {
            if (seen.add(targetSyl.text)) {
                opts.add(T9EditLeftOption(targetSyl.text, sStart, sStart + curLen))
            }
        }
        // 从 curLen 递减到 1 列出同码音节（如 936 -> wen, zen; 93 -> ye, ze; 9 -> w, x, y, z）
        for (l in curLen downTo 1) {
            val code = maxDigits.substring(0, l)
            CODE_TO_SYLLABLES[code]?.forEach { syl ->
                if (seen.add(syl)) opts.add(T9EditLeftOption(syl, sStart, sStart + l))
            }
        }
        DIGIT_TO_LETTERS[maxDigits[0]]?.forEach { ch ->
            val s = ch.toString()
            if (seen.add(s)) opts.add(T9EditLeftOption(s, sStart, sStart + 1))
        }

        val isExplicitlyLocked = lockedByStart[sStart]?.let { it.last + 1 == targetSyl.slotEnd } == true
        val selected = if (isExplicitlyLocked) targetSyl.text else null
        return opts to selected
    }

    private fun buildRimeInputFromSlots(slots: String, lockedEnds: Set<Int>): String {
        if (slots.isEmpty()) return ""
        val lockedByStart = extractLockedRanges(slots, lockedEnds).associateBy { it.first }
        val sb = StringBuilder(slots.length + 4)
        var i = 0
        while (i < slots.length) {
            val locked = lockedByStart[i]
            if (locked != null) {
                if (sb.isNotEmpty() && sb.last() != '\'') sb.append('\'')
                sb.append(slots, locked.first, locked.last + 1)
                i = locked.last + 1
                if (i < slots.length && slots[i] != '\'') sb.append('\'')
                continue
            }
            val ch = slots[i]
            if (ch == '\'') {
                if (sb.isNotEmpty() && sb.last() != '\'') sb.append('\'')
            } else {
                sb.append(ch)
            }
            i++
        }
        if (sb.isNotEmpty() && sb.last() == '\'' && slots.last() != '\'') {
            sb.deleteCharAt(sb.lastIndex)
        }
        return sb.toString()
    }

    private fun parseRawInputToSlots(rawRimeInput: String, fallbackDisplayTail: String): Pair<String, Set<Int>> {
        if (rawRimeInput.isNotEmpty()) {
            val sb = StringBuilder(rawRimeInput.length)
            val ends = LinkedHashSet<Int>()
            var i = 0
            while (i < rawRimeInput.length) {
                val ch = rawRimeInput[i]
                when {
                    ch in '2'..'9' -> {
                        sb.append(ch)
                        i++
                    }
                    ch in 'a'..'z' || ch in 'A'..'Z' -> {
                        while (i < rawRimeInput.length &&
                            (rawRimeInput[i] in 'a'..'z' || rawRimeInput[i] in 'A'..'Z')
                        ) {
                            sb.append(rawRimeInput[i].lowercaseChar())
                            i++
                        }
                        ends.add(sb.length)
                        // 跳过锁定音节后紧跟的 T9Buffer 结构分隔符 `'`
                        if (i < rawRimeInput.length && rawRimeInput[i] == '\'') {
                            i++
                        }
                    }
                    ch == '\'' -> {
                        if (sb.isNotEmpty() && sb.last() != '\'') {
                            sb.append('\'')
                        }
                        i++
                    }
                    else -> i++
                }
            }
            if (sb.isNotEmpty()) {
                return sb.toString() to ends
            }
        }
        val fallbackDigits = digitsOf(fallbackDisplayTail)
        return fallbackDigits to emptySet()
    }

    private fun mapInitialTailBoundaryToSlot(rawTailDisplay: String, slots: String, boundary: Int): Int {
        val end = boundary.coerceIn(0, rawTailDisplay.length)
        var letterSeen = 0
        for (i in 0 until end) {
            if (ToneHelper.toAscii(rawTailDisplay[i]) != null) {
                letterSeen++
            }
        }
        var slotIdx = 0
        var lettersMatched = 0
        while (slotIdx < slots.length && lettersMatched < letterSeen) {
            if (slots[slotIdx] != '\'') {
                lettersMatched++
            }
            slotIdx++
        }
        return slotIdx.coerceIn(0, slots.length)
    }

    private fun extractLockedRanges(slots: String, lockedEnds: Set<Int>): List<IntRange> {
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < slots.length) {
            if (slots[i] in 'a'..'z') {
                val start = i
                while (i < slots.length && slots[i] in 'a'..'z') {
                    i++
                    if (i in lockedEnds) break
                }
                out.add(start until i)
            } else {
                i++
            }
        }
        return out
    }

    private fun unlockSpanStrictlyContaining(
        slots: String,
        lockedEnds: Set<Int>,
        pos: Int,
    ): Pair<String, Set<Int>> {
        for (range in extractLockedRanges(slots, lockedEnds)) {
            if (pos > range.first && pos <= range.last) {
                val digits = digitsOf(slots.substring(range.first, range.last + 1))
                val nextSlots = slots.substring(0, range.first) + digits + slots.substring(range.last + 1)
                return nextSlots to (lockedEnds - (range.last + 1))
            }
        }
        return slots to lockedEnds
    }

    private fun unfoldFromPartialIndex(
        state: T9CodeEditState,
        index: Int,
    ): T9EditBackspaceOutcome {
        val kept = state.partials.subList(0, index)
        val unfolded = state.partials.subList(index, state.partials.size)
        val firstDigits = digitsOf(unfolded.first().pinyin)
        val restDigits = buildString {
            for (i in 1 until unfolded.size) {
                append(digitsOf(unfolded[i].pinyin))
            }
        }
        val prefixDigits = firstDigits + restDigits
        val mergedSlots = prefixDigits + state.slots
        val shiftedEnds = state.lockedEnds.map { it + prefixDigits.length }.toSet()
        val targetCaret = firstDigits.length.coerceIn(0, mergedSlots.length)
        if (mergedSlots.isEmpty() && kept.isEmpty()) {
            return T9EditBackspaceOutcome(
                nextState = T9CodeEditState.INACTIVE,
                unfoldedPartials = unfolded,
                clearedAll = true,
            )
        }
        val commentHint = buildString {
            for (u in unfolded) {
                if (isNotEmpty()) append(' ')
                append(u.pinyin)
            }
            if (state.displayPinyin.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append(state.displayPinyin.replace('\'', ' '))
            }
        }
        val nextState = rebuildRenderedState(
            partials = kept,
            slots = mergedSlots,
            lockedEnds = shiftedEnds,
            caret = targetCaret,
            selectedPartialIndex = -1,
            commentHint = commentHint,
        )
        return T9EditBackspaceOutcome(
            nextState = nextState,
            unfoldedPartials = unfolded,
            clearedAll = false,
        )
    }

    private fun sanitizeManualSeparators(
        slots: String,
        caret: Int,
        lockedEnds: Set<Int>,
    ): Triple<String, Int, Set<Int>> {
        val sb = StringBuilder(slots.length)
        var adjCaret = caret.coerceIn(0, slots.length)
        val oldToNew = IntArray(slots.length + 1)
        for (i in slots.indices) {
            oldToNew[i] = sb.length
            val ch = slots[i]
            val keep = if (ch == '\'') {
                sb.isNotEmpty() && sb.last() != '\''
            } else {
                true
            }
            if (keep) {
                sb.append(ch)
            } else if (i < caret) {
                adjCaret--
            }
        }
        oldToNew[slots.length] = sb.length
        if (sb.isNotEmpty() && sb.last() == '\'') {
            if (adjCaret >= sb.length) adjCaret = sb.length - 1
            sb.deleteCharAt(sb.lastIndex)
        }
        val newEnds = lockedEnds.mapNotNull { oldEnd ->
            if (oldEnd in oldToNew.indices) {
                oldToNew[oldEnd].coerceAtMost(sb.length).takeIf { it > 0 }
            } else null
        }.toSet()
        return Triple(sb.toString(), adjCaret.coerceIn(0, sb.length), newEnds)
    }

    private fun findPartialIndexAtChar(partials: List<T9EditPartialWord>, charOffset: Int): Int {
        var cursor = 0
        for (i in partials.indices) {
            val end = cursor + partials[i].text.length
            if (charOffset < end) return i
            cursor = end
        }
        return partials.lastIndex
    }

    private fun splitContiguousLetters(s: String): List<String> {
        val n = s.length
        if (n == 0) return emptyList()
        val dpCost = IntArray(n + 1)
        val dpLen = IntArray(n + 1)
        for (i in n - 1 downTo 0) {
            var bestCost = Int.MAX_VALUE
            var bestLen = 1
            val maxLen = minOf(6, n - i)
            for (len in maxLen downTo 1) {
                val sub = s.substring(i, i + len)
                if (sub in VALID_SYLLABLE_SET) {
                    val cost = 10 + dpCost[i + len]
                    if (cost < bestCost) {
                        bestCost = cost
                        bestLen = len
                    }
                }
            }
            if (i + 2 <= n) {
                val sub2 = s.substring(i, i + 2)
                if (sub2 == "zh" || sub2 == "ch" || sub2 == "sh") {
                    val cost = 100 + dpCost[i + 2]
                    if (cost < bestCost) {
                        bestCost = cost
                        bestLen = 2
                    }
                }
            }
            val singleCost = 120 + dpCost[i + 1]
            if (singleCost < bestCost) {
                bestCost = singleCost
                bestLen = 1
            }
            dpCost[i] = bestCost
            dpLen[i] = bestLen
        }
        val res = ArrayList<String>()
        var idx = 0
        while (idx < n) {
            val step = dpLen[idx].coerceAtLeast(1)
            res.add(s.substring(idx, idx + step))
            idx += step
        }
        return res
    }
}
