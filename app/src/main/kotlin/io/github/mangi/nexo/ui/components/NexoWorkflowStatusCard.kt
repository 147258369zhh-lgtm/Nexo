package io.github.mangi.nexo.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PlayArrow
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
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
import io.github.mangi.nexo.application.workflow.WorkflowApplicationActions
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val LocalWorkflowGoalEditor = staticCompositionLocalOf<(suspend (OwnerGoalEdit) -> Unit)?> { null }

@Composable
internal fun NexoPausedRunBanner(onResume: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    NexoGlassPopupSurface(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(horizontal = 13.dp, vertical = 9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NexoIconTile(
                icon = Icons.Rounded.PauseCircle,
                tone = NexoIconTone.AUTOMATION,
                accentColor = colors.primary,
                size = 34.dp,
                glyphSize = 18.dp,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = "任务已暂停",
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                )
                Text(
                    text = "已保留当前进度，点击继续恢复执行",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = 36.dp)
                    .clip(CircleShape)
                    .background(colors.primary.copy(alpha = 0.14f))
                    .clickable(onClick = onResume)
                    .padding(horizontal = 13.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(15.dp), tint = colors.primary)
                    Text(
                        text = "继续",
                        style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.primary,
                    )
                }
            }
        }
    }
}

/** Composer-aligned workflow summary with state-driven visuals, expandable step details, and sticky editor sheet. */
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
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val dark = colors.surface.luminance() < 0.42f
    val type = MiuixTheme.textStyles
    val steps = plan?.steps.orEmpty()
    val done = steps.count { plan?.progress?.get(it.id)?.state == PlanStepState.DONE }
    val active = steps.firstOrNull { plan?.progress?.get(it.id)?.state == PlanStepState.RUNNING }
    val blocked = steps.firstOrNull { plan?.progress?.get(it.id)?.state == PlanStepState.BLOCKED }
    val isPlanReview = checklist && plan?.reviewOnly == true
    val isBudgetPaused = goal?.state == GoalState.BUDGET_PAUSED
    val isCompleted = (goal?.state == GoalState.COMPLETED) || (checklist && !isPlanReview && steps.isNotEmpty() && done == steps.size)
    val modeAccent = if (checklist) WorkflowMode.PLAN.accent else WorkflowMode.GOAL.accent
    val modeIcon = if (checklist) WorkflowMode.PLAN.semanticIcon else WorkflowMode.GOAL.semanticIcon
    val cardTitle = when {
        !checklist -> "持久目标"
        selectedMode == WorkflowMode.CHAT -> "执行步骤"
        else -> "计划模式"
    }
    val (statusLabel, statusTone) = when {
        running && isPaused -> "已暂停" to NexoStatusTone.Warning
        isBudgetPaused -> "预算到限" to NexoStatusTone.Warning
        blocked != null || goal?.state == GoalState.FAILED -> "受阻" to NexoStatusTone.Danger
        isPlanReview -> "待审阅" to NexoStatusTone.Neutral
        isCompleted && !running -> "已完成" to NexoStatusTone.Positive
        goal != null && !running && goal.state in activeGoalStates -> "待继续" to NexoStatusTone.Warning
        goal != null -> stringResource(goalStateLabel(goal.state)) to when (goal.state) {
            GoalState.RUNNING, GoalState.VERIFYING -> NexoStatusTone.Positive
            GoalState.PAUSED, GoalState.WAITING_USER -> NexoStatusTone.Warning
            GoalState.CANCELLED -> NexoStatusTone.Neutral
            else -> NexoStatusTone.Neutral
        }
        steps.isNotEmpty() -> "$done / ${steps.size}" to if (running) NexoStatusTone.Positive else NexoStatusTone.Neutral
        else -> "准备中" to NexoStatusTone.Neutral
    }
    val subtitle = when {
        running && isPaused -> "已暂停 · 点击继续恢复执行"
        isBudgetPaused -> "累计预算已用尽 · 调高预算后可无缝继续"
        isPlanReview -> "方案已生成 · 确认步骤后点击「按此计划执行」"
        goal != null -> goal.objective
        active != null -> (if (running) "正在执行 · " else "待继续 · ") + active.title
        blocked != null -> "受阻 · ${blocked.title}"
        isCompleted -> "所有步骤已完成"
        else -> "共 ${steps.size} 步"
    }

    var expanded by rememberSaveable(snapshot.scopeId, selectedMode) { mutableStateOf(isPlanReview || isBudgetPaused) }
    var editing by rememberSaveable(snapshot.scopeId, goal?.goalId?.value) { mutableStateOf(false) }
    var expandedStepId by remember(snapshot.scopeId, plan?.planId) { mutableStateOf<String?>(null) }
    val save = LocalWorkflowGoalEditor.current
    val cardContext = LocalContext.current
    val cardScope = rememberCoroutineScope()
    var resumeRevision by remember(snapshot.scopeId, goal?.goalId) { mutableStateOf<Long?>(null) }
    LaunchedEffect(goal?.revision, resumeRevision, running) {
        val expected = resumeRevision ?: return@LaunchedEffect
        if (goal == null || goal.revision < expected) return@LaunchedEffect
        resumeRevision = null
        if (!running && goal.revision == expected && goal.state == GoalState.PAUSED &&
            plan?.progress?.values?.none { it.recoveryVerification } != false
        ) onResumeGoal()
    }
    LaunchedEffect(plan?.planId, plan?.revision, plan?.reviewOnly) {
        if (plan?.reviewOnly == true && !running) expanded = true
    }

    val animatedProgress by animateFloatAsState(
        targetValue = if (steps.isEmpty()) 0f else (done.toFloat() / steps.size).coerceIn(0f, 1f),
        animationSpec = tween(260),
        label = "workflow-progress",
    )

    NexoGlassPopupSurface(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(0.dp),
    ) {
        // Clean 3-part header (no 6-item crowding on 360dp phones)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = if (expanded) "收起详情" else "展开详情") { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (NexoPetPreferencesBridge.current().showInDialogs) {
                val workflowMood = when {
                    blocked != null || goal?.state == GoalState.FAILED -> NexoPetMood.ERROR
                    isCompleted && !running -> NexoPetMood.SUCCESS
                    isPlanReview || isBudgetPaused -> NexoPetMood.APPROVAL
                    running && active != null -> NexoPetMood.WORKING
                    running -> NexoPetMood.THINKING
                    else -> NexoPetMood.IDLE
                }
                NexoPetAvatarBadge(
                    mood = workflowMood,
                    size = 40.dp,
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
                        imageVector = modeIcon,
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
                        text = cardTitle,
                        style = type.footnote1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                        maxLines = 1,
                    )
                    if (!checklist && steps.isNotEmpty()) {
                        Text(
                            text = "$done/${steps.size}",
                            style = type.footnote2.copy(fontWeight = FontWeight.SemiBold),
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
            NexoStatusPill(text = statusLabel, tone = statusTone)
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
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 9.dp)
                    .fillMaxWidth()
                    .height(3.5.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(modeAccent.copy(alpha = if (dark) 0.16f else 0.12f)),
            ) {
                if (animatedProgress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(animatedProgress)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (isCompleted) Color(0xFF10B981) else modeAccent),
                    )
                }
            }
        }

        // Collapsed 1-tap primary CTA for high-intent states (Plan Review / Budget Paused / Running Pause)
        if (!expanded && !running && (isPlanReview || isBudgetPaused)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isPlanReview) {
                    NexoUniformDialogButton(
                        action = NexoDialogActionSpec(
                            text = "按此计划执行",
                            onClick = onResumeChecklist,
                            primary = true,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        height = 38.dp,
                        cornerRadius = 12.dp,
                    )
                } else if (isBudgetPaused && save != null) {
                    NexoUniformDialogButton(
                        action = NexoDialogActionSpec(
                            text = "调高预算并继续",
                            onClick = { editing = true },
                            primary = true,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                        height = 38.dp,
                        cornerRadius = 12.dp,
                    )
                }
            }
        }

        AnimatedVisibility(expanded) {
            Column(
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoHairlineDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 264.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    if (goal != null) {
                        val goalWellShape = remember { smoothShape(13.dp) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(goalWellShape)
                                .background(tokens.surface.nestedWell, goalWellShape)
                                .padding(horizontal = 11.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = goal.objective,
                                style = type.body2.copy(fontWeight = FontWeight.Medium, lineHeight = 20.sp),
                                color = colors.onSurface,
                            )
                            if (goal.constraints.isNotEmpty()) {
                                Text(
                                    text = "约束：${goal.constraints.joinToString("；")}",
                                    style = type.footnote2,
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }
                            if (goal.completionCriteria.isNotEmpty() && goal.completionCriteria != listOf(goal.objective)) {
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
                            goal.completionNote?.impact?.takeIf(String::isNotBlank)?.let { summary ->
                                Text(
                                    text = "结案说明：$summary",
                                    style = type.footnote2,
                                    color = Color(0xFF10B981),
                                )
                            }
                            val limits = GoalBudgetLimits.from(goal.budget)
                            Row(
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                BudgetStatPill("上限 ${limits.rounds} 轮", dark)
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
                            val stepExpanded = expandedStepId == step.id
                            val hasExtraDetail = step.description.isNotBlank() ||
                                (step.verification.isNotBlank() && step.verification != "核对执行结果")
                            val tint = when (status) {
                                PlanStepState.BLOCKED -> colors.error
                                PlanStepState.DONE -> Color(0xFF10B981)
                                PlanStepState.RUNNING -> modeAccent
                                PlanStepState.PENDING -> colors.onSurfaceVariantSummary
                            }
                            val label = when (status) {
                                PlanStepState.DONE -> "已完成"
                                PlanStepState.RUNNING -> if (running) "进行中" else "待继续"
                                PlanStepState.BLOCKED -> "受阻"
                                PlanStepState.PENDING -> "待处理"
                            }
                            val rowShape = remember { smoothShape(12.dp) }
                            val rowBg = when (status) {
                                PlanStepState.RUNNING -> modeAccent.copy(alpha = if (dark) 0.14f else 0.085f)
                                PlanStepState.BLOCKED -> colors.error.copy(alpha = if (dark) 0.12f else 0.075f)
                                else -> tokens.surface.nestedWell
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(rowShape)
                                    .background(rowBg, rowShape)
                                    .then(
                                        if (hasExtraDetail) {
                                            Modifier.clickable { expandedStepId = if (stepExpanded) null else step.id }
                                        } else Modifier,
                                    )
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                                ) {
                                    Box(modifier = Modifier.padding(top = 1.dp)) {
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
                                                modifier = Modifier.width(20.dp),
                                                style = type.footnote2.copy(fontWeight = FontWeight.SemiBold),
                                                color = tint,
                                            )
                                        }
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
                                                color = if (status == PlanStepState.BLOCKED) colors.error else colors.onSurfaceVariantSummary,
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
                                if (hasExtraDetail && (stepExpanded || isPlanReview)) {
                                    Column(
                                        modifier = Modifier.padding(start = 29.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        step.description.takeIf(String::isNotBlank)?.let { desc ->
                                            Text(
                                                text = desc,
                                                style = type.footnote2,
                                                color = colors.onSurfaceVariantSummary,
                                                maxLines = if (stepExpanded) 8 else 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        step.verification.takeIf { it.isNotBlank() && it != "核对执行结果" }?.let { ver ->
                                            Text(
                                                text = "核验：$ver",
                                                style = type.footnote2.copy(fontSize = 11.sp),
                                                color = modeAccent.copy(alpha = 0.85f),
                                                maxLines = if (stepExpanded) 4 else 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Uniform action bar via NexoEqualButtonRow
                val canResumeChecklist = checklist && snapshot.checklist != null && !running && (isPlanReview || done < steps.size)
                val canResumeGoal = goal != null && !running && goal.state !in terminalGoalStates && !isBudgetPaused
                val canDismiss = !running && (checklist || goal?.state in terminalGoalStates)
                val actions = buildList {
                    if (running && onTogglePause != null) {
                        add(
                            NexoDialogActionSpec(
                                text = if (isPaused) "继续执行" else "暂停运行",
                                onClick = onTogglePause,
                                primary = isPaused,
                            ),
                        )
                    }
                    if (canResumeChecklist) {
                        add(
                            NexoDialogActionSpec(
                                text = if (isPlanReview) "按此计划执行" else "继续计划",
                                onClick = onResumeChecklist,
                                primary = true,
                            ),
                        )
                    }
                    if (goal != null && save != null) {
                        add(
                            NexoDialogActionSpec(
                                text = if (isBudgetPaused) "调高预算" else "目标与预算",
                                onClick = { editing = true },
                                primary = isBudgetPaused,
                            ),
                        )
                    }
                    if (canResumeGoal) {
                        add(
                            NexoDialogActionSpec(
                                text = "继续目标",
                                onClick = onResumeGoal,
                                primary = true,
                            ),
                        )
                    }
                    if (canDismiss) {
                        add(
                            NexoDialogActionSpec(
                                text = "关闭卡片",
                                onClick = {
                                    cardScope.launch {
                                        WorkflowApplicationActions.dismissCard(cardContext, snapshot.scopeId)
                                    }
                                },
                            ),
                        )
                    }
                }
                if (actions.isNotEmpty()) {
                    NexoEqualButtonRow(actions = actions, buttonHeight = 38.dp, spacing = 8.dp)
                }
            }
        }
    }

    if (editing && goal != null && save != null) {
        WorkflowGoalEditor(goal, running, onDismiss = { editing = false }, onSave = { edit ->
            save(edit)
            if (goal.state == GoalState.BUDGET_PAUSED && edit.budget.applyTo(edit.originalBudget) != edit.originalBudget &&
                edit.objective.trim() == goal.objective && edit.criteria == goal.completionCriteria
            ) {
                resumeRevision = edit.revision + 1
            }
        })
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
