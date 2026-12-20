package io.github.mangi.nexo.ui.screens.capability

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.screens.metrics.metricSourceLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.DateFormat
import java.util.Date

internal sealed interface AbilityCallsState {
    data object Loading : AbilityCallsState
    data object Failed : AbilityCallsState
    data class Loaded(val snapshot: AbilityCallsSnapshot) : AbilityCallsState
}

@Composable
internal fun rememberAbilityCalls(refreshKey: Int): AbilityCallsState {
    val context = LocalContext.current.applicationContext
    val state by produceState<AbilityCallsState>(AbilityCallsState.Loading, context, refreshKey) {
        value = AbilityCallsState.Loading
        value = try {
            val snapshot = withContext(Dispatchers.IO) {
                val queries = RunMetricsActions.queries(context)
                // Bound detail lookups; the existing records query still supplies the lightweight run index.
                val recent = queries.records().first().take(ABILITY_CALL_RUN_LIMIT + 1)
                val details = recent.take(ABILITY_CALL_RUN_LIMIT).map { run ->
                    try {
                        queries.detail(run.recordId).first()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
                abilityCallsSnapshot(details, recent.size > ABILITY_CALL_RUN_LIMIT)
            }
            AbilityCallsState.Loaded(snapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AbilityCallsState.Failed
        }
    }
    return state
}

private const val CALL_PREVIEW_LIMIT = 5

internal fun LazyListScope.abilityCallsContent(
    state: AbilityCallsState,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSelect: (AbilityCallEvent) -> Unit,
    onRetry: () -> Unit,
) {
    item("call_title") { NexoSettingsSmallTitle("工具调用") }
    when (state) {
        AbilityCallsState.Loading -> item("calls_loading") {
            NexoSettingsGroup { DetailListRow("正在读取调用记录", icon = NexoIcons.History) }
        }
        AbilityCallsState.Failed -> item("calls_failed") {
            NexoSettingsGroup {
                DetailListRow("调用记录读取失败", "点按重试", NexoIcons.WarningAmber, onClick = onRetry)
            }
        }
        is AbilityCallsState.Loaded -> {
            val snapshot = state.snapshot
            if (snapshot.events.isEmpty()) item("calls_empty") {
                NexoSettingsGroup {
                    val title = when {
                        snapshot.missingDetails > 0 -> "未能确认调用记录"
                        snapshot.omittedTraceSteps -> "保留的追踪中没有工具事件"
                        else -> "近期记录中没有工具事件"
                    }
                    DetailListRow(title, icon = NexoIcons.History)
                }
            }
            val visible = if (expanded) snapshot.events else snapshot.events.take(CALL_PREVIEW_LIMIT)
            items(visible, key = { "call:${it.recordId}:${it.sequence}" }) { event ->
                NexoSettingsGroup {
                    DetailListRow(
                        title = event.tool.ifBlank { "未记录工具名称" },
                        subtitle = "${metricSourceLabel(event.source)} · ${event.outcomeLabel()}\n${event.timingLabel()}",
                        icon = if (event.success == false) NexoIcons.WarningAmber else NexoIcons.History,
                        onClick = { onSelect(event) },
                    )
                }
            }
            if (snapshot.events.size > CALL_PREVIEW_LIMIT) item("calls_more") {
                NexoSettingsGroup {
                    DetailListRow(if (expanded) "收起调用事件" else "查看本次读取的 ${snapshot.events.size} 条事件",
                        icon = NexoIcons.History, onClick = onToggleExpanded)
                }
            }
            item("calls_coverage") {
                AbilitySectionNote(buildList {
                    add("仅显示运行遥测里的工具事件，不包含连接测试、参数或结果正文。开始与结束是独立事件。")
                    if (snapshot.runLimitReached) add("只检查最近更新的 $ABILITY_CALL_RUN_LIMIT 条运行。")
                    if (snapshot.eventLimitReached) add("只显示最近 $ABILITY_CALL_EVENT_LIMIT 个工具事件。")
                    if (snapshot.omittedTraceSteps) add("部分运行的早期追踪已省略。")
                    if (snapshot.missingDetails > 0) add("${snapshot.missingDetails} 条运行的详情不可读取。")
                }.joinToString(" "))
            }
        }
    }
}

private fun AbilityCallEvent.outcomeLabel(): String = when {
    !finished -> "开始事件"
    success == true -> "成功"
    success == false -> "失败"
    else -> "结束，结果未知"
}

private fun AbilityCallEvent.timingLabel(): String = if (runStartedAt > 0L) {
    "运行始于 ${abilityDateTime(runStartedAt)} · +${elapsedMs.coerceAtLeast(0L)} ms"
} else "运行开始时间未知"

internal fun abilityDateTime(time: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))

@Composable
internal fun AbilityCallDetailDialog(event: AbilityCallEvent, onDismiss: () -> Unit) {
    NexoWindowDialog(show = true, title = event.tool.ifBlank { "调用事件" }, summary = buildString {
        appendLine("状态：${event.outcomeLabel()}")
        appendLine("来源：${metricSourceLabel(event.source)} · ${if (event.hosted) "托管工具" else "运行时工具"}")
        appendLine(event.timingLabel())
        event.round?.let { appendLine("模型轮次：$it") }
        appendLine("运行记录：${event.recordId}")
        append("事件序号：${event.sequence}")
    }, onDismissRequest = onDismiss) {
        NexoTextButton(text = "关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun AbilitySectionNote(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}
