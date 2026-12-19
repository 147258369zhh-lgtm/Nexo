package io.github.mangi.nexo.fork.tasks

enum class AutomationTriggerGroup { MANUAL, SCHEDULE, CONNECTION, DEVICE, LOCATION, FILE, TASK_CHAIN }

fun automationTriggerGroup(type: AutomationTrigger): AutomationTriggerGroup = when (type) {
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

/** Pure snapshot/switch/merge logic for the editor's multi-event trigger draft. */
object AutomationTriggerEditorDraft {
    data class Draft(
        val trigger: AutomationTrigger,
        val group: AutomationTriggerGroup,
        val source: String = "",
        val extension: String = "xlsx",
        val cooldown: Int = 900,
        val dependencySourceIds: List<String> = emptyList(),
        val dependencyMode: TaskDependencyConfig.Mode = TaskDependencyConfig.Mode.ALL,
        val batteryThreshold: Int = 20,
        val locationLatitude: String = "",
        val locationLongitude: String = "",
        val locationRadius: Int = 300,
    )

    data class SwitchResult(val selected: Map<AutomationTrigger, AutomationTriggerEntity>, val draft: Draft)

    fun Draft.configuredEvent(hasUsageAccess: () -> Boolean): AutomationTriggerEntity {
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
            require(hasUsageAccess()) { "请先授予使用情况访问权限" }
        }
        return AutomationTriggerEntity("", "", trigger.name, eventSource, extension, cooldown)
    }

    fun restore(trigger: AutomationTrigger, event: AutomationTriggerEntity?): Draft {
        var draft = Draft(
            trigger = trigger,
            group = automationTriggerGroup(trigger),
            source = event?.source.orEmpty(),
            extension = event?.extension ?: "xlsx",
            cooldown = event?.cooldownSeconds ?: 900,
            batteryThreshold = event?.source?.toIntOrNull()?.coerceIn(1, 100) ?: 20,
        )
        if (event != null && trigger in setOf(AutomationTrigger.LOCATION_ENTER, AutomationTrigger.LOCATION_EXIT)) {
            runCatching { LocationAutomationConfig.parse(event.source) }.getOrNull()?.let { area ->
                draft = draft.copy(
                    locationLatitude = area.latitude.toString(),
                    locationLongitude = area.longitude.toString(),
                    locationRadius = area.radiusMeters,
                )
            }
        }
        if (event != null && trigger in setOf(AutomationTrigger.TASK_SUCCEEDED, AutomationTrigger.TASK_FAILED)) {
            runCatching {
                if (TaskDependencyConfig.isConfig(event.source)) TaskDependencyConfig.parse(event.source)
                else TaskDependencyConfig(listOf(event.source), TaskDependencyConfig.Mode.ALL)
            }.getOrNull()?.let { dependency ->
                draft = draft.copy(dependencySourceIds = dependency.taskIds, dependencyMode = dependency.mode)
            }
        }
        return draft
    }

    /** The caller validates/builds the visible event before this changes the selected snapshot. */
    fun switch(
        current: Draft,
        next: AutomationTrigger,
        selected: Map<AutomationTrigger, AutomationTriggerEntity>,
        buildCurrent: () -> AutomationTriggerEntity,
    ): Result<SwitchResult> = runCatching {
        if (next == current.trigger) return@runCatching SwitchResult(selected, current)
        val saved = if (current.trigger in selected) selected + (current.trigger to buildCurrent()) else selected
        SwitchResult(saved, restore(next, saved[next]))
    }

    fun setSelected(
        draft: Draft,
        selected: Map<AutomationTrigger, AutomationTriggerEntity>,
        enabled: Boolean,
        buildCurrent: () -> AutomationTriggerEntity,
    ): Result<Map<AutomationTrigger, AutomationTriggerEntity>> = runCatching {
        when {
            !enabled -> selected - draft.trigger
            draft.trigger in selected -> selected + (draft.trigger to buildCurrent())
            else -> selected + (draft.trigger to buildCurrent())
        }
    }

    /** Keeps the original map order and replaces the currently edited event only if already selected. */
    fun mergeForSave(
        draft: Draft,
        selected: Map<AutomationTrigger, AutomationTriggerEntity>,
        buildCurrent: () -> AutomationTriggerEntity,
    ): List<AutomationTriggerEntity> =
        (if (draft.trigger in selected) selected + (draft.trigger to buildCurrent()) else selected).values.toList()

    fun areaCondition(
        condition: AutomationCondition, locationRule: Int, areaLat: String, areaLon: String, areaRadius: Int,
    ): AutomationCondition = condition.copy(
        location = if (locationRule == 0) null else LocationAutomationConfig(
            areaLat.trim().toDoubleOrNull() ?: error("请输入区域纬度"),
            areaLon.trim().toDoubleOrNull() ?: error("请输入区域经度"),
            areaRadius,
        ),
        outsideLocation = locationRule == 2,
    )

    fun eventsForSave(
        chosen: List<AutomationTriggerEntity>, rule: AgentScheduleRule?, condition: AutomationCondition,
    ): List<AutomationTriggerEntity> =
        if (chosen.isEmpty() && rule == null && condition != AutomationCondition()) {
            listOf(AutomationTriggerEntity("", "", AutomationTrigger.STATE.name))
        } else chosen
}
