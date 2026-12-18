package io.github.zhh_lgtm.nexo.ui.automation

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

public enum class StepAction(val canCreate: Boolean = true) {
    AGENT, SKILL, WAIT, CONDITION, NOTIFY, CLI(false), CAPABILITY(false), PLUGIN2(false),
}

private val StepAction.icon get() = when (this) {
    StepAction.AGENT -> Icons.Rounded.SupportAgent
    StepAction.SKILL, StepAction.CLI, StepAction.CAPABILITY, StepAction.PLUGIN2 -> Icons.Rounded.Extension
    StepAction.WAIT -> Icons.Rounded.HourglassTop
    StepAction.CONDITION -> Icons.AutoMirrored.Rounded.CallSplit
    StepAction.NOTIFY -> Icons.Rounded.Notifications
}

data class StepEditorSkill(val id: String, val name: String)

data class WorkflowStepDraft<C>(
    val kind: StepAction, val title: String, val prompt: String, val target: String, val skillId: String,
    val waitSeconds: Int, val conditions: C, val skipOnFalse: Int, val repeats: Int, val retries: Int,
    val timeoutSeconds: Int, val failureIndex: Int, val loopIndex: Int,
)

/** Owns the editable copy; the application validates it before committing it to the parent workflow. */
@Composable
fun <C, Step> AutomationWorkflowStepEditor(
    initial: WorkflowStepDraft<C>, skills: List<StepEditorSkill>,
    kindLabels: Map<StepAction, String>, loopLabels: List<String>, fixedLoopIndex: Int, failureLabels: List<String>,
    validate: (WorkflowStepDraft<C>) -> Step, onSave: (Step) -> Unit,
    chrome: AutomationEditorChrome,
    page: @Composable (onCommit: () -> Unit, content: LazyListScope.() -> Unit) -> Unit,
    number: @Composable (String, Int, IntRange, Int, (Int) -> Unit) -> Unit,
    condition: @Composable (C, (C) -> Unit) -> Unit,
    notice: @Composable (String) -> Unit,
) {
    var step by remember(initial) { mutableStateOf(initial) }
    // Keep the original action selectable without offering new actions whose parameters this editor cannot create.
    val actions = remember(initial.kind) { StepAction.entries.filter { it.canCreate || it == initial.kind } }
    var message by remember { mutableStateOf("") }
    page({ runCatching { validate(step) }.onSuccess(onSave).onFailure { message = it.message.orEmpty() } }) {
        item(key = "step_action") {
            AutomationEditorSectionCard("步骤动作", step.kind.icon, chrome, trailing = kindLabels.getValue(step.kind)) {
                chrome.Field(step.title, { step = step.copy(title = it) }, "步骤名称", 1)
                chrome.Dropdown(
                    title = "动作",
                    items = actions.map(kindLabels::getValue),
                    selectedIndex = actions.indexOf(step.kind),
                    onSelect = { step = step.copy(kind = actions[it]) },
                )
                if (step.kind in setOf(StepAction.AGENT, StepAction.SKILL, StepAction.NOTIFY)) {
                    chrome.Field(
                        step.prompt,
                        { step = step.copy(prompt = it) },
                        if (step.kind == StepAction.NOTIFY) "通知正文，留空使用前一步结果" else "执行要求",
                        4,
                    )
                }
                if (step.kind in setOf(StepAction.AGENT, StepAction.SKILL)) {
                    chrome.Field(step.target, { step = step.copy(target = it) }, "Agent 配置名称", 1)
                }
                if (step.kind == StepAction.SKILL) {
                    chrome.Dropdown(
                        title = "选择 Skill",
                        items = listOf("请选择") + skills.map { it.name },
                        selectedIndex = skills.indexOfFirst { it.id == step.skillId } + 1,
                        onSelect = { step = step.copy(skillId = skills.getOrNull(it - 1)?.id.orEmpty()) },
                    )
                }
                if (step.kind == StepAction.WAIT) {
                    number("等待秒数", step.waitSeconds, 0..300, 5) { step = step.copy(waitSeconds = it) }
                }
            }
        }
        if (step.kind == StepAction.CONDITION) {
            item(key = "step_condition") {
                AutomationEditorSectionCard("判断条件", Icons.AutoMirrored.Rounded.CallSplit, chrome) {
                    condition(step.conditions) { step = step.copy(conditions = it) }
                    number("不满足时跳过后续步骤数", step.skipOnFalse, 0..20, 1) { step = step.copy(skipOnFalse = it) }
                }
            }
        }
        item(key = "step_control") {
            AutomationEditorSectionCard("执行控制", Icons.Rounded.Tune, chrome) {
                if (step.kind != StepAction.CONDITION) {
                    chrome.Dropdown(
                        title = "循环方式",
                        items = loopLabels,
                        selectedIndex = step.loopIndex,
                        onSelect = { step = step.copy(loopIndex = it) },
                    )
                    number("最多执行次数", step.repeats, 1..5, 1) { step = step.copy(repeats = it) }
                    if (step.loopIndex != fixedLoopIndex) {
                        condition(step.conditions) { step = step.copy(conditions = it) }
                    }
                }
                number("可安全重试次数", step.retries, 0..2, 1) { step = step.copy(retries = it) }
                number("步骤超时（秒）", step.timeoutSeconds, 10..300, 10) { step = step.copy(timeoutSeconds = it) }
                chrome.Dropdown(
                    title = "失败后",
                    items = failureLabels,
                    selectedIndex = step.failureIndex,
                    onSelect = { step = step.copy(failureIndex = it) },
                )
            }
        }
        if (message.isNotBlank()) item { notice(message) }
    }
}
