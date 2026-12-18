package io.github.mangi.nexo.ui.screens.tasks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.application.tasks.AutomationTaskReads
import io.github.mangi.nexo.fork.tasks.AgentTaskDefinitionEntity
import io.github.mangi.nexo.fork.tasks.AutomationCondition
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.mangi.nexo.fork.tasks.TaskDependencyConfig
import io.github.mangi.nexo.fork.tasks.WorkflowFailure
import io.github.mangi.nexo.fork.tasks.WorkflowLoopMode
import io.github.mangi.nexo.fork.tasks.WorkflowStep
import io.github.mangi.nexo.fork.tasks.WorkflowStepKind
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorChrome
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorSectionCard
import io.github.zhh_lgtm.nexo.ui.automation.AutomationWorkflowStepEditor
import io.github.zhh_lgtm.nexo.ui.automation.StepAction
import io.github.zhh_lgtm.nexo.ui.automation.StepEditorSkill
import io.github.zhh_lgtm.nexo.ui.automation.WorkflowStepDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal object AppAutomationEditorChrome : AutomationEditorChrome {
    @Composable
    override fun Card(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
        NexoSettingsCard(modifier = modifier, content = content)
    }

    @Composable
    override fun IconTile(icon: ImageVector) = NexoIconTile(icon, tone = NexoIconTone.AUTOMATION)

    @Composable
    override fun HeaderIconTile(icon: ImageVector, size: Dp, glyphSize: Dp) =
        NexoIconTile(icon, tone = NexoIconTone.AUTOMATION, size = size, glyphSize = glyphSize)

    @Composable
    override fun StatusPill(text: String) = NexoStatusPill(text)

    @Composable
    override fun Field(value: String, onChange: (String) -> Unit, label: String, lines: Int) =
        AutomationField(value, onChange, label, lines)

    @Composable
    override fun Dropdown(title: String, items: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) =
        OverlayDropdownPreference(title = title, items = items, selectedIndex = selectedIndex, onSelectedIndexChange = onSelect)

    @Composable
    override fun ScheduleSwitch(title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) =
        SwitchPreference(title = title, summary = summary, checked = checked, onCheckedChange = onChange)

    @Composable
    override fun TimeWheel(hour: Int, minute: Int, onChange: (Int, Int) -> Unit) =
        AutomationTimeWheelPicker(hour = hour, minute = minute, onTimeChange = onChange)

    @Composable
    override fun Action(title: String, summary: String, enabled: Boolean, onClick: () -> Unit) =
        ArrowPreference(title = title, summary = summary, enabled = enabled, onClick = onClick)
}

@Composable
internal fun AutomationSectionCard(
    title: String,
    icon: ImageVector,
    trailing: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) = AutomationEditorSectionCard(title, icon, AppAutomationEditorChrome, trailing, content)

@Composable
internal fun AutomationWorkflowStepRow(
    index: Int,
    step: WorkflowStep,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onOpen: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
            .nexoGlassSurface(cornerRadius = 14.dp, shadowElevation = 1.5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier.size(28.dp).squircleSurface(MiuixTheme.colorScheme.primary.copy(alpha = .10f), 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "${index + 1}",
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    step.title.ifBlank { step.kind.label },
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${step.kind.label} · ${step.repeats} 次 · ${step.failure.label}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                Icons.Rounded.ChevronRight,
                contentDescription = "编辑步骤",
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.size(18.dp),
            )
        }
        HorizontalDivider(color = MiuixTheme.colorScheme.dividerLine.copy(alpha = .45f))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            AutomationCompactIconButton(Icons.Rounded.ArrowUpward, "上移步骤", canMoveUp, onMoveUp)
            AutomationCompactIconButton(Icons.Rounded.ArrowDownward, "下移步骤", canMoveDown, onMoveDown)
            AutomationCompactIconButton(Icons.Rounded.DeleteOutline, "删除步骤", true, onDelete, danger = true)
        }
    }
}

@Composable
internal fun AutomationCompactIconButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    danger: Boolean = false,
) {
    val tint = when {
        !enabled -> MiuixTheme.colorScheme.disabledOnSecondaryVariant
        danger -> MiuixTheme.colorScheme.error
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    NexoGlassIconButton(
        onClick = onClick,
        enabled = enabled,
        size = 36.dp,
        cornerRadius = 11.dp,
        elevated = false,
        accent = if (danger) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 2.dp),
    ) {
        NexoSculptedIcon(icon = icon, contentDescription = description, tint = tint, size = 18.dp)
    }
}

internal fun WorkflowStep.toEditorDraft() = WorkflowStepDraft(
    kind = StepAction.valueOf(kind.name),
    title = title,
    prompt = prompt,
    target = target,
    skillId = skillId,
    waitSeconds = waitSeconds,
    conditions = conditions,
    skipOnFalse = skipOnFalse,
    repeats = repeats,
    retries = retries,
    timeoutSeconds = timeoutSeconds,
    failureIndex = failure.ordinal,
    loopIndex = loopMode.ordinal,
)

internal fun WorkflowStep.withEditorDraft(draft: WorkflowStepDraft<AutomationCondition>) = copy(
    kind = WorkflowStepKind.valueOf(draft.kind.name),
    title = draft.title,
    prompt = draft.prompt,
    target = draft.target,
    skillId = draft.skillId,
    waitSeconds = draft.waitSeconds,
    conditions = draft.conditions,
    skipOnFalse = draft.skipOnFalse,
    repeats = draft.repeats,
    retries = draft.retries,
    timeoutSeconds = draft.timeoutSeconds,
    failure = WorkflowFailure.entries[draft.failureIndex],
    loopMode = WorkflowLoopMode.entries[draft.loopIndex],
)

private val stepKindLabels = StepAction.entries.associateWith { WorkflowStepKind.valueOf(it.name).label }
private val stepLoopLabels = WorkflowLoopMode.entries.map { it.label }
private val stepFailureLabels = WorkflowFailure.entries.map { it.label }

@Composable
internal fun WorkflowStepEditor(initial: WorkflowStep, onBack: () -> Unit, onSave: (WorkflowStep) -> Unit) {
    val context = LocalContext.current
    var skills by remember { mutableStateOf(emptyList<StepEditorSkill>()) }
    LaunchedEffect(Unit) {
        skills = withContext(Dispatchers.IO) { AutomationTaskReads.enabledSkills(context).map { StepEditorSkill(it.id, it.name) } }
    }
    AutomationWorkflowStepEditor(
        initial = remember(initial) { initial.toEditorDraft() },
        skills = skills,
        kindLabels = stepKindLabels,
        loopLabels = stepLoopLabels,
        fixedLoopIndex = WorkflowLoopMode.COUNT.ordinal,
        failureLabels = stepFailureLabels,
        chrome = AppAutomationEditorChrome,
        validate = { draft -> initial.withEditorDraft(draft).also { AutomationSpec(listOf(it)).validate() } },
        onSave = onSave,
        page = { onCommit, content ->
            MiuixScaffoldPage("编辑步骤", onBack, actions = {
                IconButton(onClick = onCommit) { Icon(Icons.Rounded.Check, "保存步骤") }
            }, content = content)
        },
        number = { label, value, range, delta, change -> AutomationNumber(label, value, range, delta, change) },
        condition = { value, change -> AutomationConditionEditor(value, onChange = change) },
        notice = { AutomationMessage(it) },
    )
}

@Composable
internal fun AutomationConditionEditor(value: AutomationCondition, showGroups: Boolean = true, onChange: (AutomationCondition) -> Unit) {
    val options = listOf(null, true, false)
    OverlayDropdownPreference(title = "充电状态", items = listOf("不限", "正在充电", "未充电"), selectedIndex = options.indexOf(value.charging), onSelectedIndexChange = { onChange(value.copy(charging = options[it])) })
    OverlayDropdownPreference(title = "网络状态", items = listOf("不限", "网络可用", "网络不可用"), selectedIndex = options.indexOf(value.network), onSelectedIndexChange = { onChange(value.copy(network = options[it])) })
    OverlayDropdownPreference(title = "锁屏状态", items = listOf("不限", "已解锁", "已锁定"), selectedIndex = options.indexOf(value.unlocked), onSelectedIndexChange = { onChange(value.copy(unlocked = options[it])) })
    OverlayDropdownPreference(title = "耳机状态", items = listOf("不限", "已连接", "未连接"), selectedIndex = options.indexOf(value.headset), onSelectedIndexChange = { onChange(value.copy(headset = options[it])) })
    OverlayDropdownPreference(title = "飞行模式", items = listOf("不限", "已开启", "已关闭"), selectedIndex = options.indexOf(value.airplaneMode), onSelectedIndexChange = { onChange(value.copy(airplaneMode = options[it])) })
    AutomationNumber("最低电量 %", value.minimumBattery, 0..100, 5) { onChange(value.copy(minimumBattery = it)) }
    AutomationNumber("最高电量 %（0 为不限）", value.maximumBattery, 0..100, 5) { onChange(value.copy(maximumBattery = it)) }
    if (!showGroups && value.groups.isEmpty()) return
    if (showGroups) SwitchPreference(title = "任一条件满足", checked = value.any, onCheckedChange = { onChange(value.copy(any = it)) })
    if (value.groups.isNotEmpty()) {
        Text(
            "组合子条件按「${if (value.any) "任一" else "全部"}满足」连接",
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        value.groups.forEachIndexed { index, child ->
            AutomationGroupedConditionEditor(
                index = index,
                value = child,
                depth = 1,
                onChange = { updated ->
                    onChange(value.copy(groups = value.groups.toMutableList().also { it[index] = updated }))
                },
                onDelete = { onChange(value.copy(groups = value.groups.filterIndexed { childIndex, _ -> childIndex != index })) },
            )
        }
    }
    if (showGroups) Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        TextButton(
            text = "添加组合子条件",
            enabled = value.groups.size < 15,
            onClick = { onChange(value.copy(groups = value.groups + AutomationCondition(any = !value.any))) },
        )
    }
}

@Composable
private fun AutomationGroupedConditionEditor(
    index: Int,
    value: AutomationCondition,
    depth: Int,
    onChange: (AutomationCondition) -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)
            .squircleSurface(MiuixTheme.colorScheme.surfaceContainerHigh, 12.dp)
            .padding(vertical = 6.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("子条件 ${index + 1} · 第 ${depth + 1} 层", modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
            AutomationCompactIconButton(Icons.Rounded.DeleteOutline, "删除子条件", true, onDelete, danger = true)
        }
        AutomationConditionNode(value, depth) { onChange(it) }
    }
}

@Composable
private fun AutomationConditionNode(value: AutomationCondition, depth: Int, onChange: (AutomationCondition) -> Unit) {
    val options = listOf(null, true, false)
    OverlayDropdownPreference(title = "充电状态", items = listOf("不限", "正在充电", "未充电"), selectedIndex = options.indexOf(value.charging), onSelectedIndexChange = { onChange(value.copy(charging = options[it])) })
    OverlayDropdownPreference(title = "网络状态", items = listOf("不限", "网络可用", "网络不可用"), selectedIndex = options.indexOf(value.network), onSelectedIndexChange = { onChange(value.copy(network = options[it])) })
    OverlayDropdownPreference(title = "锁屏状态", items = listOf("不限", "已解锁", "已锁定"), selectedIndex = options.indexOf(value.unlocked), onSelectedIndexChange = { onChange(value.copy(unlocked = options[it])) })
    OverlayDropdownPreference(title = "耳机状态", items = listOf("不限", "已连接", "未连接"), selectedIndex = options.indexOf(value.headset), onSelectedIndexChange = { onChange(value.copy(headset = options[it])) })
    OverlayDropdownPreference(title = "飞行模式", items = listOf("不限", "已开启", "已关闭"), selectedIndex = options.indexOf(value.airplaneMode), onSelectedIndexChange = { onChange(value.copy(airplaneMode = options[it])) })
    AutomationNumber("最低电量 %", value.minimumBattery, 0..100, 5) { onChange(value.copy(minimumBattery = it)) }
    AutomationNumber("最高电量 %（0 为不限）", value.maximumBattery, 0..100, 5) { onChange(value.copy(maximumBattery = it)) }
    SwitchPreference(title = "组内任一条件满足", checked = value.any, onCheckedChange = { onChange(value.copy(any = it)) })
    value.groups.forEachIndexed { index, child ->
        AutomationGroupedConditionEditor(
            index = index,
            value = child,
            depth = depth + 1,
            onChange = { updated -> onChange(value.copy(groups = value.groups.toMutableList().also { it[index] = updated })) },
            onDelete = { onChange(value.copy(groups = value.groups.filterIndexed { childIndex, _ -> childIndex != index })) },
        )
    }
    if (depth < 3) Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        TextButton(
            text = "添加子条件",
            enabled = value.groups.size < 15,
            onClick = { onChange(value.copy(groups = value.groups + AutomationCondition(any = !value.any))) },
        )
    }
}

@Composable
internal fun TaskDependencyPicker(
    definitions: List<AgentTaskDefinitionEntity>,
    selectedIds: List<String>,
    mode: TaskDependencyConfig.Mode,
    onSelectedIdsChange: (List<String>) -> Unit,
    onModeChange: (TaskDependencyConfig.Mode) -> Unit,
) {
    Text(
        "来源任务（已选 ${selectedIds.size}/${definitions.size.coerceAtLeast(1)}）",
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp),
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
    if (definitions.isEmpty()) {
        Text(
            "暂无可依赖的任务",
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    } else definitions.forEach { task ->
        val selected = task.id in selectedIds
        DetailListRow(
            title = task.title,
            subtitle = if (selected) "完成后参与触发" else "未选择",
            icon = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            tone = if (selected) NexoIconTone.SYSTEM else NexoIconTone.MODEL,
            onClick = {
                onSelectedIdsChange(
                    if (selected) selectedIds - task.id
                    else (selectedIds + task.id).take(20),
                )
            },
        )
    }
    OverlayDropdownPreference(
        title = "触发方式",
        items = listOf("所选任务全部完成后触发", "任一任务完成后触发"),
        selectedIndex = mode.ordinal,
        onSelectedIndexChange = { index -> onModeChange(TaskDependencyConfig.Mode.entries[index]) },
    )
}

@Composable
internal fun AutomationNumber(title: String, value: Int, range: IntRange, step: Int = 1, onChange: (Int) -> Unit) {
    AutomationAdvancedNumber(title = title, value = value, range = range, step = step, onChange = onChange)
}

@Composable
internal fun AutomationField(value: String, onChange: (String) -> Unit, label: String, lines: Int = 1) {
    TextField(
        value,
        onChange,
        label = label,
        minLines = lines,
        maxLines = if (lines == 1) 2 else 8,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
internal fun AutomationMessage(message: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .squircleSurface(MiuixTheme.colorScheme.error.copy(alpha = .09f), 12.dp)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = MiuixTheme.colorScheme.error, modifier = Modifier.size(19.dp))
        Text(message, modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error)
    }
}
