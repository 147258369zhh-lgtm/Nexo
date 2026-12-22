package io.github.mangi.nexo.ui.screens.tasks

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.tasks.AutomationSetupChecks
import io.github.mangi.nexo.application.tasks.AutomationTaskActions
import io.github.mangi.nexo.application.tasks.AutomationTaskReads
import io.github.mangi.nexo.fork.tasks.*
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorBasicsState
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorHeaderState
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorMemoryOption
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorMemoryState
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorPreviewState
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorQuickScheduleState
import io.github.zhh_lgtm.nexo.ui.automation.AutomationEditorSetupCheckState
import io.github.zhh_lgtm.nexo.ui.automation.automationEditorBasicsItems
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AutomationEditorScreen(
    initial: AgentTaskDefinitionEntity?,
    duplicate: Boolean = false,
    quickCreate: Boolean = false,
    conversationDraft: AutomationConversationDraft? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf(initial?.title.orEmpty() + if (duplicate) " 副本" else "") }
    var prompt by remember { mutableStateOf(initial?.promptTemplate ?: conversationDraft?.prompt.orEmpty()) }
    var spec by remember {
        mutableStateOf(
            runCatching { AutomationSpec.parse(initial?.policyJson ?: "{}") }
                .getOrDefault(AutomationSpec())
                .let { if (initial == null) it.copy(memorySubject = conversationDraft?.memorySubject) else it },
        )
    }
    var timed by remember { mutableStateOf(initial == null && conversationDraft == null) }
    var scheduleKind by remember { mutableStateOf(AgentScheduleKind.DAILY) }
    var hour by remember { mutableIntStateOf(8) }
    var minute by remember { mutableIntStateOf(0) }
    var interval by remember { mutableIntStateOf(60) }
    var monthDay by remember { mutableIntStateOf(1) }
    var weekdays by remember { mutableIntStateOf(1) }
    var dayInterval by remember { mutableIntStateOf(1) }
    var dayAnchor by remember { mutableStateOf(LocalDate.now().toString()) }
    var dateMode by remember { mutableIntStateOf(0) }
    var dateFilter by remember { mutableIntStateOf(0) }
    var markedDates by remember { mutableStateOf("") }
    var excludedDates by remember { mutableStateOf("") }
    var holidayDates by remember { mutableStateOf("") }
    var makeupDates by remember { mutableStateOf("") }
    var missedPolicy by remember { mutableStateOf(MissedRunPolicy.RUN_ONCE) }
    var date by remember { mutableStateOf(LocalDate.now().plusDays(1).toString()) }
    var selectedEvents by remember { mutableStateOf(emptyMap<AutomationTrigger, AutomationTriggerEntity>()) }
    var trigger by remember { mutableStateOf(AutomationTrigger.MANUAL) }
    var locationRule by remember { mutableIntStateOf(if (spec.condition.location == null) 0 else if (spec.condition.outsideLocation) 2 else 1) }
    var areaLat by remember { mutableStateOf(spec.condition.location?.latitude?.toString().orEmpty()) }
    var areaLon by remember { mutableStateOf(spec.condition.location?.longitude?.toString().orEmpty()) }
    var areaRadius by remember { mutableIntStateOf(spec.condition.location?.radiusMeters ?: 300) }
    var triggerGroup by remember { mutableStateOf(AutomationTriggerGroup.MANUAL) }
    var source by remember { mutableStateOf("") }
    var extension by remember { mutableStateOf("xlsx") }
    var dependencySourceIds by remember { mutableStateOf(emptyList<String>()) }
    var dependencyMode by remember { mutableStateOf(TaskDependencyConfig.Mode.ALL) }
    var batteryThreshold by remember { mutableIntStateOf(20) }
    var locationLatitude by remember { mutableStateOf("") }
    var locationLongitude by remember { mutableStateOf("") }
    var locationRadius by remember { mutableIntStateOf(300) }
    var cooldown by remember { mutableIntStateOf(900) }
    var installedApps by remember { mutableStateOf(emptyList<AutomationAppOption>()) }
    var usageAccess by remember { mutableStateOf(AutomationTriggers.hasUsageAccess(context)) }
    var locationGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED,
        )
    }
    var backgroundLocationGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED,
        )
    }
    var definitions by remember { mutableStateOf(emptyList<AgentTaskDefinitionEntity>()) }
    var editorReady by remember(initial?.id) { mutableStateOf(initial == null) }
    val memoryTargets by produceState(emptyList<AutomationTaskReads.MemoryOption>(), context) {
        value = try {
            AutomationTaskReads.memoryOptions(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }
    var stepEdit by remember { mutableStateOf<WorkflowStep?>(null) }
    var message by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var checkingSetup by remember { mutableStateOf(false) }
    var setupResult by remember { mutableStateOf<String?>(null) }
    var setupCheckVersion by remember { mutableIntStateOf(0) }
    var quickMode by rememberSaveable { mutableStateOf(quickCreate && initial == null) }
    var deleteConfirm by remember { mutableStateOf(false) }
    val actual = initial?.takeUnless { duplicate }

    fun triggerDraft() = AutomationTriggerEditorDraft.Draft(
        trigger = trigger,
        group = triggerGroup,
        source = source,
        extension = extension,
        cooldown = cooldown,
        dependencySourceIds = dependencySourceIds,
        dependencyMode = dependencyMode,
        batteryThreshold = batteryThreshold,
        locationLatitude = locationLatitude,
        locationLongitude = locationLongitude,
        locationRadius = locationRadius,
    )

    fun applyTriggerDraft(draft: AutomationTriggerEditorDraft.Draft) {
        trigger = draft.trigger
        triggerGroup = draft.group
        source = draft.source
        extension = draft.extension
        cooldown = draft.cooldown
        dependencySourceIds = draft.dependencySourceIds
        dependencyMode = draft.dependencyMode
        batteryThreshold = draft.batteryThreshold
        locationLatitude = draft.locationLatitude
        locationLongitude = draft.locationLongitude
        locationRadius = draft.locationRadius
    }

    fun readEvent(next: AutomationTrigger, event: AutomationTriggerEntity?) {
        applyTriggerDraft(AutomationTriggerEditorDraft.restore(next, event))
    }

    fun configuredEvent(): AutomationTriggerEntity {
        val eventSource = when (trigger) {
            AutomationTrigger.BATTERY_ABOVE, AutomationTrigger.BATTERY_BELOW -> batteryThreshold.toString()
            AutomationTrigger.TASK_SUCCEEDED, AutomationTrigger.TASK_FAILED ->
                TaskDependencyConfig(dependencySourceIds, dependencyMode).encode()
            AutomationTrigger.LOCATION_ENTER, AutomationTrigger.LOCATION_EXIT ->
                LocationAutomationConfig(
                    locationLatitude.trim().toDoubleOrNull() ?: error("请输入有效纬度"),
                    locationLongitude.trim().toDoubleOrNull() ?: error("请输入有效经度"),
                    locationRadius,
                ).encode()
            else -> source
        }
        AutomationTriggerConfig.validate(trigger, eventSource)
        if (trigger in setOf(AutomationTrigger.FILE_CREATED, AutomationTrigger.FILE_CHANGED)) {
            require(source.isNotBlank()) { "请选择监控目录" }
        }
        if (trigger == AutomationTrigger.APP_OPENED) {
            require(AutomationTriggers.hasUsageAccess(context)) { "请先授予使用情况访问权限" }
        }
        return AutomationTriggerEntity("", "", trigger.name, eventSource, extension, cooldown)
    }

    fun editEvent(next: AutomationTrigger) {
        if (next == trigger) return
        AutomationTriggerEditorDraft.switch(triggerDraft(), next, selectedEvents, ::configuredEvent)
            .onSuccess { switched ->
                selectedEvents = switched.selected
                applyTriggerDraft(switched.draft)
            }
            .onFailure { message = it.message ?: "当前事件条件填写不完整" }
    }

    LaunchedEffect(
        title, prompt, spec, timed, scheduleKind, hour, minute, interval, monthDay, weekdays, date,
        trigger, source, selectedEvents, dayInterval, dayAnchor, dateMode, dateFilter, markedDates,
        excludedDates, holidayDates, makeupDates, locationRule, areaLat, areaLon, areaRadius,
    ) {
        setupCheckVersion++
        setupResult = null
    }

    LaunchedEffect(initial?.id) {
        try {
            withContext(Dispatchers.IO) {
                val editor = AutomationTaskReads.editor(context, initial?.id, actual?.id)
                definitions = editor.definitions
                val schedule = editor.schedule
                val events = editor.events
                if (schedule != null) {
                    timed = true
                    scheduleKind = schedule.kind
                    hour = schedule.localHour ?: 8
                    minute = schedule.localMinute ?: 0
                    interval = (schedule.intervalMinutes ?: 60).toInt()
                    monthDay = schedule.monthDay ?: 1
                    if (schedule.kind == AgentScheduleKind.ONCE) {
                        date = Instant.ofEpochMilli(schedule.startAt).atZone(ZoneId.of(schedule.timeZoneId)).toLocalDate().toString()
                    }
                    weekdays = schedule.weekdaysMask ?: 1
                    missedPolicy = schedule.missedRunPolicy
                    val calendar = schedule.toRule().calendar
                    dateMode = when {
                        calendar.explicitDates.isNotEmpty() -> 2
                        calendar.intervalDays != null -> 1
                        else -> 0
                    }
                    dayInterval = calendar.intervalDays ?: 1
                    dayAnchor = calendar.anchorDate?.toString() ?: LocalDate.now().toString()
                    dateFilter = calendar.dayType.ordinal
                    markedDates = calendar.explicitDates.sorted().joinToString(", ")
                    excludedDates = calendar.excludedDates.sorted().joinToString(", ")
                    holidayDates = calendar.holidayDates.sorted().joinToString(", ")
                    makeupDates = calendar.workdayDates.sorted().joinToString(", ")
                } else if (initial != null) {
                    timed = false
                }
                selectedEvents = events.associateBy { AutomationTrigger.valueOf(it.type) }
                events.firstOrNull()?.let { readEvent(AutomationTrigger.valueOf(it.type), it) }
            }
            editorReady = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "无法读取任务设置，请返回重试。"
        }
    }

    val bluetoothPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) message = "未授予附近设备权限，蓝牙触发暂不可用"
    }
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        locationGranted = grants.values.any { it }
        if (grants.values.none { it }) message = "未授予位置权限，位置触发暂不可用"
    }
    val backgroundLocationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        backgroundLocationGranted = granted
        if (!granted) message = "未授予始终允许定位，锁屏后位置触发可能暂停"
    }
    val usageAccessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        usageAccess = AutomationTriggers.hasUsageAccess(context)
    }

    LaunchedEffect(trigger, locationRule) {
        if (trigger == AutomationTrigger.APP_OPENED) {
            installedApps = withContext(Dispatchers.IO) { AutomationAppCatalog.launchableApps(context) }
            usageAccess = AutomationTriggers.hasUsageAccess(context)
        }
        if (trigger in setOf(AutomationTrigger.BLUETOOTH_CONNECTED, AutomationTrigger.BLUETOOTH_DISCONNECTED) &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            bluetoothPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT)
        }
        if ((trigger in setOf(AutomationTrigger.LOCATION_ENTER, AutomationTrigger.LOCATION_EXIT) || locationRule != 0) &&
            !locationGranted
        ) {
            locationPermission.launch(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.ACCESS_FINE_LOCATION))
        }
        backgroundLocationGranted = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            source = uri.toString()
        }.onFailure { message = "目录授权失败：${it.javaClass.simpleName}" }
    }

    val selectedStep = stepEdit
    if (selectedStep != null) {
        EntryBackHandler { stepEdit = null }
        WorkflowStepEditor(selectedStep, onBack = { stepEdit = null }, onSave = { step ->
            val index = spec.steps.indexOfFirst { it.id == step.id }
            spec = spec.copy(steps = if (index < 0) spec.steps + step else spec.steps.toMutableList().also { it[index] = step })
            stepEdit = null
        })
        return
    }

    fun parseDates(raw: String): Set<LocalDate> = raw.split(Regex("[,，;；\\s]+")).filter(String::isNotBlank)
        .mapTo(linkedSetOf()) { LocalDate.parse(it) }

    fun scheduleRule(now: Long): AgentScheduleRule {
        if (scheduleKind == AgentScheduleKind.WEEKLY) require(weekdays != 0) { "每周任务至少选择一个执行日" }
        return AgentScheduleRule(
            scheduleKind,
            startAt = if (scheduleKind == AgentScheduleKind.ONCE) LocalDate.parse(date)
                .atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                .also { require(it > now) { "请选择未来的执行时间" } } else now,
            intervalMinutes = if (scheduleKind == AgentScheduleKind.INTERVAL) interval.toLong()
                .also { require(it >= 15) { "间隔至少 15 分钟" } } else null,
            localHour = hour, localMinute = minute, weekdaysMask = weekdays,
            timeZoneId = ZoneId.systemDefault().id, monthDay = monthDay,
            calendar = if (scheduleKind == AgentScheduleKind.DAILY) AgentScheduleCalendar(
                intervalDays = dayInterval.takeIf { dateMode == 1 },
                anchorDate = if (dateMode == 1) LocalDate.parse(dayAnchor) else null,
                explicitDates = if (dateMode == 2) parseDates(markedDates).also { require(it.isNotEmpty()) { "至少填写一个执行日" } } else emptySet(),
                excludedDates = parseDates(excludedDates),
                dayType = AgentScheduleDayType.entries[dateFilter],
                workdayDates = if (dateFilter != 0) parseDates(makeupDates) else emptySet(),
                holidayDates = if (dateFilter != 0) parseDates(holidayDates) else emptySet(),
            ) else AgentScheduleCalendar(),
        )
    }

    fun save() {
        if (saving) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    val rule = if (timed) scheduleRule(now) else null
                    val condition = spec.condition.copy(
                        any = false,
                        location = if (locationRule == 0) null else LocationAutomationConfig(
                            areaLat.trim().toDoubleOrNull() ?: error("请输入区域纬度"),
                            areaLon.trim().toDoubleOrNull() ?: error("请输入区域经度"),
                            areaRadius,
                        ),
                        outsideLocation = locationRule == 2,
                    )
                    val chosen = AutomationTriggerEditorDraft.mergeForSave(triggerDraft(), selectedEvents, ::configuredEvent)
                    val events = if (chosen.isEmpty() && rule == null && condition != AutomationCondition()) {
                        listOf(AutomationTriggerEntity("", "", AutomationTrigger.STATE.name))
                    } else chosen
                    AutomationTaskActions.save(
                        context, actual, title, prompt, spec.copy(condition = condition),
                        events.firstOrNull(), rule, initial?.runKind ?: AgentTaskRunKind.CHAT,
                        initial?.targetId ?: "default", missedPolicy, events.drop(1),
                    )
                    if (events.isNotEmpty()) {
                        AutomationMonitorService.ensureEnabledForEventTriggers(context)
                    }
                }
                onBack()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                message = e.message ?: "保存失败"
            } finally {
                saving = false
            }
        }
    }

    fun checkCurrentSetup() {
        checkingSetup = true
        setupResult = null
        val checkVersion = setupCheckVersion
        val currentTitle = title
        val currentPrompt = prompt
        val currentSpec = spec
        val currentTarget = initial?.targetId ?: "default"
        val currentKind = initial?.runKind ?: AgentTaskRunKind.CHAT
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val issues = AutomationSetupChecks.inspect(
                        context, currentTitle, currentPrompt, currentSpec, currentKind, currentTarget,
                    ) { subject -> memoryTargets.any { "${it.type}:${it.id}" == subject } }
                    if (issues.isEmpty()) "基础配置已检查；实际连接、任务条件和授权以运行时为准。"
                    else issues.joinToString("；") { issue ->
                        when (issue) {
                            AutomationSetupChecks.Issue.MissingInput -> "请填写任务名称与目标"
                            is AutomationSetupChecks.Issue.Model -> "请检查 ${issue.target} 的模型与登录配置"
                            AutomationSetupChecks.Issue.RemoteAgent -> "远端 Agent 不存在或已停用"
                            AutomationSetupChecks.Issue.Room -> "会议室不可用"
                            AutomationSetupChecks.Issue.Memory -> "记忆来源不可用，请重新选择"
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                "检查暂不可用，请稍后重试。"
            }
            if (checkVersion == setupCheckVersion) setupResult = result
            checkingSetup = false
        }
    }

    var editorCategory by rememberSaveable(actual?.id) { mutableIntStateOf(0) }
    val basicsScroll = rememberLazyListState()
    val triggersScroll = rememberLazyListState()
    val stepsScroll = rememberLazyListState()
    val toolsScroll = rememberLazyListState()

    MiuixScaffoldPage(
        title = if (actual == null) "创建自动任务" else "编辑自动任务",
        onBack = onBack,
        listState = listOf(basicsScroll, triggersScroll, stepsScroll, toolsScroll)[editorCategory],
        aboveContent = {
            Column {
                if (!quickMode) {
                    NexoSettingsTabs(
                        listOf(
                            stringResource(R.string.settings_tab_basics),
                            stringResource(R.string.settings_tab_triggers),
                            stringResource(R.string.settings_tab_steps),
                            stringResource(R.string.settings_tab_tools),
                        ),
                        editorCategory,
                        { editorCategory = it },
                    )
                }
                if (message.isNotBlank()) AutomationMessage(message)
            }
        },
        actions = {
            if (actual != null) {
                AutomationCompactIconButton(
                    icon = Icons.Rounded.DeleteOutline,
                    description = "删除任务",
                    enabled = !saving,
                    onClick = { deleteConfirm = true },
                    danger = true,
                )
            }
            NexoCompactAction(
                text = if (saving) "保存中" else "保存",
                icon = Icons.Rounded.Check,
                selected = true,
                enabled = !saving && editorReady,
                onClick = ::save,
                modifier = Modifier.padding(end = 8.dp),
            )
        },
        overlay = {
            WindowDialog(
                show = deleteConfirm,
                title = "删除自动任务",
                summary = "“${title.ifBlank { "未命名任务" }}”及运行记录将被删除，此操作无法撤销。",
                onDismissRequest = { deleteConfirm = false },
            ) {
                MiuixDialogActions(confirmText = "删除", destructive = true, onCancel = { deleteConfirm = false }, onConfirm = {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { AutomationTaskActions.delete(context, actual!!.id) }
                            onBack()
                        } catch (e: Exception) {
                            deleteConfirm = false
                            message = e.message ?: "删除失败"
                        }
                    }
                })
            }
        },
    ) {
        if (editorCategory == 0) automationEditorBasicsItems(
            quickMode = quickMode,
            chrome = AppAutomationEditorChrome,
            header = {
                AutomationEditorHeaderState(
                    title = title.ifBlank { if (actual == null) "新的自动任务" else "自动任务" },
                    timed = timed,
                    stepCount = spec.steps.size,
                )
            },
            basics = {
                AutomationEditorBasicsState(
                    title = title,
                    prompt = prompt,
                    memory = if (initial?.runKind in setOf(AgentTaskRunKind.MEETING, AgentTaskRunKind.A2A)) null else
                        AutomationEditorMemoryState(
                            options = memoryTargets.map { subject ->
                                AutomationEditorMemoryOption(
                                    key = "${subject.type}:${subject.id}",
                                    label = "${if (subject.type == "meeting") "会议室" else "会话"} · ${subject.title}",
                                )
                            },
                            selectedKey = spec.memorySubject,
                        ),
                    fromConversation = conversationDraft != null,
                    omittedAttachments = conversationDraft?.omittedAttachments == true,
                )
            },
            quickSchedule = { AutomationEditorQuickScheduleState(timed, hour, minute) },
            preview = {
                val now = System.currentTimeMillis()
                val preview = if (timed) runCatching {
                    val rule = scheduleRule(now)
                    val times = mutableListOf<Long>()
                    var cursor = maxOf(now - 1, rule.startAt - 1)
                    repeat(3) {
                        val next = TaskScheduleCalculator.nextOccurrence(rule, cursor)
                        if (next != null) {
                            times += next
                            cursor = next
                        }
                    }
                    times
                } else null
                val whenText = when {
                    !timed && selectedEvents.isNotEmpty() -> selectedEvents.keys.joinToString(" ＋ ") { it.label }
                    !timed && (spec.condition != AutomationCondition() || locationRule != 0) -> "全部状态条件满足时触发"
                    !timed -> "手动运行"
                    preview?.isFailure == true -> "执行时间尚未设置完整"
                    selectedEvents.isNotEmpty() -> "时间 ＋ ${selectedEvents.keys.joinToString(" ＋ ") { it.label }}"
                    else -> "按${scheduleLabel(scheduleKind)}计划运行"
                }
                AutomationEditorPreviewState(
                    whenText, title, prompt, spec.steps.size,
                    preview?.getOrNull()?.takeIf { it.isNotEmpty() }?.joinToString("、") { automationTime(it) },
                )
            },
            setupCheck = { AutomationEditorSetupCheckState(checkingSetup, editorReady, setupResult) },
            attentionColor = StatusWarning,
            onTitleChange = { title = it },
            onPromptChange = { prompt = it },
            onMemoryChange = { spec = spec.copy(projectId = null, memorySubject = it) },
            onTimedChange = { timed = it },
            onTimeChange = { h, m -> hour = h; minute = m },
            onMoreSettings = { quickMode = false },
            onCheckSetup = ::checkCurrentSetup,
        )
        if (editorCategory == 0) item(key = "editor_delivery_settings") {
            AutomationSectionCard("结果与通知", Icons.Rounded.Notifications) {
                val pureAi = spec.steps.isEmpty()
                val deliverySummary = if (pureAi) {
                    "任务完成后是否通知以及何时通知；旧任务默认每次都通知。"
                } else {
                    "仅对纯 AI 任务（无工作流步骤）生效；当前任务包含工作流步骤，通知由步骤中的通知动作决定。"
                }
                NexoSettingsDropdownPreference(
                    items = AutomationDeliveryMode.entries.map { it.label },
                    selectedIndex = AutomationDeliveryMode.entries.indexOf(spec.deliveryMode).coerceAtLeast(0),
                    title = "通知方式",
                    summary = deliverySummary,
                    onSelectedIndexChange = { index ->
                        AutomationDeliveryMode.entries.getOrNull(index)?.let { spec = spec.copy(deliveryMode = it) }
                    },
                )
                NexoSettingsDropdownPreference(
                    items = AutomationSessionMode.entries.map { it.label },
                    selectedIndex = AutomationSessionMode.entries.indexOf(spec.sessionMode).coerceAtLeast(0),
                    title = "结果保存位置",
                    summary = if (pureAi) {
                        "独立归档不会打断当前对话；专属对话会把该任务的历次结果汇总到同一个对话中。"
                    } else {
                        "仅对纯 AI 任务（无工作流步骤）生效。"
                    },
                    onSelectedIndexChange = { index ->
                        AutomationSessionMode.entries.getOrNull(index)?.let { spec = spec.copy(sessionMode = it) }
                    },
                )
            }
        }
        if (editorCategory == 0) item(key = "editor_quiet_progress") {
            AutomationSectionCard("运行提示", Icons.Rounded.Schedule) {
                SwitchPreference(
                    title = "静默运行",
                    summary = "隐藏普通进度提示；系统必需的通知、任务提醒、失败和审批仍保留。",
                    checked = spec.quietProgress,
                    onCheckedChange = { spec = spec.copy(quietProgress = it) },
                )
            }
        }
        if (editorCategory == 1) automationEditorTriggerTabItems(
            state = AutomationTriggerTabState(
                timed, scheduleKind, hour, minute, interval, monthDay, weekdays, dayInterval, dayAnchor,
                dateMode, dateFilter, markedDates, excludedDates, holidayDates, makeupDates, missedPolicy,
                date, selectedEvents, trigger, triggerGroup, source, extension, dependencySourceIds,
                dependencyMode, batteryThreshold, locationLatitude, locationLongitude, locationRadius,
                cooldown, installedApps, usageAccess, locationGranted, backgroundLocationGranted,
                definitions, spec, locationRule, areaLat, areaLon, areaRadius,
            ),
            callbacks = AutomationTriggerTabCallbacks(
                onTimedChange = { timed = it },
                onScheduleKindChange = { scheduleKind = it },
                onTimeChange = { h, m -> hour = h; minute = m },
                onIntervalChange = { interval = it },
                onMonthDayChange = { monthDay = it },
                onWeekdaysChange = { weekdays = it },
                onDateChange = { date = it },
                onDateModeChange = { dateMode = it },
                onDayIntervalChange = { dayInterval = it },
                onDayAnchorChange = { dayAnchor = it },
                onMarkedDatesChange = { markedDates = it },
                onDateFilterChange = { dateFilter = it },
                onHolidayDatesChange = { holidayDates = it },
                onMakeupDatesChange = { makeupDates = it },
                onExcludedDatesChange = { excludedDates = it },
                onMissedPolicyChange = { missedPolicy = it },
                onEditEvent = ::editEvent,
                onPickFolder = { folderPicker.launch(null) },
                onSourceChange = { source = it },
                onExtensionChange = { extension = it },
                onBatteryThresholdChange = { batteryThreshold = it },
                onLocationChange = { lat, lon, r -> locationLatitude = lat; locationLongitude = lon; locationRadius = r },
                onRequestLocationPermission = {
                    locationPermission.launch(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.ACCESS_FINE_LOCATION))
                },
                onRequestBackgroundLocation = { backgroundLocationPermission.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) },
                onDependencyIdsChange = { dependencySourceIds = it },
                onDependencyModeChange = { dependencyMode = it },
                onRequestUsageAccess = {
                    val target = Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS, android.net.Uri.parse("package:${context.packageName}"))
                    runCatching { usageAccessLauncher.launch(target) }.onFailure {
                        usageAccessLauncher.launch(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    }
                },
                onToggleSelectedEvent = { enabled ->
                    AutomationTriggerEditorDraft.setSelected(triggerDraft(), selectedEvents, enabled, ::configuredEvent)
                        .onSuccess { selectedEvents = it; message = "" }
                        .onFailure { message = it.message ?: "请先填完这项事件" }
                },
                onCooldownChange = { cooldown = it },
                onMaxEventRunsChange = { spec = spec.copy(maxEventRunsPerDay = it) },
                onLocationRuleChange = { locationRule = it },
                onAreaChange = { lat, lon, r -> areaLat = lat; areaLon = lon; areaRadius = r },
                onSpecChange = { spec = it },
                onMessage = { message = it },
            ),
        )
        if (editorCategory == 2) item(key = "editor_flow") {
            AutomationSectionCard("执行流程", Icons.Rounded.AccountTree, trailing = "${spec.steps.size} 步") {
                if (spec.steps.isEmpty()) {
                    Text(
                        "还没有步骤",
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                spec.steps.forEachIndexed { index, step ->
                    AutomationWorkflowStepRow(
                        index = index,
                        step = step,
                        canMoveUp = index > 0,
                        canMoveDown = index < spec.steps.lastIndex,
                        onOpen = { stepEdit = step },
                        onMoveUp = { spec = spec.copy(steps = spec.steps.toMutableList().also { java.util.Collections.swap(it, index, index - 1) }) },
                        onMoveDown = { spec = spec.copy(steps = spec.steps.toMutableList().also { java.util.Collections.swap(it, index, index + 1) }) },
                        onDelete = { spec = spec.copy(steps = spec.steps.filterNot { it.id == step.id }) },
                    )
                }
                DetailListRow(
                    "添加步骤",
                    "Agent、Skill、条件、等待或通知",
                    Icons.Rounded.Add,
                    onClick = {
                        if (spec.steps.size < 20) {
                            stepEdit = WorkflowStep(UUID.randomUUID().toString(), WorkflowStepKind.AGENT, "执行任务")
                        } else {
                            message = "最多 20 步"
                        }
                    },
                )
                AutomationNumber("流程总超时（秒）", spec.timeoutSeconds, 10..540, 30) { spec = spec.copy(timeoutSeconds = it) }
            }
        }
        if (editorCategory == 3) item(key = "editor_tools") {
            AutomationSectionCard("工具范围", Icons.Rounded.Extension) {
                AutomationTaskReads.toolGroups.forEach { (name, patterns) ->
                    val policy = AgentToolPolicy(spec.allowedTools, spec.disallowedTools)
                    SwitchPreference(
                        title = name,
                        checked = patterns.all(policy::isAllowed),
                        onCheckedChange = { allowed ->
                            spec = spec.copy(disallowedTools = if (allowed) spec.disallowedTools - patterns.toSet() else (spec.disallowedTools + patterns).distinct())
                        },
                    )
                }
            }
        }
    }
}
