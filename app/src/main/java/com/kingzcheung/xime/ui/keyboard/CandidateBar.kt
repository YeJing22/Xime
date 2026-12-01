package com.kingzcheung.xime.ui.keyboard

import com.kingzcheung.xime.i18n.tr

import com.kingzcheung.xime.service.PredictionManager
import android.annotation.SuppressLint
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.twotone.Image
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.kingzcheung.xime.R
import kotlin.math.roundToInt
import com.kingzcheung.xime.clipboard.ClipboardItem
import com.kingzcheung.xime.keyboard.KeyboardPage
import com.kingzcheung.xime.keyboard.OverlayRoute
import com.kingzcheung.xime.keyboard.PanelType
import com.kingzcheung.xime.keyboard.ToolbarAction
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.speech.RecognitionState
import com.kingzcheung.xime.ui.CLIPBOARD_CHIP_MAX_PX
import com.kingzcheung.xime.ui.rememberClipboardImageRequest
import java.io.File

@Immutable
data class CandidateBarVisuals(
    val backgroundColor: Color,
    val textColor: Color,
    val dividerColor: Color,
    val accentColor: Color = Color(0xFF1A73E8),
    val selectedTextColor: Color = Color(0xFF1A73E8),
    /** 选中候选的背景色；Unspecified 时按强调色 20% 透明派生。 */
    val selectedBackgroundColor: Color = Color.Unspecified,
    val isDarkTheme: Boolean = false,
    /** 按键底色：深色下圆形图标按钮与按键同材质（半透明白叠在键盘背景上）。 */
    val keyBgColor: Color = Color.Unspecified,
)

data class CandidateBarCallbacks(
    val onCandidateSelect: (Int) -> Unit,
    val onLogoClick: (() -> Unit)? = null,
    val onBack: (() -> Unit)? = null,
    val onHideKeyboard: (() -> Unit)? = null,
    val onShowMoreCandidates: (() -> Unit)? = null,
    val onClearAssociation: (() -> Unit)? = null,
    val onInputTextClick: (() -> Unit)? = null,
    val onAssociationSelect: ((Int) -> Unit)? = null,
    // 长按候选：抛事件给宿主（键盘视图内弹确认覆盖层，不弹独立窗口——
    // 焦点型弹窗会抢焦点导致 IME 被系统收起）。
    val onCandidateLongPress: ((Int) -> Unit)? = null,
    /** 常驻语音：点按候选栏的频谱区域结束识别（与轻触空格同一条结束路径）。 */
    val onVoiceStop: (() -> Unit)? = null,
    /**
     * 编码气泡可点区域变化（窗口坐标；null = 不可点，恢复原触摸区）。
     * 气泡画在候选栏顶边之外，服务层据此把这块矩形并进 IME 窗口触摸区。
     */
    val onPreeditTapArea: ((PreeditTapArea?) -> Unit)? = null,
)

@Composable
fun CandidateBar(
    state: CandidateBarState,
    page: KeyboardPage = KeyboardPage.Main(com.kingzcheung.xime.keyboard.MainType.FULL),
    candidatePageExpanded: Boolean = false,
    toolbarActions: List<ToolbarAction> = emptyList(),
    visuals: CandidateBarVisuals,
    callbacks: CandidateBarCallbacks,
    inlineSuggestions: List<*> = listOf<Any>(),
    @SuppressLint("ModifierParameter") modifier: Modifier = Modifier,
    isFloatingMode: Boolean = false,
    isVoiceSticky: Boolean = false,
    voiceAmplitude: Float = 0f,
    voiceSpectrum: FloatArray = FloatArray(16),
    voiceRecognitionState: RecognitionState = RecognitionState.IDLE,
    voicePluginName: String = "",
    /** 剪贴板图片候选 → 本地文件（null 时渲染占位图标）。 */
    clipboardImageFileOf: ((ClipboardItem) -> File?)? = null,
    /** 九键 26 键拼音编辑态快照（含已选词块、紧凑编辑串、光标与词块高亮）。 */
    t9CodeEditState: com.kingzcheung.xime.rime.T9CodeEditState = com.kingzcheung.xime.rime.T9CodeEditState.INACTIVE,
    /** 编码气泡是否可点（点击进入编辑态）。false 时不上报可点区域，触摸行为不变。 */
    preeditTappable: Boolean = false,
    /**
     * 无编码时借用顶部气泡显示的常驻状态文案（当前只有九键造词模式用：`〔造词中〕`）。
     *
     * 为什么放气泡：九键造词开关只能用手势切，而 Toast 在 QQ/微信里会被输入法窗口盖住
     * ——用户滑完看到的是"毫无反应"，据此误判功能没生效（2026-10-25 实测）。
     * 只在**没有真实编码**时替换：有编码时气泡显示拼音，加前缀会破坏
     * `codeIndexToPreeditCharIndex` 的字符→编码位映射（点进编码改拼音会错位）。
     */
    phraseBuildHint: String = "",
) {
    val configuration = LocalConfiguration.current
    val isLandscape = !isFloatingMode && configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    // 统一 8dp 靠边；横屏挖孔/导航栏的物理避让由服务层内容容器的边衬区 padding 统一处理，
    // 不再叠加手机横屏专用的 50dp 缩进
    val horizontalPadding = 8.dp
    val context = LocalContext.current

    // 圆形图标按钮底色（logo / 返回 / 收起）：深色下与按键同材质——按键就是半透明白叠在
    // 键盘背景上；若仍用 surface 与 primary 混色，surface 在深色下只有 6% 亮度，混出的圆底
    // 与键盘背景几乎同色，圆底等于不存在。亮色下按键是纯白，图标按钮改用混合色更耐看。
    // 统一限制最大不透明度：图片/渐变/彩色键盘背景下不形成实心圆，透出背景更自然。
    val iconButtonBase = if (visuals.isDarkTheme && visuals.keyBgColor != Color.Unspecified) {
        visuals.keyBgColor
    } else {
        androidx.compose.ui.graphics.lerp(
            MaterialTheme.colorScheme.surface,
            MaterialTheme.colorScheme.primary,
            0.15f
        )
    }
    val iconButtonContainer = iconButtonBase.copy(
        alpha = iconButtonBase.alpha.coerceAtMost(0.5f)
    )
    val iconButtonTint = MaterialTheme.colorScheme.onSurfaceVariant
    val showComments = SettingsPreferences.showCandidateComments(context)
    val inputTextLocation = SettingsPreferences.getInputTextLocation(context)
    val showInputBoxStyle = inputTextLocation == SettingsPreferences.INPUT_TEXT_INPUT_BOX
    val candidateTextSize = SettingsPreferences.getCandidateTextSize(context)
    val candidateCellWidthPercent = SettingsPreferences.getCandidateCellWidthPercent(context)
    val candidateFontFamily = AppFonts.candidateFontFamily
    val commentFontFamily = AppFonts.commentFontFamily

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val itemPaddingPx = with(density) { 8.dp.toPx() }
    val spacingPx = with(density) { 4.dp.toPx() }

    val screenWidthPx = with(density) { LocalConfiguration.current.screenWidthDp.dp.toPx() }
    val candidateCellWidthPx = screenWidthPx * candidateCellWidthPercent / 100f
    val candidateCellWidthDp = with(density) { candidateCellWidthPx.toDp() }
    val rowPaddingPx = with(density) { 16.dp.toPx() }
    val rightSidePx = with(density) {
        val moreBtn = if (callbacks.onShowMoreCandidates != null) 38.dp.toPx() else 0f
        val clearBtn = if (callbacks.onClearAssociation != null) 38.dp.toPx() else 0f
        val hideBtn = if (callbacks.onHideKeyboard != null) 28.dp.toPx() else 0f
        rowPaddingPx + maxOf(moreBtn, clearBtn) + hideBtn + 8.dp.toPx()
    }

    // 候选行滚动状态：需在 state 分支前声明——ChineseCandidates 的 hasAnyMore
    // 叠加 canScrollForward 判断（见分支内注释）
    val candidateListState = rememberLazyListState()

    val displayCandidates: List<String>
    val displayAssociation: List<String>
    val displayComments: List<String>
    /** 与 [displayCandidates] 等长：图片候选条目（非图片位为 null）。 */
    val displayImages: List<ClipboardItem?>
    val hasAnyMore: Boolean
    val showInputTextRow: Boolean
    val showLeftIcon: Boolean

    when (val s = state) {
        is CandidateBarState.Idle -> {
            displayCandidates = emptyList()
            displayAssociation = emptyList()
            displayComments = emptyList()
            displayImages = emptyList()
            hasAnyMore = false
            showLeftIcon = true
        }
        is CandidateBarState.ChineseCandidates -> {
            // 不截断：普通态为引擎当前页，单字/展开态为全量列表，LazyRow 按需虚拟化渲染，
            // 保证单字模式下候选栏单字数量与展开页严格一致。
            displayCandidates = s.candidates
            displayComments = s.comments
            displayImages = emptyList()

            hasAnyMore = s.hasMore || candidateListState.canScrollForward
            showLeftIcon = false
            displayAssociation = remember(s.associationCandidates, s.candidates, s.inputText, textMeasurer) {
                if (s.associationCandidates.isEmpty()) {
                    emptyList()
                } else if (s.candidates.isEmpty()) {
                    s.associationCandidates.take(PredictionManager.MAX_ASSOCIATION_COUNT)
                } else {
                    val measureText = { text: String ->
                        textMeasurer.measure(
                            text = AnnotatedString(text),
                            style = TextStyle(fontSize = candidateTextSize.sp)
                        ).size.width.toFloat()
                    }
                    val leftPx = with(density) { rowPaddingPx + 32.dp.toPx() }
                    val rowWidthPx = screenWidthPx - leftPx - rightSidePx
                    val dividerWidthPx = with(density) { 9.dp.toPx() }
                    val maxRegularPx = rowWidthPx - dividerWidthPx
                    var regularWidthPx = 0f
                    for (c in s.candidates) {
                        regularWidthPx += measureText(c) + itemPaddingPx
                        if (regularWidthPx >= maxRegularPx) break
                    }
                    val availablePx = maxRegularPx - regularWidthPx
                    if (availablePx <= 0f) {
                        emptyList()
                    } else {
                        var used = 0f
                        val result = mutableListOf<String>()
                        for (c in s.associationCandidates) {
                            val w =
                                measureText(c) + itemPaddingPx + (if (result.isEmpty()) 0f else spacingPx)
                            if (used + w <= availablePx) {
                                used += w
                                result.add(c)
                            } else break
                        }
                        result
                    }
                }
            }
        }
        is CandidateBarState.AssociationOnly -> {
            displayCandidates = emptyList()
            displayAssociation = s.candidates.take(PredictionManager.MAX_ASSOCIATION_COUNT)
            hasAnyMore = s.hasMore
            showLeftIcon = false
            displayComments = s.comments
            displayImages = emptyList()
        }
        is CandidateBarState.EnglishCandidates -> {
            displayCandidates = s.candidates.take(20)
            displayComments = s.comments
            displayAssociation = emptyList()
            hasAnyMore = false
            showLeftIcon = false
            displayImages = emptyList()
        }
        is CandidateBarState.ClipboardDisplay -> {
            // images 与 candidates 由服务层按同一列表同序构造，take 必须同源同步，否则索引错位
            displayCandidates = s.candidates.take(20)
            displayImages = s.images.take(20)
            displayComments = emptyList()
            displayAssociation = emptyList()
            hasAnyMore = false
            showLeftIcon = true
        }
        is CandidateBarState.Calculator -> {
            displayCandidates = s.candidates.take(20)
            displayComments = s.comments
            displayAssociation = emptyList()
            hasAnyMore = false
            showLeftIcon = false
            displayImages = emptyList()
        }
    }
    showInputTextRow = when (page) {
        is KeyboardPage.Overlay -> page.route !is OverlayRoute.Clipboard
        else -> true
    }

    LaunchedEffect(displayCandidates) {
        candidateListState.scrollToItem(0)
    }

    // 编码气泡：候选栏内计算编码文本后回写此状态，供 Column 的 drawBehind 读取绘制。
    // drawBehind 在下一帧读取最新值，无需同步；初始值取自当前 state 保证首帧即显示。
    var preeditBubbleText by remember(state, t9CodeEditState) {
        mutableStateOf(
            if (t9CodeEditState.active) {
                t9CodeEditState.displayText
            } else {
                (state as? CandidateBarState.ChineseCandidates)?.preeditText
                    ?: (state as? CandidateBarState.ChineseCandidates)?.inputText ?: ""
            }
        )
    }
    var preeditBubbleCaret by remember(state) {
        mutableStateOf((state as? CandidateBarState.ChineseCandidates)?.preeditCaretPos ?: -1)
    }
    val showPreeditBubble = showInputTextRow && preeditBubbleText.isNotEmpty() && !showInputBoxStyle
    // 气泡可点（九键「点进编码改拼音串」）：文本画笔同时用于绘制与命中测宽，
    // 必须是同一实例——字号/度量不一致会让竖线与落点错位。
    val preeditBubblePaint = remember(visuals.textColor, density) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = with(density) { PREEDIT_BASE_TEXT_SP.sp.toPx() }
            color = visuals.textColor.copy(alpha = 0.9f).toArgb()
        }
    }
    val bubbleTappable = (preeditTappable || t9CodeEditState.active) && showPreeditBubble
    // 气泡画在候选栏顶边之外（负坐标），窗口坐标 = 本节点窗口位置 + 气泡相对偏移
    var bubbleNodeOrigin by remember { mutableStateOf(Offset.Zero) }
    var bubbleNodeSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val bubbleCaretOffset = if (t9CodeEditState.active) {
        t9CodeEditState.displayCaretIndex
    } else {
        preeditBubbleCaret
    }
    val isCodeEditing = t9CodeEditState.active ||
        (((state as? CandidateBarState.ChineseCandidates)?.preeditCaretPos) ?: -1) >= 0
    val bubbleScale by animateFloatAsState(
        targetValue = if (isCodeEditing) PREEDIT_EDIT_SCALE else 1f,
        animationSpec = tween(durationMillis = 170),
        label = "preeditBubbleScale",
    )
    // 命中区按**目标**倍数算（动画途中不重报：重报要触发一次布局，逐帧重报必卡）。
    // 动画只改画面，不动命中，所以弹开途中点第二下也能落准。
    val hitAreaScale = if (isCodeEditing) PREEDIT_EDIT_SCALE else 1f

    // 可点区域上报：气泡落在 IME 窗口的不可触摸区（应用区域），必须把这块矩形
    // 并进窗口触摸区，点击才会回到输入法。不可点时上报 null（恢复原触摸区）。
    DisposableEffect(Unit) {
        onDispose { callbacks.onPreeditTapArea?.invoke(null) }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            // 我方（0d96a3d5「高度随字号」）：栏高跟随候选字号，而非官方的固定
            // IconButtonRowHeight(44dp) —— 大字号时固定高度会把候选字挤扁。
            // 官方 3.4.1 把 44.dp 抽成 IconButtonRowHeight 常量用于候选栏/菜单栏对齐，
            // 此处保留我方动态高度，语义上仍是"随字号放大的 44dp"。
            .height((candidateTextSize + 25).dp)
            .onGloballyPositioned { coords ->
                bubbleNodeOrigin = coords.positionInWindow()
                bubbleNodeSize = coords.size
            }
            .drawPreeditBubble(
                text = preeditBubbleText,
                caretOffset = bubbleCaretOffset,
                enabled = showPreeditBubble,
                bubbleColor = visuals.backgroundColor,
                textColor = visuals.textColor,
                accentColor = visuals.accentColor,
                textPaint = preeditBubblePaint,
                scale = bubbleScale,
                emphasized = isCodeEditing,
                fullWidthWithReturn = t9CodeEditState.active,
                highlightRange = t9CodeEditState.selectedPartialCharRange,
                lockedPrefixLength = if (t9CodeEditState.active) t9CodeEditState.partialCharLength else 0,
            )
            .background(visuals.backgroundColor)
            .padding(horizontal = horizontalPadding),
        verticalArrangement = Arrangement.Center
    ) {
        LaunchedEffect(
            bubbleTappable, preeditBubbleText, bubbleNodeSize, bubbleNodeOrigin,
            preeditBubblePaint, hitAreaScale, t9CodeEditState.active,
        ) {
            val report = callbacks.onPreeditTapArea
            if (report == null) return@LaunchedEffect
            if (!bubbleTappable || preeditBubbleText.isEmpty() || bubbleNodeSize.width == 0) {
                report(null)
                return@LaunchedEffect
            }
            val fullBar = t9CodeEditState.active
            val returnZonePx = with(density) { 44.dp.toPx() }
            val extraBottomPx = with(density) { 12.dp.toPx() }
            val geometry = computePreeditBubbleGeometry(
                text = preeditBubbleText,
                containerWidth = bubbleNodeSize.width.toFloat(),
                paint = preeditBubblePaint,
                baseTextSizePx = with(density) { PREEDIT_BASE_TEXT_SP.sp.toPx() },
                baseHorizontalPaddingPx = with(density) { 8.dp.toPx() },
                baseVerticalPaddingPx = with(density) { 4.dp.toPx() },
                bottomGapPx = if (fullBar) 0f else with(density) { 2.dp.toPx() },
                screenMarginPx = with(density) { 4.dp.toPx() },
                scale = hitAreaScale,
                fullWidthWithReturn = fullBar,
                returnZoneWidthPx = returnZonePx,
                extraBottomPaddingPx = extraBottomPx,
            )
            val left = bubbleNodeOrigin.x + geometry.left
            val top = bubbleNodeOrigin.y + geometry.top
            report(
                PreeditTapArea(
                    left = left.roundToInt(),
                    top = top.roundToInt(),
                    right = (left + geometry.width).roundToInt(),
                    bottom = (top + geometry.height).roundToInt(),
                    lineStarts = IntArray(geometry.lines.size) { geometry.lines[it].startCharIndex },
                    lineCharBoundsX = Array(geometry.lines.size) { li ->
                        val line = geometry.lines[li]
                        FloatArray(line.charXs.size) { i ->
                            bubbleNodeOrigin.x + geometry.textLeft + line.charXs[i]
                        }
                    },
                    lineCenterY = FloatArray(geometry.lines.size) { li ->
                        val line = geometry.lines[li]
                        bubbleNodeOrigin.y + geometry.top + line.top + line.height / 2f
                    },
                    returnButtonLeft = if (fullBar) {
                        (left + geometry.width - returnZonePx).roundToInt()
                    } else {
                        Int.MAX_VALUE
                    },
                )
            )
        }
        if (isVoiceSticky) {
            // 常驻语音模式：候选栏显示语音引擎名 + 频谱。
            // 整条候选栏可点：轻触频谱即结束识别，不必非去点空格。
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .clickable(enabled = callbacks.onVoiceStop != null) {
                        callbacks.onVoiceStop?.invoke()
                    },
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (voicePluginName.isNotEmpty()) {
                    Text(
                        text = voicePluginName,
                        color = visuals.textColor.copy(alpha = 0.7f),
                        fontSize = 10.sp,
                        maxLines = 1,
                        textAlign = TextAlign.Center
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    AudioSpectrumAnimation(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 24.dp, vertical = 2.dp),
                        isActive = voiceRecognitionState == RecognitionState.LISTENING ||
                            voiceRecognitionState == RecognitionState.PROCESSING,
                        amplitude = voiceAmplitude,
                        spectrum = voiceSpectrum,
                        barWidthFactor = 4f,
                        barCount = 16,
                        spacingRatio = 1.6f,
                        heightScale = 0.6f
                    )
                }
            }
            return@Column
        }

        val displayText = if (t9CodeEditState.active) {
            t9CodeEditState.displayText
        } else {
            (state as? CandidateBarState.ChineseCandidates)?.preeditText
                ?: (state as? CandidateBarState.ChineseCandidates)?.inputText ?: ""
        }
        preeditBubbleText = displayText
        preeditBubbleCaret = (state as? CandidateBarState.ChineseCandidates)?.preeditCaretPos ?: -1
        if (!t9CodeEditState.active && preeditBubbleText.isEmpty() && phraseBuildHint.isNotEmpty()) {
            preeditBubbleText = phraseBuildHint
            preeditBubbleCaret = -1
        }

        Row(
            modifier = Modifier
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showLeftIcon) {
                when (state) {
                    is CandidateBarState.Idle -> {
                        if (page is KeyboardPage.Overlay && page.route is OverlayRoute.SchemaList && callbacks.onBack != null) {
                            Box(
                                modifier = Modifier
                                    .size(IconButtonSize)
                                    .clip(CircleShape)
                                    .background(iconButtonContainer)
                                    .clickable { callbacks.onBack() },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                    contentDescription = tr(R.string.s_fanhuicaidan),
                                    tint = visuals.accentColor,
                                    modifier = Modifier.size(IconButtonGlyphSize)
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(IconButtonSize)
                                    .clip(CircleShape)
                                    .background(iconButtonContainer)
                                    .clickable { callbacks.onLogoClick?.invoke() },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(id = if (visuals.isDarkTheme) R.drawable.logo_dark else R.drawable.logo),
                                    contentDescription = tr(R.string.s_xima_logo),
                                    tint = Color.Unspecified,
                                    modifier = Modifier.size(IconButtonGlyphSize)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    is CandidateBarState.ClipboardDisplay -> {
                        Row(
                            modifier = Modifier.padding(end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = tr(R.string.s_jianqieban),
                                tint = visuals.accentColor,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    else -> {}
                }
            }

            if (inlineSuggestions.isNotEmpty()) {
                BoxWithConstraints(modifier = Modifier.weight(1f)) {
                    // 建议宽度不超过本行实际分到的栏宽（独占候选栏时仍为 180dp）：
                    // 与候选/剪贴板同显时本行只有一半栏宽，固定 180dp 会越界——
                    // InlineContentView 是独立 surface 渲染，clipToBounds 裁不住，
                    // 越界部分会压到右侧候选上（issue #1136）。
                    val suggestionWidth = minOf(maxWidth, 180.dp)
                    LazyRow(
                        // 占满配额：内容少时建议靠左、右侧留白到收起按钮（收起按钮
                        // 因此固定最右）；内容超出配额时占满并可横向滑动查看后续建议；
                        // clipToBounds：滑动时滑出边界的建议裁剪掉，避免与左侧 logo 重叠
                        modifier = Modifier
                            .fillMaxWidth()
                            .clipToBounds(),
                    ) {
                        itemsIndexed(inlineSuggestions, key = { index, _ -> index }) { _, suggestion ->
                            Box(modifier = Modifier.fillMaxHeight()) {
                                InlineSuggestionView(
                                    suggestion = suggestion,
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .width(suggestionWidth),
                                )
                                // 每条尾部 1dp 分隔线：条目之间为间隔，最后一条的尾线
                                // 同时充当与候选词区的分界（与旧平铺布局视觉一致）
                                InlineSuggestionDivider(
                                    modifier = Modifier.align(Alignment.CenterEnd),
                                    color = visuals.dividerColor,
                                )
                            }
                        }
                    }
                }
            }

            LazyRow(
                modifier = if (state is CandidateBarState.Idle) Modifier else Modifier.weight(1f),
                state = candidateListState,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                // 图片候选芯片比文字候选高：居中对齐，避免同排文字候选被顶到上沿
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(displayCandidates, key = { index, _ -> index }) { index, candidate ->
                    val imageItem = displayImages.getOrNull(index)
                    if (imageItem != null) {
                        // 图片候选：Gboard 风格芯片（圆角矩形底 + 圆形缩略图 + "图片"）
                        ClipboardImageCandidateItem(
                            file = clipboardImageFileOf?.invoke(imageItem),
                            isSelected = index == 0,
                            onClick = { callbacks.onCandidateSelect(index) },
                            onLongClick = if (callbacks.onCandidateLongPress != null) {
                                { callbacks.onCandidateLongPress(index) }
                            } else null,
                            containerColor = visuals.textColor.copy(alpha = 0.10f),
                            textColor = visuals.textColor,
                            accentColor = visuals.accentColor,
                            dividerColor = visuals.dividerColor,
                            selectedBackgroundColor = visuals.selectedBackgroundColor,
                            fontSize = candidateTextSize.sp,
                            fontFamily = candidateFontFamily,
                        )
                    } else {
                        val rawComment = when (val s = state) {
                            is CandidateBarState.ChineseCandidates -> s.comments.getOrElse(index) { "" }
                            is CandidateBarState.EnglishCandidates -> s.comments.getOrElse(index) { "" }
                            else -> ""
                        }
                        val isCorrection = rawComment.startsWith('\u001F')
                        val cleanComment = if (isCorrection) rawComment.substring(1) else rawComment
                        CandidateItem(
                            text = candidate,
                            index = index,
                            onClick = { callbacks.onCandidateSelect(index) },
                            onLongClick = if (callbacks.onCandidateLongPress != null) {
                                { callbacks.onCandidateLongPress(index) }
                            } else null,
                            textColor = visuals.textColor,
                            comment = if (showComments) cleanComment else "",
                            isCorrection = isCorrection,
                            modifier = Modifier.widthIn(min = candidateCellWidthDp),
                            isSelected = index == 0,
                            accentColor = visuals.accentColor,
                            selectedTextColor = visuals.selectedTextColor,
                            selectedBackgroundColor = visuals.selectedBackgroundColor,
                            fontSize = candidateTextSize.sp,
                            candidateFontFamily = candidateFontFamily,
                            commentFontFamily = commentFontFamily
                        )
                    }
                }

                // 仅当左侧存在打字候选时才需要分隔线；纯联想态（无打字候选）下
                // 该竖线会孤悬列表最左缘，属多余元素。
                // 注意：分隔线在条件内，联想词 items 必须在条件外——纯联想态
                // displayCandidates 为空，若一并包进条件会导致联想词整个不渲染。
                if (displayCandidates.isNotEmpty() && displayAssociation.isNotEmpty()) {
                    item(key = "divider") {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(20.dp)
                                .background(visuals.dividerColor.copy(alpha = 0.5f))
                                .padding(horizontal = 4.dp)
                        )
                    }
                }

                itemsIndexed(displayAssociation, key = { index, _ -> "assoc-$index" }) { index, candidate ->
                    val assocState = state as? CandidateBarState.AssociationOnly
                    CandidateItem(
                        text = candidate,
                        index = -1,
                        onClick = { callbacks.onAssociationSelect?.invoke(index) },
                        textColor = visuals.textColor,
                        comment = displayComments.getOrElse(index) { "" },
                        modifier = Modifier.widthIn(min = candidateCellWidthDp),
                        isSelected = assocState?.highlightIndex == index,
                        accentColor = visuals.accentColor,
                        selectedTextColor = visuals.selectedTextColor,
                        selectedBackgroundColor = visuals.selectedBackgroundColor,
                        fontSize = candidateTextSize.sp,
                        candidateFontFamily = candidateFontFamily,
                        commentFontFamily = commentFontFamily
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            when {
                state is CandidateBarState.Idle -> {
                    // 显示内联建议时隐藏工具栏按钮区，把宽度让给建议；logo 与
                    // 收起按钮保留，退格回到 idle 时的状态感知不变
                    if (inlineSuggestions.isEmpty()) {
                        Row(
                            modifier = Modifier
                                .weight(1f, fill = true)
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.End,
                        ) {
                            if (toolbarActions.isNotEmpty()) {
                                toolbarActions.forEach { action ->
                                    val interactionSource = remember { MutableInteractionSource() }
                                    val isPressed by interactionSource.collectIsPressedAsState()
                                    Box(
                                        modifier = Modifier
                                            .padding(horizontal = 5.dp)
                                            .size(IconButtonSize)
                                            // 工具栏在 horizontalScroll 内：用 tolerantClick 容忍轻点的小位移，
                                            // 避免 ROM 手势判定吃掉点击（与候选条目同因）
                                            .tolerantClick(
                                                showRipple = false,
                                                interactionSource = interactionSource,
                                                onClick = action.onClick
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        ToolbarButtonIcon(
                                            item = action.item,
                                            tint = if (isPressed) iconButtonTint.copy(alpha = 0.6f) else iconButtonTint,
                                            modifier = Modifier.size(IconButtonGlyphSize),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (callbacks.onHideKeyboard != null) {
                        val hideKeyboardInteractionSource = remember { MutableInteractionSource() }
                        val isHideKeyboardPressed by hideKeyboardInteractionSource.collectIsPressedAsState()

                        Spacer(modifier = Modifier.width(4.dp))

                        Box(
                            modifier = Modifier
                                .size(IconButtonSize)
                                .clickable(
                                    interactionSource = hideKeyboardInteractionSource,
                                    indication = null,
                                    onClick = { callbacks.onHideKeyboard() }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = tr(R.string.s_shouqijianpan),
                                tint = if (isHideKeyboardPressed) iconButtonTint.copy(alpha = 0.6f) else iconButtonTint,
                                modifier = Modifier.size(IconButtonGlyphSize)
                            )
                        }
                    }
                }
                candidatePageExpanded -> {
                    if (callbacks.onBack != null) {
                        Box(
                            modifier = Modifier
                                .size(IconButtonSize)
                                .clip(CircleShape)
                                .background(iconButtonContainer)
                                .clickable { callbacks.onBack() },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowUp,
                                contentDescription = tr(R.string.s_fanhuijianpan),
                                tint = visuals.accentColor,
                                modifier = Modifier.size(IconButtonGlyphSize)
                            )
                        }
                    }
                }
                displayAssociation.isNotEmpty() && callbacks.onClearAssociation != null -> {
                    val clearInteractionSource = remember { MutableInteractionSource() }
                    val isClearPressed by clearInteractionSource.collectIsPressedAsState()

                    Spacer(modifier = Modifier.width(4.dp))
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(28.dp)
                            .background(visuals.dividerColor).padding(end = 1.dp)
                    )
                    Box(
                        modifier = Modifier
                            .width(30.dp)
                            .height(24.dp)
                            .clip(CircleShape)
                            .background(
                                if (isClearPressed) (if (visuals.isDarkTheme) Color.White.copy(alpha = 0.15f) else Color.Black.copy(
                                    alpha = 0.1f
                                ))
                                else Color.Transparent
                            )
                            .clickable(
                                interactionSource = clearInteractionSource,
                                indication = null,
                                onClick = { callbacks.onClearAssociation() }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = tr(R.string.s_qingkong),
                            color = if (isClearPressed) visuals.textColor.copy(alpha = 0.6f) else visuals.textColor,
                            fontSize = 11.sp
                        )
                    }
                }
                hasAnyMore && callbacks.onShowMoreCandidates != null -> {
                    val moreInteractionSource = remember { MutableInteractionSource() }
                    val isMorePressed by moreInteractionSource.collectIsPressedAsState()

                    Spacer(modifier = Modifier.width(4.dp))
                    Box(
                        modifier = Modifier
                            .width(30.dp)
                            .height(24.dp)
                            .clip(CircleShape)
                            .background(
                                if (isMorePressed) (if (visuals.isDarkTheme) Color.White.copy(alpha = 0.15f) else Color.Black.copy(
                                    alpha = 0.1f
                                ))
                                else Color.Transparent
                            )
                            .clickable(
                                interactionSource = moreInteractionSource,
                                indication = null,
                                onClick = { callbacks.onShowMoreCandidates() }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = tr(R.string.s_gengduohouxuan),
                            tint = if (isMorePressed) visuals.textColor.copy(alpha = 0.6f) else visuals.textColor,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 候选栏的**图片候选**芯片（Gboard 剪贴板样式）：
 * 大圆角矩形底 + 左侧圆形缩略图 + 右侧「图片」二字；整体高度与候选栏行高一致。
 *
 * 「图片」只是标注型标签（主角是缩略图），字号取候选字号的 70% 并夹在 11–16sp：
 * 直接沿用候选字号会比 28dp 缩略图还抢眼，且各机型候选字号档位差异很大。
 *
 * [file] 为 null（图片已被配额淘汰/清理）时退化为占位图标，点击仍按图片链路处理
 * （服务层会提示"图片已不在本地"）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ClipboardImageCandidateItem(
    file: File?,
    onClick: () -> Unit,
    containerColor: Color,
    textColor: Color,
    accentColor: Color,
    dividerColor: Color = Color.Unspecified,
    isSelected: Boolean = false,
    selectedBackgroundColor: Color = Color.Unspecified,
    fontSize: androidx.compose.ui.unit.TextUnit = 16.sp,
    fontFamily: androidx.compose.ui.text.font.FontFamily = androidx.compose.ui.text.font.FontFamily.Default,
    onLongClick: (() -> Unit)? = null,
) {
    val selectedBg = if (selectedBackgroundColor == Color.Unspecified) {
        accentColor.copy(alpha = 0.2f)
    } else {
        selectedBackgroundColor
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (isSelected) selectedBg else containerColor
            )
            .tolerantClick(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 5.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(accentColor.copy(alpha = 0.15f))
                .then(
                    if (dividerColor != Color.Unspecified) {
                        Modifier.border(1.dp, dividerColor, CircleShape)
                    } else {
                        Modifier
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            if (file != null) {
                AsyncImage(
                    // 显式上限：28dp 圆形缩略图按 128px 方框降采样，不整图解码
                    model = rememberClipboardImageRequest(file, CLIPBOARD_CHIP_MAX_PX),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.TwoTone.Image,
                    contentDescription = null,
                    tint = textColor.copy(alpha = 0.45f),
                    modifier = Modifier.size(15.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = tr(R.string.s_tupian_2),
            color = textColor,
            // 标注型标签：比候选文字小一档，并夹住上下限（超大字号设置下也不至于撑满芯片）
            fontSize = (fontSize.value * 0.7f).coerceIn(11f, 16f).sp,
            fontFamily = fontFamily,
            maxLines = 1
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CandidateItem(
    text: String,
    index: Int,
    onClick: () -> Unit,
    textColor: Color,
    comment: String = "",
    isCorrection: Boolean = false,
    isSelected: Boolean = false,
    accentColor: Color = Color(0xFF1A73E8),
    selectedTextColor: Color = Color(0xFF1A73E8),
    selectedBackgroundColor: Color = Color.Unspecified,
    @SuppressLint("ModifierParameter") modifier: Modifier = Modifier,
    fontSize: androidx.compose.ui.unit.TextUnit = 19.sp,
    candidateFontFamily: androidx.compose.ui.text.font.FontFamily = androidx.compose.ui.text.font.FontFamily.Default,
    commentFontFamily: androidx.compose.ui.text.font.FontFamily = androidx.compose.ui.text.font.FontFamily.Default,
    onLongClick: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(5.dp))
            .background(
                if (isSelected) {
                    if (selectedBackgroundColor == Color.Unspecified) {
                        accentColor.copy(alpha = 0.2f)
                    } else {
                        selectedBackgroundColor
                    }
                } else {
                    Color.Transparent
                }
            )
            // 候选栏在 LazyRow 内且外层还有滚动手势：用 tolerantClick 容忍轻点的小位移，
            // 避免 ROM 手势判定吃掉点击（部分平板/高采样率屏幕会表现为“点候选没反应”）
            .tolerantClick(
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            color = if (isSelected) selectedTextColor else textColor,
            fontSize = fontSize,
            fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            fontFamily = candidateFontFamily
        )
        if (isCorrection) {
            // 九键纠错候选角标：暖红小圆环，紧贴候选词右侧偏上，清晰区分纠错推荐
            Box(
                modifier = Modifier
                    .padding(start = 2.dp, bottom = 8.dp)
                    .size(6.dp)
                    .border(
                        width = 1.4.dp,
                        color = Color(0xFFE53935),
                        shape = CircleShape
                    )
            )
        }
        if (comment.isNotEmpty()) {
            Spacer(modifier = Modifier.width(3.dp))
            Text(
                text = comment,
                color = if (isSelected) selectedTextColor.copy(alpha = 0.6f) else textColor.copy(alpha = 0.5f),
                fontSize = (fontSize.value * 11f / 19f).sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                fontFamily = commentFontFamily
            )
        }
    }
}

/**
 * 编码悬浮气泡：在候选栏顶部之上（栏外）绘制一个圆角胶囊气泡显示当前拼音编码。
 *
 * 参考 SwipeBubble 的锚定方式，但为纯绘制实现：
 * - 锚定宿主（候选栏 Column）左上角，气泡体向上悬浮于栏外空间；
 * - drawBehind 绘制不参与布局、不拦截触摸事件——候选栏上方的快捷发送表单/
 *   手写区等 UI 不受任何布局影响；
 * - IME 窗口为 MATCH_PARENT 全屏（onConfigureWindow），栏外绘制不会被窗口裁剪。
 *
 * 视觉：浅色模式近白底/深色模式深灰底的圆角胶囊（92% 不透明），无边框无阴影；
 * 编码文字在气泡内垂直居中；气泡与候选栏顶部之间留 2dp 间隙；宽度自适应，
 * 超出宿主右缘时左移钳制。
 *
 * 注意：不能使用传入的主题背景色——CandidateBarVisuals.backgroundColor 为
 * Color.Transparent（真实背景由外层绘制），以其合成会导致气泡无底色、
 * 文字与 app 内容混叠不可读。此处以候选文字亮度推断深浅模式取对比底色。
 */
private fun Modifier.drawPreeditBubble(
    text: String,
    enabled: Boolean,
    bubbleColor: Color,
    textColor: Color,
    accentColor: Color,
    textPaint: android.graphics.Paint,
    caretOffset: Int = -1,
    /** 放大倍数（编辑态 1.8，动画驱动）；1.0 = 原大小。 */
    scale: Float = 1f,
    /** 编辑态强调：加深底色 + 加粗竖线。 */
    emphasized: Boolean = false,
    /** 九键编辑态通栏模式：宽度撑满，绘制五边形游标指示与右侧退出返回箭头。 */
    fullWidthWithReturn: Boolean = false,
    /** 选中的已选词块区间（高亮圆角背景，提示可退格展开为拼音）。 */
    highlightRange: IntRange? = null,
    /** 前缀已选汉字总长度（编辑态下绘制底线区分已锁定汉字与可编辑拼音）。 */
    lockedPrefixLength: Int = 0,
): Modifier = composed {
    val density = LocalDensity.current
    val cornerRadiusPx = with(density) { if (fullWidthWithReturn) 0.dp.toPx() else 4.dp.toPx() }
    val chipRadiusPx = with(density) { 3.dp.toPx() }
    val horizontalPaddingPx = with(density) { 8.dp.toPx() }
    val verticalPaddingPx = with(density) { if (fullWidthWithReturn) 4.dp.toPx() else 3.dp.toPx() }
    val bubbleBottomGapPx = with(density) { if (fullWidthWithReturn) 0.dp.toPx() else 2.dp.toPx() }
    val screenMarginPx = with(density) { 4.dp.toPx() }
    val returnZonePx = with(density) { 44.dp.toPx() }
    val extraBottomPx = with(density) { 12.dp.toPx() }
    val caretWidthPx = with(density) { if (emphasized) 2.0.dp.toPx() else 1.5.dp.toPx() }
    val underlineWidthPx = with(density) { 1.3.dp.toPx() }
    val baseTextSizePx = with(density) { PREEDIT_BASE_TEXT_SP.sp.toPx() }

    val isDarkTheme = textColor.luminance() > 0.5f
    val bubbleBaseColor = if (bubbleColor.alpha > 0.01f) {
        bubbleColor
    } else {
        if (isDarkTheme) Color(0xFF2D2F31) else Color(0xFFFAFAFA)
    }
    val bubbleBgColor = bubbleBaseColor.copy(
        alpha = when {
            fullWidthWithReturn -> 0.88f
            emphasized -> 0.94f
            else -> 0.62f
        }
    )
    val bubbleTextPaint = textPaint

    drawBehind {
        if (!enabled || text.isEmpty()) return@drawBehind

        val geometry = computePreeditBubbleGeometry(
            text = text,
            containerWidth = size.width,
            paint = bubbleTextPaint,
            baseTextSizePx = baseTextSizePx,
            baseHorizontalPaddingPx = horizontalPaddingPx,
            baseVerticalPaddingPx = verticalPaddingPx,
            bottomGapPx = bubbleBottomGapPx,
            screenMarginPx = screenMarginPx,
            scale = scale,
            fullWidthWithReturn = fullWidthWithReturn,
            returnZoneWidthPx = returnZonePx,
            extraBottomPaddingPx = extraBottomPx,
        )

        drawRoundRect(
            color = bubbleBgColor,
            topLeft = Offset(geometry.left, geometry.top),
            size = Size(geometry.width, geometry.height),
            cornerRadius = CornerRadius(cornerRadiusPx)
        )

        if (fullWidthWithReturn) {
            drawLine(
                color = textColor.copy(alpha = 0.12f),
                start = Offset(geometry.left, geometry.top + geometry.height),
                end = Offset(geometry.left + geometry.width, geometry.top + geometry.height),
                strokeWidth = 1f,
            )
        }

        // 已选汉字前缀底线 + 选中词块高亮底色
        if (emphasized && (lockedPrefixLength > 0 || highlightRange != null)) {
            geometry.lines.forEach { line ->
                val lineEndChar = line.startCharIndex + line.text.length
                if (lockedPrefixLength > line.startCharIndex) {
                    val uStart = 0
                    val uEnd = (minOf(lockedPrefixLength, lineEndChar) - line.startCharIndex)
                        .coerceIn(0, line.text.length)
                    if (uEnd > uStart) {
                        val x1 = geometry.textLeft + line.charXs[uStart]
                        val x2 = geometry.textLeft + line.charXs[uEnd]
                        val y = geometry.top + line.top + line.height - 1.dp.toPx()
                        drawLine(
                            color = accentColor.copy(alpha = 0.45f),
                            start = Offset(x1, y),
                            end = Offset(x2, y),
                            strokeWidth = underlineWidthPx,
                        )
                    }
                }
                if (highlightRange != null) {
                    val hStart = maxOf(highlightRange.first, line.startCharIndex) - line.startCharIndex
                    val hEnd = minOf(highlightRange.last + 1, lineEndChar) - line.startCharIndex
                    if (hEnd > hStart && hStart >= 0 && hEnd <= line.text.length) {
                        val x1 = geometry.textLeft + line.charXs[hStart]
                        val x2 = geometry.textLeft + line.charXs[hEnd]
                        drawRoundRect(
                            color = accentColor.copy(alpha = 0.30f),
                            topLeft = Offset(x1, geometry.top + line.top),
                            size = Size(x2 - x1, line.height),
                            cornerRadius = CornerRadius(chipRadiusPx),
                        )
                    }
                }
            }
        }

        drawIntoCanvas { composeCanvas ->
            val canvas = composeCanvas.nativeCanvas
            geometry.lines.forEachIndexed { index, line ->
                val baselineY = geometry.top + geometry.firstBaseline + index * geometry.lineSpacing
                canvas.drawText(line.text, geometry.textLeft, baselineY, bubbleTextPaint)
            }
        }

        if (caretOffset in 0..text.length) {
            val (line, local) = geometry.locate(caretOffset.coerceIn(0, text.length))
            val caretX = geometry.textLeft + line.charXs[local]
            val caretTop = geometry.top + line.top
            drawLine(
                color = if (emphasized) accentColor else textColor,
                start = Offset(caretX, caretTop + 1.dp.toPx()),
                end = Offset(caretX, caretTop + line.height - 1.dp.toPx()),
                strokeWidth = caretWidthPx
            )
            // 九键通栏编辑态：在光标下方绘制上指五边形游标指示块（贴合主流九键编辑条视觉）
            if (fullWidthWithReturn) {
                val tipY = caretTop + line.height - 1.dp.toPx()
                val shoulderY = tipY + 4.5.dp.toPx()
                val baseY = tipY + 11.dp.toPx()
                val halfW = 5.dp.toPx()
                val handlePath = androidx.compose.ui.graphics.Path().apply {
                    moveTo(caretX, tipY)
                    lineTo(caretX + halfW, shoulderY)
                    lineTo(caretX + halfW, baseY)
                    lineTo(caretX - halfW, baseY)
                    lineTo(caretX - halfW, shoulderY)
                    close()
                }
                drawPath(path = handlePath, color = textColor.copy(alpha = 0.92f), style = Fill)
            }
        }

        // 九键通栏编辑态右侧绘制退出返回弧形箭头图标
        if (fullWidthWithReturn) {
            val cx = geometry.left + geometry.width - returnZonePx / 2f
            val cy = geometry.top + geometry.height / 2f
            val iconW = 9.dp.toPx()
            val iconH = 5.5.dp.toPx()
            val strokePx = 2.1.dp.toPx()
            val iconColor = textColor.copy(alpha = 0.92f)
            val curvePath = androidx.compose.ui.graphics.Path().apply {
                moveTo(cx - iconW * 0.45f, cy - iconH * 0.25f)
                cubicTo(
                    cx + iconW * 0.35f, cy - iconH * 0.25f,
                    cx + iconW * 0.95f, cy + iconH * 0.20f,
                    cx + iconW * 0.75f, cy + iconH * 0.95f,
                )
            }
            drawPath(
                path = curvePath,
                color = iconColor,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            val headTipX = cx - iconW * 0.95f
            val headBaseX = cx - iconW * 0.25f
            val headY = cy - iconH * 0.25f
            val headHalfH = 4.2.dp.toPx()
            val arrowHead = androidx.compose.ui.graphics.Path().apply {
                moveTo(headTipX, headY)
                lineTo(headBaseX, headY - headHalfH)
                lineTo(headBaseX, headY + headHalfH)
                close()
            }
            drawPath(path = arrowHead, color = iconColor, style = Fill)
        }
    }
}

/** 气泡贴在候选栏左上，右缘超界时整体左移；始终位于候选栏上方。 */
internal fun preeditBubbleOffset(
    anchorBounds: androidx.compose.ui.unit.IntRect,
    windowSize: androidx.compose.ui.unit.IntSize,
    popupContentSize: androidx.compose.ui.unit.IntSize,
    leftInsetPx: Int,
    gapPx: Int,
    screenMarginPx: Int,
): androidx.compose.ui.unit.IntOffset {
    val maxX = (windowSize.width - popupContentSize.width - screenMarginPx)
        .coerceAtLeast(screenMarginPx)
    val x = (anchorBounds.left + leftInsetPx).coerceIn(screenMarginPx, maxX)
    return androidx.compose.ui.unit.IntOffset(x = x, y = anchorBounds.top - popupContentSize.height - gapPx)
}

/** -1/越界表示光标在末尾或非编辑态，不显示竖线；有效偏移原样返回。 */
internal fun preeditCaretDisplayOffset(caretOffset: Int, textLength: Int): Int? =
    caretOffset.takeIf { it in 0 until textLength }

