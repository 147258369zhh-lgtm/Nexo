package io.github.mangi.nexo.application.tasks

import android.app.Application
import io.github.mangi.nexo.fork.tasks.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AutomationEditorReadsTest {
    @Test fun editExcludesSelfButDuplicateKeepsSourceAsDependencyAndReadsItsSchedule() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        AgentTaskDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        try {
            val repo = AutomationRepository(AgentTaskDatabase.get(context))
            val id = repo.save(null, "Source", "Original prompt", AutomationSpec(), null,
                AgentScheduleRule(AgentScheduleKind.DAILY, System.currentTimeMillis(), localHour = 9, localMinute = 15))
            val original = AutomationTaskReads.editor(context, id, id)
            val duplicate = AutomationTaskReads.editor(context, id, null)
            val fresh = AutomationTaskReads.editor(context, null, null)
            assertTrue(original.definitions.isEmpty())
            assertEquals(listOf(id), duplicate.definitions.map { it.id })
            assertEquals(id, duplicate.schedule?.definitionId)
            assertEquals(original.schedule, duplicate.schedule)
            assertNull(fresh.schedule)
        } finally { AgentTaskDatabase.closeForTests() }
    }

    @Test fun notificationOnlyWorkflowDoesNotCheckModelAndReportsMissingMemoryAfterMissingInput() = runBlocking {
        val spec = AutomationSpec(steps = listOf(WorkflowStep("notify", WorkflowStepKind.NOTIFY, "Notify")),
            memorySubject = "conversation:source")
        val issues = AutomationSetupChecks.inspect(RuntimeEnvironment.getApplication(), "", "prompt", spec,
            AgentTaskRunKind.CHAT, "default") { assertEquals("conversation:source", it); false }
        assertEquals(listOf(AutomationSetupValidator.Issue.MissingInput, AutomationSetupValidator.Issue.Memory), issues)
    }

    @Test fun setupChecksDistinctTargetsAndDoesNotSwallowCancellation() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val calls = mutableListOf<String>()
        val checks = AutomationSetupValidator(
            checkModel = { profile, prompt ->
                calls += "$profile:$prompt"
                if (profile == "abort") throw kotlinx.coroutines.CancellationException("stop")
                error("unavailable")
            },
            agentEnabled = { _, _ -> error("unrelated remote check") },
            roomAvailable = { _, _ -> false },
        )
        val steps = listOf("first", "second").map { id ->
            WorkflowStep(id, WorkflowStepKind.AGENT, "title", prompt = "step", target = "main")
        }
        val issues = checks.inspect(context, "title", "task", AutomationSpec(steps), AgentTaskRunKind.CHAT, "default") { true }
        assertEquals(listOf("main:task\nstep"), calls)
        assertEquals(listOf(AutomationSetupValidator.Issue.Model("main")), issues)
        val failure = runCatching {
            checks.inspect(context, "title", "task", AutomationSpec(), AgentTaskRunKind.CHAT, "abort") { true }
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        val missing = checks.inspect(context, "title", "task", AutomationSpec(), AgentTaskRunKind.MEETING, "room") { true }
        assertEquals(listOf(AutomationSetupValidator.Issue.Room), missing)
    }
}
