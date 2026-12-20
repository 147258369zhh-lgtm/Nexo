package io.github.mangi.nexo.ui.screens.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.fork.tasks.*
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class AutomationTriggerTabState(
    val timed: Boolean,
    val scheduleKind: AgentScheduleKind,
    val hour: Int,
    val minute: Int,
    val interval: Int,
    val monthDay: Int,
    val weekdays: Int,
    val dayInterval: Int,
    val dayAnchor: String,
    val dateMode: Int,
    val dateFilter: Int,
    val markedDates: String,
    val excludedDates: String,
    val holidayDates: String,
    val makeupDates: String,
    val missedPolicy: MissedRunPolicy,
    val date: String,
    val selectedEvents: Map<AutomationTrigger, AutomationTriggerEntity>,
    val trigger: AutomationTrigger,
    val triggerGroup: AutomationTriggerGroup,
    val source: String,
    val extension: String,
    val dependencySourceIds: List<String>,
    val dependencyMode: TaskDependencyConfig.Mode,
    val batteryThreshold: Int,
    val locationLatitude: String,
    val locationLongitude: String,
    val locationRadius: Int,
    val cooldown: Int,
    val installedApps: List<AutomationAppOption>,
    val usageAccess: Boolean,
    val locationGranted: Boolean,
    val backgroundLocationGranted: Boolean,
    val definitions: List<AgentTaskDefinitionEntity>,
    val spec: AutomationSpec,
    val locationRule: Int,
    val areaLat: String,
    val areaLon: String,
    val areaRadius: Int,
)

internal class AutomationTriggerTabCallbacks(
    val onTimedChange: (Boolean) -> Unit,
    val onScheduleKindChange: (AgentScheduleKind) -> Unit,
    val onTimeChange: (Int, Int) -> Unit,
    val onIntervalChange: (Int) -> Unit,
    val onMonthDayChange: (Int) -> Unit,
    val onWeekdaysChange: (Int) -> Unit,
    val onDateChange: (String) -> Unit,
    val onDateModeChange: (Int) -> Unit,
    val onDayIntervalChange: (Int) -> Unit,
    val onDayAnchorChange: (String) -> Unit,
    val onMarkedDatesChange: (String) -> Unit,
    val onDateFilterChange: (Int) -> Unit,
    val onHolidayDatesChange: (String) -> Unit,
    val onMakeupDatesChange: (String) -> Unit,
    val onExcludedDatesChange: (String) -> Unit,
    val onMissedPolicyChange: (MissedRunPolicy) -> Unit,
    val onEditEvent: (AutomationTrigger) -> Unit,
    val onPickFolder: () -> Unit,
    val onSourceChange: (String) -> Unit,
    val onExtensionChange: (String) -> Unit,
    val onBatteryThresholdChange: (Int) -> Unit,
    val onLocationChange: (String, String, Int) -> Unit,
    val onRequestLocationPermission: () -> Unit,
    val onRequestBackgroundLocation: () -> Unit,
    val onDependencyIdsChange: (List<String>) -> Unit,
    val onDependencyModeChange: (TaskDependencyConfig.Mode) -> Unit,
    val onRequestUsageAccess: () -> Unit,
    val onToggleSelectedEvent: (Boolean) -> Unit,
    val onCooldownChange: (Int) -> Unit,
    val onMaxEventRunsChange: (Int) -> Unit,
    val onLocationRuleChange: (Int) -> Unit,
    val onAreaChange: (String, String, Int) -> Unit,
    val onSpecChange: (AutomationSpec) -> Unit,
    val onMessage: (String) -> Unit,
)

@OptIn(ExperimentalLayoutApi::class)
internal fun LazyListScope.automationEditorTriggerTabItems(
    state: AutomationTriggerTabState,
    callbacks: AutomationTriggerTabCallbacks,
) {
    item(key = "editor_trigger") {
        AutomationSectionCard("触发条件", if (state.timed) NexoIcons.Schedule else NexoIcons.Bolt) {
            SwitchPreference(title = "时间计划", checked = state.timed, onCheckedChange = callbacks.onTimedChange)
            if (state.timed) {
                AutomationCycleSelector(selected = state.scheduleKind, onSelect = callbacks.onScheduleKindChange)
                if (state.scheduleKind == AgentScheduleKind.INTERVAL) {
                    AutomationNumber("间隔分钟", state.interval, 15..10080, onChange = callbacks.onIntervalChange)
                } else {
                    if (state.scheduleKind == AgentScheduleKind.ONCE) AutomationField(state.date, callbacks.onDateChange, "执行日期（YYYY-MM-DD）")
                    AutomationTimeWheelPicker(hour = state.hour, minute = state.minute, onTimeChange = callbacks.onTimeChange)
                    if (state.scheduleKind == AgentScheduleKind.WEEKLY) AutomationWeekdaySelector(weekdays = state.weekdays, onChange = callbacks.onWeekdaysChange)
                    if (state.scheduleKind == AgentScheduleKind.MONTHLY) AutomationNumber("每月日期", state.monthDay, 1..31, onChange = callbacks.onMonthDayChange)
                }
                if (state.scheduleKind == AgentScheduleKind.DAILY) {
                    OverlayDropdownPreference(title = "日期规则", items = listOf("每天", "每隔几天", "指定多个日期"), selectedIndex = state.dateMode, onSelectedIndexChange = callbacks.onDateModeChange)
                    if (state.dateMode == 1) {
                        AutomationNumber("每隔几天", state.dayInterval, 1..3650, onChange = callbacks.onDayIntervalChange)
                        AutomationField(state.dayAnchor, callbacks.onDayAnchorChange, "起算日期（YYYY-MM-DD）")
                    }
                    if (state.dateMode == 2) AutomationField(state.markedDates, callbacks.onMarkedDatesChange, "执行日期（逗号分隔）")
                    OverlayDropdownPreference(title = "日期筛选", items = listOf("不限", "仅工作日", "仅休息日"), selectedIndex = state.dateFilter, onSelectedIndexChange = callbacks.onDateFilterChange)
                    if (state.dateFilter != 0) {
                        AutomationField(state.holidayDates, callbacks.onHolidayDatesChange, "节假日（逗号分隔的日期）")
                        AutomationField(state.makeupDates, callbacks.onMakeupDatesChange, "补班日（逗号分隔的日期）")
                        Text("默认按周一至周五；法定放假和调休日期可在上方补充。", modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MiuixTheme.textStyles.footnote2)
                    }
                    AutomationField(state.excludedDates, callbacks.onExcludedDatesChange, "排除日期（逗号分隔，可留空）")
                }
                OverlayDropdownPreference(
                    title = "错过执行时",
                    items = listOf("跳过", "补执行一次", "询问我"),
                    selectedIndex = state.missedPolicy.ordinal,
                    onSelectedIndexChange = { callbacks.onMissedPolicyChange(MissedRunPolicy.entries[it]) },
                )
            }
        }
    }
    item(key = "editor_events") {
        AutomationSectionCard("事件触发 · 都要满足", NexoIcons.Bolt, trailing = "${state.selectedEvents.size} 项") {
            if (state.selectedEvents.isNotEmpty()) FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                state.selectedEvents.keys.forEach { type ->
                    NexoChoiceChip(text = type.label, selected = type == state.trigger, onClick = { callbacks.onEditEvent(type) })
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AutomationTriggerGroup.entries.filterNot { it == AutomationTriggerGroup.SCHEDULE || it == AutomationTriggerGroup.MANUAL }.forEach { group ->
                    NexoChoiceChip(
                        text = group.label,
                        selected = state.triggerGroup == group,
                        onClick = {
                            AutomationTrigger.entries.firstOrNull { automationTriggerGroup(it) == group && it != AutomationTrigger.STATE }?.let(callbacks.onEditEvent)
                        },
                    )
                }
            }
            val choices = AutomationTrigger.entries.filter { automationTriggerGroup(it) == state.triggerGroup && it != AutomationTrigger.STATE }
            OverlayDropdownPreference(
                title = state.triggerGroup.label,
                items = choices.map { it.label },
                selectedIndex = choices.indexOf(state.trigger).coerceAtLeast(0),
                onSelectedIndexChange = { index -> choices.getOrNull(index)?.let(callbacks.onEditEvent) },
            )
            if (state.trigger in setOf(AutomationTrigger.FILE_CREATED, AutomationTrigger.FILE_CHANGED)) {
                DetailListRow(
                    "监控目录",
                    if (state.source.isBlank()) "尚未指定" else android.net.Uri.parse(state.source).lastPathSegment.orEmpty(),
                    NexoIcons.FolderOpen,
                    onClick = callbacks.onPickFolder,
                )
                AutomationField(state.extension, { callbacks.onExtensionChange(it.trim().removePrefix(".").lowercase()) }, "扩展名，留空匹配全部")
            }
            if (state.trigger in setOf(AutomationTrigger.BATTERY_ABOVE, AutomationTrigger.BATTERY_BELOW)) {
                AutomationNumber("电量阈值 %", state.batteryThreshold, 1..100, 5, callbacks.onBatteryThresholdChange)
            }
            if (state.trigger in setOf(AutomationTrigger.LOCATION_ENTER, AutomationTrigger.LOCATION_EXIT)) {
                AutomationLocationSelectorCard(
                    latitude = state.locationLatitude,
                    longitude = state.locationLongitude,
                    radiusMeters = state.locationRadius,
                    locationGranted = state.locationGranted,
                    onRequestPermission = callbacks.onRequestLocationPermission,
                    onLocationChange = callbacks.onLocationChange,
                    onMessage = callbacks.onMessage,
                )
                if (state.locationGranted && !state.backgroundLocationGranted) {
                    DetailListRow("后台定位", "允许始终使用位置", NexoIcons.LocationOn, onClick = callbacks.onRequestBackgroundLocation)
                }
            }
            if (state.trigger in setOf(AutomationTrigger.TASK_SUCCEEDED, AutomationTrigger.TASK_FAILED)) {
                TaskDependencyPicker(
                    definitions = state.definitions,
                    selectedIds = state.dependencySourceIds,
                    mode = state.dependencyMode,
                    onSelectedIdsChange = callbacks.onDependencyIdsChange,
                    onModeChange = callbacks.onDependencyModeChange,
                )
            }
            if (state.trigger == AutomationTrigger.APP_OPENED) {
                val appItems = state.installedApps.map { "${it.label} · ${it.packageName}" }
                OverlayDropdownPreference(
                    title = "目标应用",
                    items = if (appItems.isEmpty()) listOf("正在读取应用") else appItems,
                    selectedIndex = state.installedApps.indexOfFirst { it.packageName == state.source }.coerceAtLeast(0),
                    onSelectedIndexChange = { state.installedApps.getOrNull(it)?.let { app -> callbacks.onSourceChange(app.packageName) } },
                )
                if (!state.usageAccess) {
                    DetailListRow("使用情况访问", "授予后才能监听应用打开", NexoIcons.Security, onClick = callbacks.onRequestUsageAccess)
                }
            }
            if (state.trigger == AutomationTrigger.BLUETOOTH_CONNECTED || state.trigger == AutomationTrigger.BLUETOOTH_DISCONNECTED) {
                AutomationField(state.source, { callbacks.onSourceChange(it.take(248)) }, "设备地址或名称（留空匹配任意设备）")
            }
            if (state.trigger != AutomationTrigger.MANUAL) {
                SwitchPreference(title = "选用这项事件", checked = state.trigger in state.selectedEvents, onCheckedChange = callbacks.onToggleSelectedEvent)
                AutomationNumber("冷却秒数", state.cooldown, 60..86400, 60, callbacks.onCooldownChange)
                AutomationNumber("每日事件运行上限", state.spec.maxEventRunsPerDay, 1..200, onChange = callbacks.onMaxEventRunsChange)
            }
        }
    }
    item(key = "editor_conditions") {
        AutomationSectionCard("状态触发 · 都要满足", NexoIcons.Tune) {
            OverlayDropdownPreference(title = "所在区域", items = listOf("不限", "区域内", "区域外"), selectedIndex = state.locationRule, onSelectedIndexChange = callbacks.onLocationRuleChange)
            if (state.locationRule != 0) {
                AutomationLocationSelectorCard(
                    latitude = state.areaLat,
                    longitude = state.areaLon,
                    radiusMeters = state.areaRadius,
                    locationGranted = state.locationGranted,
                    onRequestPermission = callbacks.onRequestLocationPermission,
                    onLocationChange = callbacks.onAreaChange,
                    onMessage = callbacks.onMessage,
                )
            }
            if (!state.locationGranted && state.spec.condition.usesWifiName()) {
                DetailListRow("授权 Wi-Fi 名称读取", "系统可能要求位置权限", NexoIcons.LocationOn, onClick = callbacks.onRequestLocationPermission)
            }
            if (state.locationGranted && !state.backgroundLocationGranted && (state.locationRule != 0 || state.spec.condition.usesWifiName())) {
                DetailListRow("后台定位", "锁屏执行所需；由系统单独授权", NexoIcons.LocationOn, onClick = callbacks.onRequestBackgroundLocation)
            }
            AutomationField(
                state.spec.condition.wifiSsid.orEmpty(),
                { callbacks.onSpecChange(state.spec.copy(condition = state.spec.condition.copy(wifiSsid = it.takeIf(String::isNotBlank)))) },
                "指定 Wi-Fi 名称（留空不限）",
                1,
            )
            AutomationConditionEditor(state.spec.condition, showGroups = false) {
                callbacks.onSpecChange(state.spec.copy(condition = it))
            }
        }
    }
}
