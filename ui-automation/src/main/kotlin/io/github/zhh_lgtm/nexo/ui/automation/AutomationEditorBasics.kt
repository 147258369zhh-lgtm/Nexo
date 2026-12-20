package io.github.zhh_lgtm.nexo.ui.automation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Immutable
data class AutomationEditorHeaderState(val title: String, val timed: Boolean, val stepCount: Int)

@Immutable
data class AutomationEditorMemoryOption(val key: String, val label: String)

data class AutomationEditorMemoryState(val options: List<AutomationEditorMemoryOption>, val selectedKey: String?)

data class AutomationEditorBasicsState(
    val title: String,
    val prompt: String,
    val memory: AutomationEditorMemoryState?,
    val fromConversation: Boolean,
    val omittedAttachments: Boolean,
)

@Immutable
data class AutomationEditorQuickScheduleState(val timed: Boolean, val hour: Int, val minute: Int)

@Immutable
data class AutomationEditorPreviewState(
    val whenText: String,
    val title: String,
    val prompt: String,
    val stepCount: Int,
    val nextOccurrences: String?,
)

@Immutable
data class AutomationEditorSetupCheckState(val checking: Boolean, val ready: Boolean, val result: String?)

/** The host supplies the existing themed controls; the editor owns their arrangement and labels. */
interface AutomationEditorChrome {
    @Composable fun Card(modifier: Modifier, content: @Composable ColumnScope.() -> Unit)
    @Composable fun IconTile(icon: ImageVector)
    @Composable fun HeaderIconTile(icon: ImageVector, size: Dp, glyphSize: Dp)
    @Composable fun StatusPill(text: String)
    @Composable fun Field(value: String, onChange: (String) -> Unit, label: String, lines: Int)
    @Composable fun Dropdown(title: String, items: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit)
    @Composable fun ScheduleSwitch(title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit)
    @Composable fun TimeWheel(hour: Int, minute: Int, onChange: (Int, Int) -> Unit)
    @Composable fun Action(title: String, summary: String, enabled: Boolean, onClick: () -> Unit)
}

/** State is read inside each lazy item so previews and draft fields retain their original recomposition scope. */
@Suppress("DEPRECATION") // Preserve the existing editor icons, including their layout direction behavior.
fun LazyListScope.automationEditorBasicsItems(
    quickMode: Boolean,
    chrome: AutomationEditorChrome,
    header: @Composable () -> AutomationEditorHeaderState,
    basics: @Composable () -> AutomationEditorBasicsState,
    quickSchedule: @Composable () -> AutomationEditorQuickScheduleState,
    preview: @Composable () -> AutomationEditorPreviewState,
    setupCheck: @Composable () -> AutomationEditorSetupCheckState,
    attentionColor: Color,
    onTitleChange: (String) -> Unit,
    onPromptChange: (String) -> Unit,
    onMemoryChange: (String?) -> Unit,
    onTimedChange: (Boolean) -> Unit,
    onTimeChange: (Int, Int) -> Unit,
    onMoreSettings: () -> Unit,
    onCheckSetup: () -> Unit,
) {
    item(key = "editor_header") { AutomationEditorHeader(header(), chrome) }
    item(key = "editor_basics") {
        val state = basics()
        AutomationEditorSectionCard("任务", NexoIcons.EditNote, chrome) {
            chrome.Field(state.title, onTitleChange, "任务名称", lines = 1)
            chrome.Field(state.prompt, onPromptChange, "任务目标与输出要求", lines = 3)
            state.memory?.let { memory ->
                val selected = memory.options.indexOfFirst { it.key == memory.selectedKey }
                val missing = memory.selectedKey != null && selected < 0
                chrome.Dropdown(
                    title = "使用哪处记忆",
                    items = listOf("独立运行（全局与本任务）") + memory.options.map { it.label } +
                        if (missing) listOf("原来源暂不可用") else emptyList(),
                    selectedIndex = if (missing) memory.options.size + 1 else selected + 1,
                    onSelect = { index ->
                        if (index == 0) onMemoryChange(null)
                        else memory.options.getOrNull(index - 1)?.let { onMemoryChange(it.key) }
                    },
                )
            }
            if (state.fromConversation) Text(
                "任务使用自动任务的模型与执行设置，不带入原会话历史和已选技能。",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (state.omittedAttachments) Text(
                "原消息的图片或文件未加入任务，请补充任务所需资料。",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = attentionColor,
            )
        }
    }
    if (quickMode) item(key = "quick_schedule") {
        val state = quickSchedule()
        AutomationEditorSectionCard("执行时间", NexoIcons.Schedule, chrome) {
            chrome.ScheduleSwitch("按时间执行", if (state.timed) "每天执行" else "仅手动执行", state.timed, onTimedChange)
            if (state.timed) chrome.TimeWheel(state.hour, state.minute, onTimeChange)
            chrome.Action("更多设置", "其他时间、事件、多步骤与工具", true, onMoreSettings)
        }
    }
    item(key = "editor_preview") {
        val state = preview()
        AutomationEditorSectionCard("保存前查看", NexoIcons.FactCheck, chrome) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${state.whenText} · ${state.title.ifBlank { "未命名任务" }}", style = MiuixTheme.textStyles.body2)
                Text(state.prompt.ifBlank { "请填写任务目标与输出要求" }, style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Text("结果保存在自动任务运行详情；生成的文件可从详情打开。", style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                if (state.stepCount > 0) Text("当前包含 ${state.stepCount} 个步骤；各步骤在“步骤”中配置。",
                    style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                state.nextOccurrences?.let { times ->
                    Text("预计执行：$times", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        }
    }
    item(key = "editor_check") {
        val state = setupCheck()
        AutomationEditorSectionCard("运行前检查", NexoIcons.ManageSearch, chrome) {
            chrome.Action(
                title = if (state.checking) "正在检查" else "检查当前配置",
                summary = state.result ?: "检查任务、模型设置与记忆来源",
                enabled = !state.checking && state.ready,
                onClick = onCheckSetup,
            )
        }
    }
}

@Composable
private fun AutomationEditorHeader(state: AutomationEditorHeaderState, chrome: AutomationEditorChrome) {
    val spacing = LocalNexoThemeTokens.current.spacing
    chrome.Card(Modifier.fillMaxWidth().padding(horizontal = spacing.pageHorizontal, vertical = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            chrome.HeaderIconTile(
                icon = if (state.timed) NexoIcons.Schedule else NexoIcons.Bolt,
                size = 40.dp,
                glyphSize = 21.dp,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    state.title,
                    style = MiuixTheme.textStyles.title3,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (state.timed) "按时间自动执行" else "按设备状态或事件执行",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            chrome.StatusPill(if (state.stepCount > 0) "${state.stepCount} 步" else "未编排")
        }
    }
}

@Composable
fun AutomationEditorSectionCard(
    title: String,
    icon: ImageVector,
    chrome: AutomationEditorChrome,
    trailing: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val spacing = LocalNexoThemeTokens.current.spacing
    chrome.Card(Modifier.fillMaxWidth().padding(horizontal = spacing.pageHorizontal, vertical = 6.dp)) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = spacing.rowHorizontal, end = spacing.rowHorizontal, top = 13.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                chrome.IconTile(icon)
                Text(
                    title,
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                )
                trailing?.let { chrome.StatusPill(it) }
            }
            NexoHairlineDivider(startInset = spacing.rowHorizontal, endInset = spacing.rowHorizontal)
            Column(Modifier.fillMaxWidth().padding(vertical = 5.dp), content = content)
        }
    }
}
