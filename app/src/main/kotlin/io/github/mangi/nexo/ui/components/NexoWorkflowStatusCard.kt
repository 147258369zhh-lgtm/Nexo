package io.github.mangi.nexo.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.workflow.GoalBudgetLimits
import io.github.mangi.nexo.agent.workflow.OwnerGoalEdit
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val LocalWorkflowGoalEditor = staticCompositionLocalOf<(suspend (OwnerGoalEdit) -> Unit)?> { null }

@Composable
internal fun NexoPausedRunBanner(onResume: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f))
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "任务已暂停，等待继续",
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
            color = MiuixTheme.colorScheme.onSurface,
        )
        Text(
            text = "继续",
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
            color = MiuixTheme.colorScheme.primary,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f))
                .clickable(onClick = onResume)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/** Composer-aligned summary; the expanded area scrolls without moving the composer off screen. */
@Composable
internal fun NexoWorkflowStatusCard(
    snapshot: WorkflowSnapshot,
    selectedMode: WorkflowMode,
    running: Boolean,
    isPaused: Boolean = false,
    onTogglePause: (() -> Unit)? = null,
    onResumeGoal: () -> Unit,
    onResumeChecklist: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (selectedMode == WorkflowMode.SIMPLE) return
    val checklist = when (selectedMode) {
        WorkflowMode.PLAN -> true
        WorkflowMode.GOAL -> false
        else -> {
            val activeGoal = snapshot.goal?.let { it.state !in terminalGoalStates } == true
            snapshot.checklist != null && !activeGoal
        }
    }
    val plan = if (checklist) snapshot.checklist ?: snapshot.plan?.takeIf { it.goalId == null } else snapshot.plan
    val goal = snapshot.goal.takeUnless { checklist }
    if (plan == null && goal == null) return
    val autoActivated = selectedMode == WorkflowMode.CHAT
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val type = MiuixTheme.textStyles
    val steps = plan?.steps.orEmpty()
    val done = steps.count { plan?.progress?.get(it.id)?.state == PlanStepState.DONE }
    val active = steps.firstOrNull { plan?.progress?.get(it.id)?.state == PlanStepState.RUNNING }
    val blocked = steps.firstOrNull { plan?.progress?.get(it.id)?.state == PlanStepState.BLOCKED }
    val goalStatus = if (goal == null) null else if (!running && goal.state in activeGoalStates) "待继续"
        else stringResource(goalStateLabel(goal.state))
    val subtitle = when {
        running && isPaused -> "已暂停 · 点击继续恢复执行"
        goal != null -> goal.objective
        plan?.reviewOnly == true -> "待确认 · 尚未执行"
        active != null -> (if (running) "正在执行 · " else "未完成 · ") + active.title
        blocked != null -> "受阻 · ${blocked.title}"
        steps.isNotEmpty() && done == steps.size -> "所有步骤已完成"
        else -> "准备下一步"
    }
    val modeAccent = if (checklist) WorkflowMode.PLAN.accent else WorkflowMode.GOAL.accent
    var expanded by rememberSaveable(snapshot.scopeId, selectedMode) { mutableStateOf(plan?.reviewOnly == true) }
    var editing by rememberSaveable(snapshot.scopeId, goal?.goalId?.value) { mutableStateOf(false) }
    val save = LocalWorkflowGoalEditor.current
    LaunchedEffect(plan?.planId, plan?.revision, plan?.reviewOnly) {
        if (plan?.reviewOnly == true && !running) expanded = true
    }

    NexoGlassPopupSurface(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = if (expanded) "收起详情" else "展开详情") { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (NexoPetPreferencesBridge.current().showInDialogs) {
                val workflowMood = when {
                    blocked != null -> NexoPetMood.ERROR
                    steps.isNotEmpty() && done == steps.size && !running -> NexoPetMood.SUCCESS
                    plan?.reviewOnly == true -> NexoPetMood.APPROVAL
                    running && active != null -> NexoPetMood.WORKING
                    running -> NexoPetMood.THINKING
                    else -> NexoPetMood.IDLE
                }
                NexoPetAvatarBadge(
                    mood = workflowMood,
                    size = 44.dp,
                    contentDescription = null,
                    accentOverride = modeAccent,
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(smoothShape(10.dp))
                        .background(modeAccent.copy(alpha = if (dark) 0.18f else 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (checklist) Icons.Rounded.Checklist else Icons.Rounded.Flag,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = modeAccent,
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (checklist) "计划模式" else "持久目标",
                        style = type.footnote1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                    )
                    if (autoActivated) {
                        Text(
                            text = "AI 自动启用",
                            modifier = Modifier
                                .clip(smoothShape(6.dp))
                                .background(modeAccent.copy(alpha = if (dark) 0.20f else 0.12f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                            style = type.footnote2.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = modeAccent,
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = type.footnote2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (running && onTogglePause != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            (if (isPaused) colors.primary else colors.onSurface)
                                .copy(alpha = if (isPaused) (if (dark) 0.24f else 0.14f) else (if (dark) 0.12f else 0.07f)),
                        )
                        .clickable(onClickLabel = if (isPaused) "继续任务" else "暂停任务", onClick = onTogglePause)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (isPaused) "继续" else "暂停",
                        style = type.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = if (isPaused) colors.primary else colors.onSurface,
                        maxLines = 1,
                    )
                }
            }
            if (checklist || goalStatus != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(modeAccent.copy(alpha = if (dark) 0.18f else 0.11f))
                        .padding(horizontal = 9.dp, vertical = 3.5.dp),
                ) {
                    Text(
                        text = if (checklist) "$done / ${steps.size}" else goalStatus.orEmpty(),
                        style = type.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = modeAccent,
                        maxLines = 1,
                    )
                }
            }
            val cardContext = androidx.compose.ui.platform.LocalContext.current
            val cardScope = rememberCoroutineScope()
            if (checklist && !running) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(colors.onSurface.copy(alpha = if (dark) 0.10f else 0.06f))
                        .clickable(onClickLabel = "关闭计划") {
                            cardScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
                                    .get(cardContext.applicationContext)
                                    .clearChecklist(snapshot.scopeId)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭计划",
                        modifier = Modifier.size(14.dp),
                        tint = colors.onSurfaceVariantSummary,
                    )
                }
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.size(19.dp),
                tint = colors.onSurfaceVariantSummary,
            )
        }

        if (steps.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .padding(start = 56.dp, end = 39.dp, bottom = 9.dp)
                    .fillMaxWidth()
                    .height(3.5.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(modeAccent.copy(alpha = if (dark) 0.16f else 0.12f)),
            ) {
                if (done > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth((done.toFloat() / steps.size).coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(2.dp))
                            .background(modeAccent),
                    )
                }
            }
        }

        AnimatedVisibility(expanded) {
            Column(
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 11.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 224.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (goal != null) {
                        val goalWellShape = remember { smoothShape(13.dp) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(goalWellShape)
                                .background(colors.onSurface.copy(alpha = if (dark) 0.06f else 0.04f), goalWellShape)
                                .padding(horizontal = 11.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = goal.objective,
                                style = type.body2.copy(fontWeight = FontWeight.Medium, lineHeight = 20.sp),
                                color = colors.onSurface,
                            )
                            if (goal.completionCriteria.isNotEmpty()) {
                                Text(
                                    text = "验收条件",
                                    style = type.footnote2.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.onSurfaceVariantSummary,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                                goal.completionCriteria.forEachIndexed { index, criterion ->
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                                        verticalAlignment = Alignment.Top,
                                    ) {
                                        Text(
                                            text = "${index + 1}.",
                                            style = type.footnote2.copy(fontWeight = FontWeight.Bold),
                                            color = modeAccent,
                                        )
                                        Text(
                                            text = criterion,
                                            style = type.footnote1,
                                            color = colors.onSurface,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                            val limits = GoalBudgetLimits.from(goal.budget)
                            Row(
                                modifier = Modifier.padding(top = 3.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                BudgetStatPill("${limits.rounds} 轮", dark)
                                BudgetStatPill("${limits.toolCalls} 次工具", dark)
                                BudgetStatPill("${limits.minutes} 分钟", dark)
                            }
                        }
                    }

                    if (steps.isNotEmpty()) {
                        steps.forEachIndexed { index, step ->
                            val progress = plan?.progress?.get(step.id)
                            val status = progress?.state ?: PlanStepState.PENDING
                            val isActiveRunning = status == PlanStepState.RUNNING && running
                            val tint = when (status) {
                                PlanStepState.BLOCKED -> colors.error
                                PlanStepState.DONE, PlanStepState.RUNNING -> modeAccent
                                PlanStepState.PENDING -> colors.onSurfaceVariantSummary
                            }
                            val label = when (status) {
                                PlanStepState.DONE -> "已完成"
                                PlanStepState.RUNNING -> if (running) "进行中" else "未完成"
                                PlanStepState.BLOCKED -> "受阻"
                                PlanStepState.PENDING -> "待处理"
                            }
                            val rowShape = remember { smoothShape(12.dp) }
                            val rowBg = when (status) {
                                PlanStepState.RUNNING -> modeAccent.copy(alpha = if (dark) 0.14f else 0.085f)
                                PlanStepState.BLOCKED -> colors.error.copy(alpha = if (dark) 0.12f else 0.075f)
                                else -> colors.onSurface.copy(alpha = if (dark) 0.05f else 0.036f)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(rowShape)
                                    .background(rowBg, rowShape)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                when (status) {
                                    PlanStepState.DONE -> Icon(
                                        Icons.Rounded.CheckCircle,
                                        label,
                                        Modifier.size(17.dp),
                                        tint = tint,
                                    )
                                    PlanStepState.BLOCKED -> Icon(
                                        Icons.Rounded.PauseCircle,
                                        label,
                                        Modifier.size(17.dp),
                                        tint = tint,
                                    )
                                    PlanStepState.RUNNING -> PulsingStepIndicator(
                                        color = tint,
                                        pulsing = isActiveRunning,
                                    )
                                    PlanStepState.PENDING -> Text(
                                        text = "${index + 1}".padStart(2, '0'),
                                        modifier = Modifier.width(17.dp),
                                        style = type.footnote2.copy(fontWeight = FontWeight.SemiBold),
                                        color = tint,
                                    )
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = step.title,
                                        style = type.footnote1.copy(
                                            fontWeight = if (status == PlanStepState.RUNNING) FontWeight.SemiBold else FontWeight.Medium,
                                        ),
                                        color = if (status == PlanStepState.DONE) {
                                            colors.onSurface.copy(alpha = 0.72f)
                                        } else {
                                            colors.onSurface
                                        },
                                    )
                                    progress?.detail?.takeIf(String::isNotBlank)?.let { detail ->
                                        Text(
                                            text = detail,
                                            style = type.footnote2,
                                            color = colors.onSurfaceVariantSummary,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Text(
                                    text = label,
                                    style = type.footnote2.copy(fontWeight = FontWeight.Medium),
                                    color = tint,
                                )
                            }
                        }
                    }
                }
                val canResumeChecklist = checklist && snapshot.checklist != null && !running && done < steps.size
                val canResumeGoal = goal != null && !running && goal.state !in terminalGoalStates
                if (canResumeChecklist || canResumeGoal || (goal != null && save != null)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        if (canResumeChecklist) {
                            NexoTextButton(
                                text = if (plan?.reviewOnly == true) "按此计划执行" else "继续计划",
                                onClick = onResumeChecklist,
                                cornerRadius = 14.dp,
                                colors = ButtonDefaults.textButtonColorsPrimary(),
                            )
                        }
                        if (goal != null && save != null) {
                            NexoTextButton(
                                text = "修改目标与预算",
                                onClick = { editing = true },
                                cornerRadius = 14.dp,
                            )
                        }
                        if (canResumeGoal) {
                            NexoTextButton(
                                text = "继续目标",
                                onClick = onResumeGoal,
                                cornerRadius = 14.dp,
                                colors = ButtonDefaults.textButtonColorsPrimary(),
                            )
                        }
                    }
                }
            }
        }
    }
    if (editing && goal != null && save != null) {
        WorkflowGoalEditor(goal, running, onDismiss = { editing = false }, onSave = save)
    }
}

@Composable
private fun PulsingStepIndicator(
    color: Color,
    pulsing: Boolean,
) {
    val pulseProgressState = if (pulsing && rememberIsForegroundAnimationActive()) {
        val transition = rememberInfiniteTransition(label = "plan-step-pulse")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200),
                repeatMode = RepeatMode.Restart,
            ),
            label = "plan-step-pulse-p",
        )
    } else {
        null
    }
    Box(
        modifier = Modifier.size(17.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .graphicsLayer {
                    val p = pulseProgressState?.value
                    if (p != null) {
                        val s = 1f + p * 0.95f
                        scaleX = s
                        scaleY = s
                        alpha = (1f - p) * 0.42f
                    } else {
                        scaleX = 1.35f
                        scaleY = 1.35f
                        alpha = 0.20f
                    }
                }
                .clip(CircleShape)
                .background(color),
        )
        Box(
            modifier = Modifier
                .size(7.5.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}

@Composable
private fun BudgetStatPill(text: String, dark: Boolean) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .clip(smoothShape(8.dp))
            .background(colors.onSurface.copy(alpha = if (dark) 0.08f else 0.06f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = colors.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun WorkflowGoalEditor(
    goal: GoalSpec,
    running: Boolean,
    onDismiss: () -> Unit,
    onSave: suspend (OwnerGoalEdit) -> Unit,
) {
    val initial = remember(goal.goalId, goal.revision, goal.budget) { GoalBudgetLimits.from(goal.budget) }
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val type = MiuixTheme.textStyles
    val scope = rememberCoroutineScope()
    var objective by rememberSaveable(goal.goalId.value, goal.revision) { mutableStateOf(goal.objective) }
    val criteriaItems = remember(goal.goalId.value, goal.revision) {
        mutableStateListOf<String>().apply {
            val seed = goal.completionCriteria.filter { it.isNotBlank() }
            if (seed.isEmpty()) add("") else addAll(seed)
        }
    }
    var rounds by rememberSaveable(goal.goalId.value, goal.revision, initial.rounds) { mutableStateOf(initial.rounds.toString()) }
    var tools by rememberSaveable(goal.goalId.value, goal.revision, initial.toolCalls) { mutableStateOf(initial.toolCalls.toString()) }
    var minutes by rememberSaveable(goal.goalId.value, goal.revision, initial.minutes) { mutableStateOf(initial.minutes.toString()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val nonBlankCriteria = criteriaItems.map { it.trim() }.filter { it.isNotEmpty() }
    val limits = GoalBudgetLimits.parse(rounds, tools, minutes)
    val valid = objective.isNotBlank() && nonBlankCriteria.isNotEmpty() && limits != null
    val sectionShape = remember { smoothShape(14.dp) }

    NexoWindowBottomSheet(
        show = true,
        title = "修改目标与预算",
        onDismissRequest = onDismiss,
        outsideMargin = DpSize(16.dp, 10.dp),
        sheetMaxWidth = 500.dp,
        allowDismiss = !busy,
        opaqueSurface = false,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 480.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Section 1: Objective
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "目标描述",
                    style = type.footnote1.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                )
                NexoTextField(
                    value = objective,
                    onValueChange = { objective = it.take(1200) },
                    modifier = Modifier.fillMaxWidth(),
                    label = "描述你希望持续达成的最终目标",
                    maxLines = 4,
                    enabled = !busy,
                )
            }

            // Section 2: Checklist-style completion criteria
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(sectionShape)
                    .background(colors.onSurface.copy(alpha = if (dark) 0.055f else 0.036f), sectionShape)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "验收条件",
                        style = type.footnote1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                    )
                    Text(
                        text = "${nonBlankCriteria.size} / 30 项",
                        style = type.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                criteriaItems.forEachIndexed { index, item ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(colors.primary.copy(alpha = if (dark) 0.20f else 0.12f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "${index + 1}",
                                style = type.footnote2.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                                color = colors.primary,
                            )
                        }
                        NexoTextField(
                            value = item,
                            onValueChange = { criteriaItems[index] = it.take(500) },
                            modifier = Modifier.weight(1f),
                            label = "输入验收条件…",
                            singleLine = true,
                            enabled = !busy,
                        )
                        if (criteriaItems.size > 1) {
                            NexoGlassIconButton(
                                onClick = { criteriaItems.removeAt(index) },
                                enabled = !busy,
                                size = 30.dp,
                                elevated = false,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "删除验收条件",
                                    modifier = Modifier.size(15.dp),
                                    tint = colors.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
                if (criteriaItems.size < 30) {
                    Row(
                        modifier = Modifier
                            .clip(smoothShape(10.dp))
                            .clickable(enabled = !busy) { criteriaItems.add("") }
                            .padding(horizontal = 6.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = colors.primary,
                        )
                        Text(
                            text = "添加验收条件",
                            style = type.footnote1.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.primary,
                        )
                    }
                }
            }

            // Section 3: Structured budget inputs
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(sectionShape)
                    .background(colors.onSurface.copy(alpha = if (dark) 0.055f else 0.036f), sectionShape)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "预算上限",
                        style = type.footnote1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                    )
                    Text(
                        text = "填写正整数 · 下次继续生效",
                        style = type.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GoalLimitField(rounds, { rounds = it }, "轮数", Modifier.weight(1f), !busy)
                    GoalLimitField(tools, { tools = it }, "工具次数", Modifier.weight(1f), !busy)
                    GoalLimitField(minutes, { minutes = it }, "分钟", Modifier.weight(1f), !busy)
                }
            }

            if (running) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(smoothShape(11.dp))
                        .background(colors.primary.copy(alpha = if (dark) 0.14f else 0.08f))
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = colors.primary,
                    )
                    Text(
                        text = "保存会先停止当前运行，等待已发生的操作结算。",
                        style = type.footnote2,
                        color = colors.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            error?.let {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(smoothShape(11.dp))
                        .background(colors.error.copy(alpha = if (dark) 0.16f else 0.10f))
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                ) {
                    Text(it, style = type.footnote2.copy(fontWeight = FontWeight.Medium), color = colors.error)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoTextButton(
                    text = "取消",
                    onClick = onDismiss,
                    enabled = !busy,
                    minHeight = 44.dp,
                    cornerRadius = 14.dp,
                    modifier = Modifier.weight(1f),
                )
                NexoTextButton(
                    text = if (running) "停止并保存" else "保存",
                    enabled = valid && !busy,
                    minHeight = 44.dp,
                    cornerRadius = 14.dp,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1.35f),
                    onClick = {
                        if (busy || !valid) return@NexoTextButton
                        busy = true
                        val edit = OwnerGoalEdit(
                            goal.goalId,
                            goal.revision,
                            goal.budget,
                            objective,
                            nonBlankCriteria,
                            checkNotNull(limits),
                        )
                        scope.launch {
                            try {
                                onSave(edit)
                                onDismiss()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = when (failure.message) {
                                    "GOAL_EDIT_STILL_RUNNING" -> "当前运行尚未停止，未保存。请稍后重试。"
                                    "GOAL_EDIT_EFFECT_REVIEW_REQUIRED" -> "旧运行有操作尚未核对，请先核对运行记录，目标未修改。"
                                    "GOAL_EDIT_CONFLICT" -> "目标已变化，请重新打开后编辑。"
                                    "GOAL_EDIT_INVALID" -> "目标不能为空；请填写 1–30 条不超过 500 字的验收条件。"
                                    else -> "保存未完成，请稍后重试。"
                                }
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun GoalLimitField(
    text: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier,
    enabled: Boolean,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        NexoTextField(
            value = text,
            onValueChange = { onChange(it.filter { ch -> ch in '0'..'9' }.take(10)) },
            modifier = Modifier.fillMaxWidth(),
            label = label,
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
}

private val activeGoalStates = setOf(GoalState.RUNNING, GoalState.VERIFYING)
private val terminalGoalStates = setOf(GoalState.COMPLETED, GoalState.CANCELLED, GoalState.FAILED)

private fun goalStateLabel(state: GoalState): Int = when (state) {
    GoalState.DRAFT -> R.string.workflow_goal_draft
    GoalState.WAITING_PLAN_APPROVAL -> R.string.workflow_goal_waiting_plan
    GoalState.RUNNING -> R.string.workflow_goal_running
    GoalState.VERIFYING -> R.string.workflow_goal_verifying
    GoalState.PAUSED -> R.string.workflow_goal_paused
    GoalState.WAITING_USER -> R.string.workflow_goal_waiting_user
    GoalState.BUDGET_PAUSED -> R.string.workflow_goal_budget_paused
    GoalState.COMPLETED -> R.string.workflow_goal_completed
    GoalState.FAILED -> R.string.workflow_goal_failed
    GoalState.CANCELLED -> R.string.workflow_goal_cancelled
}
