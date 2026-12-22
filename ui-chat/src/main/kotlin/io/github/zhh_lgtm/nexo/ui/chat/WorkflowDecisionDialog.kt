package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoDialogKind
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFloatingDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class WorkflowDialogAction { Later, Execute, Edit, Stop, RequestDiscard, ConfirmDiscard }

data class GoalBudgetPreset(val label: String, val rounds: Int, val tools: Int, val minutes: Int)

val GOAL_BUDGET_PRESETS = listOf(
    GoalBudgetPreset("常规", rounds = 25, tools = 120, minutes = 20),
    GoalBudgetPreset("长任务", rounds = 60, tools = 300, minutes = 60),
    GoalBudgetPreset("深度自治", rounds = 120, tools = 600, minutes = 120),
)

@Composable
fun WorkflowDecisionDialog(
    snapshot: WorkflowSnapshot,
    kind: PendingActionKind,
    running: Boolean,
    confirmingDiscard: Boolean,
    error: String?,
    executable: Boolean = true,
    usage: WorkflowUsage? = null,
    onAction: (WorkflowDialogAction) -> Unit,
) {
    val goal = snapshot.goal.takeIf { kind == PendingActionKind.Goal }
    val plan = if (kind == PendingActionKind.Plan) snapshot.checklist else snapshot.plan
    val reviewHeading = plan?.proposal?.takeIf { goal == null && plan.reviewOnly }
        ?.lineSequence()?.takeWhile { !Regex("""^\s*(?:\d+[.、)]|[-*]\s)""").containsMatchIn(it) }
        ?.map { it.trim().trimStart('#', ' ', '*').trimEnd('*') }?.filter(String::isNotBlank)?.toList().orEmpty()
    val later = { onAction(WorkflowDialogAction.Later) }
    val edit = { onAction(WorkflowDialogAction.Edit) }
    val canStart = executable && goal?.state != GoalState.BUDGET_PAUSED
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val dark = colors.surface.luminance() < 0.42f
    val accent = if (goal != null) Color(0xFFF59E0B) else colors.primary

    NexoFloatingDialog(later, cornerRadius = 22.dp, contentPadding = 16.dp) {
        if (confirmingDiscard) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("废弃当前计划？", style = MiuixTheme.textStyles.title4.copy(fontWeight = FontWeight.Bold))
                Text(
                    "清除后将无法从当前会话继续执行这份计划，已产生的对话记录会保留。",
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceVariantSummary,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WorkflowButton("取消", Modifier.weight(1f), primary = false, onClick = later)
                    WorkflowButton("确认废弃", Modifier.weight(1f), primary = true, destructive = true) {
                        onAction(WorkflowDialogAction.ConfirmDiscard)
                    }
                }
            }
            return@NexoFloatingDialog
        }

        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 540.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Semantic structured header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = if (dark) 0.20f else 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (goal != null) NexoIcons.AllInclusive else NexoIcons.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = accent,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    NexoSingleLineText(
                        text = when {
                            goal?.state == GoalState.BUDGET_PAUSED -> "目标预算已用尽"
                            goal != null -> "持久目标详情"
                            plan?.reviewOnly == true -> reviewHeading.firstOrNull() ?: "审阅执行计划"
                            else -> "计划执行进度"
                        },
                        style = MiuixTheme.textStyles.title4.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold),
                        color = colors.onSurface,
                    )
                    NexoSingleLineText(
                        text = when {
                            goal != null -> "${goal.state.label()} · 第 ${goal.revision + 1} 版"
                            plan != null -> "共 ${plan.steps.size} 步 · ${if (plan.reviewOnly) "确认后开始执行" else "第 ${plan.revision} 版"}"
                            else -> ""
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(colors.onSurface.copy(alpha = if (dark) 0.12f else 0.06f))
                        .clickable(role = Role.Button, onClick = later),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(NexoIcons.Close, "收起", Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary)
                }
            }

            NexoHairlineDivider()

            // Scrollable card-grouped body
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (goal != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(tokens.surface.nestedWell)
                            .padding(13.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("目标描述", style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold), color = accent)
                        Text(goal.objective, style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
                        if (goal.completionCriteria.isNotEmpty() && goal.completionCriteria != listOf(goal.objective)) {
                            NexoHairlineDivider()
                            Text("验收条件", style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurfaceVariantSummary)
                            goal.completionCriteria.forEachIndexed { i, criterion ->
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("${i + 1}.", style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Bold), color = accent)
                                    Text(criterion, style = MiuixTheme.textStyles.footnote1, color = colors.onSurface, modifier = Modifier.weight(1f))
                                }
                            }
                        }
                        NexoHairlineDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("预算进度", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                            Text(goal.budgetText(usage), style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
                        }
                    }
                    if (goal.state == GoalState.BUDGET_PAUSED) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.error.copy(alpha = if (dark) 0.16f else 0.09f))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(NexoIcons.WarningAmber, null, Modifier.size(16.dp), tint = colors.error)
                            Text("累计预算已用尽，调高预算后可从断点无缝继续。", style = MiuixTheme.textStyles.footnote1, color = colors.error)
                        }
                    }
                }

                if (plan != null && executable) {
                    (reviewHeading.drop(1).joinToString(" ").takeIf(String::isNotBlank) ?: plan.originalRequest)?.takeIf { goal == null && it.isNotBlank() }?.let { req ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(tokens.surface.nestedWell)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("任务目标", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                            Text(req, style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium), maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    WorkflowStepList(plan)
                    PlanRiskSummary(plan)
                } else if (plan != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(tokens.surface.nestedWell)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        WorkflowDetail("当前计划缺少结构化步骤，请补充修改后重新生成。", warning = true)
                        plan.proposal?.let { Text(it, style = MiuixTheme.textStyles.body2) }
                    }
                }

                error?.let { err ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.error.copy(alpha = if (dark) 0.16f else 0.09f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(err, style = MiuixTheme.textStyles.footnote1, color = colors.error)
                    }
                }
            }

            NexoHairlineDivider()

            // Crisp structured action footer
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val actions: @Composable (Modifier, Modifier) -> Unit = { editModifier, actionModifier ->
                    WorkflowButton(
                        label = if (goal != null) "调整目标与预算" else "提出修改",
                        modifier = editModifier,
                        primary = !canStart,
                        enabled = goal != null || !running,
                        onClick = edit,
                    )
                    if (goal != null && running) {
                        WorkflowButton(
                            label = "停止目标",
                            modifier = actionModifier,
                            primary = false,
                            destructive = true,
                            onClick = { onAction(WorkflowDialogAction.Stop) },
                        )
                    } else if (canStart) {
                        WorkflowButton(
                            label = when {
                                goal?.state == GoalState.DRAFT -> "开始推进"
                                goal != null -> "继续推进"
                                plan?.reviewOnly == true -> "批准并执行"
                                else -> "继续执行"
                            },
                            modifier = actionModifier,
                            primary = true,
                            enabled = !running,
                            onClick = { onAction(WorkflowDialogAction.Execute) },
                        )
                    }
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val labelWidth = if (goal != null) 184.dp else 152.dp
                    if (maxWidth < 58.dp + labelWidth * LocalDensity.current.fontScale) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            actions(Modifier.fillMaxWidth(), Modifier.fillMaxWidth())
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            actions(
                                Modifier.weight(if (goal != null) 1.55f else 1f),
                                Modifier.weight(if (goal != null) 1f else 1.25f),
                            )
                        }
                    }
                }
                if (goal == null && !running) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            text = "放弃",
                            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                            color = colors.error.copy(alpha = 0.85f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(role = Role.Button) { onAction(WorkflowDialogAction.RequestDiscard) }
                                .heightIn(min = 44.dp)
                                .wrapContentHeight(Alignment.CenterVertically)
                                .padding(horizontal = 14.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlanRiskSummary(plan: PlanDocument) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val note = plan.proposal.orEmpty().substringAfter("## 风险", "").trim().trimStart('：', ':')
    val effects = plan.steps.filter {
        it.effectClass != EffectClass.READ ||
            Regex("覆盖|删除|发送|上传|发布|外发|支付|转账").containsMatchIn(it.title)
    }
    val details = listOfNotNull(
        note.takeIf(String::isNotBlank),
        effects.takeIf { it.isNotEmpty() }?.joinToString("、", prefix = "涉及变更 · ") { it.title },
    )
    val tint = if (effects.isEmpty()) colors.primary else Color(0xFFF59E0B)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(tint.copy(alpha = if (dark) 0.14f else 0.08f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(NexoIcons.Info, null, Modifier.padding(top = 1.dp).size(16.dp), tint = tint)
        Text(
            text = details.joinToString("\n").ifBlank { "执行期间仍会按你的权限设置处理需要确认的操作。" },
            style = MiuixTheme.textStyles.footnote1,
            color = colors.onSurface.copy(alpha = 0.88f),
        )
    }
}

@Composable
fun LiveApprovalDialog(
    title: String,
    warning: String?,
    redLine: Boolean,
    details: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    approve: () -> Unit,
    approveRun: (() -> Unit)?,
    later: (() -> Unit)?,
    deny: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val dark = colors.surface.luminance() < 0.42f
    val accent = if (redLine) colors.error else colors.primary

    NexoFloatingDialog(onDismiss, NexoDialogKind.Approval, cornerRadius = 22.dp, contentPadding = 16.dp) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 540.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Risk banner header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(accent.copy(alpha = if (dark) 0.15f else 0.08f))
                    .border(0.6.dp, accent.copy(alpha = if (dark) 0.30f else 0.18f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(accent.copy(alpha = if (dark) 0.22f else 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (redLine) NexoIcons.WarningAmber else NexoIcons.GppMaybe,
                        contentDescription = null,
                        modifier = Modifier.size(19.dp),
                        tint = accent,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!warning.isNullOrBlank()) {
                        Text(
                            text = warning,
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                            color = accent,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Aligned key-value detail surface
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (details.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(tokens.surface.nestedWell)
                            .padding(horizontal = 13.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        details.forEachIndexed { idx, (label, value) ->
                            if (idx > 0) NexoHairlineDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                NexoSingleLineText(
                                    text = label,
                                    style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                                    color = colors.onSurfaceVariantSummary,
                                    modifier = Modifier.weight(0.28f),
                                )
                                Text(
                                    text = value,
                                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                                    color = colors.onSurface,
                                    modifier = Modifier.weight(0.72f),
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (redLine) {
                    Text(
                        text = "红线操作仅本次生效，不提供“本次任务允许”或自动学习。",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.error,
                    )
                }
            }

            NexoHairlineDivider()

            // Structured equal-button action stack
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                WorkflowButton(
                    label = "批准本次",
                    modifier = Modifier.fillMaxWidth(),
                    primary = true,
                    destructive = redLine,
                    onClick = approve,
                )
                val middleActions = buildList {
                    if (!redLine && approveRun != null) add("本次任务允许" to approveRun)
                    if (later != null) add("稍后处理" to later)
                }
                if (middleActions.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        middleActions.forEach { (label, handler) ->
                            WorkflowButton(label = label, modifier = Modifier.weight(1f), primary = false, onClick = handler)
                        }
                    }
                }
                WorkflowButton(
                    label = "拒绝",
                    modifier = Modifier.fillMaxWidth(),
                    primary = false,
                    destructive = true,
                    onClick = deny,
                )
            }
        }
    }
}
