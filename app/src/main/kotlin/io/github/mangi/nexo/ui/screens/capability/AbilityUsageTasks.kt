package io.github.mangi.nexo.ui.screens.capability

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.nexo.fork.a2a.A2AAgentEntity
import io.github.mangi.nexo.fork.a2a.A2AAgentRepository
import io.github.mangi.nexo.fork.a2a.A2AHttpClient
import io.github.mangi.nexo.fork.a2a.A2APeerPolicy
import io.github.mangi.nexo.fork.a2a.A2ATaskEntity
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOn

internal fun abilityA2aRepository(context: Context): A2AAgentRepository =
    A2AAgentRepository(context.applicationContext, A2AHttpClient(A2APeerPolicy(allowedHosts = emptySet())))

internal sealed interface AbilityTasksState {
    data object Loading : AbilityTasksState
    data object Failed : AbilityTasksState
    data class Loaded(val tasks: List<A2ATaskEntity>) : AbilityTasksState
}

private const val A2A_TASK_PREVIEW_LIMIT = 3

@Composable
internal fun rememberAbilityTasks(refreshKey: Int): AbilityTasksState {
    val context = LocalContext.current.applicationContext
    val state by produceState<AbilityTasksState>(AbilityTasksState.Loading, context, refreshKey) {
        value = AbilityTasksState.Loading
        try {
            abilityA2aRepository(context).observeTasks().flowOn(Dispatchers.IO).collect { tasks ->
                value = AbilityTasksState.Loaded(tasks)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            value = AbilityTasksState.Failed
        }
    }
    return state
}

internal fun LazyListScope.abilityTaskContent(
    state: AbilityTasksState,
    agents: List<A2AAgentEntity>?,
    onSelect: (A2ATaskEntity) -> Unit,
    onOpenA2a: () -> Unit,
    onRetry: () -> Unit,
) {
    item("usage_task_title") { NexoSettingsSmallTitle("远端任务") }
    val tasks = (state as? AbilityTasksState.Loaded)?.tasks.orEmpty()
    if (tasks.isNotEmpty()) {
        val names = agents.orEmpty().associate { it.id to it.displayName.ifBlank { it.id } }
        items(tasks.take(A2A_TASK_PREVIEW_LIMIT), key = { "ability_task:${it.localId}" }) { task ->
            NexoSettingsGroup {
                DetailListRow(names[task.agentId] ?: "A2A 任务", "${taskStatusLabel(task)} · ${abilityDateTime(task.updatedAt)}",
                    if (task.errorCode != null || task.cancelUnconfirmed) NexoIcons.WarningAmber else NexoIcons.Groups,
                    tone = NexoIconTone.AUTOMATION, onClick = { onSelect(task) })
            }
        }
    }
    item("usage_a2a_tasks_link") {
        NexoSettingsGroup {
            when (state) {
                AbilityTasksState.Loading -> DetailListRow("正在读取 A2A 任务", icon = NexoIcons.Groups)
                AbilityTasksState.Failed -> DetailListRow("A2A 任务读取失败", "点按重试", NexoIcons.WarningAmber, onClick = onRetry)
                is AbilityTasksState.Loaded -> DetailListRow(
                    if (tasks.isEmpty()) "尚无 A2A 任务" else "A2A 任务与产物",
                    if (tasks.isEmpty()) "到 A2A 页面查看任务入口" else "在 A2A 页面打开「任务」查看任务和产物",
                    NexoIcons.Groups, tone = NexoIconTone.AUTOMATION, onClick = onOpenA2a,
                )
            }
        }
    }
}

internal fun taskStatusLabel(task: A2ATaskEntity): String {
    val state = when (task.state.removePrefix("TASK_STATE_")) {
        "SUBMITTED" -> "已提交"
        "WORKING" -> "执行中"
        "COMPLETED" -> "已完成"
        "FAILED" -> "失败"
        "CANCELED" -> "已取消"
        "INPUT_REQUIRED" -> "等待输入"
        "REJECTED" -> "已拒绝"
        "AUTH_REQUIRED" -> "等待授权"
        else -> "状态未知"
    }
    return if (task.cancelUnconfirmed) "$state · 取消未确认" else state
}

@Composable
internal fun AbilityTaskDetailDialog(task: A2ATaskEntity, agentName: String?, onDismiss: () -> Unit) {
    NexoWindowDialog(show = true, title = agentName?.takeIf(String::isNotBlank) ?: "A2A 任务",
        summary = buildString {
            appendLine("任务：${task.remoteTaskId ?: task.localId}")
            appendLine("状态：${taskStatusLabel(task)}")
            task.errorCode?.takeIf(String::isNotBlank)?.let { appendLine("错误码：${it.take(120)}") }
            appendLine("提交：${abilityDateTime(task.createdAt)}")
            append("更新：${abilityDateTime(task.updatedAt)}")
        }, onDismissRequest = onDismiss) {
        NexoTextButton(text = "关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
    }
}
