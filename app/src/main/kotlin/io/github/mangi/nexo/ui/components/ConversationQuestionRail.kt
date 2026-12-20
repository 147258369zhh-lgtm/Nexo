package io.github.mangi.nexo.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class ConversationQuestionNode(val id: String, val label: String)
internal data class ConversationQuestionNavigation(
    val key: String?,
    val nodes: List<ConversationQuestionNode>,
    val loadWindow: suspend (String, Int) -> List<io.github.mangi.nexo.ui.model.AgentChatMessageUi>,
    val enabled: Boolean,
)
internal val LocalConversationQuestionNavigation = staticCompositionLocalOf<ConversationQuestionNavigation?> { null }

private const val RAIL_HOLD_DELAY_MS = 150L
private val RAIL_RESTING_HIT_WIDTH = 24.dp
private val RAIL_RESTING_HIT_HALF_HEIGHT = 38.dp

/**
 * Hit-tests only the compact resting pill handle along the right edge so normal vertical list
 * drags (especially bottom-to-top thumb swipes) pass straight through to the chat timeline.
 */
internal fun isWithinQuestionRailRestingHandle(
    touchX: Float,
    touchY: Float,
    boxWidth: Float,
    boxHeight: Float,
    hitWidthPx: Float,
    hitHalfHeightPx: Float,
): Boolean {
    if (boxWidth <= 0f || boxHeight <= 0f) return false
    val minX = (boxWidth - hitWidthPx).coerceAtLeast(0f)
    val centerY = boxHeight * 0.5f
    return touchX >= minX && abs(touchY - centerY) <= hitHalfHeightPx
}

/**
 * Liquid-Glass right-edge chronological scrubber.
 * - Safe 10dp edge inset + narrow resting pill hit zone (never steals vertical scrolling or edge-back).
 * - Requires a deliberate 150ms hold on the resting pill handle before entering scrub mode; any
 *   immediate vertical or horizontal swipe aborts without consuming so list scrolling stays 120Hz smooth.
 * - Sleek resting frosted handle + expanded mini timeline with luminous spine and smooth Q-badge preview tooltip.
 */
@Composable
internal fun ConversationQuestionRail(
    nodes: List<ConversationQuestionNode>,
    currentIndex: Int,
    onSelect: (ConversationQuestionNode) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (nodes.isEmpty()) return
    var dragging by remember(nodes) { mutableStateOf(false) }
    var selected by remember { mutableIntStateOf(currentIndex.coerceIn(0, nodes.lastIndex)) }
    val latestSelect by rememberUpdatedState(onSelect)
    val reveal by animateFloatAsState(
        targetValue = if (dragging) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.76f, stiffness = 520f),
        label = "question-rail-reveal",
    )
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val haptic = LocalHapticFeedback.current
    val activeIdx = (if (dragging) selected else currentIndex).coerceIn(0, nodes.lastIndex)
    val targetRatio = if (nodes.size > 1) activeIdx.toFloat() / nodes.lastIndex else 0.5f
    val smoothRatio by animateFloatAsState(
        targetValue = targetRatio,
        animationSpec = spring(dampingRatio = 0.84f, stiffness = 620f),
        label = "question-rail-ratio",
    )

    Row(
        modifier = modifier.padding(end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
    ) {
        AnimatedVisibility(
            visible = dragging,
            enter = fadeIn() + scaleIn(initialScale = 0.92f),
            exit = fadeOut() + scaleOut(targetScale = 0.92f),
        ) {
            val offsetYPx = ((smoothRatio - 0.5f) * 124f).roundToInt()
            NexoGlassPopupSurface(
                modifier = Modifier
                    .offset { IntOffset(0, offsetYPx) }
                    .widthIn(min = 156.dp, max = 238.dp),
                cornerRadius = 16.dp,
                shadowElevation = 8.dp,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(colors.primary.copy(alpha = if (dark) 0.22f else 0.14f))
                                .padding(horizontal = 8.dp, vertical = 2.5.dp),
                        ) {
                            Text(
                                text = "Q${selected + 1} / ${nodes.size}",
                                style = MiuixTheme.textStyles.footnote2.copy(
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = colors.primary,
                            )
                        }
                        Text(
                            text = "松手定位",
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp),
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    Text(
                        text = nodes.getOrNull(selected)?.label.orEmpty().ifBlank { "图片或附件消息" },
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontWeight = FontWeight.Medium,
                            lineHeight = 18.sp,
                        ),
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .width(48.dp)
                .height(212.dp)
                .semantics {
                    contentDescription = "聊天时间轴，按住或上下拖动按问题定位"
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        currentIndex.coerceIn(0, nodes.lastIndex).toFloat(),
                        0f..nodes.lastIndex.toFloat(),
                        (nodes.lastIndex - 1).coerceAtLeast(0),
                    )
                    setProgress { value ->
                        latestSelect(nodes[value.roundToInt().coerceIn(0, nodes.lastIndex)])
                        true
                    }
                }
                .pointerInput(nodes) {
                    val slop = viewConfiguration.touchSlop
                    val restingHitWidthPx = RAIL_RESTING_HIT_WIDTH.toPx()
                    val restingHitHalfHeightPx = RAIL_RESTING_HIT_HALF_HEIGHT.toPx()
                    fun update(y: Float) {
                        val next = ((y / size.height).coerceIn(0f, 1f) * nodes.lastIndex).roundToInt()
                        if (next != selected) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            selected = next
                        }
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!isWithinQuestionRailRestingHandle(
                                touchX = down.position.x,
                                touchY = down.position.y,
                                boxWidth = size.width.toFloat(),
                                boxHeight = size.height.toFloat(),
                                hitWidthPx = restingHitWidthPx,
                                hitHalfHeightPx = restingHitHalfHeightPx,
                            )
                        ) {
                            return@awaitEachGesture
                        }
                        val pointerId = down.id
                        var aborted = false
                        var latestY = down.position.y

                        // Require a deliberate 150ms hold on the resting pill before hijacking touch.
                        // Any immediate vertical scroll or horizontal swipe aborts unconsumed so the
                        // chat LazyColumn receives every bottom-to-top drag without getting stuck.
                        val endedEarly = withTimeoutOrNull(RAIL_HOLD_DELAY_MS) {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId } ?: return@withTimeoutOrNull true
                                if (!change.pressed || change.isConsumed) return@withTimeoutOrNull true
                                latestY = change.position.y
                                val dx = abs(change.position.x - down.position.x)
                                val dy = abs(change.position.y - down.position.y)
                                if (dx > slop || dy > slop) {
                                    aborted = true
                                    return@withTimeoutOrNull true
                                }
                            }
                        }

                        if (aborted || endedEarly == true) return@awaitEachGesture

                        dragging = true
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        selected = ((latestY / size.height).coerceIn(0f, 1f) * nodes.lastIndex).roundToInt()
                        var committed = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                if (!change.pressed) {
                                    committed = true
                                    break
                                }
                                change.consume()
                                update(change.position.y)
                            }
                        } finally {
                            dragging = false
                            if (committed) {
                                latestSelect(nodes[selected.coerceIn(0, nodes.lastIndex)])
                            }
                        }
                    }
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val trackW = 5.5.dp.toPx() + reveal * 18.5.dp.toPx()
                val trackH = if (dragging || reveal > 0.04f) {
                    size.height * (0.30f + 0.66f * reveal)
                } else {
                    54.dp.toPx().coerceAtMost(size.height * 0.34f)
                }
                val topY = (size.height - trackH) * 0.5f
                val leftX = size.width - trackW - 4.dp.toPx()
                val radius = CornerRadius(trackW / 2f, trackW / 2f)

                if (reveal <= 0.02f) {
                    // Sleek resting Liquid-Glass pill handle with specular rim and active indicator
                    val restFill = if (dark) {
                        Color.White.copy(alpha = 0.14f)
                    } else {
                        Color(0xFF0F172A).copy(alpha = 0.085f)
                    }
                    val restRim = if (dark) {
                        Color.White.copy(alpha = 0.22f)
                    } else {
                        Color.White.copy(alpha = 0.72f)
                    }
                    drawRoundRect(
                        color = restFill,
                        topLeft = Offset(leftX, topY),
                        size = Size(trackW, trackH),
                        cornerRadius = radius,
                    )
                    drawRoundRect(
                        color = restRim,
                        topLeft = Offset(leftX, topY),
                        size = Size(trackW, trackH),
                        cornerRadius = radius,
                        style = Stroke(width = 0.7.dp.toPx()),
                    )
                    val innerPad = 6.dp.toPx()
                    val indicatorH = 12.dp.toPx().coerceAtMost((trackH - innerPad * 2f).coerceAtLeast(6.dp.toPx()))
                    val indicatorTop = topY + innerPad + smoothRatio * (trackH - innerPad * 2f - indicatorH).coerceAtLeast(0f)
                    drawRoundRect(
                        color = colors.primary.copy(alpha = 0.90f),
                        topLeft = Offset(leftX + 1.1.dp.toPx(), indicatorTop),
                        size = Size((trackW - 2.2.dp.toPx()).coerceAtLeast(2f), indicatorH),
                        cornerRadius = CornerRadius(trackW / 2f, trackW / 2f),
                    )
                } else {
                    // Expanded Liquid-Glass mini timeline capsule
                    val capsuleBrush = Brush.verticalGradient(
                        colors = if (dark) {
                            listOf(
                                Color(0xFF282C36).copy(alpha = 0.92f * reveal),
                                Color(0xFF1A1D24).copy(alpha = 0.94f * reveal),
                            )
                        } else {
                            listOf(
                                Color.White.copy(alpha = 0.94f * reveal),
                                Color(0xFFF3F5FA).copy(alpha = 0.90f * reveal),
                            )
                        },
                        startY = topY,
                        endY = topY + trackH,
                    )
                    drawRoundRect(
                        brush = capsuleBrush,
                        topLeft = Offset(leftX, topY),
                        size = Size(trackW, trackH),
                        cornerRadius = radius,
                    )
                    val rimBrush = Brush.verticalGradient(
                        colors = if (dark) {
                            listOf(
                                Color.White.copy(alpha = 0.28f * reveal),
                                Color.White.copy(alpha = 0.08f * reveal),
                            )
                        } else {
                            listOf(
                                Color.White.copy(alpha = 0.95f * reveal),
                                colors.outline.copy(alpha = 0.24f * reveal),
                            )
                        },
                        startY = topY,
                        endY = topY + trackH,
                    )
                    drawRoundRect(
                        brush = rimBrush,
                        topLeft = Offset(leftX, topY),
                        size = Size(trackW, trackH),
                        cornerRadius = radius,
                        style = Stroke(width = 0.9.dp.toPx()),
                    )

                    val innerTop = topY + 14.dp.toPx()
                    val innerSpan = (trackH - 28.dp.toPx()).coerceAtLeast(1f)
                    val centerX = leftX + trackW / 2f
                    val thumbY = innerTop + smoothRatio * innerSpan

                    // Subtle center spine + active fill line
                    drawLine(
                        color = colors.onSurfaceVariantSummary.copy(alpha = 0.16f * reveal),
                        start = Offset(centerX, innerTop),
                        end = Offset(centerX, innerTop + innerSpan),
                        strokeWidth = 1.6.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = colors.primary.copy(alpha = 0.50f * reveal),
                        start = Offset(centerX, innerTop),
                        end = Offset(centerX, thumbY),
                        strokeWidth = 1.8.dp.toPx(),
                        cap = StrokeCap.Round,
                    )

                    // Node ticks with magnetic proximity scaling
                    val step = maxOf(1, nodes.size / 14)
                    for (idx in nodes.indices step step) {
                        val nodeRatio = if (nodes.size > 1) idx.toFloat() / nodes.lastIndex else 0.5f
                        val ny = innerTop + nodeRatio * innerSpan
                        val dist = abs(idx - selected).toFloat()
                        val proximity = (1f - dist / 2.2f).coerceIn(0f, 1f)
                        drawCircle(
                            color = colors.onSurfaceVariantSummary.copy(alpha = (0.30f + proximity * 0.48f) * reveal),
                            radius = (1.5.dp.toPx() + proximity * 1.1.dp.toPx()),
                            center = Offset(centerX, ny),
                        )
                    }

                    // Luminous ringed thumb dot
                    drawCircle(
                        color = colors.primary.copy(alpha = 0.22f * reveal),
                        radius = 7.5.dp.toPx(),
                        center = Offset(centerX, thumbY),
                    )
                    drawCircle(
                        color = if (dark) Color(0xFF1A1D24) else Color.White,
                        radius = 4.6.dp.toPx(),
                        center = Offset(centerX, thumbY),
                    )
                    drawCircle(
                        color = colors.primary,
                        radius = 3.2.dp.toPx(),
                        center = Offset(centerX, thumbY),
                    )
                }
            }
        }
    }
}

/** Isolates question-index scroll reads so scrolling past user turns never recomposes the chat list. */
@Composable
internal fun ChatQuestionRailOverlay(
    nodes: List<ConversationQuestionNode>,
    currentIndexState: State<Int>,
    onSelect: (ConversationQuestionNode) -> Unit,
    modifier: Modifier = Modifier,
) {
    ConversationQuestionRail(
        nodes = nodes,
        currentIndex = currentIndexState.value,
        onSelect = onSelect,
        modifier = modifier,
    )
}

/** Isolates bottom-sentinel scroll reads so crossing the bottom never recomposes the chat list. */
@Composable
internal fun ChatBackToBottomButton(
    canShow: Boolean,
    isAtBottomState: State<Boolean>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = canShow && !isAtBottomState.value,
        modifier = modifier,
        enter = fadeIn(tween(160)) + scaleIn(NexoMotion.overlaySpring(), initialScale = 0.80f),
        exit = fadeOut(tween(100)) + scaleOut(tween(120), targetScale = 0.86f),
    ) {
        val backToBottomInteraction = remember { MutableInteractionSource() }
        val backPressed by backToBottomInteraction.collectIsPressedAsState()
        Box(
            modifier = Modifier
                .size(42.dp)
                .nexoPressScale(backToBottomInteraction, enabled = true, pressedScale = 0.91f, label = "back-to-bottom")
                .nexoControlSurface(
                    cornerRadius = 21.dp,
                    elevated = true,
                    pressed = backPressed,
                    shadowElevation = 2.dp,
                )
                .clickable(
                    interactionSource = backToBottomInteraction,
                    indication = null,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = NexoIcons.ArrowDownward,
                contentDescription = stringResource(R.string.ui_back_to_bottom_32282e),
                modifier = Modifier.size(18.dp),
                tint = MiuixTheme.colorScheme.onSurface,
            )
        }
    }
}
