package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.kernel.api.*
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
private fun WorkflowMessage(icon: ImageVector, title: String, status: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = MiuixTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .background(colors.surface, RoundedCornerShape(18.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = colors.primary)
            Box(Modifier.weight(1f)) { WorkflowHeadline(title) }
            WorkflowDetail(status)
        }
        content()
    }
}

@Composable
fun InputMessageCard(item: ConversationPendingActionItem, answer: String? = null, open: () -> Unit) {
    WorkflowMessage(NexoIcons.QuestionAnswer, "需要你选择", if (answer == null) "待回答" else "已回答") {
        WorkflowHeadline(item.summary)
        if (answer == null) {
            WorkflowDetail(when {
                item.questionCount > 1 -> "共 ${item.questionCount} 个问题 · 尚未提交"
                item.optionCount > 0 -> "${item.optionCount} 个选项 · 尚未提交"
                else -> "尚未提交"
            })
            WorkflowButton("继续选择", Modifier.fillMaxWidth(), onClick = open)
        } else WorkflowDetail(answer)
    }
}

@Composable
private fun StepProgress(plan: PlanDocument) {
    if (plan.steps.isEmpty()) return
    val done = plan.steps.count { plan.progress[it.id]?.state == PlanStepState.DONE }
    val fraction = done.toFloat() / plan.steps.size
    val colors = MiuixTheme.colorScheme
    WorkflowDetail("已完成 $done / ${plan.steps.size} 步")
    Box(Modifier.fillMaxWidth().height(5.dp).background(colors.primary.copy(.12f), CircleShape)
        .semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) }) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(colors.primary, CircleShape))
    }
}

@Composable
fun PlanMessageCard(plan: PlanDocument, executable: Boolean, canOpen: Boolean, open: () -> Unit) {
    val status = when {
        !executable -> "需重新生成"
        plan.reviewOnly -> "待审阅"
        !canOpen -> "已完成"
        else -> "共 ${plan.steps.size} 步"
    }
    WorkflowMessage(NexoIcons.Checklist, "执行计划", status) {
        if (!executable) WorkflowDetail("这份旧计划缺少可核验的步骤，修改后才能执行。", true)
        else {
            if (!plan.reviewOnly) StepProgress(plan)
            WorkflowStepList(plan, preview = true)
            plan.proposal?.takeIf { it.trimStart().startsWith("## 可执行计划") }?.let { original ->
                var expanded by rememberSaveable(plan.planId.value, original) { mutableStateOf(false) }
                if (expanded) WorkflowDetail(original)
                DecisionAction(if (expanded) "收起计划原文" else "查看计划原文") { expanded = !expanded }
            }
        }
        if (canOpen) WorkflowButton(if (plan.reviewOnly) "审阅计划" else "查看计划", Modifier.fillMaxWidth(),
            primary = plan.reviewOnly, onClick = open)
    }
}

@Composable
fun GoalMessageCard(
    goal: GoalSpec, plan: PlanDocument?, usage: WorkflowUsage?, canOpen: Boolean,
    paused: Boolean, togglePause: (() -> Unit)?, open: () -> Unit,
) {
    WorkflowMessage(NexoIcons.Flag, "持续目标", if (togglePause != null && paused) "已暂停" else goal.state.label()) {
        WorkflowHeadline(goal.objective)
        if (goal.needsCriteria()) WorkflowDetail("请补充验收条件", true)
        else {
            val verified = goal.state == GoalState.COMPLETED && goal.completionNote?.let {
                it.coreCriteriaVerified && it.evidence.isNotEmpty()
            } == true
            WorkflowDetail(if (verified) "已核验全部 ${goal.completionCriteria.size} 项条件"
                else "验收条件 · ${goal.completionCriteria.size} 项")
        }
        if (plan != null) {
            StepProgress(plan)
            WorkflowStepList(plan, preview = true)
        }
        WorkflowDetail(goal.budgetText(usage))
        if (canOpen) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            WorkflowButton(if (goal.state == GoalState.DRAFT) "确认目标" else "查看目标",
                Modifier.weight(1f), primary = goal.state == GoalState.DRAFT, onClick = open)
            if (togglePause != null) WorkflowButton(if (paused) "继续" else "暂停", Modifier.weight(1f), onClick = togglePause)
        }
    }
}
