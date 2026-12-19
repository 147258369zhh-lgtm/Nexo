package io.github.mangi.nexo.fork.tasks

import androidx.work.WorkManager
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.screens.tasks.toEditorDraft
import io.github.mangi.nexo.ui.screens.tasks.withEditorDraft
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = PendingTaskTestApplication::class)
class AutomationEditRoundTripTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: AgentTaskDatabase
    private val dao get() = database.agentTaskDao()
    private val repository get() = AutomationRepository(database)

    @Before fun setup() {
        AgentTaskDatabase.closeForTests()
        DatabaseRegistry.deleteAllForTests(context)
        database = AgentTaskDatabase.get(context)
        TaskWakeupLadder.resetForTests()
        AutomationEventIngress.resetForTests()
    }

    @After fun close() {
        runCatching { WorkManager.getInstance(context).cancelAllWork().result.get(5, TimeUnit.SECONDS) }
        TaskWakeupLadder.resetForTests()
        AutomationEventIngress.resetForTests()
        AgentTaskDatabase.closeForTests()
    }

    @Test fun missingConfirmationOrBackgroundWritesCannotDeleteSavedTask() = runBlocking {
        val id = repository.save(null, "protected", "prompt", AutomationSpec(), null, null)
        val request = JSONObject().put("action", "delete").put("id", id)
        val unconfirmed = runCatching { AgentAutomationTools.execute(context, request, writesAllowed = true) }
        assertTrue(unconfirmed.exceptionOrNull() is IllegalArgumentException)
        assertEquals("protected", dao.definition(id)?.title)
        val background = runCatching {
            AgentAutomationTools.execute(context, request.put("confirmed", true), writesAllowed = false)
        }
        assertTrue(background.exceptionOrNull() is IllegalArgumentException)
        assertEquals("protected", dao.definition(id)?.title)
    }

    private suspend fun read(id: String) = JSONObject(
        AgentAutomationTools.execute(context, JSONObject().put("action", "list").put("id", id), false),
    ).getJSONArray("tasks").getJSONObject(0)

    private suspend fun save(id: String, title: String, edit: JSONObject.() -> Unit = {}) {
        val args = JSONObject().put("action", "save").put("confirmed", true).put("id", id).put("title", title).apply(edit)
        assertTrue(JSONObject(AgentAutomationTools.execute(context, args, true)).getBoolean("ok"))
    }

    @Test fun notebookOnceRetainsExactInstantZoneAndNextRunThroughEditorAndChat() = runBlocking {
        val zone = ZoneId.of("Asia/Kathmandu")
        val date = LocalDate.now(zone).plusDays(4)
        for (clock in listOf("00:05", "08:00", "20:30", "23:59")) {
            val id = "note-$clock"
            val time = LocalTime.parse(clock)
            val due = date.atTime(time).atZone(zone).toInstant().toEpochMilli() + 29_321
            assertTrue(repository.createNotebookReminder(id, "Check parcel", due, zone.id))
            val original = requireNotNull(dao.definition(id))
            val schedule = dao.schedulesNow().single { it.definitionId == id }
            val local = schedule.toRule().startInTimeZone()
            assertEquals(time, local.toLocalTime().withSecond(0).withNano(0))
            val edited = editedOnceRule(schedule.toRule(), local.toLocalDate(), local.hour, local.minute, System.currentTimeMillis())
            repository.save(original, "New editor title", original.promptTemplate, AutomationSpec.parse(original.policyJson),
                null, edited, original.runKind, original.targetId, schedule.missedRunPolicy)
            assertEquals(schedule, dao.schedulesNow().single { it.definitionId == id })
            val listed = read(id)
            assertEquals(original.promptTemplate, listed.getString("prompt"))
            assertEquals(due, listed.getJSONObject("schedule").getLong("startAt"))
            assertEquals(zone.id, listed.getJSONObject("schedule").getString("timeZoneId"))
            save(id, "New chat title") { put("workflow", listed.getJSONObject("workflow")) }
            val saved = requireNotNull(dao.definition(id))
            assertEquals(original.copy(title = "New chat title", updatedAt = saved.updatedAt), saved)
            assertEquals(schedule, dao.schedulesNow().single { it.definitionId == id })
        }
    }

    @Test fun editingOverlappingDayKeepsOriginalOffsetAndIgnoresStaleWallClockFields() {
        val zone = ZoneId.of("America/New_York")
        val local = LocalDate.of(2035, 11, 4).atTime(1, 30).atZone(zone).withLaterOffsetAtOverlap()
        val original = AgentScheduleRule(AgentScheduleKind.ONCE, local.toInstant().toEpochMilli(),
            localHour = 8, localMinute = 0, timeZoneId = zone.id)
        assertEquals(local, original.startInTimeZone())
        assertEquals(original, editedOnceRule(original, local.toLocalDate(), 1, 30, 0))
        val changed = editedOnceRule(original, local.toLocalDate(), 1, 40, 0)
        assertEquals(local.plusMinutes(10).toInstant().toEpochMilli(), changed.startAt)
        assertEquals(zone.id, changed.timeZoneId)
    }

    @Test fun chatTitleOnlyPreservesLegacyPausedMeetingAndRejectsStaleEdits() = runBlocking {
        val rule = AgentScheduleRule(AgentScheduleKind.INTERVAL, System.currentTimeMillis() + 86_400_000L,
            intervalMinutes = 45, timeZoneId = "Asia/Tokyo")
        val ids = AgentTaskRepository(dao).create(AgentTaskDraft("meeting", AgentTaskRunKind.MEETING, "room.1",
            "  retain spacing  ", participantConfigJson = """{"members":2}""", policyJson = """{"legacy":true}""",
            schedule = rule, missedRunPolicy = MissedRunPolicy.ASK_USER, paused = true))
        val before = requireNotNull(dao.definition(ids.definitionId))
        val schedule = dao.schedulesNow().single()
        val listed = read(before.id)
        save(before.id, "renamed") { put("expectedUpdatedAt", listed.getLong("updatedAt")) }
        assertTrue(runCatching {
            save(before.id, "stale") { put("expectedUpdatedAt", listed.getLong("updatedAt")) }
        }.isFailure)
        save(before.id, "renamed twice") {
            put("workflow", listed.getJSONObject("workflow"))
            put("schedule", listed.getJSONObject("schedule"))
        }
        val after = requireNotNull(dao.definition(before.id))
        assertEquals(before.copy(title = "renamed twice", updatedAt = after.updatedAt), after)
        assertEquals(schedule, dao.schedulesNow().single())
    }

    @Test fun chatPatchRetainsEveryTriggerAndMatchingStateUntilExplicitRemoval() = runBlocking {
        val rule = AgentScheduleRule(AgentScheduleKind.INTERVAL, System.currentTimeMillis() + 86_400_000L, intervalMinutes = 30)
        val spec = AutomationSpec(condition = AutomationCondition(charging = true, network = true, any = true),
            quietProgress = true, disallowedTools = listOf("terminal"))
        val id = repository.save(null, "daily", "write report", spec,
            AutomationTriggerEntity("", "", AutomationTrigger.CHARGING.name), rule,
            additionalTriggers = listOf(AutomationTriggerEntity("", "", AutomationTrigger.UNLOCKED.name)))
        val original = database.triggerDao().forDefinition(id).first()
        database.triggerDao().save(original.copy(cursor = "cursor", matchedAt = 1, matchedPayload = "{}"))
        val before = database.triggerDao().forDefinition(id)
        val schedule = dao.schedulesNow().single()
        val listed = read(id)
        assertEquals(2, listed.getJSONArray("triggers").length())
        save(id, "renamed") { put("trigger", JSONObject.NULL).put("schedule", JSONObject.NULL) }
        assertEquals(before, database.triggerDao().forDefinition(id))
        assertEquals(schedule, dao.schedulesNow().single())
        assertEquals(spec, AutomationSpec.parse(requireNotNull(dao.definition(id)).policyJson))
        assertTrue(runCatching {
            save(id, "wrong") { put("trigger", listed.getJSONArray("triggers").getJSONObject(0)) }
        }.isFailure)
        assertEquals("renamed", dao.definition(id)?.title)
        save(id, "manual") { put("clearSchedule", true).put("clearTriggers", true) }
        assertTrue(database.triggerDao().forDefinition(id).isEmpty())
        assertTrue(dao.schedulesNow().isEmpty())
    }

    @Test fun allActionTypesRoundTripThroughStepEditorAndTaskStorage() = runBlocking {
        for (kind in WorkflowStepKind.entries) {
            val original = WorkflowStep("report", kind, "original", prompt = if (kind.isDeterministic) "" else "input",
                skillId = "report", cliNamespace = "sensor", cliAction = "preview", capabilityId = "weather",
                pluginId = "example.plugin", actionArgsJson = """{"name":"report","fields":["a","b"]}""")
            val initial = AutomationSpec(steps = listOf(original))
            val id = repository.save(null, "task", "report", initial, null, null)
            val definition = requireNotNull(dao.definition(id))
            val step = AutomationSpec.parse(definition.policyJson).steps.single()
            val updated = step.withEditorDraft(step.toEditorDraft().copy(title = "changed"))
            repository.save(definition, definition.title, definition.promptTemplate, initial.copy(steps = listOf(updated)), null, null)
            val saved = AutomationSpec.parse(requireNotNull(dao.definition(id)).policyJson)
            assertEquals(initial.copy(steps = listOf(original.copy(title = "changed"))), saved)
            assertEquals(initial.requiresModel(), saved.requiresModel())
            if (kind.isDeterministic) assertFalse(saved.requiresModel())
        }
    }

    @Test fun pluginWithPromptKeepsItsArgumentsAndDoesNotStartUsingAModel() = runBlocking {
        val original = WorkflowStep("preview", WorkflowStepKind.PLUGIN2, "Preview report", prompt = "show report",
            pluginId = "example.plugin", cliAction = "preview", actionArgsJson = """{"format":"html"}""")
        val workflow = AutomationSpec(listOf(original, WorkflowStep("send", WorkflowStepKind.NOTIFY, "Notify")))
        val id = repository.save(null, "report", "show report", workflow, null, null)
        val before = requireNotNull(dao.definition(id))
        val steps = AutomationSpec.parse(before.policyJson).steps.toMutableList()
        steps[0] = steps[0].withEditorDraft(steps[0].toEditorDraft().copy(title = "Renamed"))
        repository.save(before, before.title, before.promptTemplate, workflow.copy(steps = steps), null, null)
        val saved = AutomationSpec.parse(requireNotNull(dao.definition(id)).policyJson)
        assertEquals(listOf(original.copy(title = "Renamed"), workflow.steps[1]), saved.steps)
        assertFalse(saved.requiresModel())
    }

    @Test fun unknownActionCannotBeReplacedByEmptyEditorFallback() = runBlocking {
        val id = repository.save(null, "original", "input", AutomationSpec(), null, null)
        val raw = JSONObject(AutomationSpec().json()).apply {
            getJSONArray("steps").put(WorkflowStep("future", WorkflowStepKind.WAIT, "unsupported").json().put("kind", "FUTURE"))
        }.toString()
        val original = requireNotNull(dao.definition(id)).copy(policyJson = raw)
        dao.updateDefinition(original)
        assertTrue(runCatching {
            repository.save(original, "renamed", original.promptTemplate, AutomationSpec(), null, null)
        }.isFailure)
        assertEquals(original, dao.definition(id))
    }
}
