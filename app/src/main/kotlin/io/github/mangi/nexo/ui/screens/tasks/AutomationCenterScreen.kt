package io.github.mangi.nexo.ui.screens.tasks

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.tasks.AutomationTaskActions
import io.github.mangi.nexo.application.tasks.AutomationTaskReads
import io.github.mangi.nexo.fork.tasks.*
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.automation.AutomationOverviewCard
import io.github.zhh_lgtm.nexo.ui.automation.AutomationOverviewCardState
import io.github.zhh_lgtm.nexo.ui.automation.AutomationTaskCard
import io.github.zhh_lgtm.nexo.ui.automation.AutomationTaskCardState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class AutomationTriggerGroup(val label: String) {
    MANUAL("手动"),
    SCHEDULE("时间"),
    CONNECTION("连接"),
    DEVICE("设备"),
    LOCATION("位置"),
    FILE("文件"),
    TASK_CHAIN("任务链"),
}

internal fun automationTriggerGroup(type: AutomationTrigger): AutomationTriggerGroup = when (type) {
    AutomationTrigger.MANUAL -> AutomationTriggerGroup.MANUAL
    AutomationTrigger.CHARGING,
    AutomationTrigger.CHARGING_STOPPED,
    AutomationTrigger.NETWORK,
    AutomationTrigger.NETWORK_CONNECTED,
    AutomationTrigger.NETWORK_DISCONNECTED,
    AutomationTrigger.WIFI_CONNECTED,
    AutomationTrigger.WIFI_DISCONNECTED,
    AutomationTrigger.MOBILE_CONNECTED,
    AutomationTrigger.MOBILE_DISCONNECTED,
    AutomationTrigger.BLUETOOTH_CONNECTED,
    AutomationTrigger.BLUETOOTH_DISCONNECTED,
    AutomationTrigger.HEADSET_CONNECTED,
    AutomationTrigger.HEADSET_DISCONNECTED,
    AutomationTrigger.AIRPLANE_MODE_ON,
    AutomationTrigger.AIRPLANE_MODE_OFF,
    -> AutomationTriggerGroup.CONNECTION
    AutomationTrigger.UNLOCKED,
    AutomationTrigger.SCREEN_ON,
    AutomationTrigger.SCREEN_OFF,
    AutomationTrigger.BATTERY_ABOVE,
    AutomationTrigger.BATTERY_BELOW,
    AutomationTrigger.APP_START,
    AutomationTrigger.APP_OPENED,
    AutomationTrigger.BOOT,
    AutomationTrigger.STATE, AutomationTrigger.NOTIFICATION_RECEIVED, AutomationTrigger.HOOK_EVENT,
    -> AutomationTriggerGroup.DEVICE
    AutomationTrigger.LOCATION_ENTER, AutomationTrigger.LOCATION_EXIT -> AutomationTriggerGroup.LOCATION
    AutomationTrigger.FILE_CREATED, AutomationTrigger.FILE_CHANGED -> AutomationTriggerGroup.FILE
    AutomationTrigger.TASK_SUCCEEDED, AutomationTrigger.TASK_FAILED, AutomationTrigger.MEMORY_UPDATED -> AutomationTriggerGroup.TASK_CHAIN
}

private fun automationTriggerIcon(type: AutomationTrigger?): ImageVector = when (type) {
    AutomationTrigger.CHARGING, AutomationTrigger.CHARGING_STOPPED -> Icons.Rounded.BatteryChargingFull
    AutomationTrigger.NETWORK, AutomationTrigger.NETWORK_CONNECTED, AutomationTrigger.NETWORK_DISCONNECTED,
    AutomationTrigger.WIFI_CONNECTED, AutomationTrigger.WIFI_DISCONNECTED,
    AutomationTrigger.MOBILE_CONNECTED, AutomationTrigger.MOBILE_DISCONNECTED,
    -> Icons.Rounded.Wifi
    AutomationTrigger.BLUETOOTH_CONNECTED, AutomationTrigger.BLUETOOTH_DISCONNECTED -> Icons.Rounded.Bluetooth
    AutomationTrigger.HEADSET_CONNECTED, AutomationTrigger.HEADSET_DISCONNECTED -> Icons.Rounded.Headset
    AutomationTrigger.AIRPLANE_MODE_ON, AutomationTrigger.AIRPLANE_MODE_OFF -> Icons.Rounded.AirplanemodeActive
    AutomationTrigger.UNLOCKED -> Icons.Rounded.LockOpen
    AutomationTrigger.SCREEN_ON -> Icons.Rounded.LightMode
    AutomationTrigger.SCREEN_OFF -> Icons.Rounded.DarkMode
    AutomationTrigger.BATTERY_ABOVE, AutomationTrigger.BATTERY_BELOW -> Icons.Rounded.BatteryAlert
    AutomationTrigger.LOCATION_ENTER, AutomationTrigger.LOCATION_EXIT -> Icons.Rounded.LocationOn
    AutomationTrigger.APP_START, AutomationTrigger.APP_OPENED -> Icons.Rounded.Apps
    AutomationTrigger.BOOT -> Icons.Rounded.RestartAlt
    AutomationTrigger.FILE_CREATED, AutomationTrigger.FILE_CHANGED -> Icons.Rounded.Folder
    AutomationTrigger.TASK_SUCCEEDED, AutomationTrigger.TASK_FAILED, AutomationTrigger.MEMORY_UPDATED -> Icons.Rounded.AccountTree
    AutomationTrigger.STATE, AutomationTrigger.NOTIFICATION_RECEIVED, AutomationTrigger.HOOK_EVENT -> Icons.Rounded.Tune
    AutomationTrigger.MANUAL, null -> Icons.Rounded.PlayCircle
}

internal data class AutomationConversationDraft(
    val prompt: String,
    val memorySubject: String?,
    val omittedAttachments: Boolean,
    val meetingSource: MeetingTaskSource? = null,
) {
    companion object {
        fun fromMeeting(handoff: MeetingTaskHandoff) = AutomationConversationDraft(
            prompt = handoff.taskPrompt(),
            memorySubject = handoff.memorySubject,
            omittedAttachments = false,
            meetingSource = handoff.source,
        )
    }

    fun initialSpec() = AutomationSpec(memorySubject = memorySubject, meetingSource = meetingSource)
}

@Composable
internal fun AgentTaskCenterScreen(
    initialTaskId: String? = null,
    initialDraft: AutomationConversationDraft? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val reads = remember { AutomationTaskReads.center(context) }
    val definitions by reads.definitions.collectAsStateWithLifecycle(initialValue = emptyList())
    val runs by reads.recentRuns.collectAsStateWithLifecycle(initialValue = emptyList())
    val latestRuns by reads.latestRuns.collectAsStateWithLifecycle(initialValue = emptyList())
    val attentionRuns by reads.attentionRuns.collectAsStateWithLifecycle(initialValue = emptyList())
    val attention by reads.openAttention.collectAsStateWithLifecycle(initialValue = emptyList())
    val reviewRuns by reads.reviewRuns.collectAsStateWithLifecycle(initialValue = emptyList())
    val schedules by reads.schedules.collectAsStateWithLifecycle(initialValue = emptyList())
    val triggers by reads.triggers.collectAsStateWithLifecycle(initialValue = emptyList())

    var editing by remember { mutableStateOf<AgentTaskDefinitionEntity?>(null) }
    var creating by remember { mutableStateOf(initialDraft != null) }
    var showCreateChoice by remember { mutableStateOf(false) }
    var quickCreate by remember { mutableStateOf(initialDraft != null) }
    var conversationDraft by remember { mutableStateOf(initialDraft) }
    var consumedConversationDraft by remember { mutableStateOf(false) }
    var duplicate by remember { mutableStateOf(false) }
    var selectedAttention by remember { mutableStateOf<AgentTaskAttentionEntity?>(null) }
    var attentionInput by remember { mutableStateOf("") }
    var attentionBusy by remember { mutableStateOf(false) }
    var attentionError by remember { mutableStateOf<String?>(null) }
    var history by remember { mutableStateOf<AgentTaskRunEntity?>(null) }
    var pendingInitialTask by rememberSaveable(initialTaskId) { mutableStateOf(initialTaskId) }
    var message by remember { mutableStateOf("") }
    var monitor by remember { mutableStateOf(AutomationMonitorService.enabled(context)) }
    var maxConcurrentRuns by remember { mutableStateOf(AgentTaskSchedulerSettings.maxConcurrentRuns(context)) }
    var wakeupHealth by remember { mutableStateOf(TaskWakeupLadder.inspectHealth(context)) }
    val monitorRunning by AutomationMonitorService.running.collectAsStateWithLifecycle()

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                wakeupHealth = TaskWakeupLadder.inspectHealth(context)
                monitor = AutomationMonitorService.enabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun action(block: suspend () -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                message = e.message ?: "操作失败"
            }
        }
    }

    var category by rememberSaveable { mutableIntStateOf(0) }
    val taskListState = rememberLazyListState()
    val historyListState = rememberLazyListState()

    val enabledIds = remember(definitions) { definitions.filter { it.enabled }.mapTo(hashSetOf()) { it.id } }
    val hasActiveEventTask = remember(triggers, enabledIds) {
        triggers.any { it.enabled && it.definitionId in enabledIds }
    }

    LaunchedEffect(definitions, pendingInitialTask) {
        pendingInitialTask?.let { id ->
            definitions.firstOrNull { it.id == id }?.let { task ->
                editing = task
                pendingInitialTask = null
            }
        }
    }

    if (creating || editing != null) {
        EntryBackHandler {
            creating = false; editing = null; duplicate = false; quickCreate = false
            consumedConversationDraft = conversationDraft != null; conversationDraft = null
        }
        AutomationEditorScreen(
            initial = editing,
            duplicate = duplicate,
            quickCreate = quickCreate,
            conversationDraft = conversationDraft,
            onBack = {
                creating = false; editing = null; duplicate = false; quickCreate = false
                consumedConversationDraft = conversationDraft != null; conversationDraft = null
                monitor = AutomationMonitorService.enabled(context)
            },
        )
        return
    }
    if (consumedConversationDraft) {
        EntryBackHandler(onBack = onBack)
        LaunchedEffect(Unit) { onBack() }
        return
    }
    history?.let { run ->
        EntryBackHandler { history = null }
        AutomationHistoryScreen(run) { history = null }
        return
    }

    MiuixScaffoldPage(
        title = "自动任务",
        onBack = onBack,
        listState = if (category == 0) taskListState else historyListState,
        aboveContent = {
            NexoSettingsTabs(
                listOf(
                    stringResource(R.string.settings_tab_tasks),
                    stringResource(R.string.settings_tab_history),
                ),
                category,
                { category = it },
            )
        },
        actions = {
            NexoGlassIconButton(
                onClick = { showCreateChoice = true },
                size = 38.dp,
                modifier = Modifier.padding(end = 6.dp),
            ) {
                NexoSculptedIcon(
                    icon = Icons.Rounded.Add,
                    contentDescription = "创建自动任务",
                    tint = MiuixTheme.colorScheme.onSurface,
                    size = 20.dp,
                )
            }
        },
    ) {
        // Actionable top reliability banners ONLY when required permissions/monitors are missing.
        if (category == 0 && wakeupHealth.needsAttention) {
            item(key = "wakeup_health_banner") {
                AutomationWakeupHealthBanner(
                    health = wakeupHealth,
                    onRequestExactAlarm = { openExactAlarmSettings(context) },
                    onRequestBatteryWhitelist = { openBatteryWhitelistSettings(context) },
                )
            }
        }
        if (category == 0 && hasActiveEventTask && (!monitor || !monitorRunning)) {
            item(key = "event_monitor_banner") {
                AutomationEventMonitorBanner(
                    onEnable = {
                        runCatching { AutomationMonitorService.setEnabled(context, true) }
                            .onSuccess {
                                monitor = true
                                message = ""
                            }
                            .onFailure { err ->
                                message = err.message ?: "请先开启通知权限以启用实时事件监听"
                                if (!wakeupHealth.notificationsEnabled) openNotificationSettings(context)
                            }
                    },
                )
            }
        }

        item(key = "automation_overview") {
            AutomationOverviewCard(
                state = AutomationOverviewCardState(
                    enabledCount = definitions.count { it.enabled },
                    totalCount = definitions.size,
                    recentRuns = runs.size,
                    monitor = monitor,
                    monitorRunning = monitorRunning,
                    maxConcurrentRuns = maxConcurrentRuns,
                    concurrentRunRange = 1..AgentTaskSchedulerSettings.MAX_CONCURRENT_RUNS,
                ),
                chrome = AppAutomationCardChrome,
                onMonitorChange = { value ->
                    runCatching { AutomationMonitorService.setEnabled(context, value) }
                        .onSuccess { monitor = value }
                        .onFailure { message = it.message ?: "启动监听失败" }
                },
                onMaxConcurrentRunsChange = { value ->
                    maxConcurrentRuns = AgentTaskSchedulerSettings.setMaxConcurrentRuns(context, value)
                },
            )
        }
        if (message.isNotBlank()) item { AutomationMessage(message) }

        if (category == 0 && (attention.isNotEmpty() || reviewRuns.isNotEmpty())) {
            item(key = "attention_title") { SmallTitle("需要你处理 · ${attention.size + reviewRuns.size}") }
            attention.forEach { pending ->
                item(key = "attention:${pending.id}") {
                    val taskTitle = attentionRuns.firstOrNull { it.id == pending.runId }?.let { run ->
                        definitions.firstOrNull { it.id == run.definitionId }?.title
                    }
                    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    taskTitle ?: "自动任务",
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    pending.title,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = StatusWarning,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(text = "处理", onClick = { selectedAttention = pending; attentionInput = ""; attentionError = null })
                        }
                    }
                }
            }
            reviewRuns.forEach { run ->
                item(key = "review:${run.id}") {
                    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(definitions.firstOrNull { it.id == run.definitionId }?.title ?: "自动任务", style = MiuixTheme.textStyles.body1)
                            Text("远端结果待核对", color = StatusWarning)
                            run.errorMessage?.let { Text(it, style = MiuixTheme.textStyles.footnote1) }
                            TextButton(text = "查看并处理", onClick = { history = run })
                        }
                    }
                }
            }
        }

        if (category == 0) item { SmallTitle("我的任务 · ${definitions.size}", modifier = Modifier.padding(start = 4.dp, bottom = 2.dp)) }
        if (category == 0 && definitions.isEmpty()) item {
            ListEmptyState(title = "创建第一个自动任务", summary = "时间、事件与多步骤流程", icon = Icons.Rounded.AccountTree)
        }
        if (category == 0) definitions.forEach { definition ->
            item(key = definition.id) {
                val taskTriggers = triggers.filter { it.definitionId == definition.id && it.enabled }
                val trigger = taskTriggers.firstOrNull()
                val schedule = schedules.firstOrNull { it.definitionId == definition.id }
                val spec = runCatching { AutomationSpec.parse(definition.policyJson) }.getOrNull()
                val parsedTrigger = trigger?.type?.let { runCatching { AutomationTrigger.valueOf(it) }.getOrNull() }
                val taskIcon = if (schedule != null) Icons.Rounded.Schedule else automationTriggerIcon(parsedTrigger)
                val latestRun = latestRuns.firstOrNull { it.definitionId == definition.id }
                val needsAttention = attentionRuns.any { it.definitionId == definition.id } ||
                    reviewRuns.any { it.definitionId == definition.id }
                AutomationTaskCard(
                    state = AutomationTaskCardState(
                        title = definition.title,
                        enabled = definition.enabled,
                        triggerLabel = (listOfNotNull(schedule?.let { scheduleLabel(it.kind) }) + taskTriggers.map {
                            runCatching { AutomationTrigger.valueOf(it.type).label }.getOrDefault("事件")
                        }).joinToString(" ＋ ").ifBlank { "手动" },
                        stepCount = spec?.steps?.size ?: 0,
                        prompt = definition.promptTemplate,
                        detail = trigger?.detail?.takeIf(String::isNotBlank),
                        nextRunTime = schedule?.takeIf { definition.enabled && !it.paused }?.nextRunAt?.let(::automationTime),
                        latestRunSummary = latestRun?.let { "${taskStateLabel(it.state)} · ${automationTime(it.createdAt)}" },
                        needsAttention = needsAttention,
                        icon = taskIcon,
                    ),
                    attentionColor = StatusWarning,
                    chrome = AppAutomationCardChrome,
                    onOpen = { editing = definition },
                    onOpenRun = { latestRun?.let { history = it } },
                    onToggle = {
                        val nextEnabled = !definition.enabled
                        action {
                            AutomationTaskActions.setEnabled(context, definition.id, nextEnabled)
                            if (nextEnabled && taskTriggers.isNotEmpty()) {
                                val started = AutomationMonitorService.ensureEnabledForEventTriggers(context)
                                withContext(Dispatchers.Main) { monitor = AutomationMonitorService.enabled(context) || started }
                            }
                        }
                    },
                    onRun = { action { AutomationTaskActions.runNow(context, definition.id) } },
                    onDuplicate = { duplicate = true; editing = definition },
                )
            }
        }

        if (category == 1) item { SmallTitle("最近运行 · ${runs.size}", modifier = Modifier.padding(start = 4.dp, bottom = 2.dp)) }
        if (category == 1 && runs.isEmpty()) item {
            ListEmptyState(title = "暂无运行记录", summary = "自动任务触发或手动执行后会在此显示状态与耗时", icon = Icons.Rounded.History)
        }
        if (category == 1 && runs.isNotEmpty()) {
            val recentList = runs.take(40)
            recentList.forEachIndexed { index, run ->
                item(key = run.id) {
                    NexoPreferenceGroupItem(isFirst = index == 0, isLast = index == recentList.lastIndex) {
                        DetailListRow(
                            title = definitions.firstOrNull { it.id == run.definitionId }?.title ?: "任务记录",
                            subtitle = "${taskStateLabel(run.state)} · ${automationRunTimeSummary(run)}",
                            icon = Icons.Rounded.History,
                            tone = NexoIconTone.AUTOMATION,
                            preview = run.errorMessage,
                            onClick = { history = run },
                        )
                    }
                }
            }
        }
    }

    if (showCreateChoice) {
        WindowDialog(show = true, title = "创建自动任务", onDismissRequest = { showCreateChoice = false }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ArrowPreference(title = "快速创建", summary = "填写任务内容和执行时间", onClick = {
                    showCreateChoice = false; duplicate = false; quickCreate = true; creating = true
                })
                ArrowPreference(title = "完整配置", summary = "事件触发、多步骤与工具设置", onClick = {
                    showCreateChoice = false; duplicate = false; quickCreate = false; creating = true
                })
                TextButton(text = stringResource(R.string.action_cancel), onClick = { showCreateChoice = false })
            }
        }
    }

    selectedAttention?.let { pending ->
        WindowDialog(show = true, title = pending.title, onDismissRequest = { if (!attentionBusy) selectedAttention = null }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(pending.body, style = MiuixTheme.textStyles.body2)
                attentionError?.let { Text(it, color = MiuixTheme.colorScheme.error) }
                when (pending.kind) {
                    AgentTaskAttentionKind.MISSED_RUN_DECISION -> {
                        Text("补跑会进入执行队列；跳过只关闭本次提醒。", style = MiuixTheme.textStyles.footnote1)
                        MiuixDialogActions(
                            confirmText = "现在补跑",
                            cancelText = "跳过",
                            confirmEnabled = !attentionBusy,
                            onCancel = {
                                if (!attentionBusy) {
                                    attentionBusy = true
                                    scope.launch {
                                        try {
                                            if (AutomationTaskActions.cancelRun(context, pending.runId)) selectedAttention = null
                                            else attentionError = "任务状态已变化，请返回后重试。"
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            attentionError = "无法处理，请重试。"
                                        } finally {
                                            attentionBusy = false
                                        }
                                    }
                                }
                            },
                            onConfirm = {
                                if (!attentionBusy) {
                                    attentionBusy = true
                                    scope.launch {
                                        try {
                                            if (AutomationTaskActions.queueMissedRun(context, pending.runId)) selectedAttention = null
                                            else attentionError = "任务状态已变化，请返回后重试。"
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            attentionError = "无法处理，请重试。"
                                        } finally {
                                            attentionBusy = false
                                        }
                                    }
                                }
                            },
                        )
                    }
                    AgentTaskAttentionKind.RETRY_REQUIRED -> {
                        val defId = attentionRuns.firstOrNull { it.id == pending.runId }?.definitionId
                        MiuixDialogActions(
                            confirmText = "立即重试",
                            cancelText = "知道了",
                            confirmEnabled = !attentionBusy && defId != null,
                            onCancel = {
                                if (!attentionBusy) {
                                    attentionBusy = true
                                    scope.launch {
                                        try {
                                            AutomationTaskActions.cancelRun(context, pending.runId)
                                            selectedAttention = null
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            attentionError = "无法关闭提醒，请重试。"
                                        } finally {
                                            attentionBusy = false
                                        }
                                    }
                                }
                            },
                            onConfirm = {
                                if (!attentionBusy && defId != null) {
                                    attentionBusy = true
                                    scope.launch {
                                        try {
                                            AutomationTaskActions.cancelRun(context, pending.runId)
                                            AutomationTaskActions.runNow(context, defId)
                                            selectedAttention = null
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (e: Exception) {
                                            attentionError = e.message ?: "无法重新运行，请稍后重试。"
                                        } finally {
                                            attentionBusy = false
                                        }
                                    }
                                }
                            },
                        )
                    }
                    else -> {
                        TextField(
                            value = attentionInput,
                            onValueChange = { attentionInput = it },
                            label = if (pending.kind == AgentTaskAttentionKind.AUTH_REQUIRED) "授权完成后说明如何继续" else "补充输入",
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        MiuixDialogActions(
                            confirmText = "继续执行",
                            confirmEnabled = attentionInput.isNotBlank() && !attentionBusy,
                            onCancel = { selectedAttention = null },
                            onConfirm = {
                                if (AutomationTaskActions.resumeWaiting(context, pending.runId, attentionInput)) {
                                    selectedAttention = null
                                    android.widget.Toast.makeText(context, "已提交继续执行，请在运行详情查看状态。", android.widget.Toast.LENGTH_SHORT).show()
                                } else {
                                    attentionError = "任务正在处理或输入为空，请稍后重试。"
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AutomationWakeupHealthBanner(
    health: AutomationWakeupHealth,
    onRequestExactAlarm: () -> Unit,
    onRequestBatteryWhitelist: () -> Unit,
) {
    val summary = buildList {
        if (health.missingExactAlarm) add("精准闹钟权限未开启，定时可能延迟")
        if (health.missingBatteryWhitelist) add("未加入电池白名单，熄屏可能被系统休眠")
    }.joinToString("；")
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = StatusWarning, modifier = Modifier.size(18.dp))
                Text(
                    text = "定时准点保障未就绪",
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    color = StatusWarning,
                )
            }
            Text(
                text = summary,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            val actions = buildList {
                if (health.missingExactAlarm) {
                    add(NexoDialogActionSpec("授予精准闹钟", onClick = onRequestExactAlarm, primary = true))
                }
                if (health.missingBatteryWhitelist) {
                    add(NexoDialogActionSpec("关闭电池优化", onClick = onRequestBatteryWhitelist, primary = !health.missingExactAlarm))
                }
            }
            NexoEqualButtonRow(actions = actions, buttonHeight = 38.dp, spacing = 8.dp)
        }
    }
}

@Composable
private fun AutomationEventMonitorBanner(onEnable: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp), onClick = onEnable) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Rounded.Bolt, contentDescription = null, tint = StatusWarning, modifier = Modifier.size(19.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "实时事件触发未开启 · 点击开启",
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    color = StatusWarning,
                )
                Text(
                    text = "已启用事件触发任务，开启监听后充电、网络、解锁、蓝牙与目录变化可即时触发",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            NexoCompactAction(text = "开启", selected = true, onClick = onEnable)
        }
    }
}

private fun openExactAlarmSettings(context: Context) {
    val pkgUri = Uri.parse("package:${context.packageName}")
    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

private fun openBatteryWhitelistSettings(context: Context) {
    val pkgUri = Uri.parse("package:${context.packageName}")
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(direct) }.onFailure {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
