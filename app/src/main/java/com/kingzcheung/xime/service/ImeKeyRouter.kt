package com.kingzcheung.xime.service

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import com.kingzcheung.xime.association.AssociationManager
import com.kingzcheung.xime.service.CandidateAction
import com.kingzcheung.xime.correction.CorrectionPriors
import com.kingzcheung.xime.correction.KeyTapLogger
import com.kingzcheung.xime.keyboard.OverlayRoute
import com.kingzcheung.xime.rime.RimeCandidate
import com.kingzcheung.xime.rime.deleteJapaneseRomaji
import com.kingzcheung.xime.rime.smallKanaRomaji
import com.kingzcheung.xime.rime.swapRomajiCase
import com.kingzcheung.xime.rime.voicedKanaRomaji
import com.kingzcheung.xime.rime.resolveRimeCandidateIndex
import com.kingzcheung.xime.settings.PairWrap
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.keyboard.CandidateSortAction
import com.kingzcheung.xime.ui.keyboard.KeyboardLayoutState
import com.kingzcheung.xime.ui.keyboard.isT9Schema
import com.kingzcheung.xime.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 按键输入路由。
 *
 * 承载按键派发（handleKeyPress）、长按退格合并、候选选择/翻页、计算器候选等逻辑。
 * 所有共享状态通过 service 引用访问（同模块 internal 成员）。
 */
internal class ImeKeyRouter(private val service: XimeInputMethodService) {
    private companion object {
        /** 纠错插件产出候选的标注（correction_translator 的 SimpleCandidate comment）。 */
        const val CORRECTION_COMMENT = "纠错"

        /** 九键造词：连按两下反引号的去抖窗口（ms）。用户习惯连按两下才「开始造词」。 */
        const val PHRASE_BUILD_DEBOUNCE_MS = 800L

        // librime / X11 修饰位（对应 rime KeyEvent::modifier），长按排序派发快捷键用
        const val RIME_SHIFT_MASK = 1
        const val RIME_LOCK_MASK = 2
        const val RIME_CONTROL_MASK = 4
        const val RIME_ALT_MASK = 8
        const val RIME_SUPER_MASK = 16
    }

    /**
     * 九键造词模式（2026-10-25）。
     *
     * 为什么不用全键盘那套「`` 前缀 + add_user_dict」：九键方案挂了 `t9_processor`，
     * 每个数字键都会用自身 digit buffer 重建引擎 input（`Context::set_input`），
     * 任何非数字前缀（``）都会被抹掉，recognizer 永远匹配不到；而只放数字又会让
     * 造出来的词带数字码，全键盘查不到。
     *
     * 所以九键走「Kotlin 侧标记 + 提交时写库」：开关只决定「这次上屏要不要落库」，
     * 码仍由 t9_processor 转成拼音字母，落库目标由 C++ 固定为共享的 zc 用户词库
     * （`user_dict_set` 负责召回，全键盘与九键都能查）。
     * 关闭时完全不写库 —— 同时满足「不自动记录自造词」。
     */
    @Volatile
    var t9PhraseBuild: Boolean = false
        private set

    /** 上一次造词开关的时间戳（去抖用）。 */
    private var t9PhraseBuildToggledAt = 0L

    /**
     * 造词开关的唯一写入口：同时镜像到 [XimeInputMethodService.uiState]。
     *
     * 为什么必须镜像：九键没有实体反引号键，开关只能靠手势切，而 Toast 在部分宿主
     * （QQ/微信）里会被输入法窗口盖住看不到（2026-10-25 实测：日志里 `T9 phrase build`
     * 连续翻转三次，用户看到的却是"完全没反应"）。镜像后候选栏顶部气泡会常显
     * 「〔造词中〕」，开关状态不再依赖 Toast。
     */
    private fun setT9PhraseBuild(on: Boolean) {
        if (t9PhraseBuild == on) return
        t9PhraseBuild = on
        service.mainHandler.post {
            service.uiState.value = service.uiState.value.copy(t9PhraseBuildOn = on)
        }
    }

    /**
     * 成对符号包裹模式（九键）。
     *
     * 触发：手势 `send_rime` 送出 `pair_wrap.trigger`（默认 `\`），在 [handleKeyPress]
     * 入口截住，不进引擎（与九键造词同一套路）。进入后候选栏换成符号对，点选即
     * 把「进入时快照的首选候选」包成 `左 + 目标 + 右` 上屏；**没有候选时也进模式**，
     * 此时点选是「上屏一对、光标居中」（等同符号自动成对）。
     *
     * 退出：任何改变编码的输入（数字键、退格——它们不走 [handleKeyPress]）由
     * [onCompositionChangedForPairWrap] 比对编码快照退出；再按一次触发符也退出。
     */
    @Volatile
    private var pairWrapActive: Boolean = false

    /** 待包裹的目标（进入时的首选候选）；空 = 只插入一对符号。 */
    @Volatile
    private var pairWrapTarget: String? = null

    /** 进入时的引擎编码快照：编码一变就说明用户在继续输入，退出包裹模式。
     *  null 表示进入瞬间 rimeEngine.getInput() 因锁竞争未读到，由紧随其后的首帧 composition 补录。 */
    @Volatile
    private var pairWrapInput: String? = ""

    /** 包裹待选中（供 [ImeSessionController] 判断候选栏要不要显示符号对）。 */
    internal val isPairWrapActive: Boolean get() = pairWrapActive

    /**
     * 符号对使用次数（内存权威 + 落盘镜像）。
     *
     * 排序只认这份内存计数：候选栏渲染与点选索引必须同源，否则会出现
     * 「选了引号、顺序却按旧计数排」的错位。初始化时从 prefs 载入一次。
     */
    private val pairWrapCounts: MutableMap<String, Int> by lazy {
        SettingsPreferences.getPairWrapCounts(service).toMutableMap()
    }

    /** 按「使用次数降序 → 表内顺序」排好的符号对（候选栏渲染与点选共用这一份）。 */
    internal fun pairWrapSymbolsSorted(): List<PairWrap.Symbol> {
        val cfg = PairWrap.config(service)
        val order = cfg.symbols.withIndex().associate { (index, symbol) -> symbol.id to index }
        return cfg.symbols.sortedWith(
            compareByDescending<PairWrap.Symbol> { pairWrapCounts[it.id] ?: 0 }
                .thenBy { order[it.id] ?: 0 }
        )
    }

    private fun bumpPairWrapCount(symbol: PairWrap.Symbol) {
        pairWrapCounts[symbol.id] = (pairWrapCounts[symbol.id] ?: 0) + 1
        PairWrap.bumpCount(service, symbol)
        FileLogger.d(
            XimeInputMethodService.TAG,
            "PairWrap bump ${symbol.id} -> ${pairWrapCounts[symbol.id]} (head=${pairWrapSymbolsSorted().take(4).joinToString { it.id }})"
        )
    }

    private fun resetPairWrapUsage(symbol: PairWrap.Symbol) {
        pairWrapCounts.remove(symbol.id)
        PairWrap.resetCount(service, symbol)
        FileLogger.d(
            XimeInputMethodService.TAG,
            "PairWrap reset ${symbol.id} (head=${pairWrapSymbolsSorted().take(4).joinToString { it.id }})"
        )
    }

    /** 包裹触发符（xime.yaml `pair_wrap.trigger`）。 */
    private fun pairWrapTrigger(): String = PairWrap.config(service).trigger

    /** 触发符语义：模式内再按一次 = 退出；否则快照首选候选进入（无候选则目标为空）。 */
    private fun togglePairWrap() {
        if (pairWrapActive) {
            exitPairWrap()
            return
        }
        pairWrapActive = true
        val cs = service.candidateState.value
        pairWrapTarget = cs.displayCandidates.firstOrNull()?.takeIf { it.isNotEmpty() }
        val engineInput = service.rimeEngine.getInput()
        // 防御 tryLocked 竞态：若当前在组合态但引擎锁忙返回空串，置 null 待首帧 composition 补录快照，
        // 避免紧接着到达的旧帧 applyComposition 因 input != "" 把刚打开的包裹模式瞬间关闭。
        pairWrapInput = if (engineInput.isEmpty() && (cs.isComposing || cs.inputText.isNotEmpty())) {
            null
        } else {
            engineInput
        }
        FileLogger.d(
            XimeInputMethodService.TAG,
            "PairWrap enter target=${pairWrapTarget?.take(16)} input='${pairWrapInput ?: "<pending>"}' " +
                "head=${pairWrapSymbolsSorted().take(4).joinToString { it.id }}"
        )
        service.mainHandler.post {
            service.sessionController.applyPairWrapDisplay(pairWrapSymbolsSorted())
        }
    }

    /** 退出包裹模式：丢弃目标，恢复引擎候选栏。 */
    internal fun exitPairWrap() {
        if (!pairWrapActive) return
        clearPairWrapState()
        service.mainHandler.post { service.updateUI() }
    }

    /**
     * 编码变化时退出包裹模式（[ImeSessionController.applyComposition] / [ImeSessionController.updateUIWithResult] 调用）。
     *
     * 九键数字键/退格走的是 T9 控制器，不经过 [handleKeyPress]，只能靠编码快照比对：
     * 编码一变（含退格删到空）就退出，回到普通候选；这次刷新本身就是最新编码，不额外 post updateUI。
     */
    internal fun onCompositionChangedForPairWrap(input: String) {
        if (!pairWrapActive) return
        val expected = pairWrapInput
        if (expected == null) {
            pairWrapInput = input
            return
        }
        if (input != expected) clearPairWrapState()
    }

    private fun clearPairWrapState() {
        pairWrapActive = false
        pairWrapTarget = null
        pairWrapInput = ""
    }

    /** 会话结束/键盘收起时统一复位九键临时模式（包裹态、造词态），不跨输入框残留。 */
    internal fun clearTransientModes() {
        clearPairWrapState()
        setT9PhraseBuild(false)
    }

    /** 包裹点选符号对：有目标则包住上屏，无目标则上屏一对并把光标放中间。 */
    private fun selectPairWrap(index: Int) {
        val symbol = pairWrapSymbolsSorted().getOrNull(index)
        if (symbol == null) {
            exitPairWrap()
            return
        }
        val target = pairWrapTarget
        clearPairWrapState()
        bumpPairWrapCount(symbol)
        FileLogger.d(
            XimeInputMethodService.TAG,
            "PairWrap select idx=$index symbol=${symbol.id} target=${target?.take(16)}"
        )
        postRimeJob {
            service.rimeEngine.clearComposition()
            withContext(Dispatchers.Main) {
                if (target.isNullOrEmpty()) {
                    service.commitPairCentered(symbol)
                } else {
                    service.commitText(symbol.left + target + symbol.right)
                }
                // 九键包裹上屏后同步清空 partial 累积与 T9 控制器缓冲，防止旧数字编码残留到下一轮输入
                if (isT9Schema(service.uiState.value.currentSchemaId)) {
                    service.t9PartialSegments.clear()
                    service.uiState.value = service.uiState.value.copy(
                        t9ResetSignal = service.uiState.value.t9ResetSignal + 1,
                        t9RightCandidateSelectedCount = 0,
                        t9SelectedCandidatePinyin = ""
                    )
                }
                service.updateUI()
            }
        }
    }

    /**
     * 包裹候选的「删除」：清空该符号对的使用次数（回到表内默认位置），
     * 与候选的「删除」共用同一个长按菜单。
     */
    internal fun resetPairWrapCount(index: Int) {
        val symbol = pairWrapSymbolsSorted().getOrNull(index) ?: return
        resetPairWrapUsage(symbol)
        service.mainHandler.post {
            service.sessionController.applyPairWrapDisplay(pairWrapSymbolsSorted())
        }
    }


    /**
     * 候选词变换（hotPath 插件能力）+ 发送 UI 更新。
     * 必须在 key-processing 线程调用：同步等插件至多 15ms；
     * 超时/失败/插件不干预（null）均回退原始候选（actions 为空 = 纯引擎语义）。
     */
    private fun sendTransformedResult(
        result: com.kingzcheung.xime.rime.RimeProcessResult,
        afterUpdate: (suspend () -> Unit)? = null,
    ) {
        val transformed = service.candidateTransform.transformFor(result)
        // 会话日志：记录本键处理后的组合快照（输入串/候选/上屏增量），供离线重建纠错标签
        KeyTapLogger.recordComposition(
            result.inputText, result.preeditText, result.committedText, result.isAsciiMode,
            result.candidates.map { it.text to it.comment }
        )

        // 邻键误触纠错：把按键几何先验与当前组合编码对齐后送入 librime 插件
        // （候选生成/打分/出词/排序都在插件内完成，用同一份词典与用户词典）。
        // 编码为空/不一致时清空先验，插件拿不到对齐先验会直接返回空 → 结构性不误纠。
        CorrectionPriors.syncWithComposition(result.inputText)

        // 纠错候选升位：引擎把纠错候选排在末尾（插件 quality=-1000），展示层把它提到
        // 首选之后（二选起）。语义：首选必须留给正常候选（无法确认用户真的按错了），
        // 但纠错埋到几十名开外就失去了意义。
        val baseCandidates = transformed?.candidates ?: result.candidates.toList()
        val baseActions = transformed?.actions ?: emptyList()
        val promoted = promoteCorrectionCandidates(baseCandidates, baseActions)

        service.uiEventChannel.trySend {
            service.sessionController.updateUIWithResult(
                result.copy(candidates = (promoted?.first?.toList() ?: baseCandidates).toTypedArray()),
                promoted?.second ?: baseActions
            )
            if (afterUpdate != null) afterUpdate()
        }
    }

    /**
     * 把带「纠错」标注的候选整体插到首个正常候选之后；其余正常候选顺延。
     * 动作列表逐位映射回引擎原始索引（actions 为空 = 引擎语义即位置索引）。
     * 仅当正常候选与纠错候选同时存在时才重排；空码救回（只有纠错候选）保持原样。
     */
    private fun promoteCorrectionCandidates(
        candidates: List<RimeCandidate>,
        actions: List<CandidateAction>,
    ): Pair<Array<RimeCandidate>, List<CandidateAction>>? {
        val correctionIdx = candidates.indices.filter { candidates[it].comment == CORRECTION_COMMENT }
        if (correctionIdx.isEmpty()) return null
        val normalIdx = candidates.indices.filter { candidates[it].comment != CORRECTION_COMMENT }
        if (normalIdx.isEmpty()) return null
        val order = listOf(normalIdx.first()) + correctionIdx + normalIdx.drop(1)
        val newCandidates = order.map { candidates[it] }.toTypedArray()
        val newActions = order.map { if (actions.isEmpty()) CandidateAction.engine(it) else actions[it] }
        return newCandidates to newActions
    }

    /**
     * 切换九键造词模式（反引号手势触发）。
     *
     * 去抖：用户习惯「连按两下反引号再开始造词」，800ms 内的第二下视为同一次操作，
     * 否则会出现「开了又立刻关上」。隔一段时间再按则是正常关闭。
     *
     * 反馈走候选栏气泡（[InputUIState.t9PhraseBuildOn]），不再用 Toast：Toast 在 QQ/微信
     * 里会被输入法窗口盖住，用户看到的是"滑了没反应"，据此误判功能没生效（2026-10-25 实测）。
     */
    private fun toggleT9PhraseBuild() {
        val now = SystemClock.uptimeMillis()
        if (now - t9PhraseBuildToggledAt < PHRASE_BUILD_DEBOUNCE_MS) return
        t9PhraseBuildToggledAt = now
        setT9PhraseBuild(!t9PhraseBuild)
    }

    /**
     * 九键退格把编码删空后的收尾：复位造词标记。
     *
     * 不复位的话：开造词 → 打一半 → 全删 → 重新正常输入 → 上屏时会被当成
     * 「造词上屏」写进 zc，等于把普通输入记成自造词。只在真的删掉字符并删空时
     * 才由键盘层上报（刚切到造词模式时编码本就是空的，不触发）。
     * 只清标记、不动词库，可在任意线程调用。
     */
    internal fun onT9CodeDeletedToEmpty() {
        setT9PhraseBuild(false)
        // 编码删空 = 这一轮输入结束：包裹模式必须退出，否则接下来的退格会去删已上屏文字
        if (pairWrapActive) exitPairWrap()
    }

    /**
     * 日语假名变换键：小字 / 浊音 / 半浊音 / 平假名⇄片假名。
     *
     * 全部靠「改写罗马音输入串 + setInput 整串重建」实现，与假名级退格同一套口径：
     * 不做字符级插入删除，避免半截罗马音残留成字母。没有可变换的假名时静默返回
     * （键面无任何反馈＝无效，符合「不存在对应假名时无效果」的预期）。
     *
     * @return true 表示已消化该按键，调用方应直接返回。
     */
    private fun handleKanaFunctionKey(key: String): Boolean {
        when (key) {
            "kana_katakana" -> {
                service.japaneseKatakana = !service.japaneseKatakana
                val input = service.rimeEngine.getInput()
                if (input.isEmpty()) {
                    // 没有未上屏的输入：只切换后续输入的送键形式，刷新一下键面状态
                    service.updateUI()
                } else {
                    service.rimeEngine.setInput(swapRomajiCase(input))
                    val result = service.rimeEngine.getProcessResult(true)
                    sendTransformedResult(result)
                }
                return true
            }
            "kana_small", "kana_voice", "kana_semi" -> {
                val input = service.rimeEngine.getInput()
                if (input.isEmpty()) return true
                val next = when (key) {
                    "kana_small" -> smallKanaRomaji(input)
                    "kana_voice" -> voicedKanaRomaji(input, semi = false)
                    else -> voicedKanaRomaji(input, semi = true)
                } ?: return true
                service.rimeEngine.setInput(next)
                val result = service.rimeEngine.getProcessResult(true)
                sendTransformedResult(result)
                return true
            }
        }
        return false
    }

    internal fun handleKeyPress(key: String, isShifted: Boolean) {        // 空键无任何按键语义，且下游 Rime 路由按 key[0] 取码（key.lowercase()[0]），
        // 空串会越界崩溃（2026-09-14 真机实证：滑动手势 commit 值为空时触发）。
        if (key.isEmpty()) return
        // 成对符号包裹：触发符进入/退出（九键组合态）；模式内按其它任何键即放弃，回到普通输入。
        val wrapTrigger = pairWrapTrigger()
        if (isPairWrapActive && key != wrapTrigger) exitPairWrap()
        if (key == wrapTrigger && isT9Schema(service.uiState.value.currentSchemaId)) {
            togglePairWrap()
            return
        }
        // 九键造词开关：九键没有实体反引号键，用户用手势 send_rime 打 `。
        // 这里把它解释成「切换造词模式」，不写进 rime 编码（原因见 t9PhraseBuild 注释）。
        if (key == "`" && isT9Schema(service.uiState.value.currentSchemaId)) {
            toggleT9PhraseBuild()
            return
        }
        // ── 日语假名变换键（小字 / 浊音 / 半浊音 / カナ）──
        // 这几个动作都是「改写罗马音输入串」，必须在这里截住：落到普通字母路径会被
        // 当成字母送进引擎（kana_small 的首字母 k）。
        if (key.startsWith("kana_") && JapaneseInput.isJapanese(service.uiState.value.currentSchemaId)) {
            if (handleKanaFunctionKey(key)) return
        }
        // 片假名模式：假名键盘送的是小写罗马音，这里转成大写（方案侧大写 = 片假名）。
        // 用 setInput 整串重建而不是 processKey 逐字符——processKey 对 keycode 大小写的
        // 解释依赖 shift 状态，只有 setInput 能保证输入串就是我们想要的大写形式。
        if (service.japaneseKatakana &&
            key.length in 1..4 &&
            key.all { it in 'a'..'z' || it in 'A'..'Z' } &&
            JapaneseInput.isJapanese(service.uiState.value.currentSchemaId) &&
            !service.rimeEngine.isAsciiMode()
        ) {
            service.rimeEngine.setInput(service.rimeEngine.getInput() + key.uppercase())
            val kanaResult = service.rimeEngine.getProcessResult(true)
            if (kanaResult.inputText.isEmpty()) service.rimeEngine.clearComposition()
            sendTransformedResult(kanaResult)
            return
        }
        // 任何非删除键的新输入 = 英文待处理文本不再处于「删空」状态（复位权威标记，
        // 使下一次英文输入的长按退格可正常删空后进入空闲删上屏语义）
        if (key != "delete") service.englishPendingCleared = false
        if (service.uiState.value.toolPanelInputFocused) {
            val candState = service.candidateState.value
            val hasComposing = candState.isComposing || candState.inputText.isNotEmpty()
            when (key) {
                "enter" -> {
                    if (hasComposing) {
                        // 组合态：先把拼音提交进面板输入框，再触发生成
                        val input = candState.inputText
                        service.mainHandler.post {
                            ToolPanelEditTextHolder.editText?.let { et ->
                                val start = et.selectionStart.coerceAtLeast(0)
                                et.text?.replace(start, et.selectionEnd.coerceAtLeast(start), input)
                                try { et.setSelection(start + input.length) } catch (_: Exception) {}
                            }
                            service.rimeEngine.clearComposition()
                            service.candidateState.value = service.candidateState.value.copy(
                                inputText = "",
                                preeditText = "",
                                pendingEnglishText = "",
                                candidates = emptyList(),
                                candidateComments = emptyList(),
                                associationCandidates = emptyList(),
                                isComposing = false,
                                candidateActions = emptyList()
                            )
                        }
                    }
                    service.triggerToolPanelGenerate()
                    return
                }
                "delete" -> {
                    if (hasComposing) {
                        // 组合态：退格走 Rime，更新候选栏
                        service.rimeEngine.processKey(0xff08, 0)
                        val result = service.rimeEngine.getProcessResult(true)
                        if (result.inputText.isEmpty()) {
                            service.rimeEngine.clearComposition()
                        }
                        sendTransformedResult(result)
                    } else {
                        ToolPanelEditTextHolder.editText?.let { et ->
                            val start = et.selectionStart.coerceAtLeast(0)
                            val end = et.selectionEnd.coerceAtLeast(start)
                            if (start == end && start > 0) {
                                et.text?.delete(start - 1, start)
                                try { et.setSelection(start - 1) } catch (_: Exception) {}
                            } else if (end > start) {
                                et.text?.delete(start, end)
                                try { et.setSelection(start) } catch (_: Exception) {}
                            }
                        }
                    }
                    return
                }
                "space" -> {
                    if (hasComposing && (candState.displayCandidates.isNotEmpty() || candState.candidates.isNotEmpty())) {
                        // 组合态：空格选候选栏第一个可见项（显示索引 0 → 映射引擎索引，keyJobs 保序）
                        if (candState.displayCandidates.isNotEmpty()) {
                            val snapshot = candState
                            postRimeJob { selectCandidateAsync(0, snapshot) }
                        }
                    } else {
                        ToolPanelEditTextHolder.editText?.let { et ->
                            val start = et.selectionStart.coerceAtLeast(0)
                            et.text?.insert(start, " ")
                            try { et.setSelection(start + 1) } catch (_: Exception) {}
                        }
                    }
                    return
                }
                else -> {
                    if (key.length == 1) {
                        val isLetter = key.matches(Regex("[a-zA-Z]"))
                        val isChineseMode = !service.uiState.value.isAsciiMode
                        if (isLetter && isChineseMode) {
                            // 中文模式：字母进 Rime 拼音组合，候选栏选词后经 commitText 重定向进面板输入框
                            val keyCode = key.lowercase()[0].code
                            val result = service.rimeEngine.processKeyAndGetResult(keyCode, 0)
                            if (result.processed) {
                                sendTransformedResult(result)
                            }
                            return
                        }
                        val char = if (isShifted) key.uppercase() else key
                        ToolPanelEditTextHolder.editText?.let { et ->
                            val start = et.selectionStart.coerceAtLeast(0)
                            et.text?.insert(start, char)
                            try { et.setSelection(start + char.length) } catch (_: Exception) {}
                        }
                        return
                    }
                }
            }
        }
        // 表单显示期间（无论 EditText 是否持有焦点）都拦截：
        // 焦点可能因点击表单外区域丢失，此时回车仍应提交并关闭表单、
        // 退格仍应作用于表单输入框，否则按键落入普通输入语义造成"关闭无效"。
        if (service.uiState.value.showQuickSendForm) {
            when (key) {
                "enter" -> {
                    val editText = QuickSendFormEditTextHolder.editText
                    val codeEditText = QuickSendFormCodeEditTextHolder.editText
                    val text = editText?.text?.toString() ?: ""
                    val code = codeEditText?.text?.toString()?.trim() ?: ""
                    val s = service.uiState.value
                    val editingId = s.quickSendEditingItemId
                    if (text.isNotBlank()) {
                        if (editingId != null) {
                            service.keyboardViewModel.updateQuickSendItem(editingId, text, code)
                        } else {
                            service.keyboardViewModel.addQuickSendText(text, code)
                        }
                    }
                    service.uiState.value = s.copy(
                        showQuickSendForm = false,
                        quickSendFormFocused = false,
                        quickSendCodeFocused = false,
                        quickSendEditingItemId = null,
                        quickSendEditingItemText = "",
                        quickSendEditingItemCode = ""
                    )
                    QuickSendFormEditTextHolder.editText = null
                    QuickSendFormCodeEditTextHolder.editText = null
                    service.keyboardViewModel.showOverlay(OverlayRoute.Clipboard(1))
                    return
                }
                "delete" -> {
                    val candState = service.candidateState.value
                    val isComposing = candState.isComposing || candState.inputText.isNotEmpty()
                    if (isComposing) {
                        // Rime 有组合态 → 转发退格到 Rime 清空候选字母/联想词
                        service.rimeEngine.processKey(0xff08, 0)
                        val result = service.rimeEngine.getProcessResult(true)
                        if (result.inputText.isEmpty()) {
                            service.rimeEngine.clearComposition()
                        }
                        sendTransformedResult(result)
                    } else {
                        // 无组合态 → 按焦点路由删除表单内（文本框/触发编码框）已上屏文字
                        service.deleteInQuickSendForm()
                    }
                    return
                }
            }
        }
        // 常驻语音模式下开始打字：先结束语音会话（提交已识别文本），再处理按键
        val current = service.uiState.value
        if (current.isVoiceMode && current.voiceSticky) {
            // 回车/换行会立即触发宿主动作（聊天应用里回车即"发送"）：必须先封口，
            // 否则收尾等待中的最终结果在发送之后才落进输入框，内容重复/错位。
            if (key == "enter" || key == "newline") {
                service.sealVoiceSessionForSend()
            } else {
                service.endVoiceSession()
            }
        }
        // 长按退格以固定频率重复派发，走合并路径，避免 keyJobs 堆积导致候选栏抖动
        if (key == "delete") {
            // 删除会话开始（下滑撤回删除）：按下态已开账时为空操作；数字/符号等只发
            // 退格也自动退出单字模式
            service.keyboardViewModel.setSingleCharFilter(false)
            // key、无按下态回调的键盘在此兜底开账（会话由后续按键/撤回请求结算）。
            service.beginDeleteSession()
            handleDeleteKey()
            return
        }
        // 按了别的键 → 上一段删除会话立即结算，避免"删除 → 打字 → 删除"被并成一段。
        // 无活动会话时是一次布尔判断，热路径零开销。
        service.finishDeleteSession()
        val job = service.serviceScope.launch(service.keyProcessingDispatcher, start = CoroutineStart.LAZY) {
            val state = service.uiState.value
            val candState = service.candidateState.value
            if (key.startsWith("commit_literal_digit:")) {
                val digit = key.substringAfter(':')
                if (digit.length != 1 || digit[0] !in '0'..'9') return@launch
                service.predictionManager.invalidatePendingPredictions()
                clearInputStateForKeys(clearCalculator = false)
                service.calculatorEngine.handleDigit(digit)
                withContext(Dispatchers.Main) { service.commitTextSilently(digit) }
                updateCalculatorCandidates()
                return@launch
            }
            var needsUIUpdate = false
            var pendingResult: com.kingzcheung.xime.rime.RimeProcessResult? = null
            var committedText: String? = null

            // 以词定字（万象 super_processor/select_character）：必须在通用分支之前，
            // 否则【】会落进下面「非 ASCII 直接上屏」那条路。判定见 resolveSelectCharacterKey。
            val selectCharKey = resolveSelectCharacterKey(
                key = key,
                schemaId = state.currentSchemaId,
                composing = candState.isComposing,
                asciiMode = state.isAsciiMode,
            )
            if (selectCharKey != null) {
                val result = service.rimeEngine.processKeyAndGetResult(selectCharKey.code, 0)
                if (result.processed) {
                    if (result.committedText.isNotEmpty()) {
                        withContext(Dispatchers.Main) { service.commitText(result.committedText) }
                    }
                    // 方案侧取字后 ctx:clear() 已结束组合态，但 T9 的数字/分段/高亮计数
                    // 都还在 Kotlin 侧：不复位的话下一键会把旧编码重新建成 composition。
                    if (isT9Schema(state.currentSchemaId)) {
                        withContext(Dispatchers.Main) {
                            service.t9PartialSegments.clear()
                            service.editingCaretPos = -1
                            service.editingCaretInput = ""
                            service.uiState.value = service.uiState.value.copy(
                                t9ResetSignal = service.uiState.value.t9ResetSignal + 1,
                                t9RightCandidateSelectedCount = 0,
                                t9SelectedCandidatePinyin = ""
                            )
                        }
                    }
                } else {
                    // 方案没认这个键（没开以词定字 / 候选只有单字）：保持原语义，整字上屏
                    withContext(Dispatchers.Main) { service.commitText(key) }
                }
                sendTransformedResult(result)
                return@launch
            }

            when (key) {
                "clear_composition" -> {
                    // 只清输入态（预编辑/候选/联想/partial 累积/计算器/左栏），不动已上屏文本。
                    // 清理逻辑见 clearInputStateForKeys()（与 clear_all 输入态分支共用）。
                    clearInputStateForKeys()
                    // 清空输入态后自动退出单字模式
                    service.keyboardViewModel.setSingleCharFilter(false)
                    needsUIUpdate = true
                }
                // command: show_ime_picker 的值同样走按键路由；弹选择器要在主线程
                "show_ime_picker" -> withContext(Dispatchers.Main) {
                    service.executeCommand("show_ime_picker")
                }
                "clear_all" -> {
                    // 上滑清空 = 多次退格快捷方式（对标主流输入法）：输入态只清输入态，空闲态清空全部已上屏。
                    // 输入态判定见 hasInputState()——不能用 RIME getInput()，tryLocked 锁竞争时静默返回空。
                    if (hasInputState(candState)) {
                        // 输入态：只清输入态（等价于 clear_composition），并记录 lastClearedText 供下滑撤回。
                        // 需在 clearInputStateForKeys() 之前记录（该函数会清空 preeditText/inputText）。
                        val pendingEnglish = candState.pendingEnglishText
                        if (pendingEnglish.isNotEmpty()) {
                            // 直接上屏模式：英文编码已逐字落盘，"清输入态"需回删屏上对应字符；
                            // 校验光标前文本一致才删除并记录撤回，否则只清状态不动已上屏文本。
                            val removed = withContext(Dispatchers.Main) {
                                val ic = service.currentInputConnection ?: return@withContext false
                                val before = runCatching {
                                    ic.getTextBeforeCursor(pendingEnglish.length, 0)?.toString()
                                }.getOrNull()
                                before == pendingEnglish && ic.deleteSurroundingText(pendingEnglish.length, 0)
                            }
                            if (removed) service.lastClearedText = pendingEnglish
                        } else {
                            // 撤回重放用 inputText（原始键入串）：preeditText 现为带回显分隔符的
                            // 展示串（如 ni'hao），上屏必须无分隔符版本。T9 时 inputText 为合成显示态，
                            // 与 preeditText 同值，行为不变。
                            service.lastClearedText = candState.inputText
                        }
                        clearInputStateForKeys()
                    } else {
                        // 空闲态：清空输入框全部已上屏文本。
                        service.calculatorEngine.clear()
                        updateCalculatorCandidates()
                        // 记录撤回内容：输入框模式 getTextBeforeCursor 已含 composing 区（与 inputText 同源，
                        // 避免重复拼接）；候选栏模式输入框只有已上屏文本，需补候选栏编码 inputText。
                        // 英文输入态已被 hasInputState() 拦截，此处 pendingEnglishText 恒为空，拼接仅作防御。
                        val codeInInputBox = SettingsPreferences.getInputTextLocation(service) ==
                            SettingsPreferences.INPUT_TEXT_INPUT_BOX
                        val inputFieldText = withContext(Dispatchers.Main) {
                            service.currentInputConnection?.getTextBeforeCursor(XimeInputMethodService.SAFE_TEXT_LIMIT, 0)?.toString() ?: ""
                        }
                        service.lastClearedText = when {
                            codeInInputBox -> inputFieldText + candState.pendingEnglishText
                            else -> inputFieldText + candState.inputText + candState.pendingEnglishText
                        }
                        // 清空 partial 累积，避免残留词被 buildT9DisplayState 拼进下一轮 preedit。
                        service.t9PartialSegments.clear()
                        service.rimeEngine.clearComposition()
                        service.candidateState.value = service.candidateState.value.copy(
                            candidates = emptyList(),
                            candidateComments = emptyList(),
                            associationCandidates = emptyList(),
                            pendingEnglishText = "",
                            inputText = "",
                            isComposing = false,
                            isShowingRecentClipboard = false,
                            candidateActions = emptyList()
                        )
                        withContext(Dispatchers.Main) {
                            service.currentInputConnection?.let {
                                service.endComposingInputBox()
                                // 删除输入框中所有文字
                                val textLen = inputFieldText.length
                                if (textLen > 0) {
                                    it.deleteSurroundingText(textLen, 0)
                                }
                            }
                        }
                    }
                    // 本次入账来自"清空"：不做落点校验（撤回语义与改动前逐字节一致）。
                    // 置空锚同时防止上一段删除会话留下的锚误伤本次撤回。
                    service.lastUndoAnchorText = null
                    needsUIUpdate = true
                }
                "undo_clear" -> {
                    // 下滑撤回 = 撤销"上滑清空 / 删除"，仅空闲态有效（输入态恢复会插入错误位置），
                    // 判定与 clear_all 共用 hasInputState()。
                    if (!hasInputState(candState)) {
                        withContext(Dispatchers.Main) {
                            // 长按连删后直接下滑撤回时，删除会话可能尚未结算（抬手事件与
                            // 下滑手势同一帧）→ 先结账再读撤销槽。
                            service.finishDeleteSession()
                            val text = service.lastClearedText
                            // 落点校验：删除会话入账时记录了光标前文本，若此后用户又打过字 /
                            // 移过光标则位置已变，放弃本次撤回，避免把旧内容插错地方。
                            val anchorOk = text.isNotEmpty() && service.isUndoAnchorValid()
                            service.lastClearedText = ""
                            service.lastUndoAnchorText = null
                            val ic = service.currentInputConnection
                            if (anchorOk && ic != null) {
                                // newCursorPosition=1：光标停在撤回内容末尾；
                                // 传 text.length 会被 clamp 到整段文本末尾。
                                service.noteSelfWriteCaretDelta(text.length)
                                ic.commitText(text, 1)
                            }
                        }
                    }
                    needsUIUpdate = true
                }
                "enter" -> {
                    // 动态回车：组合态提交编码；空闲态按编辑器 imeOptions 执行动作（发送/搜索/下一项…）或换行。
                    service.calculatorEngine.clear()
                    updateCalculatorCandidates()
                    if (candState.isComposing) {
                        commitComposingInput(candState, state.currentSchemaId)
                        needsUIUpdate = true
                    } else {
                        service.rimeEngine.clearComposition()
                        withContext(Dispatchers.Main) {
                            val imeOptions = service.currentInputEditorInfo?.imeOptions ?: 0
                            val action = imeOptions and EditorInfo.IME_MASK_ACTION
                            val noEnterAction = imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
                            when {
                                noEnterAction -> service.sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                                action == EditorInfo.IME_ACTION_GO ||
                                action == EditorInfo.IME_ACTION_SEARCH ||
                                action == EditorInfo.IME_ACTION_SEND ||
                                action == EditorInfo.IME_ACTION_NEXT ||
                                action == EditorInfo.IME_ACTION_DONE ->
                                    service.currentInputConnection?.performEditorAction(action)
                                else -> service.sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                            }
                        }
                    }
                    resetEnterLikeCandidates(state.currentSchemaId)
                }
                "newline" -> {
                    // 纯换行：无视编辑器 imeOptions，恒定发送换行；组合态先提交编码再换行。
                    service.calculatorEngine.clear()
                    updateCalculatorCandidates()
                    if (candState.isComposing) {
                        commitComposingInput(candState, state.currentSchemaId)
                        needsUIUpdate = true
                    } else {
                        service.rimeEngine.clearComposition()
                    }
                    withContext(Dispatchers.Main) { service.sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER) }
                    resetEnterLikeCandidates(state.currentSchemaId)
                }
                "space" -> {
                    val pendingEnglish = candState.pendingEnglishText

                    if (pendingEnglish.isNotEmpty()) {
                        // 直接上屏模式：词已逐字落盘，此处只提交空格并结束本轮英文输入。
                        withContext(Dispatchers.Main) {
                            service.commitText(" ")
                            service.candidateState.value = service.candidateState.value.copy(
                                pendingEnglishText = "",
                                associationCandidates = emptyList()
                            )
                        }
                    } else if (candState.isComposing) {
                        if (candState.displayCandidates.isNotEmpty()) {
                            // 显示索引 0 → 引擎索引：单字模式上屏首单字，非单字模式上屏当前页首候选
                            selectCandidateAsync(0, candState)
                        } else if (candState.candidates.isEmpty()) {
                            // 仅引擎本身无候选（真·空码）时上屏编码字母；
                            // 单字模式筛出 0 个单字但引擎仍有词组候选时，按空格不误上屏字母。
                            val input = candState.inputText
                            if (input.isNotEmpty()) {
                                withContext(Dispatchers.Main) {
                                    service.commitText(input)
                                    service.candidateState.value = service.candidateState.value.copy(
                                        inputText = "",
                                        preeditText = "",
                                        isComposing = false,
                                        pendingEnglishText = "",
                                        candidates = emptyList(),
                                        candidateComments = emptyList(),
                                        associationCandidates = emptyList(),
                                        candidateActions = emptyList(),
                                        expandedCandidates = emptyList(),
                                        expandedActions = emptyList(),
                                        isRightCommitDisplay = false,
                                        isCalculatorCandidates = false,
                                    )
                                }
                                service.rimeEngine.clearComposition()
                                // T9模式：清空partialCommit累积文本，避免下一轮输入
                                // preedit中残留上一轮的提交内容（如"看"→下一轮"看jihua"）
                                if (isT9Schema(state.currentSchemaId)) {
                                    withContext(Dispatchers.Main) {
                                        service.t9PartialSegments.clear()
                                        service.uiState.value = service.uiState.value.copy(
                                            t9ResetSignal = service.uiState.value.t9ResetSignal + 1,
                                            t9RightCandidateSelectedCount = 0,
                                            t9SelectedCandidatePinyin = ""
                                        )
                                    }
                                }
                                needsUIUpdate = true
                            }
                        }
                    } else if (!state.isAsciiMode &&
                        SettingsPreferences.isSpaceCommitAssociationEnabled(service) &&
                        candState.associationCandidates.isNotEmpty()
                    ) {
                        // 空格上屏联想候选（中文模式 + 开关开启 + 联想候选存在）：上屏第一个联想词。
                        // 仅中文联想——英文模式此分支不生效，空格保持上屏空格字符；
                        // 连续联想模式：commitText 会自动触发下一轮推理（一直上屏一直推理）；
                        // 单次联想模式：先置抑制标志，上屏引发的那轮推理被跳过并清空联想候选。
                        val association = candState.associationCandidates.first()
                        withContext(Dispatchers.Main) {
                            if (SettingsPreferences.isSingleAssociationMode(service)) {
                                service.predictionManager.suppressNextPredictionOnce()
                            }
                            service.commitText(association)
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            service.commitText(" ")
                        }
                    }
                }
                "word_separator" -> {
                    if (candState.isComposing || candState.inputText.isNotEmpty()) {
                        val result = service.rimeEngine.processKeyAndGetResult(0x27, 0)
                        if (result.processed) {
                            sendTransformedResult(result)
                        } else {
                            needsUIUpdate = true
                        }
                    } else {
                        needsUIUpdate = true
                    }
                }
                "shift" -> {
                }
                "mode_change" -> {
                }
                "ime_switch", "ime_switch_panel" -> {
                    // 面板来源（ime_switch_panel）走 PANEL_SYNC：不持久化，见 dispatchAsciiSwitch
                    dispatchAsciiSwitch(persist = key == "ime_switch")
                }
                "abc" -> {
                    service.calculatorEngine.clear()
                    updateCalculatorCandidates()
                }
                "number", "common_symbol" -> {
                    // Number/CommonSymbol 内部切换由 KeyboardView 的 key handler 处理
                }
                "emoji" -> {
                    withContext(Dispatchers.Main) {
                        service.commitText("😊")
                    }
                }
                else -> {
                    val isNumberKeyboard = service.keyboardViewModel.keyboardState.value is com.kingzcheung.xime.ui.keyboard.KeyboardLayoutState.Number
                    val isCommonSymbolKeyboard = service.keyboardViewModel.keyboardState.value is com.kingzcheung.xime.ui.keyboard.KeyboardLayoutState.CommonSymbol

                    val routeResult = com.kingzcheung.xime.calculator.routeCalculatorKey(
                        key = key,
                        isNumberKeyboard = isNumberKeyboard,
                        isCommonSymbolKeyboard = isCommonSymbolKeyboard,
                        calculatorEngine = service.calculatorEngine,
                    )
                    if (routeResult is com.kingzcheung.xime.calculator.CalculatorRouteResult.Handled) {
                        withContext(Dispatchers.Main) { service.commitText(routeResult.commitText) }
                        if (isNumberKeyboard) updateCalculatorCandidates()
                        needsUIUpdate = true
                        return@launch
                    }

                    val pendingEnglish = candState.pendingEnglishText
                    
                    // 非计算器键清除计算器状态
                    if (!key.matches(Regex("[0-9]")) && key !in listOf("+", "-", "*", "/", ".")) {
                        if (service.calculatorEngine.isActive() || service.calculatorEngine.getCandidate() != null) {
                            service.calculatorEngine.clear()
                            updateCalculatorCandidates()
                        }
                    }
                    
                    // 计算器模式：追踪数字、运算符和小数点
                    if (key.matches(Regex("[0-9]")) || key in listOf("+", "-", "*", "/", ".")) {
                        if (key.matches(Regex("[0-9]")) || key == ".") {
                            service.calculatorEngine.handleDigit(key)
                        } else {
                            service.calculatorEngine.handleOperator(key)
                        }
                        updateCalculatorCandidates()
                    }
                    
                    // 数字选词拦截（插件候选变换或单字/展开全量源存在时）：数字键不进入引擎，
                    // 映射为对应显示位置的选词（显示索引 → 引擎索引/插件候选）。
                    // 普通无变换态保持原生数字选词行为不变。
                    if (!state.isAsciiMode && candState.isComposing &&
                        key.length == 1 && key[0] in '1'..'9'
                    ) {
                        val cs = service.candidateState.value
                        val digitIndex = key[0] - '1'
                        if ((cs.candidateActions.isNotEmpty() || cs.isDisplayFromGlobal) &&
                            digitIndex < cs.displayCandidates.size
                        ) {
                            selectCandidateAsync(digitIndex, cs)
                            return@launch
                        }
                    }

                    // 所有按键统一经过 Rime 引擎
                    // 字母键不进入此分支（即使 pendingEnglish 非空），需要继续积累编码
                    // 英文模式（isAsciiMode）下非字母键（QWERTY 上滑的数字/符号、数字/符号面板）
                    // 直接上屏，不进入 Rime 引擎与 pendingEnglish 累积（上滑字符即输即上）。
                    if ((state.isAsciiMode || pendingEnglish.isNotEmpty()) && !key.matches(Regex("[a-zA-Z]"))) {
                        val finalKey = key
                        withContext(Dispatchers.Main) {
                            // 直接上屏模式：pendingEnglish 对应字符已逐字落盘，只提交增量键值。
                            service.commitText(finalKey)
                            service.candidateState.value = service.candidateState.value.copy(
                                pendingEnglishText = "",
                                associationCandidates = emptyList()
                            )
                        }
                    } else {
                        val isChinese = !state.isAsciiMode
                        val mask = if (isShifted) KeyEvent.META_SHIFT_ON else 0
                        // 日语假名键送的是整段罗马音（te / ka / nn …）。Rime 每次只接受一个键码，
                        // 原来直接取首字母 → "te" 只有 t 进引擎，屏幕上就变成字母。
                        // 前 n-1 个字符先喂给引擎，最后一个仍走下面的常规路径，
                        // 保证 UI 刷新用的是最终状态（不会出现半截罗马音的中间帧）。
                        val effectiveKey = if (key.length > 1 && key.all { it in 'a'..'z' || it in 'A'..'Z' }) {
                            key.dropLast(1).forEach { c ->
                                service.rimeEngine.processKey(c.lowercaseChar().code, mask)
                            }
                            key.last().toString()
                        } else {
                            key
                        }
                        val char = effectiveKey
                        val keyCode = effectiveKey.lowercase()[0].code
                        val isLetter = effectiveKey.matches(Regex("[a-zA-Z]"))
                        val isShiftedChinese = isShifted && isChinese && isLetter

                        // 非 ASCII 可打印字符（全角符号/中文标点）：直接上屏，不进入 Rime 引擎。
                        // Rime processKey 只接受标准键码，全角键码（如 U+FF0F）无法识别会被静默
                        // 丢弃，导致中文模式下符号面板点击全角字符无输出（与 rime 生态既有行为一致）。
                        if (char.isNotEmpty() && char.any { it.code > 0x7E }) {
                            committedText = char
                            needsUIUpdate = true
                        } else if (isShifted && !isLetter) {
                            if (char.length == 1) {
                                val charCode = char[0].code
                                val processed = service.rimeEngine.processKey(charCode, 0)
                                if (processed) {
                                    val result = service.rimeEngine.getProcessResult(processed)
                                    // commitText 不走 CONFLATED channel：channel 会覆盖丢弃未消费事件，
                                    // 快速打字时中间的 commitText 会被吞（吃键）。
                                    if (result.committedText.isNotEmpty()) {
                                        withContext(Dispatchers.Main) { service.commitText(result.committedText) }
                                    }
                                    sendTransformedResult(result) { if (service.calculatorEngine.isActive()) updateCalculatorCandidates() }
                                } else {
                                    committedText = char
                                    needsUIUpdate = true
                                }
                            } else {
                                committedText = char
                                needsUIUpdate = true
                            }
                        } else {
                            // 注：T9 数字键不经过此处（T9KeyboardLayout 直接调
                            // controller.onDigitPressed → applyComposition）。
                            // 编码编辑态：宿主把字母插入光标处并 setInput 整串重建——
                            // librime caret 恒在编码末尾，候选始终针对整个编码转换。
                            val editingCaret = service.editingCaretPos
                            val editingInput = if (editingCaret >= 0) service.rimeEngine.getInput() else ""
                            if (!state.isAsciiMode && candState.isComposing && !isShifted &&
                                editingCaret in 0..editingInput.length && editingInput.isNotEmpty()
                            ) {
                                val ch = effectiveKey.lowercase()[0]
                                val newInput = editingInput.substring(0, editingCaret) + ch +
                                    editingInput.substring(editingCaret)
                                service.editingCaretPos = editingCaret + 1
                                service.editingCaretInput = newInput
                                service.rimeEngine.setInput(newInput)
                                sendTransformedResult(service.rimeEngine.getProcessResult(true)) {
                                    if (service.calculatorEngine.isActive()) updateCalculatorCandidates()
                                }
                                return@launch
                            } else {
                                val result = service.rimeEngine.processKeyAndGetResult(keyCode, mask)
                            if (result.processed) {
                                if (isShiftedChinese && result.committedText != char) {
                                    service.rimeEngine.clearComposition()
                                    committedText = char
                                    needsUIUpdate = true
                                } else {
                                    val committed = result.committedText
                                    if (state.isAsciiMode && committed.isNotEmpty() && result.inputText.isEmpty() && result.candidates.isEmpty()) {
                                        val current = candState.pendingEnglishText
                                        val newPending = current + committed
                                        service.candidateState.value = service.candidateState.value.copy(pendingEnglishText = newPending)
                                        // 直接上屏模式：只提交 Rime 返回的增量字符（如智能引号转换结果），
                                        // 整段 pending 对应的文本已逐字上屏，不可重复提交。
                                        withContext(Dispatchers.Main) {
                                            service.commitText(committed)
                                        }
                                        sendTransformedResult(result) { if (service.calculatorEngine.isActive()) updateCalculatorCandidates() }
                                    } else {
                                        if (committed.isNotEmpty()) {
                                            withContext(Dispatchers.Main) { service.commitText(committed) }
                                        }
                                        sendTransformedResult(result) { if (service.calculatorEngine.isActive()) updateCalculatorCandidates() }
                                    }
                                }
                            } else {
                                val isAscii = state.isAsciiMode
                                if (!candState.isComposing || isShiftedChinese) {
                                                    if (isAscii) {
                                                        val charToCommit = if (isShifted) char.uppercase() else char.lowercase()
                                                        val currentPending = candState.pendingEnglishText
                                                        val newPending = currentPending + charToCommit
                                                        // 英文直接上屏模式：字符不经 composing region，即输即落盘；
                                                        // pendingEnglishText 仅作编码记录（供联想与选中候选后回删替换校验）。
                                                        withContext(Dispatchers.Main) {
                                                            service.commitText(charToCommit)
                                                        }
                                                        service.candidateState.value = service.candidateState.value.copy(
                                                            pendingEnglishText = newPending,
                                                            associationCandidates = emptyList(),
                                                            englishReplaceSupported = service.supportsEnglishCandidateReplace()
                                                        )
                                                        needsUIUpdate = true
                                    } else {
                                        committedText = char
                                        needsUIUpdate = true
                                    }
                                } else {
                                    val candidateText = if (service.rimeEngine.selectCandidate(0)) {
                                        service.rimeEngine.commit()
                                    } else {
                                        ""
                                    }
                                    committedText = candidateText + char
                                    needsUIUpdate = true
                                }
                            }
                            }
                        }
                    }
                }
            }
            
            if (needsUIUpdate) {
                val result = pendingResult
                val textToCommit = committedText
                if (result != null) {
                    if (textToCommit != null) {
                        withContext(Dispatchers.Main) { service.commitText(textToCommit) }
                    }
                    sendTransformedResult(result) {
                        if (service.calculatorEngine.isActive()) {
                            updateCalculatorCandidates()
                        }
                    }
                } else {
                    val capturedInputText = service.rimeEngine.getInput()
                    val capturedCandidates = service.rimeEngine.getCandidatesWithComments()
                    val capturedIsAscii = service.rimeEngine.isAsciiMode()
                    val capturedHasNext = service.rimeEngine.hasNextPage()
                    val capturedHasPrev = service.rimeEngine.hasPrevPage()
                    // 候选词变换（hotPath 插件能力）：内联刷新路径（无 RimeProcessResult），
                    // key-processing 线程同步调用；ascii 场景不变换（调用点语义与 transformFor 一致）
                    val transformed = if (capturedInputText.isNotEmpty() && !capturedIsAscii) {
                        service.candidateTransform.transform(
                            capturedInputText, "", capturedCandidates.toList(), capturedIsAscii
                        )
                    } else {
                        null
                    }
                    val displayCandidates: List<com.kingzcheung.xime.rime.RimeCandidate> =
                        transformed?.candidates ?: capturedCandidates.toList()
                    if (textToCommit != null) {
                        withContext(Dispatchers.Main) { service.commitText(textToCommit) }
                    }
                    service.uiEventChannel.trySend {
                        val pendingEnglish = service.candidateState.value.pendingEnglishText
                        val (filteredTexts, filteredComments) = if (capturedIsAscii) {
                            val filtered = capturedCandidates.filterNot { candidate ->
                                candidate.text.any { it.code in 0x4E00..0x9FFF }
                            }
                            filtered.map { it.text } to filtered.map { it.comment }
                        } else {
                            displayCandidates.map { it.text } to displayCandidates.map { it.comment }
                        }
                        // 秘密输入框（密码/终端）禁英文联想：联想会泄漏输入前缀，
                        // 回删替换也会破坏受限宿主的输入。NO_SUGGESTIONS 只是宿主
                        // 不要内联补全，候选栏联想仍提供（与退格/applyComposition 路径同口径）。
                        val secret = service.isSecretEditor()
                        val expandedAll = service.fetchExpandedCandidatesIfNeeded(
                            hasActiveEngineCandidates = capturedInputText.isNotEmpty() || filteredTexts.isNotEmpty()
                        )
                        service.candidateState.value = service.candidateState.value.copy(
                            inputText = capturedInputText,
                            candidates = filteredTexts,
                            candidateComments = filteredComments,
                            isComposing = capturedInputText.isNotEmpty(),
                            associationCandidates = if (secret || ((capturedIsAscii || !service.isChineseMode) && pendingEnglish.isEmpty())) emptyList() else service.candidateState.value.associationCandidates,
                            isShowingRecentClipboard = false,
                            hasNextPage = capturedHasNext,
                            hasPrevPage = capturedHasPrev,
                            candidateActions = transformed?.actions ?: emptyList(),
                            expandedCandidates = expandedAll,
                            expandedActions = emptyList(),
                            singleCharFilter = service.keyboardViewModel.singleCharFilter.value,
                            candidatePageExpanded = service.keyboardViewModel.candidatePageExpanded.value,
                            isCalculatorCandidates = false,
                            isRightCommitDisplay = false,
                        )
                        if (capturedIsAscii != service.uiState.value.isAsciiMode) {
                            FileLogger.i(XimeInputMethodService.TAG, "keyRouter UI refresh: ascii ${service.uiState.value.isAsciiMode}->$capturedIsAscii")
                        }
                        service.uiState.value = service.uiState.value.copy(isAsciiMode = capturedIsAscii)
                        if (pendingEnglish.isNotEmpty() && !secret && service.supportsEnglishCandidateReplace()) {
                            service.serviceScope.launch {
                                val candidates = service.predictionManager.getEnglishAssociations(pendingEnglish, PredictionManager.MAX_ASSOCIATION_COUNT)
                                withContext(Dispatchers.Main) {
                                    val current = service.candidateState.value
                                    // 在途联想过期校验：pendingEnglish 已变/已清 → 丢弃迟到回填
                                    if (current.pendingEnglishText == pendingEnglish) {
                                        service.candidateState.value = current.copy(associationCandidates = candidates)
                                    }
                                }
                            }
                        }
                        if (service.calculatorEngine.isActive()) {
                            updateCalculatorCandidates()
                        }
                    }
                }
            }
        }
        service.keyJobs.trySend(job)
    }

    /**
     * 提交当前组合态编码（enter / newline 组合态共用）。
     *
     * T9 模式提交完整预编辑（含 partial commit 累积），非 T9 模式用 RIME input；
     * 提交后清除组合态并结束输入框 composing。
     */
    private suspend fun commitComposingInput(candState: CandidateState, schemaId: String) {
        val isT9 = isT9Schema(schemaId)
        val input = if (isT9 && candState.preeditText.isNotEmpty()) {
            // preedit 是展示形态：rime 用空格渲染音节边界（"kong kong"）、分词键为 '。
            // 回车上屏的是原始编码，须去掉分隔符（→"kongkong"），空格分隔符不属于用户输入。
            candState.preeditText.replace(" ", "").replace("'", "")
        } else {
            service.rimeEngine.getInput()
        }
        if (input.isNotEmpty()) {
            withContext(Dispatchers.Main) { service.commitText(input) }
        }
        if (isT9) {
            // 同步清空，避免异步 postRimeJob 延迟导致后续 backspace 拿到旧状态。
            service.t9PartialSegments.clear()
            service.rimeEngine.setInput("")
            service.rimeEngine.clearComposition()
        } else {
            service.rimeEngine.clearComposition()
        }
        withContext(Dispatchers.Main) { service.endComposingInputBox() }
    }

    /** 回车类按键收尾：清空候选态（enter / newline 共用），T9 方案额外复位分段选择状态。 */
    private suspend fun resetEnterLikeCandidates(schemaId: String) {
        // 回车/换行结束本轮输入 = 放弃造词标记
        setT9PhraseBuild(false)
        withContext(Dispatchers.Main) {
            service.candidateState.value = service.candidateState.value.copy(
                inputText = "",
                preeditText = "",
                pendingEnglishText = "",
                candidates = emptyList(),
                candidateComments = emptyList(),
                associationCandidates = emptyList(),
                isComposing = false,
                candidateActions = emptyList(),
                expandedCandidates = emptyList(),
                expandedActions = emptyList(),
                isRightCommitDisplay = false,
                isCalculatorCandidates = false,
            )
            if (isT9Schema(schemaId)) {
                service.uiState.value = service.uiState.value.copy(
                    t9ResetSignal = service.uiState.value.t9ResetSignal + 1,
                    t9RightCandidateSelectedCount = 0,
                    t9SelectedCandidatePinyin = ""
                )
            }
        }
    }

    /**
     * ascii 切换统一分发（key-processing 协程内执行）。
     *
     * 乐观更新：立即按目标模式切换 UI（主键盘布局/面板字符），不等引擎异步切换，
     * 消除"进入面板/切键盘后才闪变"的可见延迟（引擎切换完成后权威同步，一致则无感）。
     * [persist] 仅决定日志溯源原因（USER_TOGGLE / PANEL_SYNC）；ascii 为会话级
     * 状态，两种来源均不写 user.yaml，收起键盘后回到默认中文。
     */
    private suspend fun dispatchAsciiSwitch(persist: Boolean) {
        val original = service.uiState.value.isAsciiMode
        val optimisticTarget = !original
        val schemaId = service.rimeEngine.getCurrentSchema()
        withContext(Dispatchers.Main) {
            service.uiState.value = service.uiState.value.copy(isAsciiMode = optimisticTarget)
            service.keyboardViewModel.dispatch(
                com.kingzcheung.xime.ui.keyboard.KeyboardDispatchAction.AsciiModeChanged(optimisticTarget, schemaId)
            )
        }
        // 在 key-processing 线程上执行切换：toggleAsciiMode 阻塞等待 rimeLock
        // （部署/维护持锁时排队，完成后自动切换），不在主线程阻塞避免 ANR。
        val t0 = System.nanoTime()
        FileLogger.i(XimeInputMethodService.TAG, "dispatchAsciiSwitch(persist=$persist): ui ascii=${service.uiState.value.isAsciiMode}, thread=${Thread.currentThread().name}")
        val reason = if (persist) AsciiModeController.Reason.USER_TOGGLE else AsciiModeController.Reason.PANEL_SYNC
        if (!service.asciiModeController.switchAscii(reason)) {
            // 引擎不可用：回滚乐观状态到切换前的原值
            withContext(Dispatchers.Main) {
                service.uiState.value = service.uiState.value.copy(isAsciiMode = original)
                service.keyboardViewModel.dispatch(
                    com.kingzcheung.xime.ui.keyboard.KeyboardDispatchAction.AsciiModeChanged(original, schemaId)
                )
            }
        }
        FileLogger.i(XimeInputMethodService.TAG, "dispatchAsciiSwitch handled, total ${(System.nanoTime() - t0) / 1_000_000}ms (queue+rimeLock+main)")
    }

    /**
     * 退格键合并入口（主线程调用）。
     *
     * 无退格任务在执行时启动一个；已有任务在执行/排队时只累加 [service.pendingDeleteCount]，
     * 由执行中的任务完成后顺带排空。这样长按退格不会让 keyJobs 无限堆积，
     * 候选栏 UI 更新保持平滑，抬手后最多多删 1~2 个字符。
     */
    internal fun handleDeleteKey() {
        val shouldLaunch = synchronized(service.deleteCoalesceLock) {
            if (service.deleteJobActive) {
                service.pendingDeleteCount++
                false
            } else {
                service.deleteJobActive = true
                true
            }
        }
        if (!shouldLaunch) return
        launchDeleteJob()
    }

    /**
     * 启动一个退格 job（keyJobs FIFO 保序）。完成后若仍有累积的退格请求，
     * 通过 [maybeScheduleFollowUp] 排入下一个 job。这样 keyJobs 中至多有一个
     * 退格 job 在执行/排队：既避免长按退格（~80ms 重复）超过 rime 退格吞吐时
     * 把 keyJobs 堆满、导致候选栏 UI 以"迟到的跳帧"方式刷新（一闪一闪），
     * 也保持与其它按键的相对顺序——合并的退格会在夹在中间的字母键之后执行。
     */
    internal fun launchDeleteJob() {
        val job = service.serviceScope.launch(service.keyProcessingDispatcher, start = CoroutineStart.LAZY) {
            try {
                processDeleteKey()
            } catch (t: Throwable) {
                FileLogger.e(XimeInputMethodService.TAG, "processDeleteKey failed", t)
            } finally {
                maybeScheduleFollowUp()
            }
        }
        service.keyJobs.trySend(job)
    }

    /** 若长按退格期间有累积的请求，排入下一个退格 job；否则结束合并状态。 */
    internal fun maybeScheduleFollowUp() {
        val shouldLaunch = synchronized(service.deleteCoalesceLock) {
            if (service.pendingDeleteCount == 0) {
                service.deleteJobActive = false
                false
            } else {
                service.pendingDeleteCount--
                true
            }
        }
        if (shouldLaunch) {
            launchDeleteJob()
        }
    }

    /** 单次退格处理（service.keyProcessingDispatcher 上执行）。 */
    internal suspend fun processDeleteKey() {
        // 快捷发送表单显示：退格按焦点路由到表单内 EditText（与单击退格同一路径），不进入 Rime
        if (service.uiState.value.showQuickSendForm) {
            withContext(Dispatchers.Main) { service.deleteInQuickSendForm() }
            return
        }
        val candState = service.candidateState.value
        // 会话日志：退格前输入串（用于识别"回删重打"纠错对）
        KeyTapLogger.recordDelete(candState.inputText, candState.pendingEnglishText)
        // 退格改变输入上下文：使在途的联想预测结果失效，防止过期结果迟到回填
        // associationCandidates，导致长按退格删除时候选栏在"联想词↔空"之间闪动。
        service.predictionManager.invalidatePendingPredictions()
        // 计算器模式：追踪退格
        service.calculatorEngine.handleDelete()
        updateCalculatorCandidates()

        // 数字/符号键盘：直接发送系统退格，不经过 Rime
        // 防止 T9 残留状态被 Rime 退格修改导致 UI 不一致
        val layoutState = service.keyboardViewModel.keyboardState.value
        if (layoutState is KeyboardLayoutState.Number || layoutState is KeyboardLayoutState.Symbol) {
            withContext(Dispatchers.Main) {
                service.sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            }
        } else when {
            // 0. 日语：按「假名」为单位退格（整串重建）。
            //    Rime 默认只删一个罗马音字母，te 会残留成 t、屏幕上变字母，
            //    接着再打 a 就拼成 ta —— 这是"退格后继续输入不对"的根因。
            JapaneseInput.isJapanese(service.uiState.value.currentSchemaId) &&
                service.rimeEngine.getInput().isNotEmpty() -> {
                service.backspaceDeletedInput = true
                val input = service.rimeEngine.getInput()
                service.rimeEngine.setInput(deleteJapaneseRomaji(input))
                val result = service.rimeEngine.getProcessResult(true)
                if (result.inputText.isEmpty()) service.rimeEngine.clearComposition()
                sendTransformedResult(result) { if (service.calculatorEngine.isActive()) updateCalculatorCandidates() }
            }

            // 1. 英文待处理文本：逐个删除字符，重新加载联想
            candState.pendingEnglishText.isNotEmpty() -> {
                // 英文待处理文本删空即停（权威判定）：pendingEnglishText 的 UI 快照经
                // Channel 异步更新、删空后可能滞后显示非空而误入本分支；本周期已真正
                // 删空过待处理文本（englishPendingCleared）时立即停止，避免空态回删上屏。
                if (service.backspaceDeletedInput && service.englishPendingCleared) return
                // 删了英文待处理输入串：标记「本周期删除过输入串」（供「删空即停」判定）。
                // 不要求按键仍在按住中：抬手后 keyJobs 队列里排队的 follow-up 删除同样
                // 属于本长按周期，若此时才删输入串也必须标记，否则删空后失去防护。
                service.backspaceDeletedInput = true
                val newPending = candState.pendingEnglishText.dropLast(1)
                if (newPending.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        service.sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                        service.candidateState.value = service.candidateState.value.copy(
                            pendingEnglishText = newPending,
                            candidates = emptyList(),
                            candidateComments = emptyList(),
                            associationCandidates = emptyList(),
                            candidateActions = emptyList()
                        )
                    }
                    if (!service.isSecretEditor() && service.supportsEnglishCandidateReplace()) {
                        service.serviceScope.launch {
                            val candidates = service.predictionManager.getEnglishAssociations(newPending, PredictionManager.MAX_ASSOCIATION_COUNT)
                            withContext(Dispatchers.Main) {
                                service.candidateState.value = service.candidateState.value.copy(associationCandidates = candidates)
                            }
                        }
                    }
                } else {
                    // 英文待处理文本真正删空：置权威标记（供后续 job 删空即停判定，
                    // 此时 UI 快照可能仍显示非空）
                    service.englishPendingCleared = true
                    withContext(Dispatchers.Main) {
                        service.sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                        service.candidateState.value = service.candidateState.value.copy(
                            pendingEnglishText = "",
                            candidates = emptyList(),
                            candidateComments = emptyList(),
                            associationCandidates = emptyList(),
                            isShowingRecentClipboard = false,
                            candidateActions = emptyList()
                        )
                    }
                    // 待确认英文已删空：候选展开页若开着则收起（无内容可展示）
                    service.maybeCollapseCandidatePage()
                }
            }

            // 2. Rime 编码中：让 Rime 处理退格，更新候选
            candState.isComposing || candState.inputText.isNotEmpty() -> {
                // 删了 Rime 输入串（拼音等）：标记「本周期删除过输入串」（供「删空即停」判定）。
                // 不要求按键仍在按住中：抬手后 keyJobs 队列里排队的 follow-up 删除同样
                // 属于本长按周期，若此时才删输入串也必须标记，否则删空后失去防护。
                service.backspaceDeletedInput = true
                val editingCaret = service.editingCaretPos
                val editingInput = if (editingCaret > 0) service.rimeEngine.getInput() else ""
                if (editingCaret > 0 && editingInput.length >= editingCaret) {
                    // 编码编辑态：宿主删除光标前字符并 setInput 整串重建——librime caret
                    // 恒在编码末尾，候选始终针对整个编码转换（光标只是编辑位置）
                    val newInput = editingInput.removeRange(editingCaret - 1, editingCaret)
                    service.editingCaretPos = if (newInput.isEmpty()) -1 else editingCaret - 1
                    service.editingCaretInput = newInput
                    service.rimeEngine.setInput(newInput)
                    val result = service.rimeEngine.getProcessResult(true)
                    if (result.inputText.isEmpty()) {
                        service.rimeEngine.clearComposition()
                        service.editingCaretPos = -1
                    }
                    sendTransformedResult(result) { if (service.calculatorEngine.isActive()) updateCalculatorCandidates() }
                } else {
                    // 删空即停（权威判定）：candidateState 的 UI 快照经 Channel 异步更新，
                    // 删空后仍可能滞后显示非空而误入本分支；以 Rime 实际输入串为准——
                    // 本周期删除过输入串、且实际已删空（无 T9 partial 段残留时）→ 立即
                    // 停止，不再向 Rime 发退格（空态退格会回删已上屏文本）。
                    // 有 partial 段时保留原逻辑：删空那一轮已在其内完成 partial 回滚，
                    // 之后不再追加空态退格，避免误删上屏文字。
                    if (service.backspaceDeletedInput && service.rimeEngine.getInput().isEmpty()
                        && service.t9PartialSegments.isEmpty()) return
                    service.rimeEngine.processKey(0xff08, 0)
                    val result = service.rimeEngine.getProcessResult(true)
                    if (result.inputText.isEmpty()) {
                        service.rimeEngine.clearComposition()
                        // T9 部分提交：剩余编码删完后，已上屏/ composing 的部分候选词无法用
                        // RIME 退格删除，会一直卡在候选栏。这里撤销最近一次部分提交：
                        // 清空 composing 区域（或删除上屏文本）并从累积列表移除。
                        if (service.t9PartialSegments.isNotEmpty()) {
                            val len = service.t9PartialSegments.last().text.length
                            withContext(Dispatchers.Main) {
                                if (SettingsPreferences.getInputTextLocation(service)
                                    == SettingsPreferences.INPUT_TEXT_INPUT_BOX) {
                                    service.endComposingInputBox()
                                } else {
                                    service.deleteBeforeCursor(len)
                                }
                            }
                            // undo 联动：撤销段时回滚用户词典调频。
                            val undone = service.t9PartialSegments.removeLastOrNull()
                            if (undone != null) {
                                service.rimeEngine.t9Forget(undone.text, undone.pinyin)
                            }
                        }
                    }
                    sendTransformedResult(result) { if (service.calculatorEngine.isActive()) updateCalculatorCandidates() }
                }
            }

            // 3. 联想词或剪贴板：仅清空候选栏，不回删已上屏字符
            candState.associationCandidates.isNotEmpty() || candState.isShowingRecentClipboard -> {
                service.candidateState.value = service.candidateState.value.copy(
                    candidates = emptyList(),
                    candidateComments = emptyList(),
                    associationCandidates = emptyList(),
                    isShowingRecentClipboard = false
                )
                // 候选展开页：联想/剪贴板候选清空后无内容，收起
                service.maybeCollapseCandidatePage()
            }

            // 4. 无候选也无编码：直接回删已上屏文本
            else -> {
                // 删空即停：本退格周期删除过输入串且当前已删空 → 立即停止，不再删除
                // 已上屏文字。标志在下次按下时重置、长按周期（含抬手后队列中残留的
                // follow-up 尾单）内持续为 true——因此删空后即使已经抬手、仍有积压的
                // 退格请求在 keyJobs 中排队，也全部被拦截，不会误删上屏文本；
                // 空闲态长按（本周期从未删过输入串）则保持连续删除已上屏文字。
                if (service.backspaceDeletedInput) return
                // 诊断日志（九键场景专用）：九键退格正常应由 T9 链路消化，只有「空闲态
                // 长按 / 单击」才转发到这里真正删上屏文字。若用户反馈"删拼音时上屏文字
                // 被吃掉"，这条日志能确认删除确实发生在公共链路，便于定位转发源头。
                if (isT9Schema(service.uiState.value.currentSchemaId)) {
                    FileLogger.d(
                        XimeInputMethodService.TAG,
                        "delete: 九键态回删上屏文字 (deletedInput=${service.backspaceDeletedInput}, pressActive=${service.backspacePressActive})"
                    )
                }
                service.predictionManager.deleteLastChar()

                withContext(Dispatchers.Main) {
                    service.sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                }

                service.candidateState.value = service.candidateState.value.copy(
                    candidates = emptyList(),
                    candidateComments = emptyList(),
                    associationCandidates = emptyList(),
                    isShowingRecentClipboard = false
                )
                // 候选展开页：无候选无编码，收起
                service.maybeCollapseCandidatePage()
            }
        }
    }

    /**
     * Posts a rime operation to [keyJobs] for sequential execution.
     * Ensures no interleaving with key processing.
     */
    internal fun postRimeJob(block: suspend CoroutineScope.() -> Unit) {
        val job = service.serviceScope.launch(service.keyProcessingDispatcher, start = CoroutineStart.LAZY) {
            block()
        }
        service.keyJobs.trySend(job)
    }

    /**
     * 按候选栏显示索引选词（空格=0、候选栏点选、数字选词、序号手势共用）。
     *
     * 显示索引 → 引擎索引的唯一换算点：从 [snapshotState] 查表解析出目标候选的文本、注释、
     * 引擎索引（或插件候选标记）及所属索引空间（跨页全局 / 当前页），交由 [commitResolvedCandidate] 上屏。
     */
    suspend fun selectCandidateAsync(
        displayIndex: Int,
        snapshotState: CandidateState = service.candidateState.value,
    ) {
        if (isPairWrapActive) {
            exitPairWrap()
            return
        }
        val resolved = snapshotState.resolveDisplayCandidate(displayIndex) ?: return
        commitResolvedCandidate(resolved, snapshotState)
    }

    /**
     * 统一的候选上屏内核（候选栏点选、空格、数字选词、序号手势、展开页点选全部收敛于此）。
     *
     * - [ResolvedDisplayCandidate.isPluginCandidate]（engineIndex < 0）：直接 commitText，绝不进引擎
     * - T9 方案：按 (comment, text, text.length) 通知 t9_processor 消费，保持 full / partial commit 语义
     * - 非 T9 方案：按 fromGlobal 决定走 selectCandidateByGlobalIndex（跨页全局）或 selectCandidate（当前页）
     */
    private suspend fun commitResolvedCandidate(
        resolved: ResolvedDisplayCandidate,
        snapshotState: CandidateState,
    ) {
        if (isPairWrapActive) {
            exitPairWrap()
            return
        }
        if (resolved.isPluginCandidate) {
            // 防御：中英/方案切换后引擎组合已清空但 candidateState 残留旧候选+actions，
            // 此时点选必须回落原生路径（引擎侧 selectCandidate 失败自动防呆，与旧行为一致），
            // 否则残留插件候选会绕过引擎校验直接上屏。
            val engineHasComposition = service.rimeEngine.getInput().isNotEmpty() ||
                service.rimeEngine.getCandidates().isNotEmpty()
            if (engineHasComposition) {
                commitPluginCandidate(resolved.pluginCommitText ?: resolved.text)
                return
            }
        }

        val selectedCandidate = resolved.text
        val isT9 = isT9Schema(service.uiState.value.currentSchemaId)
        val rawCandidateComment = if (isT9) {
            resolved.comment.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val wasT9Correction = rawCandidateComment?.startsWith('\u001F') == true
        val rawCandidatePinyin = rawCandidateComment?.removePrefix("\u001F")?.takeIf { it.isNotEmpty() }
        // 无 comment 候选兜底（如超 spelling_hints 的 4 字整句或无注释末字）：
        // 从 snapshotState.preeditText 剥离已选 partial 前缀，仅当剩余音节数与候选字数
        // 严格一致时采用，避免将未消费的后续音节误算为当前候选拼音。
        val fallbackTailPinyin = if (isT9 && rawCandidatePinyin == null && !snapshotState.isRightCommitDisplay) {
            val partialPrefix = service.t9PartialSegments.joinToString("") { it.text }
            val rawTail = snapshotState.preeditText
                .removePrefix(partialPrefix)
                .replace("'", " ")
                .trim()
            val sylCount = rawTail.split(Regex("\\s+")).count { it.isNotEmpty() }
            rawTail.takeIf {
                it.isNotEmpty() &&
                    it.none { ch -> ch.isDigit() } &&
                    sylCount == selectedCandidate.length
            }
        } else {
            null
        }
        val candidatePinyin = rawCandidatePinyin ?: fallbackTailPinyin

        // 在 RIME 真正 select/commit 之前，先同步通知 T9 控制器消费数字。
        // 控制器返回 true 表示输入序列已被该候选词完整消费，服务层应视为 full commit。
        // 传入候选文本用于 C++ (comment, text) 双条件精确定位（注释歧义防错码）。
        val candidateTextLength = selectedCandidate.length
        val fullyConsumed = if (isT9) {
            service.keyboardCallbacks?.onT9RightCandidateWillBeSelected?.invoke(
                candidatePinyin, selectedCandidate, candidateTextLength
            ) ?: false
        } else {
            false
        }
        // T9：跳过 service.rimeEngine.selectCandidate，消费已由 T9 处理器（t9_processor）
        // 独立完成。selectCandidate 会遗留 [confirmed, phony] 残留 composition 状态，
        // 导致后续 forceSendToRime 的 setInput 无法正常重建候选项（对齐 main 分支）。
        // 非 T9：跨页全量源走 selectCandidateByGlobalIndex(engineIndex)；
        // 当前页源保持原逻辑（有显式 candidateActions 直接用 engineIndex，否则 resolveRimeCandidateIndex）。
        val selectRimeOk = if (isT9) {
            true
        } else if (resolved.fromGlobal) {
            val ok = service.rimeEngine.selectCandidateByGlobalIndex(resolved.engineIndex)
            FileLogger.i(
                "ImeKeyRouter",
                "commitResolvedCandidate(global): engineIndex=${resolved.engineIndex} text=$selectedCandidate ok=$ok"
            )
            ok
        } else {
            val rimeIndex = if (snapshotState.candidateActions.isNotEmpty() && resolved.engineIndex >= 0) {
                resolved.engineIndex
            } else {
                resolveRimeCandidateIndex(
                    resolved.engineIndex,
                    selectedCandidate,
                    service.rimeEngine.getCandidates().toList()
                )
            }
            service.rimeEngine.selectCandidate(rimeIndex)
        }
        if (!selectRimeOk) {
            // 引擎拒绝该索引（通常是界面候选与引擎当前页不一致）：刷新候选让两者重新对齐，
            // 而不是静默无反应（用户会表现为"点候选没反应"）
            FileLogger.w(
                XimeInputMethodService.TAG,
                "commitResolvedCandidate: engine rejected engineIndex=${resolved.engineIndex} fromGlobal=${resolved.fromGlobal} text=$selectedCandidate, refresh UI",
            )
            service.updateUI()
            return
        }

        // T9：跳过 service.rimeEngine.commit()，用用户点选的 selectedCandidate 作为权威上屏文本。
        val committedText = if (isT9) "" else service.rimeEngine.commit()
        // T9 模式下 fullyConsumed 是判断 full/partial commit 的唯一权威：
        // 当控制器明确 partial commit 时，即使 RIME commit() 返回非空文本
        // （RIME 内部做了 partial commit），也不应走 full commit 路径。
        val isFullCommit = if (isT9) {
            fullyConsumed
        } else {
            committedText.isNotEmpty()
        }
        if (isFullCommit) {
            val recordWord = if (isT9) selectedCandidate else committedText
            if (SettingsPreferences.isSmartPredictionEnabled(service) && AssociationManager.isInitialized()) {
                if (service.predictionManager.lastCommittedText.isNotEmpty()) {
                    val lastChar = service.predictionManager.lastCommittedText.last().toString()
                    service.predictionManager.recordInputPair(lastChar, recordWord)
                }
            }
            // T9 full commit：以用户点选的候选词文本为权威上屏文本；
            // 非 T9 仍用 RIME committedText（可能含简繁转换等处理）。
            val textToMerge = if (isT9) {
                selectedCandidate
            } else if (committedText.isNotEmpty()) {
                committedText
            } else {
                selectedCandidate
            }
            // T9 full commit：partial commit 累积文本（未单独上屏，只存在于
            // service.t9PartialSegments 的 composing 区）与本次上屏文本是独立词，必须拼接，
            // 不能去重（mergePartialCommitText 仅用于显示，会吞掉重复的词）。
            // 仅在 RightCommit 纯回显态（RIME 无菜单、候选栏显示的就是 partial 词本身）才跳过追加，
            // 避免因末段候选无 comment（如超 spelling_hints 的 4 字句或无注音单字）误吞末段词。
            val partialTexts = service.t9PartialSegments.map { it.text }
            val fullCommitText = if (isT9 && partialTexts.isNotEmpty()) {
                if (snapshotState.isRightCommitDisplay) {
                    partialTexts.joinToString("")
                } else {
                    partialTexts.joinToString("") + textToMerge
                }
            } else {
                textToMerge
            }
            // 调频拼音与上屏文本同源：partial 累积拼音 + 当前候选拼音（如 "ji hu a"）。
            val fullCommitPinyin = buildString {
                service.t9PartialSegments.forEachIndexed { i, seg ->
                    if (i > 0) append(' ')
                    append(seg.pinyin)
                }
                if (candidatePinyin != null) {
                    if (isNotEmpty()) append(' ')
                    append(candidatePinyin)
                }
            }
            val partialCountForLog = service.t9PartialSegments.size
            if (isT9) {
                com.kingzcheung.xime.correction.T9CorrectionPriors.onT9FullCommit(
                    committedInput = snapshotState.inputText,
                    committedText = fullCommitText,
                    committedPinyin = fullCommitPinyin,
                    wasCorrectionCandidate = wasT9Correction,
                )
            }
            withContext(Dispatchers.Main) {
                service.commitText(fullCommitText)
                service.t9PartialSegments.clear()
                // 编码已随候选整串上屏：退出编码编辑态（光标复位到末尾语义）
                service.editingCaretPos = -1
                service.editingCaretInput = ""
                service.candidateState.value = service.candidateState.value.copy(
                    inputText = "",
                    preeditText = "",
                    candidates = emptyList(),
                    candidateComments = emptyList(),
                    isComposing = false,
                    hasNextPage = false,
                    hasPrevPage = false,
                    isShowingRecentClipboard = false,
                    candidateActions = emptyList(),
                    expandedCandidates = emptyList(),
                    expandedActions = emptyList(),
                    isRightCommitDisplay = false,
                    isCalculatorCandidates = false,
                )
                service.uiState.value = service.uiState.value.copy(
                    t9ResetSignal = service.uiState.value.t9ResetSignal + 1,
                    t9RightCandidateSelectedCount = 0,
                    t9SelectedCandidatePinyin = ""
                )
            }
            // 造词落库（后台线程，rimeLock 保护）：只有「造词模式」才写，正常打字一律不写
            // —— 满足「不自动调频 / 不自动记录自造词」。C++ 侧固定写入共享 zc 词库。
            if (isT9 && t9PhraseBuild) {
                if (fullCommitText.isNotEmpty() && fullCommitPinyin.isNotEmpty()) {
                    val ok = service.rimeEngine.t9Memorize(fullCommitText, fullCommitPinyin)
                    FileLogger.i(
                        XimeInputMethodService.TAG,
                        "T9 phrase build memorize: text='$fullCommitText' pinyin='$fullCommitPinyin' " +
                            "partials=$partialCountForLog rawCandPinyin='${rawCandidatePinyin ?: ""}' " +
                            "fallback='${fallbackTailPinyin ?: ""}' ok=$ok"
                    )
                } else {
                    FileLogger.w(
                        XimeInputMethodService.TAG,
                        "T9 phrase build skipped (empty): text='$fullCommitText' pinyin='$fullCommitPinyin' " +
                            "partials=$partialCountForLog preedit='${snapshotState.preeditText}'"
                    )
                }
            }
            // 一次造词只对一个上屏结果负责：本次 full commit 后关闭造词模式。
            if (isT9) setT9PhraseBuild(false)
            // T9 跳过了 service.rimeEngine.commit()，需显式清除 RIME composition，
            // 防止残留状态影响后续输入（在 service.keyProcessingDispatcher 上执行）。
            if (isT9) service.rimeEngine.clearComposition()
        } else {
            withContext(Dispatchers.Main) {
                if (isT9) {
                    // partial commit：累积候选文本与拼音，供合并显示与 full commit 调频拼接。
                    service.t9PartialSegments.add(T9PartialSegment(selectedCandidate, candidatePinyin ?: ""))
                    // 保留状态字段，供 UI 层感知右侧选词事件
                    service.uiState.value = service.uiState.value.copy(
                        t9RightCandidateSelectedCount = service.uiState.value.t9RightCandidateSelectedCount + 1,
                        t9SelectedCandidatePinyin = candidatePinyin ?: ""
                    )
                    // RIME composition 未被 selectCandidate 修改（已跳过），
                    // 直接发送剩余数字到 RIME 重建 composition。
                    // 候选栏由 forceSendToRime 异步 post 刷新；此处不可同步调 updateUI，
                    // 否则与 refreshOnBackground 竞争 rimeLock，空数据覆盖候选栏。
                    service.keyboardCallbacks?.onT9ForceSendToRime?.invoke()
                } else {
                    // 非 T9 非 full commit（确认段未覆盖全部输入）：选词动作已结束
                    // 编辑会话，复位编码编辑态（displayCaretOffset 亦会失同步自愈兜底）
                    service.editingCaretPos = -1
                    service.editingCaretInput = ""
                    service.updateUI()
                }
            }
        }
    }

    /**
     * 插件候选直接上屏（所见即所得）：不经引擎 select/commit。
     * 先上屏并清空候选状态（与 enter 提交分支同序），再清引擎组合态。
     */
    private suspend fun commitPluginCandidate(text: String) {
        withContext(Dispatchers.Main) {
            service.commitText(text)
            service.candidateState.value = service.candidateState.value.copy(
                inputText = "",
                preeditText = "",
                candidates = emptyList(),
                candidateComments = emptyList(),
                associationCandidates = emptyList(),
                pendingEnglishText = "",
                isComposing = false,
                isShowingRecentClipboard = false,
                hasNextPage = false,
                hasPrevPage = false,
                candidateActions = emptyList(),
                expandedCandidates = emptyList(),
                expandedActions = emptyList(),
                isRightCommitDisplay = false,
                isCalculatorCandidates = false,
            )
            // T9：清 partial 累积与左栏状态（与引擎候选 full commit 同款清理，
            // 防残留 partial 混入下一轮 preedit / 左侧面板残留）
            service.t9PartialSegments.clear()
            service.uiState.value = service.uiState.value.copy(
                t9ResetSignal = service.uiState.value.t9ResetSignal + 1,
                t9RightCandidateSelectedCount = 0,
                t9SelectedCandidatePinyin = ""
            )
        }
        service.rimeEngine.clearComposition()
    }
    
    /**
     * 输入态判定（clear_all 与 undo_clear 共用）。
     *
     * 输入态 = 存在未上屏内容：RIME 组合（candidateState 派生字段）或英文输入
     *（pendingEnglishText 非空——英文按键不经 RIME，故 inputText/preeditText/isComposing 恒空，
     * 漏判会让 clear_all 把 composing 区文本与 pendingEnglishText 重复拼接）
     * 或 T9 partial 累积。
     * 不能用 RIME getInput()——tryLocked 锁竞争时静默返回空，会误判空闲态。
     */
    private fun hasInputState(candState: CandidateState): Boolean =
        candState.isComposing ||
            candState.inputText.isNotEmpty() ||
            candState.preeditText.isNotEmpty() ||
            candState.pendingEnglishText.isNotEmpty() ||
            service.t9PartialSegments.isNotEmpty()

    /**
     * 清空输入态（预编辑/候选/联想/partial 累积/计算器），不动已上屏文本。
     * 供 clear_composition 与 clear_all 输入态分支共用。
     *
     * 显式清 preeditText（与提交路径"残留根治"一致），不依赖 updateUI 自愈；
     * 输入框模式清 composing 区；T9 方案重置左侧候选区（其他键盘无左栏，跳过）。
     */
    private suspend fun clearInputStateForKeys(clearCalculator: Boolean = true) {
        if (clearCalculator) {
            service.calculatorEngine.clear()
            updateCalculatorCandidates()
        }
        // 清空输入 = 放弃本次造词（否则标记会残留到下一轮，误把普通上屏的词写进词库）
        setT9PhraseBuild(false)
        service.t9PartialSegments.clear()
        service.rimeEngine.clearComposition()
        service.candidateState.value = service.candidateState.value.copy(
            candidates = emptyList(),
            candidateComments = emptyList(),
            associationCandidates = emptyList(),
            pendingEnglishText = "",
            inputText = "",
            preeditText = "",
            isComposing = false,
            isShowingRecentClipboard = false,
            candidateActions = emptyList(),
            expandedCandidates = emptyList(),
            expandedActions = emptyList(),
            isRightCommitDisplay = false,
            isCalculatorCandidates = false,
        )
        if (SettingsPreferences.getInputTextLocation(service) ==
            SettingsPreferences.INPUT_TEXT_INPUT_BOX
        ) {
            withContext(Dispatchers.Main) { service.endComposingInputBox() }
        }
        if (isT9Schema(service.uiState.value.currentSchemaId)) {
            service.uiState.value = service.uiState.value.copy(
                t9ResetSignal = service.uiState.value.t9ResetSignal + 1,
                t9RightCandidateSelectedCount = 0,
                t9SelectedCandidatePinyin = ""
            )
        }
    }

    /**
     * 更新计算器候选栏显示
     * 显示两个候选：
     * - index 0: 计算结果（如 "2"），点击直接替换为结果
     * - index 1: 带公式的结果（如 "1+1=2"），点击显示公式和结果
     */
    internal fun updateCalculatorCandidates() {
        val candidate = service.calculatorEngine.getCandidate()
        val result = service.calculatorEngine.getResult()
        service.candidateState.value = if (candidate != null && result.isNotEmpty()) {
            service.candidateState.value.copy(
                candidates = listOf(result, candidate),
                candidateComments = emptyList(),
                isCalculatorCandidates = true,
            )
        } else {
            // 如果计算器之前有显示但现在已清除，也要清空候选栏
            if (service.candidateState.value.candidates.isNotEmpty() && !service.calculatorEngine.isActive()) {
                service.candidateState.value.copy(
                    candidates = emptyList(),
                    candidateComments = emptyList(),
                    isCalculatorCandidates = false,
                )
            } else if (service.candidateState.value.isCalculatorCandidates) {
                service.candidateState.value.copy(isCalculatorCandidates = false)
            } else {
                service.candidateState.value
            }
        }
    }

    internal fun selectCandidate(index: Int) {
        service.composeViewRef?.let { service.feedbackManager.performKeyPressEffect(view = it) }

        // 包裹待选：候选栏此刻显示的是符号对，点选即包裹上屏（不走引擎选词）
        if (isPairWrapActive) {
            selectPairWrap(index)
            return
        }

        // 计算器模式（仅在数字/常用符号键盘下生效，防止状态残留导致其他键盘候选词点击异常）
        val layoutState = service.keyboardViewModel.keyboardState.value
        val isCalculatorKeyboard = layoutState is com.kingzcheung.xime.ui.keyboard.KeyboardLayoutState.Number
                || layoutState is com.kingzcheung.xime.ui.keyboard.KeyboardLayoutState.CommonSymbol
        if (service.calculatorEngine.isActive() && isCalculatorKeyboard) {
            val result = service.calculatorEngine.getResult()
            val expression = service.calculatorEngine.getExpression()
            val formulaResult = service.calculatorEngine.getFormulaResult()
            if (result.isNotEmpty() && expression.isNotEmpty()) {
                val textToCommit: String
                // index 0: 纯结果（如 "2"）
                // index 1: 公式结果（如 "1+1=2"）
                textToCommit = when (index) {
                    0 -> result
                    1 -> formulaResult
                    else -> ""
                }
                if (textToCommit.isNotEmpty()) {
                    service.calculatorEngine.clear()
                    service.serviceScope.launch(Dispatchers.Main) {
                        val ic = service.currentInputConnection
                        if (ic != null) {
                            // 删除表达式 + 提交结果：净光标位移 = 结果长度 - 表达式长度
                            service.noteSelfWriteCaretDelta(textToCommit.length - expression.length)
                            // 删除输入框中已键入的表达式
                            ic.deleteSurroundingText(expression.length, 0)
                            // 提交选中的文本
                            ic.commitText(textToCommit, textToCommit.length)
                        }
                        service.candidateState.value = CandidateState()
                    }
                }
            }
            return
        }
        
        if (service.candidateState.value.isShowingRecentClipboard && index >= 0 && index < service.recentClipboardItemsState.value.size) {
            // 文本与图片共用同一候选索引空间：图片走"commitContent 直插 → 失败落系统剪贴板"链路
            val item = service.recentClipboardItemsState.value[index]
            if (item.isImage) {
                service.textCommit.selectClipboardImage(item)
            } else {
                service.textCommit.selectClipboardItem(item.text)
            }
            service.candidateState.value = service.candidateState.value.copy(
                isShowingRecentClipboard = false,
                candidates = emptyList(),
                candidateComments = emptyList()
            )
        } else {
            // 入队前快照当前 CandidateState：调用线程读到的 displayCandidates 正是用户点击
            // 那一帧 UI 渲染的同一份列表，防止异步执行前编码刷新导致显示索引错位。
            val snapshot = service.candidateState.value
            postRimeJob {
                selectCandidateAsync(index, snapshot)
            }
        }
    }

    /**
     * 候选序号动作：选第 [index] 个候选（0 起），该序号不存在时退化为空格键语义。
     *
     * 判定与选择都在按键任务内按 keyJobs 顺序执行——前面按键（如刚敲的字母）的候选
     * 若还没回填，直接在主线程判定会误判成「没有候选」而退化成空格。
     */
    internal fun selectCandidateOrSpace(index: Int) {
        postRimeJob {
            val state = service.candidateState.value
            val hasComposing = state.isComposing || state.inputText.isNotEmpty()
            if (candidateIndexForSelection(index, hasComposing, state.displayCandidates.size) != null) {
                selectCandidateAsync(index, state)
            } else {
                // 候选不足：等同按空格键（组合态提交首候选 / 空闲态上屏空格）
                handleKeyPress("space", false)
            }
        }
    }

    /**
     * 长按候选删除自造词（键盘无关，T9/全键盘通用）。
     * 显示索引经 CandidateState.resolveDisplayCandidate 映射回引擎索引：
     * - 跨页全量源（单字模式 / 展开态）→ deleteCandidateByGlobalIndex(engineIndex)
     * - 当前页源 → deleteCandidateOnCurrentPage(engineIndex)
     * - 插件候选（engineIndex < 0）→ 只读建议，直接跳过
     */
    internal fun deleteCandidate(displayIndex: Int) {
        val snapshot = service.candidateState.value
        postRimeJob {
            val resolved = snapshot.resolveDisplayCandidate(displayIndex) ?: return@postRimeJob
            if (resolved.text.isEmpty()) return@postRimeJob
            if (resolved.isPluginCandidate) {
                FileLogger.i(
                    XimeInputMethodService.TAG,
                    "DeleteCandidate: skip external candidate '${resolved.text}' display=$displayIndex"
                )
                return@postRimeJob
            }
            val ok = if (resolved.fromGlobal) {
                service.rimeEngine.deleteCandidateByGlobalIndex(resolved.engineIndex)
            } else {
                val engineIndex = if (snapshot.candidateActions.isNotEmpty() && resolved.engineIndex >= 0) {
                    resolved.engineIndex
                } else {
                    resolveRimeCandidateIndex(
                        displayIndex,
                        resolved.text,
                        service.rimeEngine.getCandidates().toList()
                    )
                }
                service.rimeEngine.deleteCandidateOnCurrentPage(engineIndex)
            }
            FileLogger.i(
                XimeInputMethodService.TAG,
                "DeleteCandidate: text='${resolved.text}' display=$displayIndex engine=${resolved.engineIndex} global=${resolved.fromGlobal} ok=$ok"
            )
            if (ok) {
                withContext(Dispatchers.Main) {
                    service.updateUI()
                }
            }
        }
    }
    
    internal fun pageDown() {
        postRimeJob {
            service.rimeEngine.pageDown()
            withContext(Dispatchers.Main) {
                service.updateUI()
            }
        }
    }
    
    internal fun pageUp() {
        postRimeJob {
            service.rimeEngine.pageUp()
            withContext(Dispatchers.Main) {
                service.updateUI()
            }
        }
    }

    /**
     * 候选展开页点选：按跨页全局索引选词（[globalIndex] 即 [CandidateState.expandedCandidates] 原索引）。
     * 与候选栏点选共用 [commitResolvedCandidate]，保证 T9 / 非 T9 / 插件候选上屏口径一致。
     */
    internal fun selectCandidateGlobal(globalIndex: Int) {
        // 点选震动反馈与候选栏同源（performKeyPressEffect），保证手感一致
        service.composeViewRef?.let { service.feedbackManager.performKeyPressEffect(view = it) }
        // 入队前先按全局索引取全量候选：调用线程读到的 expandedCandidates 正是
        // UI 渲染的同一份列表；入队后再取可能被编码刷新清空/重建而扑空
        val state = service.candidateState.value
        val expandedCandidate = state.expandedCandidates.getOrNull(globalIndex) ?: return
        val action = state.expandedActions.getOrNull(globalIndex)
        val engineIndex = action?.engineIndex ?: globalIndex
        val pluginText = if (action != null && action.isPluginCandidate) {
            action.commitText.ifEmpty { expandedCandidate.text }
        } else {
            null
        }
        val resolved = ResolvedDisplayCandidate(
            text = expandedCandidate.text,
            comment = expandedCandidate.comment,
            engineIndex = engineIndex,
            fromGlobal = true,
            pluginCommitText = pluginText,
        )
        postRimeJob {
            commitResolvedCandidate(resolved, state)
        }
    }

    /** 候选展开页长按删除自造词：按跨页全局索引删除，删除后重拉全量候选 */
    internal fun deleteCandidateGlobal(globalIndex: Int) {
        postRimeJob {
            val state = service.candidateState.value
            // 外部候选（智能纠错）：非实时会话词条，禁止按全局索引删除
            val action = state.expandedActions.getOrNull(globalIndex)
            if (action != null && action.isPluginCandidate) {
                FileLogger.i("ImeKeyRouter", "deleteCandidateGlobal: skip external index=$globalIndex")
                return@postRimeJob
            }
            val text = state.expandedCandidates.getOrNull(globalIndex)?.text
            if (text.isNullOrEmpty()) return@postRimeJob
            val ok = service.rimeEngine.deleteCandidateByGlobalIndex(globalIndex)
            FileLogger.i(
                "ImeKeyRouter",
                "deleteCandidateGlobal: text='$text' index=$globalIndex ok=$ok"
            )
            if (!ok) return@postRimeJob
            withContext(Dispatchers.Main) {
                service.updateUI()
            }
        }
    }

    // ── 候选长按手动排序（对接方案里的 super_sequence） ──

    /**
     * 候选栏长按排序：先把目标候选设为高亮候选，再按方案配置派发
     * super_sequence 的快捷键（默认 Pin=Ctrl+p / Up=Ctrl+j / Down=Ctrl+k）。
     *
     * 不自己改词条权重或排序库：super_sequence 只处理「高亮候选」，
     * 它自己把结果写进方案的排序 userdb，所以必须由 lua 侧落地，
     * 这样与桌面端快捷键完全等价（含后续被挤动的候选位置修正）。
     */
    internal fun sortCandidate(displayIndex: Int, action: CandidateSortAction) {
        val snapshot = service.candidateState.value
        postRimeJob {
            val resolved = snapshot.resolveDisplayCandidate(displayIndex) ?: return@postRimeJob
            if (resolved.text.isEmpty()) return@postRimeJob
            if (resolved.isPluginCandidate) {
                FileLogger.i(
                    XimeInputMethodService.TAG,
                    "SortCandidate: skip external candidate '${resolved.text}' display=$displayIndex"
                )
                return@postRimeJob
            }
            val engineIndex = if (resolved.fromGlobal || (snapshot.candidateActions.isNotEmpty() && resolved.engineIndex >= 0)) {
                resolved.engineIndex
            } else {
                resolveRimeCandidateIndex(displayIndex, resolved.text, service.rimeEngine.getCandidates().toList())
            }
            applySequenceSort(engineIndex, global = resolved.fromGlobal, action, resolved.text)
            withContext(Dispatchers.Main) {
                service.updateUI()
            }
        }
    }

    /** 候选展开页长按排序：按跨页全局索引高亮，排序语义与候选栏一致。 */
    internal fun sortCandidateGlobal(globalIndex: Int, action: CandidateSortAction) {
        postRimeJob {
            val state = service.candidateState.value
            val text = state.expandedCandidates.getOrNull(globalIndex)?.text
            if (text.isNullOrEmpty()) return@postRimeJob
            val meta = state.expandedActions.getOrNull(globalIndex)
            if (meta != null && meta.isPluginCandidate) {
                FileLogger.i(
                    XimeInputMethodService.TAG,
                    "SortCandidateGlobal: skip external candidate index=$globalIndex"
                )
                return@postRimeJob
            }
            applySequenceSort(globalIndex, global = true, action, text)
            withContext(Dispatchers.Main) {
                service.updateUI()
            }
        }
    }

    private fun applySequenceSort(
        index: Int,
        global: Boolean,
        action: CandidateSortAction,
        text: String,
    ) {
        val engine = service.rimeEngine
        val schema = engine.getCurrentSchema()
        val key = when (action) {
            CandidateSortAction.PIN -> engine.getSchemaString(schema, "super_sequence/pin")
            CandidateSortAction.UP -> engine.getSchemaString(schema, "super_sequence/up")
            CandidateSortAction.DOWN -> engine.getSchemaString(schema, "super_sequence/down")
        }
        val fallback = when (action) {
            CandidateSortAction.PIN -> 'p'
            CandidateSortAction.UP -> 'j'
            CandidateSortAction.DOWN -> 'k'
        }
        val (keycode, mask) = parseSequenceKey(key, fallback)
        // 顺序不能反：super_sequence 只作用于高亮候选。
        val highlighted = if (global) engine.highlightCandidate(index)
        else engine.highlightCandidateOnCurrentPage(index)
        val handled = engine.processKey(keycode, mask)
        FileLogger.i(
            XimeInputMethodService.TAG,
            "SortCandidate: action=$action text='$text' index=$index global=$global " +
                "key=${key ?: "(default)"} highlighted=$highlighted handled=$handled"
        )
    }

    /**
     * 以词定字：把全角【】翻译成方案 `super_processor/select_character` 约定的按键。
     *
     * RIME 引擎只认 0x20–0x7E 的键码（Punctuator 与各处理器都按 keycode 匹配，
     * 全角字符没有对应键码可送），所以自定义手势 send_rime 打【】原本必然落进
     * 「非 ASCII 直接上屏」分支——即使处于组合态，也只是把【插进输入框，
     * 方案侧的以词定字永远收不到这个键。
     *
     * 这里在「中文 + 组合态」下读方案配置（万象默认 `select_character: "[,]"`），
     * 把【】换成首字/尾字键送引擎，由 lua 完成「取高亮候选首字/尾字上屏」。
     * 方案未配置以词定字（缺省 / 空 / false）时返回 null，按键行为与改动前一致。
     */
    private fun resolveSelectCharacterKey(
        key: String,
        schemaId: String,
        composing: Boolean,
        asciiMode: Boolean,
    ): Char? {
        val slot = when (key) {
            "【" -> 0
            "】" -> 1
            else -> return null
        }
        if (asciiMode || !composing) return null
        val config = service.rimeEngine
            .getSchemaString(schemaId, "super_processor/select_character")
            ?.trim()
            .orEmpty()
        if (config.isEmpty() || config.equals("false", ignoreCase = true)) return null
        val parts = config.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val token = when {
            parts.size >= 2 -> parts[slot]
            // 兜底兼容旧的 "[]" 无逗号写法
            config.length == 2 -> config[slot].toString()
            else -> return null
        }
        return asciiKeyChar(token)
    }

    /** 解析方案里写的键名或字符（`[` / `bracketleft`）为可送引擎的单个 ASCII 键码字符。 */
    private fun asciiKeyChar(token: String): Char? {
        if (token.length == 1) {
            val c = token[0]
            return if (c.code in 0x21..0x7E) c else null
        }
        return when (token.lowercase()) {
            "bracketleft" -> '['
            "bracketright" -> ']'
            "semicolon" -> ';'
            "apostrophe", "quote" -> '\''
            "comma" -> ','
            "period" -> '.'
            "slash" -> '/'
            "backslash" -> '\\'
            "grave" -> '`'
            "minus" -> '-'
            "equal" -> '='
            else -> null
        }
    }

    /**
     * 解析方案里的 super_sequence 键位写法（rime KeyEvent.repr 形式，如 `Control+j`）
     * 为 librime 的 (keysym, modifier mask)。缺省/无法解析时回落到默认 Ctrl+字母。
     */
    private fun parseSequenceKey(expr: String?, fallbackChar: Char): Pair<Int, Int> {
        val default = fallbackChar.code to RIME_CONTROL_MASK
        val text = expr?.trim().orEmpty()
        if (text.isEmpty()) return default
        val parts = text.split("+").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return default
        var mask = 0
        for (i in 0 until parts.size - 1) {
            when (parts[i].lowercase()) {
                "control", "ctrl" -> mask = mask or RIME_CONTROL_MASK
                "shift" -> mask = mask or RIME_SHIFT_MASK
                "alt", "mod1" -> mask = mask or RIME_ALT_MASK
                "super", "mod4", "meta" -> mask = mask or RIME_SUPER_MASK
                "lock", "caps" -> mask = mask or RIME_LOCK_MASK
            }
        }
        val keyName = parts.last()
        val keycode = if (keyName.length == 1) {
            keyName[0].code
        } else {
            when (keyName.lowercase()) {
                "space" -> 0x20
                "return", "enter" -> 0xFF0D
                "tab" -> 0xFF09
                "escape" -> 0xFF1B
                "backspace" -> 0xFF08
                else -> fallbackChar.code
            }
        }
        return keycode to mask
    }

}

/**
 * 候选序号动作解算：序号 [index]（0 起）落在 [candidateCount] 内且处于组合态时返回该索引，
 * 否则返回 null —— 调用方据此退化为空格键语义。
 */
internal fun candidateIndexForSelection(index: Int, isComposing: Boolean, candidateCount: Int): Int? =
    index.takeIf { isComposing && it in 0 until candidateCount }