package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFrostedSurface
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFloatingDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.rememberNexoPressIndication
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class PendingActionKind { Input, Approval, Plan, Goal }

data class ConversationPendingActionItem(
    val kind: PendingActionKind,
    val id: String,
    val summary: String,
    val runId: String? = null,
    val questionCount: Int = 1,
    val optionCount: Int = 0,
    val expanded: Boolean = false,
)

fun WorkflowSnapshot.workflowDecisions(): List<ConversationPendingActionItem> = buildList {
    checklist?.takeIf { it.reviewOnly }?.let {
        add(ConversationPendingActionItem(PendingActionKind.Plan,
            "$scopeId/${it.planId.value}/${it.revision}/PLAN_REVIEW", "待审阅计划 · ${it.steps.size} 步"))
    }
    goal?.let {
        val title = when (it.state) {
            GoalState.DRAFT -> "待确认目标"
            GoalState.WAITING_PLAN_APPROVAL -> "待确认目标计划"
            GoalState.BUDGET_PAUSED -> "预算到限"
            GoalState.WAITING_USER -> "目标等待确认"
            else -> return@let
        }
        add(ConversationPendingActionItem(PendingActionKind.Goal,
            "$scopeId/${it.goalId.value}/${it.revision}/${it.state}", "$title · ${it.objective}"))
    }
}

@Composable
fun PendingActionBadge(count: Int, open: () -> Unit) {
    if (count == 0) return
    Box(Modifier.heightIn(min = 44.dp).clickable(role = Role.Button, onClick = open), contentAlignment = Alignment.Center) {
        Text("待处理 ($count)", modifier = Modifier.background(MiuixTheme.colorScheme.primary.copy(.12f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 5.dp), maxLines = 1,
            style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.primary)
    }
}

@Composable
fun PendingDot() {
    Box(Modifier.size(8.dp).background(Color(0xFFF59E0B), CircleShape)
        .semantics { contentDescription = "有待处理事项" })
}

/**
 * Refined floating dock strip anchored directly above the chat composer.
 * Consolidates pending questions, approvals, plan reviews, and live goal status in thumb reach.
 */
@Composable
fun PendingActionBar(
    summary: String,
    open: () -> Unit,
    action: String = "去处理",
    kind: PendingActionKind? = null,
    extraCount: Int = 0,
    onOpenAll: (() -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val accent = when (kind) {
        PendingActionKind.Approval -> colors.error
        PendingActionKind.Goal -> Color(0xFFF59E0B)
        PendingActionKind.Plan -> colors.primary
        PendingActionKind.Input -> colors.primary
        null -> colors.primary
    }
    val icon = when (kind) {
        PendingActionKind.Approval -> NexoIcons.GppMaybe
        PendingActionKind.Goal -> NexoIcons.AllInclusive
        PendingActionKind.Plan -> NexoIcons.CheckCircle
        PendingActionKind.Input -> NexoIcons.AutoAwesome
        null -> NexoIcons.AutoAwesome
    }
    NexoFrostedSurface(cornerRadius = 18.dp, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(
                    interactionSource = null,
                    indication = rememberNexoPressIndication(),
                    role = Role.Button,
                    onClick = open,
                )
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = if (dark) 0.20f else 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = accent)
            }
            NexoSingleLineText(
                text = summary,
                modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurface,
            )
            if (extraCount > 0 && onOpenAll != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.onSurface.copy(alpha = if (dark) 0.12f else 0.07f))
                        .clickable(role = Role.Button, onClick = onOpenAll)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "+$extraCount",
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(accent.copy(alpha = if (dark) 0.22f else 0.12f))
                    .padding(horizontal = 11.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = action,
                    color = accent,
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

@Composable
internal fun DecisionAction(label: String, enabled: Boolean = true, destructive: Boolean = false, onClick: () -> Unit) {
    WorkflowButton(
        label = label,
        primary = false,
        destructive = destructive,
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
fun PendingActionList(
    items: List<ConversationPendingActionItem>,
    dismiss: () -> Unit,
    select: (ConversationPendingActionItem) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val dark = colors.surface.luminance() < 0.42f
    NexoFloatingDialog(dismiss, cornerRadius = 20.dp, contentPadding = 16.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.primary.copy(alpha = if (dark) 0.20f else 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(NexoIcons.Inbox, null, Modifier.size(18.dp), tint = colors.primary)
                }
                Column(Modifier.weight(1f)) {
                    Text("待处理事项 (${items.size})", style = MiuixTheme.textStyles.title4.copy(fontWeight = FontWeight.Bold))
                    Text("点击任意项立即展开并继续任务", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                }
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(colors.onSurface.copy(alpha = if (dark) 0.12f else 0.06f))
                        .clickable(role = Role.Button, onClick = dismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(NexoIcons.Close, "收起", Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary)
                }
            }
            NexoHairlineDivider()
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items.forEach { item ->
                    val tag = when (item.kind) {
                        PendingActionKind.Input -> "提问"
                        PendingActionKind.Approval -> "审批"
                        PendingActionKind.Plan -> "计划"
                        PendingActionKind.Goal -> "目标"
                    }
                    val accent = if (item.kind == PendingActionKind.Approval) colors.error else colors.primary
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(tokens.surface.nestedWell)
                            .clickable(role = Role.Button) { select(item) }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(accent.copy(alpha = if (dark) 0.20f else 0.12f))
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                        ) {
                            Text(tag, style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold), color = accent)
                        }
                        Text(
                            text = item.summary,
                            modifier = Modifier.weight(1f),
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(NexoIcons.ChevronRight, null, Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary)
                    }
                }
            }
        }
    }
}

@Composable
fun WorkflowPreparation(mode: WorkflowMode, pause: () -> Unit) {
    val (label, kind) = when (mode) {
        WorkflowMode.PLAN -> "正在调研并生成计划…" to PendingActionKind.Plan
        WorkflowMode.GOAL -> "正在启动持久目标…" to PendingActionKind.Goal
        else -> return
    }
    PendingActionBar(summary = label, open = pause, action = "暂停", kind = kind)
}

@Composable
fun WorkflowStatusCard(
    snapshot: WorkflowSnapshot,
    running: Boolean,
    paused: Boolean,
    togglePause: () -> Unit,
    usage: WorkflowUsage? = null,
    open: (PendingActionKind) -> Unit,
) {
    val activeGoal = snapshot.goal?.takeIf {
        it.state in setOf(GoalState.RUNNING, GoalState.VERIFYING, GoalState.PAUSED)
    }
    if (activeGoal != null) {
        val steps = snapshot.plan?.steps.orEmpty()
        val done = steps.count { snapshot.plan?.progress?.get(it.id)?.state == PlanStepState.DONE }
        val progressPrefix = buildString {
            if (steps.isNotEmpty()) append("$done/${steps.size} 步 · ")
            usage?.let {
                append(it.rounds)
                activeGoal.budget.hardRounds?.let { cap -> append("/$cap") }
                append(" 轮 · ")
            }
        }
        val statePrefix = when {
            running && paused -> "已暂停 · "
            running -> "目标推进中 · "
            else -> "目标待继续 · "
        }
        PendingActionBar(
            summary = "$statePrefix$progressPrefix${activeGoal.objective}",
            open = { open(PendingActionKind.Goal) },
            action = if (running && !paused) "详情" else "继续",
            kind = PendingActionKind.Goal,
        )
        return
    }
    if (running && snapshot.checklist != null) {
        val steps = snapshot.checklist!!.steps
        val done = steps.count { snapshot.checklist!!.progress[it.id]?.state == PlanStepState.DONE }
        val label = if (paused) "计划已暂停 ($done/${steps.size})" else "计划执行中 ($done/${steps.size})"
        PendingActionBar(
            summary = label,
            open = togglePause,
            action = if (paused) "继续" else "暂停",
            kind = PendingActionKind.Plan,
        )
        return
    }
    snapshot.checklist?.takeUnless { it.reviewOnly }?.let { plan ->
        val done = plan.steps.count { plan.progress[it.id]?.state == PlanStepState.DONE }
        if (done < plan.steps.size) {
            PendingActionBar(
                summary = "执行计划 · 已完成 $done / ${plan.steps.size} 步",
                open = { open(PendingActionKind.Plan) },
                action = "查看",
                kind = PendingActionKind.Plan,
            )
        }
    }
}
