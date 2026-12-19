package io.github.mangi.nexo.fork.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationTriggerEditorDraftTest {
    @Test
    fun switchingSelectedTriggersSnapshotsCurrentAndRestoresPreviouslyEditedFields() {
        val battery = event(AutomationTrigger.BATTERY_BELOW, source = "15", cooldown = 300)
        val selected = linkedMapOf(AutomationTrigger.BATTERY_BELOW to battery)
        val current = AutomationTriggerEditorDraft.restore(AutomationTrigger.BATTERY_BELOW, battery)
            .copy(batteryThreshold = 25, cooldown = 600)

        val switched = AutomationTriggerEditorDraft.switch(
            current,
            AutomationTrigger.FILE_CREATED,
            selected,
        ) { event(AutomationTrigger.BATTERY_BELOW, source = current.batteryThreshold.toString(), cooldown = current.cooldown) }
            .getOrThrow()

        assertEquals("25", switched.selected.getValue(AutomationTrigger.BATTERY_BELOW).source)
        assertEquals(600, switched.selected.getValue(AutomationTrigger.BATTERY_BELOW).cooldownSeconds)
        assertEquals(AutomationTrigger.FILE_CREATED, switched.draft.trigger)
        assertEquals(AutomationTriggerGroup.FILE, switched.draft.group)
        assertEquals("", switched.draft.source)

        val restored = AutomationTriggerEditorDraft.switch(
            switched.draft,
            AutomationTrigger.BATTERY_BELOW,
            switched.selected,
        ) { error("active file trigger is not selected") }.getOrThrow()
        assertEquals(25, restored.draft.batteryThreshold)
        assertEquals(600, restored.draft.cooldown)
    }

    @Test
    fun invalidCurrentDraftDoesNotPartiallySnapshotOrSwitchTriggers() {
        val locationEvent = event(AutomationTrigger.LOCATION_ENTER, source = "37.5,-122.2,800")
        val fileEvent = event(AutomationTrigger.FILE_CREATED, source = "/watch")
        val selected = linkedMapOf(
            AutomationTrigger.LOCATION_ENTER to locationEvent,
            AutomationTrigger.FILE_CREATED to fileEvent,
        )
        val current = AutomationTriggerEditorDraft.restore(AutomationTrigger.LOCATION_ENTER, locationEvent)
        val result = AutomationTriggerEditorDraft.switch(current, AutomationTrigger.FILE_CREATED, selected) {
            error("请输入有效纬度")
        }
        assertTrue(result.isFailure)
        assertEquals(listOf(AutomationTrigger.LOCATION_ENTER, AutomationTrigger.FILE_CREATED), selected.keys.toList())
        assertEquals("37.5,-122.2,800", selected.getValue(AutomationTrigger.LOCATION_ENTER).source)
        assertEquals("/watch", selected.getValue(AutomationTrigger.FILE_CREATED).source)
        assertEquals(AutomationTrigger.LOCATION_ENTER, current.trigger)
    }

    @Test
    fun enablingInvalidTriggerKeepsPriorSelectionAndSaveMergeRequiresValidDraft() {
        val selected = linkedMapOf(
            AutomationTrigger.WIFI_CONNECTED to event(AutomationTrigger.WIFI_CONNECTED),
            AutomationTrigger.LOCATION_EXIT to event(AutomationTrigger.LOCATION_EXIT, source = "37.5,-122.2,800"),
        )
        val location = AutomationTriggerEditorDraft.restore(AutomationTrigger.LOCATION_EXIT, null)
        val toggled = AutomationTriggerEditorDraft.setSelected(location, selected, enabled = true) {
            error("请输入有效经度")
        }
        assertTrue(toggled.isFailure)
        assertEquals(listOf(AutomationTrigger.WIFI_CONNECTED, AutomationTrigger.LOCATION_EXIT), selected.keys.toList())
        assertThrows(IllegalStateException::class.java) {
            AutomationTriggerEditorDraft.mergeForSave(location, selected) { error("请输入有效经度") }
        }
    }

    @Test
    fun disablingSelectedTriggerAndSaveMergePreserveMapOrder() {
        val first = event(AutomationTrigger.WIFI_CONNECTED, source = "wifi")
        val second = event(AutomationTrigger.BATTERY_ABOVE, source = "40")
        val selected = linkedMapOf(
            AutomationTrigger.WIFI_CONNECTED to first,
            AutomationTrigger.BATTERY_ABOVE to second,
        )
        val batteryDraft = AutomationTriggerEditorDraft.restore(AutomationTrigger.BATTERY_ABOVE, second).copy(batteryThreshold = 50)
        assertEquals(
            listOf(first, event(AutomationTrigger.BATTERY_ABOVE, source = "50")),
            AutomationTriggerEditorDraft.mergeForSave(batteryDraft, selected) { event(AutomationTrigger.BATTERY_ABOVE, source = "50") },
        )
        val disabled = AutomationTriggerEditorDraft.setSelected(batteryDraft, selected, enabled = false) {
            error("disabled event must not be rebuilt")
        }.getOrThrow()
        assertEquals(listOf(AutomationTrigger.WIFI_CONNECTED), disabled.keys.toList())
        assertFalse(AutomationTrigger.BATTERY_ABOVE in disabled)
    }

    @Test
    fun restoresLocationAndLegacyTaskDependencyFields() {
        val location = AutomationTriggerEditorDraft.restore(
            AutomationTrigger.LOCATION_ENTER,
            event(AutomationTrigger.LOCATION_ENTER, source = "37.5,-122.2,800"),
        )
        assertEquals("37.5", location.locationLatitude)
        assertEquals("-122.2", location.locationLongitude)
        assertEquals(800, location.locationRadius)

        val legacyTask = AutomationTriggerEditorDraft.restore(
            AutomationTrigger.TASK_SUCCEEDED,
            event(AutomationTrigger.TASK_SUCCEEDED, source = "task-1"),
        )
        assertEquals(listOf("task-1"), legacyTask.dependencySourceIds)
        assertEquals(TaskDependencyConfig.Mode.ALL, legacyTask.dependencyMode)
    }

    @Test fun onlyValidAppTriggersRequestUsageAccess() = with(AutomationTriggerEditorDraft) {
        var checks = 0
        fun build(type: AutomationTrigger, source: String) =
            restore(type, event(type, source)).configuredEvent { checks++; false }
        assertEquals("30", build(AutomationTrigger.BATTERY_BELOW, "30").source)
        assertThrows(IllegalArgumentException::class.java) { build(AutomationTrigger.APP_OPENED, "bad") }
        assertEquals(0, checks)
        assertThrows(IllegalArgumentException::class.java) { build(AutomationTrigger.APP_OPENED, "com.example.app") }
        assertEquals(1, checks)
    }

    @Test fun implicitStateTriggerRequiresConditionWithoutScheduleOrEvent() {
        val condition = AutomationTriggerEditorDraft.areaCondition(AutomationCondition(), 2, "31.2", "121.4", 300)
        assertTrue(condition.outsideLocation)
        val scheduled = AgentScheduleRule(AgentScheduleKind.ONCE, 1000)
        assertTrue(AutomationTriggerEditorDraft.eventsForSave(emptyList(), scheduled, condition).isEmpty())
        assertTrue(AutomationTriggerEditorDraft.eventsForSave(emptyList(), null, AutomationCondition()).isEmpty())
        assertEquals(AutomationTrigger.STATE.name,
            AutomationTriggerEditorDraft.eventsForSave(emptyList(), null, condition).single().type)
        val chosen = listOf(event(AutomationTrigger.WIFI_CONNECTED))
        assertEquals(chosen, AutomationTriggerEditorDraft.eventsForSave(chosen, null, condition))
    }

    private fun event(trigger: AutomationTrigger, source: String = "", cooldown: Int = 900) =
        AutomationTriggerEntity("", "", trigger.name, source, "xlsx", cooldown)
}
