package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.approval.executionAudit
import io.github.mangi.nexo.agent.model.ModelConfig

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.beforeChildToolCall

import android.app.Application
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.model.*
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicy
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.repository.*
import io.github.zhh_lgtm.nexo.kernel.api.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/** Controlled-provider integration: this executes the actual child loop and Android SQLite store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[36],application=Application::class)
class SubagentDurableExecutionTest {
    @Test fun failedChildReturnsOnlyLocallyVerifiedArtifactReferences() = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val reference = RunArtifactReference("verified-file", "report.txt", "text/plain")
        val executor = SubagentExecutor(
            conversationKey = "artifact-failure", parentController = AgentRunController(),
            configProvider = { _, _, _, _, _ ->
                ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY)
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentToolProtocol.ToolExecutor {
                AgentToolProtocol.ToolResult("""{"ok":true,"artifact_id":"forged"}""", artifacts = listOf(reference))
            },
            skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(), executionContext = null, onProgress = {},
            providerFactory = { object : AgentProviderClient {
                override val id = "artifact-fixture"
                override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false)
                var round = 0
                override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                    if (++round > 1) throw IllegalStateException("fixture failure")
                    onEvent(ProviderEvent.RequestStarted)
                    return ProviderResponse(JSONObject().put("role", "assistant").put("content", "")
                        .put("finish_reason", "tool_calls").put("tool_calls", JSONArray().put(
                            JSONObject().put("id", "read-1").put("type", "function").put("function",
                                JSONObject().put("name", "read_file").put("arguments", """{"path":"fixture.txt"}""")),
                        )))
                }
            } },
        )
        val result = executor.execute(1, AgentToolProtocol.ToolCall("artifact", "subagent", JSONObject()
            .put("subagent_type", "explore").put("prompt", "inspect fixture").put("description", "inspect").toString()))
        assertFalse(JSONObject(result.content).getBoolean("ok"))
        assertTrue(result.content.contains("fixture failure"))
        assertEquals(listOf(reference), result.artifacts)
        assertEquals("verified-file", JSONObject(result.content).getJSONArray("artifacts").getJSONObject(0).getString("id"))
    }

    @Test fun childSwitchesModelWithinFailedRoundWithoutReplayingTool() = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val backup = config.copy(providerId = "fallback-fixture", model = "backup-fixture")
        val gateway = ModelGateway()
        val attempts = mutableListOf<String>()
        var toolsExecuted = 0
        var primaryCalls = 0
        val executor = SubagentExecutor(
            conversationKey = "fallback-integration", parentController = AgentRunController(),
            configProvider = { _, _, _, _, _ ->
                ResolvedSubagentConfig(config, SubagentConfigSource.EXPLICIT, SubagentConfigSource.PRIMARY)
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentToolProtocol.ToolExecutor {
                toolsExecuted++
                AgentToolProtocol.ToolResult("""{"ok":true}""")
            },
            skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(), executionContext = null, onProgress = {},
            fallbackConfigsProvider = { _, _ -> listOf(backup) },
            providerFactory = { object : AgentProviderClient {
                override val id = "gateway-fixture"
                override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false)
                override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                    val selected = mutableSetOf<String>()
                    return gateway.execute(request, io.github.mangi.nexo.data.model.ModelPool.SUBAGENT, false,
                        { runController.preferredAlternates }, {},
                        { it.takeIf { candidate -> selected.add(candidate.config.model) } }, { _, _ -> }, {}, onEvent,
                    ) { actual, emit ->
                        attempts += actual.config.model
                        emit(ProviderEvent.RequestStarted)
                        if (actual.config.model == config.model && ++primaryCalls == 1) {
                            ProviderResponse(JSONObject().put("role", "assistant").put("content", "")
                                .put("finish_reason", "tool_calls").put("tool_calls", JSONArray().put(
                                    JSONObject().put("id", "read-1").put("type", "function").put("function",
                                        JSONObject().put("name", "read_file").put("arguments", """{"path":"fixture.txt"}""")),
                                )))
                        } else if (actual.config.model == config.model) {
                            throw AgentModelFailure.http(503, "unavailable")
                        } else {
                            ProviderResponse(JSONObject().put("role", "assistant").put("content", "finished")
                                .put("finish_reason", "stop"))
                        }
                    }
                }
            } },
        )
        val result = executor.execute(1, AgentToolProtocol.ToolCall("fallback", "subagent", JSONObject()
            .put("subagent_type", "explore").put("prompt", "inspect fixture").put("description", "inspect").toString()))
        assertTrue(result.content, JSONObject(result.content).getBoolean("ok"))
        assertEquals(listOf(config.model, config.model, backup.model), attempts)
        assertEquals(1, toolsExecuted)
    }
    @Test fun researchOnlyChildCannotExpandAccessViaOverridesResumeOrNestedCalls() = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        for (mode in listOf(RunMode.PLAN)) {
            val key = "research-$mode"
            val parent = AgentRunController()
            parent.workflowPolicy = WorkflowRunPolicy(mode, "parent", key, reviewOnly = true) { WorkflowSnapshot(key) }
            val session = SubagentSessionStore.create(key, SubagentProfile.CODER)
            SubagentSessionStore.releaseRunning(key, session)
            val dispatched = mutableListOf<String>()
            val rejected = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            val transport = provider()
            val executor = SubagentExecutor(
                conversationKey = key, parentController = parent,
                configProvider = { _, _, _, _, _ ->
                    // Even a parent approval after dispatch cannot authorize the earlier read-only delegation.
                    parent.workflowPolicy = null
                    ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY,
                        toolsOverride = listOf("*"))
                },
                capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
                baseToolExecutor = AgentToolProtocol.ToolExecutor { call ->
                    dispatched += call.name
                    if (call.name == "read_file") {
                        for (name in listOf("write_file", "terminal", "mcp_unverified", "goal_manage")) {
                            val result = requireNotNull(RuntimeInvocationScope.nestedToolExecutor)
                                .execute(AgentToolProtocol.ToolCall("nested-$name", name, "{}"))
                            rejected += JSONObject(result.content).optString("code")
                        }
                    }
                    AgentToolProtocol.ToolResult("""{"ok":true,"text":"fixture"}""")
                },
                skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED, mcpTools = JSONArray(),
                executionContext = null, onProgress = {},
                providerFactory = { object : AgentProviderClient by transport {
                    override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                        for (i in 0 until request.tools.length()) {
                            seen += request.tools.getJSONObject(i).getJSONObject("function").getString("name")
                        }
                        return transport.complete(request, runController, onEvent)
                    }
                } },
            )
            val result = executor.execute(1, AgentToolProtocol.ToolCall("spawn", "subagent", JSONObject()
                .put("resume", session.subagentId).put("tools", JSONArray().put("*"))
                .put("prompt", "读取附件").put("description", "检查").toString()))
            assertTrue(result.content, JSONObject(result.content).optBoolean("ok"))
            assertTrue(seen.toString(), "read_file" in seen)
            assertTrue(seen.toString(), seen.none { it in setOf("write_file", "terminal", "mcp_unverified", "goal_manage") })
            assertEquals(listOf("read_file"), dispatched)
            assertEquals(List(4) { "SUBAGENT_TOOL_FORBIDDEN" }, rejected)
        }
    }

    @Test fun failureDuringFirstProgressNotificationReleasesAttemptAndKeepsResumeHistory() = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val key = "progress-error"
        val entry = SubagentSessionStore.create(key, SubagentProfile.CODER)
        val history = listOf(ConversationMessage("user", "保留上一轮"))
        SubagentSessionStore.complete(key, entry, history)
        val executor = SubagentExecutor(
            conversationKey = key, parentController = AgentRunController(),
            configProvider = { _, _, _, _, _ -> ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY) },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentToolProtocol.ToolExecutor { error("unexpected tool") },
            skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED, mcpTools = JSONArray(),
            executionContext = null, onProgress = { error("progress failed") }, providerFactory = { error("unexpected request") },
        )
        val failure = runCatching { executor.execute(1, AgentToolProtocol.ToolCall("spawn", "subagent", JSONObject()
            .put("resume", entry.subagentId).put("prompt", "继续").put("description", "测试").toString())) }.exceptionOrNull()
        assertEquals("progress failed", failure?.message)
        val released = checkNotNull(SubagentSessionStore.get(key, entry.subagentId))
        assertFalse(released.running.get())
        assertEquals(history, released.history)
        val resumed = checkNotNull(SubagentSessionStore.resume(key, released))
        SubagentSessionStore.releaseRunning(key, resumed)
    }

    @Test fun resumedChildOfCloudParentFiltersItsSessionAndTheConversationHistoryTool() = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val key = "child-history-privacy"
        val parent = AgentRunController()
        val session = SubagentSessionStore.create(key, SubagentProfile.CODER)
        val prior = listOf(ConversationMessage("user", "PRIVATE_CHILD", onDeviceOnly = true),
            ConversationMessage("assistant", "PRIVATE_ANSWER"), ConversationMessage("user", "public-child"))
        SubagentSessionStore.complete(key, session, prior)
        val historyTool = io.github.mangi.nexo.agent.tool.ConversationHistoryTool.forRun("parent", parent) { prior }
        var calls = 0
        val transport = object : AgentProviderClient by provider() {
            override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                assertFalse(request.messages.toString().contains("PRIVATE_"))
                assertTrue(request.messages.toString().contains("public-child"))
                val out = JSONObject().put("role", "assistant")
                if (++calls == 1) out.put("content", "").put("finish_reason", "tool_calls").put("tool_calls", JSONArray(
                    """[{"id":"read","type":"function","function":{"name":"conversation_history","arguments":"{}"}}]"""))
                else {
                    val tail = request.messages.getJSONObject(request.messages.length() - 1)
                    assertTrue(tail.getBoolean(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER))
                    assertTrue(tail.getString("content").contains("Meter ctx="))
                    val receipt = request.messages.getJSONObject(request.messages.length() - 2)
                    assertEquals("read", receipt.getString("tool_call_id"))
                    val text = receipt.getString("content")
                    assertEquals(1, JSONObject(text).getInt("total_messages"))
                    out.put("content", "public-child").put("finish_reason", "stop")
                }
                return ProviderResponse(out)
            }
        }
        val executor = SubagentExecutor(conversationKey = key, parentController = parent,
            configProvider = { _, _, _, _, _ -> ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY,
                toolsOverride = listOf(AgentConversationToolCatalog.READ_HISTORY)) },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) }, baseToolExecutor = historyTool,
            skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray().put(AgentConversationToolCatalog.schema()), executionContext = null,
            onProgress = {}, providerFactory = { transport })
        val result = executor.execute(1, AgentToolProtocol.ToolCall("spawn", "subagent", JSONObject().put("resume", session.subagentId)
            .put("description", "fixture").put("prompt", "独立问题").toString()))
        assertEquals(result.content, "public-child", JSONObject(result.content).optString("summary"))
        assertEquals(2, calls)
        assertEquals(prior, session.history.take(prior.size))
    }

    @Test fun childExtensionsAreOwnedByTheChildAndCannotUseItsNativeExecutorToEscapeTheProfile() = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val parent = AgentRunController()
        var denied = ""; var closed = false; var intercepted = 0
        val executor = SubagentExecutor(conversationKey = "child-hooks", parentController = parent,
            configProvider = { _, _, _, _, _ -> ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY) },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentToolProtocol.ToolExecutor { AgentToolProtocol.ToolResult("{\"ok\":true}") },
            skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED, mcpTools = JSONArray(), executionContext = null,
            onProgress = {}, providerFactory = { provider() }, extensionsFactory = { child, native, _ ->
                assertNotSame(parent, child)
                val rejected = runBlocking { native.execute(AgentToolProtocol.ToolCall("hook-write", "write_file", "{\"path\":\"no\",\"content\":\"no\"}")) }
                denied = JSONObject(rejected.content).getString("code")
                object : AgentRunExtensions {
                    override fun intercept(call: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult? { intercepted++; return null }
                    override fun close() { closed = true }
                }
            })
        val result = executor.execute(1, AgentToolProtocol.ToolCall("spawn-hooks", "subagent", JSONObject().put("subagent_type", "explore")
            .put("prompt", "fixture").put("description", "fixture").toString()))
        assertTrue(result.content, JSONObject(result.content).getBoolean("ok"))
        assertEquals("SUBAGENT_TOOL_FORBIDDEN", denied); assertTrue(intercepted > 0); assertTrue(closed)
    }
    @Test fun aNestedPackageCannotUseTheParentExecutorToBypassTheActualChildProfile() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        var executions = 0
        var denied: String? = null
        val executor = SubagentExecutor(conversationKey = "nested-package-policy", parentController = AgentRunController(),
            configProvider = { _, _, _, _, _ -> ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY) },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentToolProtocol.ToolExecutor {
                executions++
                val nested = requireNotNull(RuntimeInvocationScope.nestedToolExecutor).execute(AgentToolProtocol.ToolCall("nested-write", "write_file", "{\"path\":\"blocked.txt\",\"content\":\"no\"}"))
                denied = JSONObject(nested.content).optString("code")
                AgentToolProtocol.ToolResult("{\"ok\":true,\"text\":\"read fixture\"}")
            },
            skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED, mcpTools = JSONArray(),
            executionContext = null, onProgress = {}, providerFactory = { provider() })
        val result = executor.execute(1, AgentToolProtocol.ToolCall("spawn-nested", "subagent", JSONObject().put("subagent_type", "explore")
            .put("prompt", "inspect fixture").put("description", "fixture").toString()))
        assertTrue(result.content, JSONObject(result.content).getBoolean("ok"))
        assertEquals("SUBAGENT_TOOL_FORBIDDEN", denied)
        assertEquals(1, executions)
    }

    @Test fun actualParentAndChildProvidersShareTheTotalRequestAllowance() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        io.github.mangi.nexo.agent.permission.AgentPermissionPolicy.setMode(io.github.zhh_lgtm.nexo.approval.AgentPermissionMode.MANUAL_APPROVAL)
        NexoExecutionStore(context).use { store ->
            val api = NexoRunApplicationApi(store, RuntimeRunRegistry<RuntimeServiceRun>()) {}
            val parentController = AgentRunController()
            val legacy = AgentRuntimeWire.RunRequest("shared-requests", "fixture", config, images = emptyList())
            lateinit var parent: NexoExecutionRecorder
            api.admit(legacy, resolveContext = { NexoRunContext(goalId = GoalId("shared-goal"), goalBudget = RunBudget(hardRounds = 3)) }) { recorder ->
                parent = recorder; recorder.bindController(parentController)
                RuntimeServiceRun(legacy, AgentRuntimeSession(legacy.runId, parentController, executionRequest = recorder.request))
            }
            parent.start()
            val request = ProviderRequest(config, JSONArray().put(JSONObject().put("role", "user").put("content", "fixture")), JSONArray())
            BudgetedAgentProvider.wrap(provider()).complete(request, parentController) {}
            val executor = SubagentExecutor(conversationKey = "shared-model-budget", parentController = parentController,
                configProvider = { _, _, _, _, _ -> ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY) },
                capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
                baseToolExecutor = AgentToolProtocol.ToolExecutor { AgentToolProtocol.ToolResult("""{"ok":true,"text":"fixture result"}""") },
                skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED, mcpTools = JSONArray(),
                executionContext = null, onProgress = {},
                childExecutionFactory = { operation, session, budget, controller -> api.openChild(parent.request.runId, operation, session, budget, controller) },
                providerFactory = { provider() })
            val result = executor.execute(1, AgentToolProtocol.ToolCall("spawn", "subagent", JSONObject().put("subagent_type", "explore")
                .put("prompt", "inspect fixture").put("description", "fixture").toString()))
            assertTrue(result.content, JSONObject(result.content).getBoolean("ok"))
            val child = store.recent().single { it.request.parentRunId != null }
            assertEquals(3L, store.modelBudgetTotals(parent.request.runId).requests)
            assertEquals(1, store.modelBudgetRequests(parent.request.runId).size)
            assertEquals(2, store.modelBudgetRequests(child.request.runId).size)
            assertEquals(RunState.SUCCEEDED, child.state)
            val exhausted = async(Dispatchers.Default) {
                runCatching { BudgetedAgentProvider.wrap(provider()).complete(request, parentController) {} }
            }
            try {
                val prompt = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertTrue(prompt.capabilityId.startsWith("run_budget:extend:"))
                assertEquals(RunState.WAITING_AUTH, store.find(parent.request.runId)?.state)
                assertEquals(3L, store.modelBudgetTotals(parent.request.runId).requests)
                assertTrue(NexoAppControlConfirmation.reject(prompt.id))
                val failure = withTimeout(5_000) { exhausted.await() }.exceptionOrNull()
                assertEquals("RUN_BUDGET_EXTENSION_NOT_APPROVED", (failure as AgentModelFailure).code)
                assertEquals(3L, store.modelBudgetTotals(parent.request.runId).requests)
                assertFalse(parentController.isUserCancelled)
            } finally {
                NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
                exhausted.cancelAndJoin()
                parent.finish(AgentRuntimeWire.RunResult(legacy.runId, false, "", "budget reached"), false)
            }
        }
    }

    private val config=ModelConfig(baseUrl="https://fixture.invalid",apiKey="PRIVATE_CONFIG_KEY",
        model="fixture",systemPrompt="",terminalTools=true,browserTools=false,autoCompactionEnabled=false)

    @Test fun actualChildToolApprovalBelongsOnlyToTheChildRun() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        NexoExecutionStore(context).use { store ->
            val parent = RunRequest(RunId("approval-parent"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"))
            val parentController = AgentRunController()
            val parentRecorder = NexoExecutionRecorder(store, parent)
            parentRecorder.bindController(parentController)
            parentRecorder.start()
            val api = NexoRunApplicationApi(store, RuntimeRunRegistry<RuntimeServiceRun>()) {}
            val executor = SubagentExecutor(
                conversationKey = "child-approval", parentController = parentController,
                configProvider = { _, _, _, _, _ -> ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY) },
                capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
                baseToolExecutor = AgentToolProtocol.ToolExecutor {
                    val reply = NexoAppControlRegistry.tool.execute(context, JSONObject()
                        .put("action", "execute").put("id", "settings.memory.clear"))
                    assertEquals(reply, "USER_CANCELLED", JSONObject(reply).optString("code"))
                    AgentToolProtocol.ToolResult(reply)
                },
                skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED,
                mcpTools = JSONArray(), executionContext = null, onProgress = {},
                childExecutionFactory = { operation, session, budget, controller ->
                    api.openChild(parent.runId, operation, session, budget, controller)
                }, providerFactory = { provider() },
            )
            val execution = async(Dispatchers.Default) {
                RuntimeInvocationScope.withControllerSuspend(parentController) {
                    executor.execute(1, AgentToolProtocol.ToolCall("spawn-approval", "subagent", JSONObject()
                        .put("subagent_type", "explore").put("prompt", "fixture").put("description", "fixture").toString()))
                }
            }
            try {
                val approval = withTimeout(5_000) {
                    val pending = async { NexoAppControlConfirmation.pending.filterNotNull().first() }
                    try {
                        kotlinx.coroutines.selects.select<io.github.mangi.nexo.agent.control.NexoAppControlConfirmationRequest> {
                            pending.onAwait { it }
                            execution.onAwait { error("Child completed before approval: " + it.content) }
                        }
                    } finally {
                        pending.cancel()
                    }
                }
                val child = store.recent().single { it.request.parentRunId == parent.runId }
                assertEquals(RunState.WAITING_AUTH, child.state)
                assertEquals(RunState.RUNNING, store.find(parent.runId)?.state)
                assertFalse(parentController.waitingForApproval)
                assertTrue(store.timeline(parent.runId).none { it.event.type == RunEventType.APPROVAL_REQUIRED })
                NexoAppControlConfirmation.cancel(approval.id)
                val result = withTimeout(5_000) { execution.await() }
                assertTrue(result.content, JSONObject(result.content).getBoolean("ok"))
                val approvalItem = store.items(child.request.runId).single { it.kind == ItemKind.APPROVAL }
                assertEquals(RunState.FAILED, approvalItem.state)
                assertNotNull(approvalItem.completedAt)
                assertEquals(RunState.SUCCEEDED, store.find(child.request.runId)?.state)
                assertEquals(RunState.RUNNING, store.find(parent.runId)?.state)
            } finally {
                parentController.cancel()
                execution.cancelAndJoin()
                NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
                parentRecorder.finish(AgentRuntimeWire.RunResult("approval-parent", false, "", "fixture stopped"), true)
            }
        }
    }

    @Test fun actualChildLoopHasIndependentRunItemsCheckpointAndParentLink() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        NexoExecutionStore(context).use { store ->
            val parent=RunRequest(RunId("parent"),RunSource.CHAT,RunMode.CHAT,HostId("native-android"),
                sessionId=SessionId("session"),budget=RunBudget(hardRounds=8,hardToolCalls=5,hardDurationMs=60_000))
            val parentRecorder=NexoExecutionRecorder(store,parent)
            parentRecorder.start()
            val api=NexoRunApplicationApi(store,RuntimeRunRegistry<RuntimeServiceRun>()) {}
            val audit = AgentToolExecutionAudit(
                ApprovalLearningStore(context),
                RuntimeInvocationScope::withDeviceExecutionTrace,
                RuntimeInvocationScope::withDeviceExecutionTraceSuspend,
            )
            val parentController = AgentRunController().apply { recordSourcePlugins(setOf("fixture.plugin")) }
            var executed=0
            val executor=SubagentExecutor(
                conversationKey="durable-integration",parentController=parentController,
                configProvider={_,_,_,_,_->ResolvedSubagentConfig(config,SubagentConfigSource.PRIMARY,SubagentConfigSource.PRIMARY,maxToolCalls=3)},
                capabilitiesProvider={AgentToolCapabilities(rootAvailable=false)},
                baseToolExecutor=AgentToolProtocol.ToolExecutor { call ->
                    val child = requireNotNull(RuntimeInvocationScope.controller)
                    audit.execute(requireNotNull(child.executionIdentity).runId.value, child, call) { dispatched ->
                        dispatched(call, "native-android")
                        executed++
                        AgentToolProtocol.ToolResult("""{"ok":true,"text":"fixture file"}""")
                    }
                },
                skillContext=SkillContext.EMPTY,memoryContext=AgentMemoryContext.DISABLED,
                mcpTools=JSONArray(),executionContext=null,onProgress={},
                childExecutionFactory={operation,session,budget,controller->api.openChild(parent.runId,operation,session,budget,controller)},
                recordRejectedChildTool = { call, child ->
                    audit.rejected(requireNotNull(child.executionIdentity).runId.value, child, call)
                },
                extensionsFactory = { _, native, _ ->
                    val blocked = runBlocking { native.execute(AgentToolProtocol.ToolCall("blocked", "write_file", "{}")) }
                    assertEquals("SUBAGENT_TOOL_FORBIDDEN", JSONObject(blocked.content).optString("code"))
                    AgentRunExtensions.NONE
                },
                providerFactory={provider()},
            )
            val result=executor.execute(1,AgentToolProtocol.ToolCall("spawn-1","subagent",JSONObject()
                .put("subagent_type","explore").put("prompt","read a fixture").put("description","inspect fixture").toString()))
            assertTrue(result.content,JSONObject(result.content).getBoolean("ok"))
            assertEquals(1,executed)
            val child=store.recent().single { it.request.source==RunSource.SUBAGENT }
            assertEquals(parent.runId,child.request.parentRunId)
            assertEquals(RunState.SUCCEEDED,child.state)
            assertEquals(3,child.request.budget.hardToolCalls)
            assertTrue(child.request.budget.hardDurationMs!!<=60_000)
            assertNotEquals(parent.runId,child.request.runId)
            assertTrue(store.items(child.request.runId).any { it.kind==ItemKind.TOOL_CALL && it.state==RunState.SUCCEEDED })
            val cp=store.checkpoint(child.request.runId)!!
            assertTrue(cp.payload.contains("fixture file"))
            assertFalse(cp.payload.contains("PRIVATE_CONFIG_KEY"))
            assertTrue(store.timeline(parent.runId).none { it.fact.toolName=="read_file" })
            assertEquals(RunState.RUNNING,store.find(parent.runId)?.state)
            io.github.mangi.nexo.storage.NexoRunDatabase.closeForTests()
            val receipts = executionAudit(context).records().filter { it.optString("type") == "execution_result" }
            assertEquals(listOf("not_dispatched", "returned"), receipts.map { it.getString("outcome") })
            assertTrue(receipts.all { it.getString("run_id") == child.request.runId.value })
            assertTrue(receipts.all { it.getJSONArray("source_plugin_ids").getString(0) == "fixture.plugin" })
            assertFalse(receipts[0].has("handler_host"))
            assertEquals("native-android", receipts[1].getString("handler_host"))
        }
    }

    @Test fun canonicalChildCancellationReleasesItsControllerWithoutCancellingParent() {
        NexoExecutionStore(RuntimeEnvironment.getApplication()).use { store ->
            val parent=RunRequest(RunId("parent-cancel"),RunSource.CHAT,RunMode.CHAT,HostId("native-android"),budget=RunBudget(hardRounds=2))
            val recorder=NexoExecutionRecorder(store,parent);recorder.start()
            val api=NexoRunApplicationApi(store,RuntimeRunRegistry<RuntimeServiceRun>()) { error("must not cancel parent") }
            val controller=AgentRunController()
            val child=api.openChild(parent.runId,"operation","child-session",RunBudget(hardRounds=9),controller)
            assertEquals(2,child.request.budget.hardRounds)
            child.start()
            api.cancel(child.request.runId,"local user")
            assertTrue(controller.isUserCancelled)
            child.finish(AgentRuntimeWire.RunResult("operation",false,"","stopped"),cancelled=true)
            assertEquals(RunState.CANCELLED,store.find(child.request.runId)?.state)
            assertEquals(RunState.RUNNING,store.find(parent.runId)?.state)
        }
    }

    @Test fun childCannotExceedTheParentsSharedToolAllowanceAndPreservesBudgetFailure() = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        NexoExecutionStore(RuntimeEnvironment.getApplication()).use { store ->
            val budget=RunBudget(hardRounds=8,hardToolCalls=1,hardDurationMs=60_000)
            val parent=RunRequest(RunId("aggregate-parent"),RunSource.CHAT,RunMode.CHAT,HostId("native-android"),budget=budget)
            NexoExecutionRecorder(store,parent).start()
            val api=NexoRunApplicationApi(store,RuntimeRunRegistry<RuntimeServiceRun>()) {}
            val controller=AgentRunController()
            val guard=AgentRunBudgetGuard(budget)
            guard.beforeToolCall() // Parent already spent its allowance dispatching this child.
            var executed=false
            val executor=SubagentExecutor(
                conversationKey="aggregate-integration",parentController=controller,
                configProvider={_,_,_,_,_->ResolvedSubagentConfig(config,SubagentConfigSource.PRIMARY,SubagentConfigSource.PRIMARY)},
                capabilitiesProvider={AgentToolCapabilities(rootAvailable=false)},
                baseToolExecutor=AgentToolProtocol.ToolExecutor { executed=true;error("must not execute") },
                skillContext=SkillContext.EMPTY,memoryContext=AgentMemoryContext.DISABLED,mcpTools=JSONArray(),
                executionContext=null,onProgress={},authorizeChildTool={_,_->guard.beforeChildToolCall(controller);null},
                childExecutionFactory={operation,session,childBudget,child->api.openChild(parent.runId,operation,session,childBudget,child)},
                providerFactory={provider()},
            )
            val failure=assertThrows(AgentModelFailure::class.java) { runBlocking { executor.execute(1,
                AgentToolProtocol.ToolCall("spawn","subagent",JSONObject().put("subagent_type","explore")
                    .put("prompt","fixture").put("description","fixture").toString())) } }
            assertEquals("RUN_BUDGET_EXCEEDED_TOOL_CALLS",failure.code)
            assertFalse(executed)
            assertFalse(controller.isUserCancelled)
            assertEquals(RunState.FAILED,store.recent().single { it.request.parentRunId==parent.runId }.state)
        }
    }

    @Test fun childResponseBasedOnOldTaskCannotStartItsToolAfterParentCorrection() = runBlocking {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val parent = AgentRunController()
        var dispatched = 0
        val executor = SubagentExecutor(
            conversationKey = "child-steering-fixture", parentController = parent,
            configProvider = { _, _, _, _, _ ->
                ResolvedSubagentConfig(config, SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY)
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentToolProtocol.ToolExecutor {
                dispatched++
                AgentToolProtocol.ToolResult("""{"ok":true}""")
            },
            skillContext = SkillContext.EMPTY, memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(), executionContext = null, onProgress = {},
            providerFactory = { provider { assertTrue(parent.steer("先别读附件")) } },
        )
        val result = executor.execute(1, AgentToolProtocol.ToolCall("child-late", "subagent", JSONObject()
            .put("subagent_type", "explore").put("prompt", "读取附件").put("description", "读取").toString()))
        assertFalse(JSONObject(result.content).getBoolean("ok"))
        assertEquals(0, dispatched)
        assertEquals("先别读附件", parent.pollSteeringMessage()?.text)
        assertFalse(parent.isCancelled)
    }

    private fun provider(beforeFirstResponse: (() -> Unit)? = null)=object:AgentProviderClient {
        override val id="controlled-fixture"
        override val capabilities=ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS,true,true,false,false,false,false)
        var round=0
        override fun complete(request: ProviderRequest,runController: AgentRunController,onEvent:(ProviderEvent)->Unit):ProviderResponse {
            round++
            if (round == 1) beforeFirstResponse?.invoke()
            onEvent(ProviderEvent.RequestStarted)
            val message=JSONObject().put("role","assistant").put("content",if(round==1) "" else "fixture analyzed")
                .put("finish_reason",if(round==1) "tool_calls" else "stop")
            if(round==1) message.put("tool_calls",JSONArray().put(JSONObject().put("id","read-1").put("type","function")
                .put("function",JSONObject().put("name","read_file").put("arguments","""{"path":"fixture.txt"}"""))))
            return ProviderResponse(message)
        }
    }
}
