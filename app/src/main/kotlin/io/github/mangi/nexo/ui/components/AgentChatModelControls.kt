package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.rememberIsForegroundAnimationActive
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.model.AgentContextUsageUi
import io.github.mangi.nexo.ui.model.formatCompactTokenCount
import io.github.mangi.nexo.ui.model.formatContextUsage
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.unit.dp

private val ContextGreenStart = Color(0xFF10B981)
private val ContextGreenVibrant = Color(0xFF22C55E)
private val ContextAmberMid = Color(0xFFF59E0B)
private val ContextOrangeHigh = Color(0xFFF97316)
private val ContextRedCritical = Color(0xFFEF4444)

/**
 * 上下文占用连续色彩映射：
 * 0% 翡翠绿起步 → 45%~70% 暖琥珀 → 70%~88% 珊瑚橙 → 88%~100% 绯红临界。
 */
internal fun contextUsageRingColor(progress: Float): Color {
    val p = progress.coerceIn(0f, 1f)
    return when {
        p <= 0.45f -> lerp(ContextGreenStart, ContextGreenVibrant, (p / 0.45f).coerceIn(0f, 1f))
        p <= 0.70f -> lerp(ContextGreenVibrant, ContextAmberMid, ((p - 0.45f) / 0.25f).coerceIn(0f, 1f))
        p <= 0.88f -> lerp(ContextAmberMid, ContextOrangeHigh, ((p - 0.70f) / 0.18f).coerceIn(0f, 1f))
        else -> lerp(ContextOrangeHigh, ContextRedCritical, ((p - 0.88f) / 0.12f).coerceIn(0f, 1f))
    }
}

private fun contextUsageStatusLabel(progress: Float?): String = when {
    progress == null || progress <= 0.01f -> "充裕"
    progress <= 0.45f -> "充裕"
    progress <= 0.72f -> "适中"
    progress <= 0.88f -> "偏高"
    else -> "触顶"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AgentContextUsageButton(
    usage: AgentContextUsageUi,
    popupAnchorTopPx: Int,
    popupMaxHeight: Dp,
    isCompacting: Boolean = false,
    onCompact: () -> Unit = {},
    onConfigure: () -> Unit = {},
    canCompact: Boolean = false,
    anchorTopPxProvider: (() -> Int)? = null,
    maxHeightProvider: (() -> Dp)? = null,
    modifier: Modifier = Modifier,
) {
    var showPopup by remember { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val locale = LocalConfiguration.current.locales[0]
    val noUsage = stringResource(R.string.context_no_previous_usage)
    val noLimit = stringResource(R.string.context_no_model_limit)
    val summary = remember(usage, locale, noUsage, noLimit) {
        formatContextUsage(usage, noUsage, noLimit, locale)
    }

    val rawProgress = usage.progress ?: 0f
    val clampedProgress = rawProgress.coerceIn(0f, 1f)
    val animatedProgressState = animateFloatAsState(
        targetValue = clampedProgress,
        animationSpec = spring(dampingRatio = 0.66f, stiffness = 240f),
        label = "context-ring-progress",
    )
    val targetRingColor = contextUsageRingColor(rawProgress)
    val ringColorState = animateColorAsState(
        targetValue = targetRingColor,
        animationSpec = tween(durationMillis = 280),
        label = "context-ring-color",
    )
    val startColor = contextUsageRingColor((rawProgress * 0.45f).coerceIn(0f, 1f))
    val description = stringResource(R.string.context_usage_description, summary.replace('\n', ' '))

    Box(modifier) {
        Box(
            modifier = Modifier
                .size(ComposerActionButtonSize)
                .nexoPressScale(interaction, enabled = true, pressedScale = 0.86f, label = "context-usage")
                .nexoEmbeddedIconSurface(ComposerActionButtonSize / 2, accent = targetRingColor, selected = showPopup, pressed = pressed)
                .clip(CircleShape)
                .semantics { contentDescription = description }
                .combinedClickable(
                    interactionSource = interaction,
                    indication = nexoRippleIndication(),
                    role = Role.Button,
                    onClick = { showPopup = true },
                    onLongClick = onConfigure,
                ),
            contentAlignment = Alignment.Center,
        ) {
            ContextGradientRingCanvas(
                progressState = animatedProgressState,
                targetProgress = clampedProgress,
                hasMeasuredTokens = usage.progress != null && (usage.contextTokens ?: 0) > 0,
                startColor = startColor,
                targetEndColor = targetRingColor,
                endColorState = ringColorState,
                trackColor = colors.onSurface.copy(alpha = 0.14f),
                isCompacting = isCompacting,
                ringSize = ComposerContextRingSize,
                strokeWidth = ComposerContextRingStroke,
                showCenterDot = false,
            )
        }

        ComposerPopup(
            show = showPopup,
            anchorTopPx = popupAnchorTopPx,
            maxHeight = popupMaxHeight,
            onDismiss = { showPopup = false },
            width = ComposerAttachmentPopupWidth,
            opaqueSurface = false,
            anchorTopPxProvider = anchorTopPxProvider,
            maxHeightProvider = maxHeightProvider,
        ) {
            val ringColor = ringColorState.value
            val animatedProgress = animatedProgressState.value
            val dark = colors.surface.luminance() < 0.42f
            val summaryWellShape = remember { smoothShape(12.dp) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                ComposerPopupHeader(
                    title = stringResource(R.string.context_compaction),
                    badgeText = contextUsageStatusLabel(usage.progress),
                    badgeAccent = ringColor,
                )

                // Clean borderless tonal summary well inside single-border ComposerPopup
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(summaryWellShape)
                        .background(
                            colors.onSurface.copy(alpha = if (dark) 0.065f else 0.042f),
                            summaryWellShape,
                        )
                        .padding(horizontal = 9.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Box(
                            modifier = Modifier.size(40.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ContextGradientRingCanvas(
                                progressState = animatedProgressState,
                                targetProgress = clampedProgress,
                                hasMeasuredTokens = usage.progress != null && (usage.contextTokens ?: 0) > 0,
                                startColor = startColor,
                                targetEndColor = targetRingColor,
                                endColorState = ringColorState,
                                trackColor = colors.onSurface.copy(alpha = 0.12f),
                                isCompacting = isCompacting,
                                ringSize = 38.dp,
                                strokeWidth = 3.4.dp,
                                showCenterDot = false,
                            )
                            NexoSingleLineText(
                                text = if (usage.progress != null) {
                                    "${(rawProgress * 100f).roundToInt()}%"
                                } else {
                                    "0%"
                                },
                                style = MiuixTheme.textStyles.footnote2.copy(
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = ringColor,
                            )
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            NexoSingleLineText(
                                text = if (usage.contextTokens != null && usage.contextWindow != null && usage.contextWindow > 0) {
                                    "${formatCompactTokenCount(usage.contextTokens, locale)} / ${formatCompactTokenCount(usage.contextWindow, locale)}"
                                } else if (usage.contextWindow != null && usage.contextWindow > 0) {
                                    "上限 ${formatCompactTokenCount(usage.contextWindow, locale)}"
                                } else {
                                    summary
                                },
                                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                color = colors.onSurface,
                            )
                            Text(
                                text = when {
                                    usage.contextWindow == null -> summary
                                    usage.contextTokens == null -> stringResource(R.string.context_usage_after_response)
                                    else -> stringResource(R.string.context_usage_previous_response, summary)
                                },
                                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp, lineHeight = 13.5.sp),
                                color = colors.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    // 连续绿→黄→橙→红渐变比例尺条
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(CircleShape)
                            .background(colors.onSurface.copy(alpha = 0.10f)),
                    ) {
                        val barFraction = if (usage.progress != null) animatedProgress.coerceIn(0.06f, 1f) else 0.08f
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(barFraction)
                                .height(5.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(ContextGreenStart, ringColor),
                                    ),
                                ),
                        )
                    }
                }

                if (canCompact && !isCompacting) {
                    AttachmentPopupOption(
                        title = stringResource(R.string.context_compact_action),
                        icon = ConversationActionIcons.CompactContext,
                        accent = ringColor,
                    ) {
                        showPopup = false
                        onCompact()
                    }
                }
                AttachmentPopupOption(
                    title = "上下文预算设置",
                    icon = NexoIcons.Tune,
                    accent = colors.primary,
                    hasChildren = true,
                ) {
                    showPopup = false
                    onConfigure()
                }
            }
        }
    }
}

@Composable
private fun ContextGradientRingCanvas(
    progressState: androidx.compose.runtime.State<Float>,
    targetProgress: Float,
    hasMeasuredTokens: Boolean,
    startColor: Color,
    targetEndColor: Color,
    endColorState: androidx.compose.runtime.State<Color>,
    trackColor: Color,
    isCompacting: Boolean,
    ringSize: Dp,
    strokeWidth: Dp,
    showCenterDot: Boolean = true,
) {
    val foregroundAnimating = rememberIsForegroundAnimationActive()
    val spinAngleState = if (isCompacting && foregroundAnimating) {
        val transition = rememberInfiniteTransition(label = "context-compact-spin")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1050, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "compact-angle",
        )
    } else {
        null
    }

    val criticalPulseState = if (!isCompacting && targetProgress >= 0.88f && foregroundAnimating) {
        val transition = rememberInfiniteTransition(label = "context-critical-pulse")
        transition.animateFloat(
            initialValue = 0.14f,
            targetValue = 0.36f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "critical-alpha",
        )
    } else {
        null
    }

    val drawMod = remember(
        strokeWidth, trackColor, isCompacting, hasMeasuredTokens, startColor, targetEndColor,
        progressState, endColorState, spinAngleState, criticalPulseState,
    ) {
        Modifier.drawWithCache {
            val sw = strokeWidth.toPx()
            val diameter = (size.minDimension - sw * 1.35f).coerceAtLeast(2f)
            val radius = diameter * 0.5f
            val topLeft = Offset((size.width - diameter) * 0.5f, (size.height - diameter) * 0.5f)
            val arcSize = Size(diameter, diameter)
            val arcStroke = Stroke(width = sw, cap = StrokeCap.Round)
            val compactBrush = Brush.linearGradient(listOf(ContextGreenStart, targetEndColor))
            val arcStart = Offset(topLeft.x, topLeft.y)
            val arcEnd = Offset(topLeft.x + diameter, topLeft.y + diameter)
            val steadyArcBrush = Brush.linearGradient(
                colors = listOf(startColor, targetEndColor),
                start = arcStart,
                end = arcEnd,
            )
            onDrawBehind {
                val progress = progressState.value
                val endColor = endColorState.value
                val criticalPulse = criticalPulseState?.value ?: if (!isCompacting && progress >= 0.88f) 0.24f else 0f
                if (criticalPulse > 0f) {
                    drawCircle(
                        color = endColor.copy(alpha = criticalPulse),
                        radius = radius + sw * 0.9f,
                        center = center,
                    )
                }

                // 底轨圆环
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = arcStroke,
                )

                if (isCompacting) {
                    val brush = if (endColor == targetEndColor) {
                        compactBrush
                    } else {
                        Brush.linearGradient(listOf(ContextGreenStart, endColor))
                    }
                    drawArc(
                        brush = brush,
                        startAngle = -90f + (spinAngleState?.value ?: 0f),
                        sweepAngle = 118f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = arcStroke,
                    )
                } else {
                    // 新会话无上下文时保持轻细起弧；随真实用量增长顺时针顺滑铺满，保留纯净中空环心（无中心圆点）
                    val sweep = if (!hasMeasuredTokens) {
                        20f
                    } else {
                        (progress * 360f).coerceIn(14f, 360f)
                    }
                    val arcBrush = if (endColor == targetEndColor) {
                        steadyArcBrush
                    } else {
                        Brush.linearGradient(
                            colors = listOf(startColor, endColor),
                            start = arcStart,
                            end = arcEnd,
                        )
                    }
                    drawArc(
                        brush = arcBrush,
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = arcStroke,
                    )
                }
            }
        }
    }
    Spacer(modifier = Modifier.size(ringSize).then(drawMod))
}
