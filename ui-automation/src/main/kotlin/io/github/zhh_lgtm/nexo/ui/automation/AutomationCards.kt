package io.github.zhh_lgtm.nexo.ui.automation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import io.github.zhh_lgtm.nexo.ui.foundation.nexoTokenWellSurface
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Immutable
data class AutomationOverviewCardState(
    val enabledCount: Int,
    val totalCount: Int,
    val recentRuns: Int,
    val monitor: Boolean,
    val monitorRunning: Boolean,
    val maxConcurrentRuns: Int,
    val concurrentRunRange: IntRange,
)

@Immutable
data class AutomationTaskCardState(
    val title: String,
    val enabled: Boolean,
    val triggerLabel: String,
    val stepCount: Int,
    val prompt: String,
    val detail: String?,
    val nextRunTime: String?,
    val latestRunSummary: String?,
    val needsAttention: Boolean,
    val icon: ImageVector,
)

/** Shared app controls retain their theme and semantics when hosted inside the automation cards. */
interface AutomationCardChrome {
    @Composable fun Card(modifier: Modifier, insideMargin: PaddingValues, content: @Composable ColumnScope.() -> Unit)
    @Composable fun IconTile(icon: ImageVector, emphasized: Boolean, size: Dp, glyphSize: Dp)
    @Composable fun StatusPill(text: String, positive: Boolean)
    @Composable fun Action(text: String, icon: ImageVector, onClick: () -> Unit)
    @Composable fun MonitorSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier)
    @Composable fun ConcurrentRunLimit(title: String, value: Int, range: IntRange, onChange: (Int) -> Unit)
}

@Composable
fun AutomationOverviewCard(
    state: AutomationOverviewCardState,
    chrome: AutomationCardChrome,
    onMonitorChange: (Boolean) -> Unit,
    onMaxConcurrentRunsChange: (Int) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val themeTokens = LocalNexoThemeTokens.current
    chrome.Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = themeTokens.spacing.pageHorizontal, vertical = 6.dp),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                chrome.IconTile(NexoIcons.Bolt, emphasized = true, size = 36.dp, glyphSize = 20.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("运行设置", style = MiuixTheme.textStyles.main, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${state.enabledCount}/${state.totalCount} 个任务启用 · ${state.recentRuns} 条最近运行",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                chrome.StatusPill(
                    text = if (state.monitorRunning) "监听中" else if (state.monitor) "待启动" else "按周期检查",
                    positive = state.monitorRunning,
                )
                Icon(
                    imageVector = if (expanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                    contentDescription = if (expanded) "收起运行设置" else "展开运行设置",
                    modifier = Modifier.size(18.dp),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                )
            }
            if (expanded) {
                NexoHairlineDivider(
                    startInset = 64.dp,
                    endInset = themeTokens.spacing.rowHorizontal,
                )
                Column(
                    modifier = Modifier.padding(horizontal = themeTokens.spacing.rowHorizontal, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().nexoTokenWellSurface(cornerRadius = themeTokens.radius.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("实时监听", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                            Text(
                                if (state.monitorRunning) "设备事件与应用目录正常监听" else "连接、文件与系统事件",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        chrome.MonitorSwitch(
                            checked = state.monitor,
                            onCheckedChange = onMonitorChange,
                            modifier = Modifier.padding(end = 12.dp),
                        )
                    }
                    chrome.ConcurrentRunLimit(
                        title = "同时运行上限",
                        value = state.maxConcurrentRuns,
                        range = state.concurrentRunRange,
                        onChange = onMaxConcurrentRunsChange,
                    )
                    Text(
                        "超出的任务继续排队，不会并行执行同一个运行实例。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun AutomationTaskCard(
    state: AutomationTaskCardState,
    attentionColor: Color,
    chrome: AutomationCardChrome,
    onOpen: () -> Unit,
    onOpenRun: () -> Unit,
    onToggle: () -> Unit,
    onRun: () -> Unit,
    onDuplicate: () -> Unit,
) {
    val themeTokens = LocalNexoThemeTokens.current
    chrome.Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = themeTokens.spacing.pageHorizontal, vertical = 5.dp),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpen)
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                chrome.IconTile(
                    icon = state.icon,
                    emphasized = state.enabled,
                    size = 34.dp,
                    glyphSize = 19.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            state.title,
                            modifier = Modifier.weight(1f),
                            style = MiuixTheme.textStyles.main,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        chrome.StatusPill(
                            text = if (state.enabled) "已启用" else "已暂停",
                            positive = state.enabled,
                        )
                    }
                    if (state.prompt.isNotBlank()) {
                        Text(
                            state.prompt,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val metaSummary = buildList {
                        add(state.triggerLabel)
                        if (state.stepCount > 0) add("${state.stepCount} 步")
                        state.detail?.takeIf(String::isNotBlank)?.let(::add)
                        state.nextRunTime?.let { add("下次 $it") }
                    }.joinToString(" · ")
                    Text(
                        text = metaSummary,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.needsAttention) {
                        Text(
                            text = "有事项需要处理",
                            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                            color = attentionColor,
                        )
                    }
                }
            }
            NexoHairlineDivider(
                startInset = 62.dp,
                endInset = themeTokens.spacing.rowHorizontal,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.latestRunSummary != null) {
                    Text(
                        text = "最近运行 · ${state.latestRunSummary}",
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenRun)
                            .padding(horizontal = 2.dp),
                        style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                        color = MiuixTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = "尚未产生运行记录",
                        modifier = Modifier.padding(horizontal = 2.dp),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        chrome.Action(
                            text = if (state.enabled) "暂停" else "恢复",
                            icon = if (state.enabled) NexoIcons.Pause else NexoIcons.PlayArrow,
                            onClick = onToggle,
                        )
                    }
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        chrome.Action(
                            text = "立即运行",
                            icon = NexoIcons.PlayCircle,
                            onClick = onRun,
                        )
                    }
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        chrome.Action(
                            text = "复制",
                            icon = NexoIcons.ContentCopy,
                            onClick = onDuplicate,
                        )
                    }
                }
            }
        }
    }
}
