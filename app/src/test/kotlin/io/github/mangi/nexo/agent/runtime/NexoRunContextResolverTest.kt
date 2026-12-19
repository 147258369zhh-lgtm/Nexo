package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import android.app.Application
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.fork.projects.*
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoRunContextResolverTest {
    @Test fun ownerResourceChoicesStaySeparateFromGoalAndProfileConstraints() {
        val prefsApi = io.github.mangi.nexo.config.Prefs
        prefsApi.initLocal(context)
        val prefs = checkNotNull(prefsApi.localAgentPreferences())
        val resolver = NexoRunContextResolver(context)
        fun budget(request: AgentRuntimeWire.RunRequest) = NexoRunMapper.fromLegacy(request, context = resolver.resolve(request)).request.budget
        assertNull(budget(legacy(mode = "CHAT")).hardRounds)
        prefs.edit().putBoolean(io.github.mangi.nexo.config.Prefs.Keys.AGENT_MAIN_RESOURCE_LIMIT, true)
            .putBoolean(io.github.mangi.nexo.config.Prefs.Keys.AGENT_CHILD_RESOURCE_LIMIT, true)
            .commit()
        assertEquals(64, budget(legacy(mode = "CHAT")).hardRounds)
        val child = AgentRunResourceSettings.childBudget(RunBudget(hardToolCalls = 8))
        assertEquals(8, child.hardToolCalls)
        assertEquals(32, child.hardRounds)
        prefs.edit().putBoolean(io.github.mangi.nexo.config.Prefs.Keys.AGENT_BACKGROUND_RESOURCE_LIMIT, true).commit()
        val automation = legacy().let { it.copy(handoff = AgentRuntimeWire.EntryHandoff(it.runId, "scheduled_task", "fixture")) }
        assertEquals(80, budget(automation).hardRounds)
        prefs.edit().putBoolean(io.github.mangi.nexo.config.Prefs.Keys.AGENT_BACKGROUND_RESOURCE_LIMIT, false).commit()
        assertNull(budget(automation).hardRounds)
        assertEquals(64, budget(legacy()).hardRounds)
    }

    @Test fun corruptGoalCannotSilentlyExpandTheBudgetOrStartANewRun() {
        val workflow = GoalPlanNotepadStore.get(context)
        assertTrue(workflow.goalManage("context-chat", JSONObject().put("action", "create").put("objective", "fixture")).getBoolean("ok"))
        val directory = java.io.File(context.filesDir, "workflow-state")
        directory.listFiles()!!.single().writeText("{broken", Charsets.UTF_8)
        NexoExecutionStore(context).use { store ->
            val api = NexoRunApplicationApi(store, RuntimeRunRegistry<RuntimeServiceRun>()) {}
            assertThrows(Exception::class.java) {
                api.admit(legacy(), resolveContext = NexoRunContextResolver(context)::resolve) { error("must not execute") }
            }
            assertTrue(store.recent().isEmpty())
        }
    }
    private val context get() = RuntimeEnvironment.getApplication()
    private fun legacy(id: String = "context-run", conversation: String = "context-chat", mode: String = "GOAL") =
        AgentRuntimeWire.RunRequest(id, "fixture", ModelConfig(
            baseUrl = "https://fixture.invalid", apiKey = "private", model = "fixture", systemPrompt = ""),
            images = emptyList(), handoff = AgentRuntimeWire.EntryHandoff(id, "agent_ui",
                AgentUiHandoffPayload(conversation, workflowMode = mode).toJson()))

    @After fun close() {
        ProjectDatabase.closeForTests()
        NexoDatabase.closeForTests()
    }

    private fun project(name: String) = runBlocking(Dispatchers.IO) {
        ProjectRepository.create(context, ProjectDraft(name, "fixture", "root:$name", name, "fixture"))
    }

    @Test fun legacyBindingsDoNotAffectAdmissionAndGoalMetadataStaysCommitted() {
        val oldProject = project("first")
        val newProject = project("second")
        val legacy = legacy()
        val workflow = GoalPlanNotepadStore.get(context)
        val goal = workflow.goalManage("context-chat", JSONObject().put("action", "create")
            .put("objective", "fixture objective").put("soft_rounds", 1).put("hard_rounds", 2)
            .put("soft_tool_calls", 1).put("hard_tool_calls", 2))
        assertTrue(goal.toString(), goal.getBoolean("ok"))
        val goalId = GoalId(goal.getJSONObject("goal").getString("goal_id"))
        runBlocking(Dispatchers.IO) { ProjectRepository.bindSubject(context, oldProject, ProjectSubjectType.CONVERSATION, "context-chat") }
        NexoExecutionStore(context).use { store ->
            val registry = RuntimeRunRegistry<RuntimeServiceRun>()
            val api = NexoRunApplicationApi(store, registry) {}
            val resolver = NexoRunContextResolver(context)
            var resolutions = 0
            val admitted = api.admit(legacy, resolveContext = { resolutions++; resolver.resolve(it) }) { recorder ->
                RuntimeServiceRun(legacy, AgentRuntimeSession(legacy.runId, AgentRunController(), executionRequest = recorder.request,
                    executionStartRecorder = recorder::start))
            } as RuntimeRunRegistry.Admission.Accepted
            val canonical = admitted.run.session.executionRequest!!
            assertNull(canonical.projectId)
            assertEquals(goalId, canonical.goalId)
            assertEquals(2, canonical.budget.hardRounds)
            assertEquals(2, canonical.budget.hardToolCalls)
            assertEquals(canonical, store.find(canonical.runId)?.request)
            runBlocking(Dispatchers.IO) { ProjectRepository.bindSubject(context, newProject, ProjectSubjectType.CONVERSATION, "context-chat") }
            assertTrue(api.admit(legacy, resolveContext = { resolutions++; resolver.resolve(it) }) { error("duplicate") }
                is RuntimeRunRegistry.Admission.Duplicate)
            assertEquals(1, resolutions)
            assertNull(store.find(canonical.runId)?.request?.projectId)
            admitted.run.session.beginExecution()
            val child = api.openChild(canonical.runId, "child", "child-session", RunBudget(hardRounds = 100), AgentRunController())
            assertNull(child.request.projectId)
            assertEquals(goalId, child.request.goalId)
            assertEquals(2, child.request.budget.hardRounds)
            var snapshot: AgentRunTelemetrySnapshot? = null
            AgentRunTelemetry(legacy, projectId = canonical.projectId, onSnapshot = { snapshot = it })
            assertNull(snapshot?.projectId)
            assertNull(resolver.resolve(legacy.copy(runId = "next-run")).projectId)
        }
    }

    @Test fun busyAdmissionDoesNotInitializeOrResolveTheRejectedContext() {
        NexoExecutionStore(context).use { store ->
            val registry = RuntimeRunRegistry<RuntimeServiceRun>()
            val api = NexoRunApplicationApi(store, registry) {}
            val first = legacy()
            api.admit(first) { recorder -> RuntimeServiceRun(first, AgentRuntimeSession(first.runId, AgentRunController(), executionRequest = recorder.request)) }
            val rejected = api.admit(legacy("other-run"), resolveContext = { error("must not initialize busy run") }) {
                error("must not execute busy run")
            } as RuntimeRunRegistry.Admission.Rejected
            assertEquals("CONVERSATION_BUSY", rejected.code)
            assertEquals(1, store.recent().size)
        }
    }

    @Test fun ordinaryChatDoesNotInheritAnUnrelatedGoalBudgetAndMeetingIgnoresLegacyBinding() {
        val project = project("meeting")
        runBlocking(Dispatchers.IO) { ProjectRepository.bindSubject(context, project, ProjectSubjectType.MEETING, "room") }
        val store = GoalPlanNotepadStore.get(context)
        assertTrue(store.goalManage("context-chat", JSONObject().put("action", "create").put("objective", "fixture")).getBoolean("ok"))
        val resolver = NexoRunContextResolver(context)
        val chat = resolver.resolve(legacy(mode = "CHAT"))
        assertNull(chat.goalId)
        assertNull(chat.goalBudget)
        val meeting = legacy().copy(handoff = AgentRuntimeWire.EntryHandoff("meeting", "meeting", "room"))
        assertNull(resolver.resolve(meeting).projectId)
        assertNull(resolver.resolve(meeting).goalId)
    }
}
