package io.github.mangi.nexo.ui.screens.tasks

import io.github.mangi.nexo.fork.tasks.AutomationDeliveryState
import android.content.Context
import android.os.FileObserver
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.application.tasks.AutomationTaskActions
import io.github.mangi.nexo.application.tasks.AutomationTaskReads
import io.github.mangi.nexo.data.repository.NexoArtifactLedger
import io.github.mangi.nexo.fork.tasks.AgentScheduleKind
import io.github.mangi.nexo.fork.tasks.AgentTaskEventEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskRunEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskState
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoArtifactBrowser
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun scheduleLabel(kind: AgentScheduleKind): String = when (kind) {
    AgentScheduleKind.ONCE -> "一次"
    AgentScheduleKind.INTERVAL -> "间隔"
    AgentScheduleKind.DAILY -> "每天"
    AgentScheduleKind.WEEKLY -> "每周"
    AgentScheduleKind.MONTHLY -> "每月"
}

/** 纯 AI 任务结果的交付状态文案；未结算或不适用时返回 null。 */
internal fun taskDeliveryLabel(run: AgentTaskRunEntity): String? =
    AutomationDeliveryState.label(run.deliveryState).takeIf { it.isNotBlank() }

internal fun taskStateLabel(state: AgentTaskState): String = when (state) {
    AgentTaskState.SUCCEEDED -> "已完成"
    AgentTaskState.FAILED -> "失败"
    AgentTaskState.CANCELED -> "已取消"
    AgentTaskState.RUNNING -> "运行中"
    AgentTaskState.WAITING_AUTH -> "等待授权"
    AgentTaskState.WAITING_INPUT -> "等待输入"
    AgentTaskState.WAITING_REMOTE -> "等待远端任务"
    AgentTaskState.A2A_REVIEW -> "远端结果待核对"
    AgentTaskState.REVIEW_DECIDED -> "已记录核对决定"
    AgentTaskState.QUEUED, AgentTaskState.LEASED -> "排队中"
}

internal fun automationRunTimeSummary(run: AgentTaskRunEntity, now: Long = System.currentTimeMillis()): String =
    when {
        run.state in setOf(AgentTaskState.QUEUED, AgentTaskState.LEASED) && run.scheduledFor > now ->
            "计划 ${automationTime(run.scheduledFor)}"
        run.state == AgentTaskState.WAITING_REMOTE && run.scheduledFor > now ->
            "检查 ${automationTime(run.scheduledFor)}"
        run.state in setOf(AgentTaskState.QUEUED, AgentTaskState.LEASED) ->
            "等待执行 · ${automationTime(run.createdAt)}"
        else -> "${automationTime(run.createdAt)}开始"
    }

internal fun automationTime(time: Long): String =
    Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))

private data class AutomationHistoryEvent(
    val event: AgentTaskEventEntity,
    val title: String,
    val code: String,
    val stepId: String,
    val success: Boolean,
)

private data class AutomationHistoryProjection(
    val events: List<AutomationHistoryEvent> = emptyList(),
    val recordedStepTitles: Map<String, String> = emptyMap(),
    val fallbackOutput: String? = null,
)

private suspend fun projectAutomationHistory(events: List<AgentTaskEventEntity>): AutomationHistoryProjection {
    val titles = mutableMapOf<String, String>()
    val visible = ArrayList<AutomationHistoryEvent>(minOf(events.size, 200))
    var fallbackOutput: String? = null
    val firstVisible = (events.size - 200).coerceAtLeast(0)
    events.forEachIndexed { index, event ->
        if (index % 64 == 0) currentCoroutineContext().ensureActive()
        val data = runCatching { JSONObject(event.payloadJson) }.getOrNull()
        val step = data?.optString("step").orEmpty()
        val title = data?.optString("title").orEmpty()
        if (step.isNotBlank() && title.isNotBlank()) titles[step] = title
        if (index >= firstVisible) {
            visible.add(
                AutomationHistoryEvent(
                    event = event,
                    title = title,
                    code = data?.optString("code").orEmpty(),
                    stepId = step,
                    success = data?.optBoolean("success") == true,
                ),
            )
            if (event.eventType == "SUCCEEDED") fallbackOutput = data?.optString("output")?.takeIf(String::isNotBlank)
        }
    }
    return AutomationHistoryProjection(visible, titles, fallbackOutput)
}

private fun observeArtifactIndex(context: Context) = callbackFlow {
    val observer = object : FileObserver(
        context.applicationContext.filesDir,
        CLOSE_WRITE or MOVED_TO or CREATE or DELETE,
    ) {
        override fun onEvent(event: Int, path: String?) {
            if (path == "workspace-artifacts.json") trySend(Unit)
        }
    }
    observer.startWatching()
    trySend(Unit)
    awaitClose { observer.stopWatching() }
}.conflate()

@Composable
internal fun AutomationHistoryScreen(run: AgentTaskRunEntity, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reads = remember(run.id) { AutomationTaskReads.history(context, run.id) }
    val current by reads.run.collectAsStateWithLifecycle(initialValue = run)
    val history by produceState(AutomationHistoryProjection(), reads, run.id) {
        reads.events.conflate().collect { events ->
            value = withContext(Dispatchers.Default) { projectAutomationHistory(events) }
        }
    }
    var showOutput by rememberSaveable(run.id) { mutableStateOf(false) }
    var showSteps by rememberSaveable(run.id) { mutableStateOf(false) }
    var showDetails by rememberSaveable(run.id) { mutableStateOf(false) }
    var showFiles by rememberSaveable(run.id) { mutableStateOf(false) }
    var actionError by remember(run.id) { mutableStateOf<String?>(null) }
    var artifactRefresh by remember(run.id) { mutableIntStateOf(0) }
    val artifactResult by produceState<Result<List<ArtifactRecord>>?>(
        null, current?.localRunId, current?.resultRef, current?.state?.terminal, artifactRefresh,
    ) {
        value = null
        val runIds = setOfNotNull(current?.localRunId, current?.resultRef)
        observeArtifactIndex(context).collect {
            value = try {
                Result.success(withContext(Dispatchers.IO) {
                    NexoArtifactLedger(context).forTaskRun(run.id, runIds)
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
    }
    val artifacts = artifactResult?.getOrNull().orEmpty()
    var outputRefresh by remember(run.id) { mutableIntStateOf(0) }
    val savedOutputResult by produceState<Result<String?>?>(null, current?.resultRef, current?.state, outputRefresh) {
        value = null
        value = try {
            Result.success(withContext(Dispatchers.IO) {
                AutomationTaskReads.savedOutput(context, run.id)
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    val savedOutput = savedOutputResult?.getOrNull()
    val events = history.events
    val output = savedOutput?.takeIf(String::isNotBlank) ?: history.fallbackOutput
    val stepEvents = events.filter {
        it.event.eventType in setOf("STEP_STARTED", "STEP_FINISHED", "STEP_WAIT_SCHEDULED", "STEP_UNCONFIRMED")
    }
    if (showFiles) {
        NexoArtifactBrowser(records = artifacts, title = "本次文件", onDismiss = { showFiles = false })
    }
    MiuixScaffoldPage("运行详情", onBack, actions = {
        if (current?.state?.terminal == false) IconButton(onClick = {
            scope.launch { AutomationTaskActions.cancelRun(context, run.id) }
        }) { Icon(Icons.Rounded.Stop, "停止任务") }
    }) {
        item(key = "run_summary") {
            val state = current ?: run
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val delivery = taskDeliveryLabel(state)
                    Text(
                        "执行结果 · ${taskStateLabel(state.state)}" + (delivery?.let { " · $it" } ?: ""),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        automationTime(state.createdAt),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        current?.errorMessage?.let { item { AutomationMessage(it) } }
        actionError?.let { item { AutomationMessage(it) } }
        if (output != null) item(key = "output") {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (showOutput) output else output.take(600),
                        style = MiuixTheme.textStyles.body2,
                        maxLines = if (showOutput) Int.MAX_VALUE else 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(text = if (showOutput) "收起结果" else "查看完整结果", onClick = { showOutput = !showOutput })
                    if (savedOutput.isNullOrBlank() && output.length >= 12_000) {
                        Text(
                            "这里只保留了结果摘要，完整结果可能不可用。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        if (savedOutputResult?.isFailure == true) item(key = "output_error") {
            ArrowPreference(title = "无法读取完整结果", summary = "点击重试", onClick = { outputRefresh++ })
        }
        if (output == null && savedOutputResult?.isSuccess == true && (current?.state ?: run.state) == AgentTaskState.SUCCEEDED) {
            item(key = "no_output") {
                Text(
                    "本次运行没有可显示的文字结果。",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        if (current?.state == AgentTaskState.A2A_REVIEW && current?.a2aReviewDecision == null) item(key = "review_actions") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("请先核对远端任务。重新发起只记录你的决定，不会自动发送新任务。", style = MiuixTheme.textStyles.footnote1)
                listOf("CHECKED" to "已核对", "RESTART_REQUESTED" to "记录重新发起", "CANCELED" to "取消任务").forEach { (decision, label) ->
                    TextButton(text = label, onClick = {
                        scope.launch {
                            try {
                                if (!AutomationTaskActions.recordA2AReviewDecision(context, run.id, decision)) {
                                    actionError = "任务状态已变化，请返回后重试。"
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                actionError = "无法保存决定，请重试。"
                            }
                        }
                    })
                }
            }
        }
        if (artifactResult?.isFailure == true) item(key = "artifact_error") {
            ArrowPreference(title = "无法读取本次文件", summary = "点击重试", onClick = { artifactRefresh++ })
        }
        if (artifacts.isNotEmpty()) {
            item { SmallTitle("本次文件") }
            artifacts.forEach { artifact ->
                item(key = "artifact:${artifact.id}") {
                    DetailListRow(
                        artifact.label,
                        if (artifact.status == ArtifactStatus.VERIFIED) "打开文件" else "文件暂不可用",
                        Icons.Rounded.InsertDriveFile,
                        onClick = { showFiles = true },
                    )
                }
            }
        }
        if (stepEvents.isNotEmpty()) {
            item(key = "step_toggle") {
                ArrowPreference(
                    title = if (showSteps) "收起执行步骤" else "查看执行步骤 · ${stepEvents.size}",
                    onClick = { showSteps = !showSteps },
                )
            }
            if (showSteps) stepEvents.forEach { row ->
                item(key = "step:${row.event.id}") {
                    val event = row.event
                    val label = when (event.eventType) {
                        "STEP_STARTED" -> "开始"
                        "STEP_WAIT_SCHEDULED" -> "等待中"
                        "STEP_UNCONFIRMED" -> "结果待核对"
                        else -> if (row.success) "完成" else "未完成"
                    }
                    val title = row.title.takeIf(String::isNotBlank)
                        ?: history.recordedStepTitles[row.stepId]
                        ?: "步骤（历史名称未记录）"
                    Text(
                        "${automationTime(event.createdAt)} · $title · $label",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        style = MiuixTheme.textStyles.footnote1,
                    )
                }
            }
        }
        item(key = "event_toggle") {
            ArrowPreference(title = if (showDetails) "收起运行记录" else "查看运行记录", onClick = { showDetails = !showDetails })
        }
        if (showDetails) events.forEach { row ->
            item(key = "event:${row.event.id}") {
                val event = row.event
                val label = when (event.eventType) {
                    "STEP_STARTED" -> "步骤开始"
                    "STEP_FINISHED" -> "步骤结束"
                    "STEP_WAIT_SCHEDULED" -> "等待已排期"
                    "STEP_UNCONFIRMED" -> "步骤结果待核对"
                    "BRANCH" -> "条件分支"
                    "LOOP_FINISHED" -> "循环结束"
                    "STEP_RETRY" -> "安全重试"
                    "TRIGGER" -> "事件触发"
                    "WAITING_CONDITIONS" -> "等待设备条件"
                    "CLAIMED" -> "取得任务"
                    "REMOTE_POLL_CLAIMED" -> "核对远端任务"
                    "STARTED" -> "开始执行"
                    "CANCELED" -> "已取消"
                    "RETRY_QUEUED" -> "重试已排队"
                    "RETRY_EXHAUSTED_ATTENTION" -> "重试耗尽，后续计划保留"
                    "SCHEDULE_PAUSED_AFTER_RETRIES" -> "重试耗尽，任务已暂停"
                    "LEASE_EXPIRED_REQUEUED" -> "执行租约过期，重新排队"
                    "LEASE_EXPIRED_FAILED" -> "执行结果未确认，已停止"
                    "WORKFLOW_RESUMED_AFTER_LEASE_EXPIRY" -> "从持久断点恢复"
                    "WORKFLOW_STEP_UNCONFIRMED" -> "未确认步骤已阻止重放"
                    "WORKFLOW_DEFINITION_CHANGED" -> "任务定义已变化，旧断点已停止"
                    "A2A_WAITING_REMOTE" -> "等待远端任务"
                    "A2A_REMOTE_RESUMED_AFTER_LEASE_EXPIRY" -> "继续核对原远端任务"
                    "A2A_WAIT_EXPIRED" -> "远端等待到期，待核对"
                    "RUN_TIMEOUT" -> "运行超时"
                    "SUCCEEDED" -> "任务完成"
                    "FAILED" -> "任务失败"
                    else -> automationEventFallbackLabel(event.eventType)
                }
                AutomationMessage("${automationTime(event.createdAt)} · $label\n${row.title} ${row.code}")
            }
        }
    }
}

internal fun automationEventFallbackLabel(eventType: String): String = when (eventType) {
    "STEP_STARTED" -> "步骤开始"
    "STEP_FINISHED", "STEP_UNCONFIRMED" -> "步骤结束，结果待核对"
    "STEP_WAIT_SCHEDULED" -> "等待已排期"
    "BRANCH" -> "条件分支"
    "LOOP_FINISHED" -> "循环结束"
    "STEP_RETRY" -> "安全重试"
    "WAITING_CONDITIONS" -> "等待设备条件"
    "CLAIMED", "REMOTE_POLL_CLAIMED" -> "取得任务"
    "STARTED" -> "开始执行"
    "RETRY_EXHAUSTED_ATTENTION" -> "重试耗尽，后续计划保留"
    "WORKFLOW_RESUMED_AFTER_LEASE_EXPIRY" -> "从持久断点恢复"
    "WORKFLOW_STEP_UNCONFIRMED" -> "未确认步骤已阻止重放"
    "WORKFLOW_DEFINITION_CHANGED" -> "任务定义已变化，旧断点已停止"
    "LEASE_EXPIRED_FAILED" -> "执行结果未确认，已停止"
    "LEASE_EXPIRED_REQUEUED" -> "执行租约过期，重新排队"
    "A2A_WAIT_EXPIRED" -> "远端等待到期，待核对"
    "RUN_TIMEOUT" -> "运行超时"
    "SUCCEEDED" -> "任务完成"
    "FAILED" -> "任务失败"
    else -> eventType.takeIf(String::isNotBlank) ?: "任务状态更新"
}
