package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.kernel.api.*
import io.github.zhh_lgtm.nexo.ui.foundation.LocalAppearanceSettings
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.rememberNexoPressIndication
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonCornerRadius
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonMinHeight
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class WorkflowUsage(val rounds: Long, val tools: Long, val durationMs: Long)

internal fun GoalSpec.needsCriteria() = completionCriteria.isEmpty()

internal fun GoalSpec.budgetText(usage: WorkflowUsage?): String {
    val preset = GOAL_BUDGET_PRESETS.find {
        budget.hardRounds == it.rounds && budget.hardToolCalls == it.tools &&
            budget.hardDurationMs == it.minutes * 60_000L
    }
    fun count(used: Long?, cap: Number?, unit: String): String? = cap?.let {
        (used?.let { n -> "$n / " }.orEmpty()) + "$it $unit"
    }
    val limits = listOfNotNull(
        count(usage?.rounds, budget.hardRounds, "轮"),
        count(usage?.tools, budget.hardToolCalls, "次调用"),
        count(usage?.durationMs?.div(60_000), budget.hardDurationMs?.div(60_000), "分钟"),
    )
    val label = if (usage != null) "已用预算" else preset?.label ?: "预算上限"
    return if (limits.isEmpty()) "使用默认预算" else (listOf(label) + limits).joinToString(" · ")
}

internal fun GoalState.label() = when (this) {
    GoalState.DRAFT -> "待确认"
    GoalState.WAITING_PLAN_APPROVAL -> "待审阅计划"
    GoalState.RUNNING -> "推进中"
    GoalState.PAUSED -> "已暂停"
    GoalState.WAITING_USER -> "等待回答"
    GoalState.BUDGET_PAUSED -> "预算已用尽"
    GoalState.VERIFYING -> "核验中"
    GoalState.COMPLETED -> "已完成"
    GoalState.FAILED -> "执行失败"
    GoalState.CANCELLED -> "已取消"
}

/**
 * Unified clipped dialog/workflow button that honors user DIY button corner radius & height
 * and keeps press indication strictly inside the visible surface (zero outer-box ripple bleed).
 */
@Composable
internal fun WorkflowButton(
    label: String,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    destructive: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val dark = colors.surface.luminance() < 0.42f
    val radius = resolveNexoButtonCornerRadius(14.dp, tokens.cornerRadiusScale, appearance.buttonCornerScale)
    val visualHeight = resolveNexoButtonMinHeight(40.dp, appearance.buttonHeightScale)
    val shape = remember(radius) { RoundedCornerShape(radius) }
    val interaction = remember { MutableInteractionSource() }
    val indication = rememberNexoPressIndication()
    val containerColor = when {
        !enabled -> colors.onSurface.copy(alpha = if (dark) 0.08f else 0.06f)
        destructive && primary -> colors.error
        destructive -> colors.error.copy(alpha = if (dark) 0.18f else 0.10f)
        primary -> colors.primary
        else -> colors.onSurface.copy(alpha = if (dark) 0.11f else 0.07f)
    }
    val contentColor = when {
        !enabled -> colors.onSurfaceVariantSummary.copy(alpha = 0.6f)
        destructive && primary -> colors.onError
        destructive -> colors.error
        primary -> colors.onPrimary
        else -> colors.onSurface
    }
    val borderColor = when {
        destructive && !primary && enabled -> colors.error.copy(alpha = if (dark) 0.34f else 0.24f)
        !primary && enabled -> colors.onSurface.copy(alpha = if (dark) 0.12f else 0.08f)
        else -> Color.Transparent
    }
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(visualHeight)
                .clip(shape)
                .background(containerColor, shape)
                .then(if (borderColor != Color.Transparent) Modifier.border(0.6.dp, borderColor, shape) else Modifier)
                .indication(interaction, indication)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            NexoSingleLineText(
                text = label,
                color = contentColor,
                style = MiuixTheme.textStyles.body2.copy(
                    fontWeight = if (primary || destructive) FontWeight.SemiBold else FontWeight.Medium,
                ),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
internal fun WorkflowDetail(text: String, warning: Boolean = false) {
    val colors = MiuixTheme.colorScheme
    Text(text, style = MiuixTheme.textStyles.footnote1,
        color = if (warning) colors.error else colors.onSurfaceVariantSummary)
}

@Composable
internal fun WorkflowHeadline(text: String) {
    Text(text, style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
        color = MiuixTheme.colorScheme.onSurface)
}

@Composable
internal fun WorkflowStepList(plan: PlanDocument, preview: Boolean = false) {
    var showAll by rememberSaveable(plan.planId.value) { mutableStateOf(false) }
    val visible = if (preview && !showAll) plan.steps.take(3) else plan.steps
    val tokens = LocalNexoThemeTokens.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(tokens.surface.nestedWell)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        visible.forEachIndexed { index, step ->
            key(plan.planId.value, step.id) {
                WorkflowStep(index, step, plan.progress[step.id], preview, index < visible.lastIndex)
            }
        }
        if (preview && plan.steps.size > 3) {
            WorkflowButton(
                label = if (showAll) "收起步骤" else "展开全部 ${plan.steps.size} 步",
                primary = false,
                onClick = { showAll = !showAll },
            )
        }
    }
}

@Composable
private fun WorkflowStep(index: Int, step: PlanStep, progress: PlanStepProgress?, preview: Boolean, connected: Boolean) {
    val colors = MiuixTheme.colorScheme
    var expanded by rememberSaveable(step.title, step.verification) { mutableStateOf(!preview) }
    val status = when (progress?.state) {
        PlanStepState.RUNNING -> "进行中"
        PlanStepState.DONE -> "已完成"
        PlanStepState.BLOCKED -> "受阻"
        else -> null
    }
    val stepColor = when (progress?.state) {
        PlanStepState.DONE -> Color(0xFF10B981)
        PlanStepState.BLOCKED -> colors.error
        else -> colors.primary
    }
    val action = if (preview) Modifier else Modifier.clip(RoundedCornerShape(10.dp))
        .clickable(role = Role.Button) { expanded = !expanded }
        .semantics { stateDescription = if (expanded) "已展开核验" else "核验已收起" }
    Row(action.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min = 44.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.padding(top = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(24.dp).background(stepColor.copy(.12f), CircleShape), contentAlignment = Alignment.Center) {
                if (progress?.state == PlanStepState.DONE) Icon(NexoIcons.Check, "已完成", Modifier.size(14.dp), tint = stepColor)
                else Text((index + 1).toString(), color = stepColor, style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold))
            }
            if (connected) Box(Modifier.padding(top = 3.dp).width(1.dp).fillMaxHeight().background(stepColor.copy(.18f)))
        }
        Column(Modifier.weight(1f).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(step.title, style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
            if (status != null && (progress?.state != PlanStepState.DONE || !preview)) {
                WorkflowDetail(listOf(status, progress?.detail.orEmpty()).filter(String::isNotBlank).joinToString(" · "),
                    progress?.state == PlanStepState.BLOCKED)
            }
            if (expanded) {
                if (step.description.isNotBlank() && step.description != step.title) WorkflowDetail(step.description)
                if (step.dependsOn.isNotEmpty()) WorkflowDetail("依赖 · " + step.dependsOn.joinToString())
                if (step.verification.isNotBlank() && step.verification != "核对执行结果") {
                    WorkflowDetail("核验 · ${step.verification}")
                }
            }
        }
        if (!preview) Icon(if (expanded) NexoIcons.ExpandMore else NexoIcons.ChevronRight, null,
            Modifier.padding(top = 13.dp).size(16.dp), tint = colors.onSurfaceVariantSummary)
    }
}
