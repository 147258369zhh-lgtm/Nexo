package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.workflow.GoalBudgetLimits
import io.github.mangi.nexo.agent.workflow.OwnerGoalEdit
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class GoalBudgetPreset(val label: String, val rounds: Int, val tools: Int, val minutes: Int)

private val GOAL_BUDGET_PRESETS = listOf(
    GoalBudgetPreset("常规", rounds = 25, tools = 120, minutes = 20),
    GoalBudgetPreset("长任务", rounds = 60, tools = 300, minutes = 60),
    GoalBudgetPreset("深度自治", rounds = 120, tools = 600, minutes = 120),
)

@Composable
internal fun WorkflowGoalEditor(
    goal: GoalSpec,
    running: Boolean,
    onDismiss: () -> Unit,
    onSave: suspend (OwnerGoalEdit) -> Unit,
) {
    val initial = remember(goal.goalId, goal.revision, goal.budget) { GoalBudgetLimits.from(goal.budget) }
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val dark = colors.surface.luminance() < 0.42f
    val type = MiuixTheme.textStyles
    val scope = rememberCoroutineScope()
    var objective by rememberSaveable(goal.goalId.value, goal.revision) { mutableStateOf(goal.objective) }
    var encodedCriteria by rememberSaveable(goal.goalId.value, goal.revision) {
        mutableStateOf(
            JSONArray(goal.completionCriteria.filter { it.isNotBlank() }.ifEmpty { listOf("") }).toString(),
        )
    }
    val criteriaItems = remember(goal.goalId.value, goal.revision) {
        mutableStateListOf<String>().apply {
            val arr = runCatching { JSONArray(encodedCriteria) }.getOrNull()
            if (arr != null && arr.length() > 0) {
                for (i in 0 until arr.length()) add(arr.optString(i))
            } else {
                add("")
            }
        }
    }
    fun syncCriteria() {
        encodedCriteria = JSONArray(criteriaItems.toList()).toString()
    }
    var focusNewestCriteria by remember { mutableStateOf(false) }
    val newestFocus = remember { FocusRequester() }
    var rounds by rememberSaveable(goal.goalId.value, goal.revision, initial.rounds) { mutableStateOf(initial.rounds.toString()) }
    var tools by rememberSaveable(goal.goalId.value, goal.revision, initial.toolCalls) { mutableStateOf(initial.toolCalls.toString()) }
    var minutes by rememberSaveable(goal.goalId.value, goal.revision, initial.minutes) { mutableStateOf(initial.minutes.toString()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val nonBlankCriteria = criteriaItems.map { it.trim() }.filter { it.isNotEmpty() }
    val limits = GoalBudgetLimits.parse(rounds, tools, minutes)
    val validationHint = when {
        objective.isBlank() -> "请填写目标描述"
        nonBlankCriteria.isEmpty() -> "请至少填写 1 条验收条件"
        limits == null -> "轮数、工具次数、分钟数均须为正整数"
        else -> null
    }
    val valid = validationHint == null
    val sectionShape = remember { smoothShape(14.dp) }

    NexoWindowBottomSheet(
        show = true,
        title = "修改目标与预算",
        onDismissRequest = onDismiss,
        outsideMargin = DpSize(14.dp, 10.dp),
        sheetMaxWidth = 500.dp,
        allowDismiss = !busy,
        opaqueSurface = false,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Scrollable form body (keeps footer pinned above IME)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "目标描述",
                        style = type.footnote1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                    )
                    NexoTextField(
                        value = objective,
                        onValueChange = { objective = it.take(1200); error = null },
                        modifier = Modifier.fillMaxWidth(),
                        label = "描述你希望持续达成的最终目标…",
                        useLabelAsPlaceholder = true,
                        maxLines = 4,
                        enabled = !busy,
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(sectionShape)
                        .background(tokens.surface.nestedWell, sectionShape)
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
                        val isLast = index == criteriaItems.lastIndex
                        LaunchedEffect(focusNewestCriteria, criteriaItems.size) {
                            if (focusNewestCriteria && isLast) {
                                focusNewestCriteria = false
                                runCatching { newestFocus.requestFocus() }
                            }
                        }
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
                                onValueChange = {
                                    criteriaItems[index] = it.take(500)
                                    syncCriteria()
                                    error = null
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .then(if (isLast) Modifier.focusRequester(newestFocus) else Modifier),
                                label = "输入验收条件…",
                                useLabelAsPlaceholder = true,
                                maxLines = 3,
                                enabled = !busy,
                            )
                            if (criteriaItems.size > 1) {
                                NexoGlassIconButton(
                                    onClick = {
                                        criteriaItems.removeAt(index)
                                        syncCriteria()
                                    },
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
                                .clickable(enabled = !busy) {
                                    criteriaItems.add("")
                                    syncCriteria()
                                    focusNewestCriteria = true
                                }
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

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(sectionShape)
                        .background(tokens.surface.nestedWell, sectionShape)
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp),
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
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            GOAL_BUDGET_PRESETS.forEach { preset ->
                                val activePreset = rounds == preset.rounds.toString() &&
                                    tools == preset.tools.toString() &&
                                    minutes == preset.minutes.toString()
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(
                                            if (activePreset) colors.primary.copy(alpha = if (dark) 0.24f else 0.14f)
                                            else colors.onSurface.copy(alpha = if (dark) 0.08f else 0.06f),
                                        )
                                        .clickable(enabled = !busy) {
                                            rounds = preset.rounds.toString()
                                            tools = preset.tools.toString()
                                            minutes = preset.minutes.toString()
                                            error = null
                                        }
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                ) {
                                    Text(
                                        text = preset.label,
                                        style = type.footnote2.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (activePreset) colors.primary else colors.onSurfaceVariantSummary,
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GoalLimitField(rounds, { rounds = it; error = null }, "轮数", "60", Modifier.weight(1f), !busy)
                        GoalLimitField(tools, { tools = it; error = null }, "工具次数", "300", Modifier.weight(1f), !busy)
                        GoalLimitField(minutes, { minutes = it; error = null }, "分钟", "60", Modifier.weight(1f), !busy)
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
            }

            // Sticky footer: validation hints + equal-width actions never scroll off screen
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoHairlineDivider()
                (error ?: validationHint)?.let { notice ->
                    val isError = error != null
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(smoothShape(11.dp))
                            .background(
                                (if (isError) colors.error else colors.onSurfaceVariantSummary)
                                    .copy(alpha = if (dark) 0.16f else 0.09f),
                            )
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = notice,
                            style = type.footnote2.copy(fontWeight = FontWeight.Medium),
                            color = if (isError) colors.error else colors.onSurfaceVariantSummary,
                        )
                    }
                }
                NexoEqualButtonRow(
                    actions = listOf(
                        NexoDialogActionSpec(
                            text = "取消",
                            onClick = onDismiss,
                            enabled = !busy,
                        ),
                        NexoDialogActionSpec(
                            text = when {
                                busy -> if (running) "正在停止并保存…" else "正在保存…"
                                running -> "停止并保存"
                                else -> "保存"
                            },
                            enabled = valid && !busy,
                            primary = true,
                            onClick = {
                                if (busy || !valid) return@NexoDialogActionSpec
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
                        ),
                    ),
                    buttonHeight = 44.dp,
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
    placeholder: String,
    modifier: Modifier,
    enabled: Boolean,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
        )
        NexoTextField(
            value = text,
            onValueChange = { onChange(it.filter { ch -> ch in '0'..'9' }.take(10)) },
            modifier = Modifier.fillMaxWidth(),
            label = placeholder,
            useLabelAsPlaceholder = true,
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
}

