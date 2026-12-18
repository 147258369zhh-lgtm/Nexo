package io.github.mangi.nexo.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val ComposerControlPopupWidth = 248.dp
internal val ComposerAttachmentPopupWidth = 200.dp

private val SimpleModeAccent = Color(0xFF10B981)
private val ChatModeAccent = Color(0xFF3C8CFF)
private val PlanModeAccent = Color(0xFF8B6CFF)
private val GoalModeAccent = Color(0xFFF97316)
private val FullAccessAccent = Color(0xFF27C47B)
private val SmartApprovalAccent = Color(0xFFF59E0B)
private val ManualApprovalAccent = Color(0xFFEF536B)

/** Archery target bullseye icon for Plan workflow mode. */
private val TargetBullseyeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "TargetBullseye",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        // Outer ring
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(20.6f, 12f)
            arcTo(8.6f, 8.6f, 0f, true, true, 12f, 3.4f)
        }
        // Middle ring
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(17.1f, 12f)
            arcTo(5.1f, 5.1f, 0f, true, true, 12f, 6.9f)
        }
        // Center bullseye dot
        path(fill = SolidColor(Color.Black)) {
            moveTo(14.1f, 12f)
            arcTo(2.1f, 2.1f, 0f, true, true, 9.9f, 12f)
            arcTo(2.1f, 2.1f, 0f, true, true, 14.1f, 12f)
            close()
        }
        // Arrow shaft + fletching entering from top-right into bullseye
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(12f, 12f)
            lineTo(19.6f, 4.4f)
            moveTo(16.6f, 4.4f)
            lineTo(19.6f, 4.4f)
            lineTo(19.6f, 7.4f)
        }
    }.build()
}

internal val WorkflowMode.compactLabel: String
    get() = when (this) {
        WorkflowMode.SIMPLE -> "简单"
        WorkflowMode.CHAT -> "对话"
        WorkflowMode.PLAN -> "计划"
        WorkflowMode.GOAL -> "目标"
    }

internal val WorkflowMode.accent: Color
    get() = when (this) {
        WorkflowMode.SIMPLE -> SimpleModeAccent
        WorkflowMode.CHAT -> ChatModeAccent
        WorkflowMode.PLAN -> PlanModeAccent
        WorkflowMode.GOAL -> GoalModeAccent
    }

internal val WorkflowMode.semanticIcon: ImageVector
    get() = when (this) {
        WorkflowMode.SIMPLE -> Icons.Rounded.ChatBubbleOutline
        WorkflowMode.CHAT -> Icons.Rounded.AutoAwesome
        WorkflowMode.PLAN -> TargetBullseyeIcon
        WorkflowMode.GOAL -> Icons.Rounded.AllInclusive
    }

internal val WorkflowMode.popupBrief: String
    get() = when (this) {
        WorkflowMode.SIMPLE -> "轻快直接问答，不启用多步规划"
        WorkflowMode.CHAT -> "自由调用工具，复杂任务自主拆解"
        WorkflowMode.PLAN -> "先只读调研列清步骤，确认后执行"
        WorkflowMode.GOAL -> "持续推进直至达成，中途减少打断"
    }

internal val AgentPermissionMode.compactLabel: String
    get() = when (this) {
        AgentPermissionMode.FULL_ACCESS -> "全权"
        AgentPermissionMode.SMART_APPROVAL -> "智能"
        AgentPermissionMode.MANUAL_APPROVAL -> "审慎"
    }

internal val AgentPermissionMode.accent: Color
    get() = when (this) {
        AgentPermissionMode.FULL_ACCESS -> FullAccessAccent
        AgentPermissionMode.SMART_APPROVAL -> SmartApprovalAccent
        AgentPermissionMode.MANUAL_APPROVAL -> ManualApprovalAccent
    }

internal val AgentPermissionMode.semanticIcon: ImageVector
    get() = when (this) {
        AgentPermissionMode.FULL_ACCESS -> Icons.Rounded.Bolt
        AgentPermissionMode.SMART_APPROVAL -> Icons.Rounded.CheckCircle
        AgentPermissionMode.MANUAL_APPROVAL -> Icons.Rounded.Shield
    }

internal val AgentPermissionMode.settingsLabel: String
    get() = when (this) {
        AgentPermissionMode.FULL_ACCESS -> "完全访问"
        AgentPermissionMode.SMART_APPROVAL -> "智能审批"
        AgentPermissionMode.MANUAL_APPROVAL -> "手动审批"
    }

internal val AgentPermissionMode.popupBrief: String
    get() = when (this) {
        AgentPermissionMode.FULL_ACCESS -> "除四条安全红线外直接执行"
        AgentPermissionMode.SMART_APPROVAL -> "低风险直行，敏感操作再确认"
        AgentPermissionMode.MANUAL_APPROVAL -> "所有写入与外部操作逐项确认"
    }

internal val ReasoningEffort.thinkingLabel: String
    get() = when (this) {
        ReasoningEffort.OFF -> "关闭"
        ReasoningEffort.DEFAULT -> "标准"
        ReasoningEffort.MINIMAL -> "极简"
        ReasoningEffort.LOW -> "轻量"
        ReasoningEffort.MEDIUM -> "平衡"
        ReasoningEffort.HIGH -> "深入"
        ReasoningEffort.XHIGH -> "深入+"
        ReasoningEffort.MAX -> "最大"
    }

internal val ReasoningEffort.thinkingPopupSummary: String
    get() = when (this) {
        ReasoningEffort.OFF -> "不启用额外推理"
        ReasoningEffort.DEFAULT -> "由模型自动决定推理深度"
        ReasoningEffort.MINIMAL -> "优先速度，只做必要推理"
        ReasoningEffort.LOW -> "适合日常问答与快速处理"
        ReasoningEffort.MEDIUM -> "速度与推理质量平衡"
        ReasoningEffort.HIGH -> "适合复杂分析与规划"
        ReasoningEffort.XHIGH -> "用于高难任务与长链路推理"
        ReasoningEffort.MAX -> "消耗更多时间与上下文"
    }

internal val ReasoningEffort.thinkingAccent: Color
    get() = when (this) {
        ReasoningEffort.OFF -> Color(0xFF8D939E)
        ReasoningEffort.DEFAULT -> Color(0xFF2FA4B8)
        ReasoningEffort.MINIMAL -> Color(0xFF4F86FF)
        ReasoningEffort.LOW -> Color(0xFF6B77EB)
        ReasoningEffort.MEDIUM -> Color(0xFF936EEB)
        ReasoningEffort.HIGH -> Color(0xFFC06AD4)
        ReasoningEffort.XHIGH -> Color(0xFFE0629B)
        ReasoningEffort.MAX -> Color(0xFFEF6A5B)
    }

/** Clean single-layer popup header with optional status badge or dismiss icon. */
@Composable
internal fun ComposerPopupHeader(
    title: String,
    badgeText: String? = null,
    badgeAccent: Color = MiuixTheme.colorScheme.primary,
    onClose: (() -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 28.dp)
            .padding(start = 6.dp, end = 2.dp, top = 1.dp, bottom = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
            color = colors.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!badgeText.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(badgeAccent.copy(alpha = 0.14f))
                    .padding(horizontal = 6.5.dp, vertical = 2.dp),
            ) {
                Text(
                    text = badgeText,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                    color = badgeAccent,
                    maxLines = 1,
                )
            }
        }
        if (onClose != null) {
            NexoGlassIconButton(onClick = onClose, size = 26.dp, elevated = false) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_close),
                    modifier = Modifier.size(14.dp),
                    tint = colors.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
internal fun ComposerPopupSectionLabel(text: String, accent: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 7.dp, end = 6.dp, top = 3.dp, bottom = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(Modifier.size(4.5.dp).background(accent, CircleShape))
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Clean borderless popup option row inside a single-border [ComposerPopup].
 * Zero nested glass borders; subtle tonal accent fill + check icon ONLY on the selected row.
 */
@Composable
internal fun ComposerPopupOptionRow(
    title: String,
    summary: String? = null,
    selected: Boolean = false,
    accent: Color = MiuixTheme.colorScheme.primary,
    enabled: Boolean = true,
    hasChildren: Boolean = false,
    leading: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val rowShape = remember { smoothShape(11.dp) }
    val rowBg by animateColorAsState(
        targetValue = when {
            selected -> accent.copy(alpha = if (dark) 0.18f else 0.11f)
            pressed && enabled -> colors.onSurface.copy(alpha = if (dark) 0.09f else 0.055f)
            else -> Color.Transparent
        },
        animationSpec = tween(140),
        label = "popup-row-bg",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.975f, label = "popup-opt-$title")
            .clip(rowShape)
            .background(rowBg, rowShape)
            .clickable(interactionSource = interaction, indication = nexoRippleIndication(), enabled = enabled, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        leading()
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = colors.onSurface.copy(alpha = if (enabled) 1f else 0.45f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp, lineHeight = 13.5.sp),
                    color = colors.onSurfaceVariantSummary.copy(alpha = if (enabled) 0.92f else 0.45f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = "已选择", modifier = Modifier.size(15.dp), tint = accent)
        } else if (hasChildren) {
            Icon(Icons.Rounded.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary.copy(alpha = 0.78f))
        }
    }
}

/** Borderless tonal icon badge used inside popup rows. */
@Composable
internal fun ComposerPopupIconBadge(
    icon: ImageVector,
    accent: Color,
    selected: Boolean = false,
    enabled: Boolean = true,
) {
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    val shape = remember { smoothShape(8.dp) }
    val bg = if (selected) accent else accent.copy(alpha = if (dark) 0.16f else 0.11f)
    val tint = if (selected) Color.White else accent.copy(alpha = if (enabled) 1f else 0.45f)
    Box(
        modifier = Modifier.size(26.dp).clip(shape).background(bg, shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(15.dp), tint = tint)
    }
}

/** Custom crisp Canvas graded signal-bar / energy-level icon for [ReasoningEffort] (zero Hanzi). */
@Composable
internal fun ThinkingEffortLevelBadge(effort: ReasoningEffort, selected: Boolean) {
    val accent = effort.thinkingAccent
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    val shape = remember { smoothShape(8.dp) }
    val bg = if (selected) accent else accent.copy(alpha = if (dark) 0.16f else 0.11f)
    val glyphTint = if (selected) Color.White else accent
    Box(
        modifier = Modifier.size(26.dp).clip(shape).background(bg, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (effort == ReasoningEffort.DEFAULT) {
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(15.dp), tint = glyphTint)
        } else {
            ThinkingSignalBarsCanvas(effort = effort, tint = glyphTint, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun ThinkingSignalBarsCanvas(effort: ReasoningEffort, tint: Color, modifier: Modifier = Modifier) {
    val activeBars = when (effort) {
        ReasoningEffort.OFF -> 0
        ReasoningEffort.MINIMAL -> 1
        ReasoningEffort.LOW -> 2
        ReasoningEffort.MEDIUM -> 3
        ReasoningEffort.HIGH -> 4
        ReasoningEffort.XHIGH, ReasoningEffort.MAX -> 5
        ReasoningEffort.DEFAULT -> 3
    }
    val showPeakSpark = effort == ReasoningEffort.MAX
    Canvas(modifier = modifier) {
        val barCount = 5
        val w = size.width
        val h = size.height
        val padX = w * 0.08f
        val padBottom = h * 0.12f
        val topLimit = if (showPeakSpark) h * 0.24f else h * 0.14f
        val usableW = w - padX * 2f
        val gap = usableW * 0.10f
        val barW = ((usableW - gap * (barCount - 1)) / barCount).coerceAtLeast(1.6.dp.toPx())
        val maxBarH = h - padBottom - topLimit
        val minBarH = maxBarH * 0.30f
        val radius = CornerRadius(barW * 0.5f, barW * 0.5f)
        for (i in 0 until barCount) {
            val barH = minBarH + (maxBarH - minBarH) * (i.toFloat() / (barCount - 1))
            val left = padX + i * (barW + gap)
            drawRoundRect(
                color = if (i < activeBars) tint else tint.copy(alpha = 0.24f),
                topLeft = Offset(left, h - padBottom - barH),
                size = Size(barW, barH),
                cornerRadius = radius,
            )
        }
        if (effort == ReasoningEffort.OFF) {
            drawLine(
                color = tint.copy(alpha = 0.85f),
                start = Offset(w * 0.16f, h * 0.84f),
                end = Offset(w * 0.84f, h * 0.16f),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round,
            )
        } else if (showPeakSpark) {
            val peakCenterX = padX + (barCount - 1) * (barW + gap) + barW * 0.5f
            drawCircle(color = tint, radius = 1.6.dp.toPx(), center = Offset(peakCenterX, h * 0.11f))
        }
    }
}

/** Clean single-border Mode & Permission popup using semantic rounded vector icons. */
@Composable
internal fun SessionControlsPopup(
    show: Boolean,
    anchorLeftPx: Int,
    workflowMode: WorkflowMode,
    permissionMode: AgentPermissionMode,
    enabled: Boolean,
    popupAnchorTopPx: Int,
    popupMaxHeight: Dp,
    onWorkflowModeChange: (WorkflowMode) -> Unit,
    onPermissionModeChange: (AgentPermissionMode) -> Unit,
    onDismiss: () -> Unit,
    anchorTopPxProvider: (() -> Int)? = null,
    maxHeightProvider: (() -> Dp)? = null,
) {
    ComposerPopup(
        show = show,
        anchorTopPx = popupAnchorTopPx,
        onDismiss = onDismiss,
        maxHeight = popupMaxHeight,
        width = ComposerControlPopupWidth,
        anchorLeftPx = anchorLeftPx,
        alignment = if (androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Ltr) {
            PopupPositionProvider.Align.TopStart
        } else {
            PopupPositionProvider.Align.TopEnd
        },
        opaqueSurface = false,
        anchorTopPxProvider = anchorTopPxProvider,
        maxHeightProvider = maxHeightProvider,
    ) {
        SessionControlsContent(workflowMode, permissionMode, enabled, onWorkflowModeChange, onPermissionModeChange, onDismiss)
    }
}

@Composable
internal fun SessionControlsContent(
    workflowMode: WorkflowMode,
    permissionMode: AgentPermissionMode,
    enabled: Boolean,
    onWorkflowModeChange: (WorkflowMode) -> Unit,
    onPermissionModeChange: (AgentPermissionMode) -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ComposerPopupHeader(title = "运行与审批", onClose = onDismiss)
        ComposerPopupSectionLabel("运行模式", workflowMode.accent)
        listOf(WorkflowMode.SIMPLE, WorkflowMode.CHAT, WorkflowMode.PLAN, WorkflowMode.GOAL).forEach { option ->
            val isSelected = workflowMode == option
            ComposerPopupOptionRow(
                title = option.title,
                summary = option.popupBrief,
                selected = isSelected,
                accent = option.accent,
                enabled = enabled,
                leading = { ComposerPopupIconBadge(option.semanticIcon, option.accent, isSelected, enabled) },
                onClick = { onWorkflowModeChange(option) },
            )
        }
        io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
        ComposerPopupSectionLabel("审批权限", permissionMode.accent)
        AgentPermissionMode.entries.forEach { option ->
            val isSelected = permissionMode == option
            ComposerPopupOptionRow(
                title = option.settingsLabel,
                summary = option.popupBrief,
                selected = isSelected,
                accent = option.accent,
                enabled = enabled,
                leading = { ComposerPopupIconBadge(option.semanticIcon, option.accent, isSelected, enabled) },
                onClick = { onPermissionModeChange(option) },
            )
        }
    }
}

/** 思考强度选择：双轨星核按钮 + 清晰单描边分级能量条弹层。 */
@Composable
internal fun ThinkingEffortChip(
    effort: ReasoningEffort,
    options: List<ReasoningEffort>,
    enabled: Boolean,
    popupAnchorTopPx: Int,
    popupMaxHeight: Dp,
    onEffortChange: (ReasoningEffort) -> Unit,
    anchorTopPxProvider: (() -> Int)? = null,
    maxHeightProvider: (() -> Dp)? = null,
    modifier: Modifier = Modifier,
) {
    var showPopup by remember { mutableStateOf(false) }
    val active = effort != ReasoningEffort.OFF
    val menuEnabled = enabled && options.size > 1
    LaunchedEffect(menuEnabled) { if (!menuEnabled) showPopup = false }
    val contentColorState = animateColorAsState(
        targetValue = if (active) effort.thinkingAccent else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        animationSpec = tween(durationMillis = 180),
        label = "thinking_content",
    )
    val orbitRotationState = animateFloatAsState(
        targetValue = (if (showPopup) 30f else 0f) + effort.ordinal * 18f,
        animationSpec = NexoMotion.jellyBounceSpring(),
        label = "thinking_orbit_rot",
    )
    val coreScaleState = animateFloatAsState(
        targetValue = if (active) 1f else 0.72f,
        animationSpec = NexoMotion.jellyBounceSpring(),
        label = "thinking_core_scale",
    )
    val desc = stringResource(R.string.chat_reasoning_effort, effort.displayName)
    Box(modifier = modifier) {
        NexoGlassIconButton(
            onClick = { showPopup = !showPopup },
            enabled = menuEnabled,
            size = ComposerActionButtonSize,
            accent = if (active) effort.thinkingAccent else MiuixTheme.colorScheme.primary,
            selected = active || (showPopup && menuEnabled),
            elevated = false,
        ) {
            ComposerThinkingGlyph(contentColorState, active, orbitRotationState, coreScaleState, desc)
        }
        ComposerPopup(
            show = showPopup && menuEnabled,
            anchorTopPx = popupAnchorTopPx,
            onDismiss = { showPopup = false },
            maxHeight = popupMaxHeight,
            width = ComposerControlPopupWidth,
            anchorTopPxProvider = anchorTopPxProvider,
            maxHeightProvider = maxHeightProvider,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ComposerPopupHeader(title = "思考强度", badgeText = effort.thinkingLabel, badgeAccent = effort.thinkingAccent)
                options.forEach { option ->
                    val isSelected = option == effort
                    ComposerPopupOptionRow(
                        title = option.thinkingLabel,
                        summary = option.thinkingPopupSummary,
                        selected = isSelected,
                        accent = option.thinkingAccent,
                        enabled = true,
                        leading = { ThinkingEffortLevelBadge(option, isSelected) },
                        onClick = {
                            onEffortChange(option)
                            showPopup = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ComposerThinkingGlyph(
    tintState: State<Color>,
    active: Boolean,
    orbitRotationDegState: State<Float>,
    coreScaleState: State<Float>,
    contentDescription: String,
) {
    Canvas(modifier = Modifier.size(20.dp).semantics { this.contentDescription = contentDescription }) {
        val tint = tintState.value
        val orbitRotationDeg = orbitRotationDegState.value
        val coreScale = coreScaleState.value
        val sw = 1.6.dp.toPx()
        val rx = size.width * 0.43f
        val ry = size.height * 0.19f
        val ovalTopLeft = Offset(center.x - rx, center.y - ry)
        val ovalSize = Size(rx * 2f, ry * 2f)
        for (i in 0..1) {
            val angle = if (i == 0) 32f else -32f
            with(drawContext.canvas) {
                save()
                translate(center.x, center.y)
                rotate(angle + orbitRotationDeg)
                translate(-center.x, -center.y)
                drawOval(
                    color = tint.copy(alpha = if (active) 0.92f else 0.78f),
                    topLeft = ovalTopLeft,
                    size = ovalSize,
                    style = Stroke(width = sw),
                )
                restore()
            }
        }
        val coreR = (2.3.dp.toPx() * coreScale).coerceAtLeast(1.2f)
        if (active) drawCircle(color = tint.copy(alpha = 0.25f), radius = coreR * 1.85f, center = center)
        drawCircle(color = tint, radius = coreR, center = center)
    }
}
