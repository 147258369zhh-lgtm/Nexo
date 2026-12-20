package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import android.app.Application
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.mangi.nexo.agent.model.*
import io.github.mangi.nexo.agent.tool.AgentLocalTools
import io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RunUserInputTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val arguments get() = JSONObject().put("question", "Choose the report format")
        .put("options", JSONArray(listOf("PDF", "Markdown"))).put("allow_free_text", false)
    @Before fun setup() { Prefs.initLocal(context); SettingsDataStore.init(context) }

    @Test fun actualLoopWaitsForAnAnswerThenUsesItInTheNextModelTurnWithoutRestarting() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController()
            val run = request("input-loop")
            val recorder = NexoExecutionRecorder(store, run)
            recorder.bindController(controller); recorder.start(); recorder.prepareInput(emptyList(), "Create a report", 0)
            var calls = 0
            val provider = object : AgentProviderClient {
                override val id = "input-fixture"
                override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false)
                override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                    calls++
                    onEvent(ProviderEvent.RequestStarted)
                    if (calls > 1) {
                        val received = (0 until request.messages.length()).map(request.messages::getJSONObject)
                            .single { it.optString("role") == "tool" }
                        assertEquals("Markdown", JSONObject(received.getString("content")).getString("answer"))
                    }
                    return if (calls == 1) ProviderResponse(JSONObject().put("role", "assistant").put("content", "")
                        .put("finish_reason", "tool_calls").put("tool_calls", JSONArray().put(JSONObject().put("id", "ask-format")
                            .put("type", "function").put("function", JSONObject().put("name", REQUEST_USER_INPUT_TOOL).put("arguments", arguments.toString())))))
                    else ProviderResponse(JSONObject().put("role", "assistant").put("content", "Report prepared as requested"))
                }
            }
            AgentLocalTools(context, AndroidAgentLogger, rootAvailable = { false }).use { tools ->
                val task = async(Dispatchers.IO) {
                    AgentModelClient.complete(ModelConfig(baseUrl = "https://fixture.invalid", apiKey = "fixture",
                        model = "fixture", systemPrompt = "fixture", supportsTools = true, browserTools = false, terminalTools = false,
                        subagentTools = false, autoCompactionEnabled = false), "Create a report",
                        AgentToolProtocol.ToolExecutor { call -> RuntimeInvocationScope.withControllerSuspend(controller) { tools.execute(call) } },
                        provider = provider, runController = controller, runBudget = run.budget,
                        onEvent = recorder::record, onTranscript = { recorder.saveCheckpoint(it, null) })
                }
                try {
                    val pending = withTimeout(5000) { RunUserInput.pending.first { it.isNotEmpty() }.single() }
                    assertEquals(RunState.WAITING_USER, store.find(run.runId)!!.state)
                    assertTrue(controller.waitingForUser)
                    val registry = RuntimeRunRegistry<RuntimeServiceRun>()
                    val wire = AgentRuntimeWire.RunRequest("input-loop", "fixture", ModelConfig(
                        baseUrl = "https://fixture.invalid", apiKey = "", model = "fixture", systemPrompt = ""), emptyList())
                    registry.admit(wire) { RuntimeServiceRun(wire, AgentRuntimeSession(wire.runId, controller)).also { it.prepared(wire) } }
                    assertEquals(AgentRuntimeWire.RunPhase.WaitingForInput, registry.snapshots().single().phase)
                    assertEquals(1, calls); assertFalse(task.isCompleted)
                    assertFalse(RunUserInput.answer(pending.part.requestId, "Unexpected"))
                    assertTrue(RunUserInput.answer(pending.part.requestId, "Markdown"))
                    val response = withTimeout(5000) { task.await() }
                    assertEquals("Report prepared as requested", response.content)
                    assertEquals(2, calls)
                    val checkpoint = JSONObject(store.checkpoint(run.runId)!!.payload)
                    val transcript = checkpoint.getJSONArray("transcript")
                    assertEquals(1, (0 until transcript.length()).count { transcript.getJSONObject(it).optString("role") == "tool" })
                    val ended = store.timeline(run.runId).single { it.event.type == RunEventType.USER_INPUT_RESOLVED }
                    val input = WorkflowRevisionStore(context).read(run.runId.value, "input", ended.fact.payloadRef!!)
                    assertEquals("Markdown", input.getJSONObject("result").getString("answer"))
                    assertFalse(store.timeline(run.runId).toString().contains("Choose the report format"))
                    assertFalse(RunUserInput.answer(pending.part.requestId, "PDF"))
                    assertFalse(controller.waitingForUser)
                    recorder.finish(AgentRuntimeWire.RunResult("input-loop", true, response.content), false)
                    val item = store.items(run.runId).single { it.kind == ItemKind.USER_INPUT_REQUEST }
                    assertEquals(RunState.SUCCEEDED, item.state); assertNotNull(item.completedAt)
                    assertEquals(RunState.SUCCEEDED, store.find(run.runId)!!.state)
                } finally { controller.cancel(); task.cancelAndJoin() }
            }
        }
        assertTrue(RunUserInput.pending.value.isEmpty())
    }

    @Test fun pauseAndCancelPreserveTheirOwnStatesAndReleaseThePendingQuestion() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val run = request("input-cancel"); val recorder = NexoExecutionRecorder(store, run); val controller = AgentRunController()
            recorder.bindController(controller); recorder.start()
            val task = async(Dispatchers.IO) { runCatching { RuntimeInvocationScope.withControllerSuspend(controller) { RunUserInput.execute(context, arguments) } } }
            try {
                val pending = withTimeout(5000) { RunUserInput.pending.first { it.isNotEmpty() }.single() }
                controller.pause()
                assertEquals(RunState.PAUSED, store.find(run.runId)!!.state)
                assertTrue(RunUserInput.answer(pending.part.requestId, "PDF"))
                assertEquals(RunState.PAUSED, store.find(run.runId)!!.state)
                controller.cancel()
                assertTrue(withTimeout(5000) { task.await() }.exceptionOrNull() is AgentRunCancelledException)
                recorder.finish(AgentRuntimeWire.RunResult("input-cancel", false, "", "cancelled"), true)
                assertEquals(RunState.CANCELLED, store.find(run.runId)!!.state)
            } finally { controller.cancel(); task.cancelAndJoin() }
        }
        assertTrue(RunUserInput.pending.value.isEmpty())
    }

    @Test fun timeoutSettlesTheQuestionAndReusesTheSameRun() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val run = request("input-timeout"); val recorder = NexoExecutionRecorder(store, run); val controller = AgentRunController()
            recorder.bindController(controller); recorder.start()
            val result = RuntimeInvocationScope.withControllerSuspend(controller) { RunUserInput.execute(context, arguments, timeoutMillis = 1) }
            assertFalse(result.getBoolean("ok")); assertEquals("INPUT_TIMED_OUT", result.getString("code"))
            assertEquals(RunState.RUNNING, store.find(run.runId)!!.state)
            assertTrue(RunUserInput.pending.value.isEmpty())
            recorder.finish(AgentRuntimeWire.RunResult("input-timeout", true, "done"), false)
        }
    }

    @Test fun cancellationWhileWaitingCannotBeMistakenForAUserAnswer() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val run = request("input-stop"); val recorder = NexoExecutionRecorder(store, run); val controller = AgentRunController()
            recorder.bindController(controller); recorder.start()
            val task = async(Dispatchers.IO) { runCatching { RuntimeInvocationScope.withControllerSuspend(controller) { RunUserInput.execute(context, arguments) } } }
            try {
                val pending = withTimeout(5000) { RunUserInput.pending.first { it.isNotEmpty() }.single() }
                controller.cancel()
                assertTrue(withTimeout(5000) { task.await() }.exceptionOrNull() is AgentRunCancelledException)
                assertFalse(RunUserInput.answer(pending.part.requestId, "PDF"))
                val resolved = store.timeline(run.runId).single { it.event.type == RunEventType.USER_INPUT_RESOLVED }
                assertEquals("INPUT_CANCELLED", resolved.fact.errorCode); assertEquals(false, resolved.fact.success)
                recorder.finish(AgentRuntimeWire.RunResult("input-stop", false, "", "cancelled"), true)
            } finally { controller.cancel(); task.cancelAndJoin() }
        }
    }

    @Test fun orphanResolutionAndSuccessfulFinishWithAnUnansweredQuestionAreRejected() {
        NexoExecutionStore(context).use { store ->
            val run = request("input-integrity"); val recorder = NexoExecutionRecorder(store, run); val controller = AgentRunController()
            recorder.bindController(controller); recorder.start()
            assertThrows(IllegalStateException::class.java) {
                store.append(run.runId, ExecutionFact("orphan", RunEventType.USER_INPUT_RESOLVED, 1,
                    itemId = ItemId("missing"), success = true, payloadRef = "nexo-workflow://private/input/ref"))
            }
            controller.recordUserInput(RunInputChange("pending", RunInputPhase.REQUESTED, "nexo-workflow://private/input/ref"))
            assertThrows(IllegalStateException::class.java) {
                store.append(run.runId, ExecutionFact("terminal", RunEventType.RUN_SUCCEEDED, 2, state = RunState.SUCCEEDED))
            }
            recorder.finish(AgentRuntimeWire.RunResult("input-integrity", false, "", "interrupted"), false)
        }
    }

    @Test fun terminalUpdateDuringRecoveryCannotRepublishAnOldQuestion() = runBlocking {
        val requestId = "input-recovery-${UUID.randomUUID()}"
        val conversationId = "conversation-recovery-${UUID.randomUUID()}"
        NexoExecutionStore(context).use { store ->
            val run = request(requestId)
            val recorder = NexoExecutionRecorder(store, run)
            val controller = AgentRunController()
            controller.bindConversationId(conversationId)
            recorder.bindController(controller)
            recorder.start()
            val body = JSONObject()
                .put("request_id", requestId)
                .put("run_id", run.runId.value)
                .put("conversation_id", conversationId)
                .put("source", RunSource.CHAT.name)
                .put("question", "Choose the recovered report format")
                .put("options", JSONArray(listOf("PDF", "Markdown")))
                .put("allow_free_text", false)
            val reference = WorkflowRevisionStore(context).save(run.runId.value, "input", body)
            controller.recordUserInput(RunInputChange(requestId, RunInputPhase.REQUESTED, reference))
            recorder.finish(AgentRuntimeWire.RunResult(runId = run.runId.value, ok = false,
                content = "", error = "interrupted"), cancelled = false)

            lateinit var coordinator: RunInputCoordinator<AgentRunController>
            var finishDuringRead = false
            coordinator = RunInputCoordinator(
                currentController = { null },
                currentInvocation = { null },
                ledger = { store },
                openOutbox = { RecoveredRunInputStore(it) },
                additionalPending = {
                    // Ledger rows have been read, but the snapshot has not been published.
                    if (finishDuringRead) {
                        finishDuringRead = false
                        assertTrue(coordinator.finishRecovered(context, requestId, RunInputPhase.DECLINED))
                    }
                    emptyList()
                },
                attachElicitation = {},
                committedQuestion = { _, _ -> },
            )
            coordinator.restore(context)
            assertTrue(coordinator.pending.value.any { it.part.requestId == requestId })
            finishDuringRead = true
            assertTrue(coordinator.restore(context).none { it.first.part.requestId == requestId })
            assertFalse(finishDuringRead)
            assertFalse(coordinator.pending.value.any { it.part.requestId == requestId })
            assertTrue(RecoveredRunInputStore(context).use { it.consumed(requestId) })
        }
    }

    @Test fun interruptedQuestionIsRestoredOnceAndConsumedOnlyAfterTheContinuationStarts() = runBlocking {
        val requestId = "input-recovery-${UUID.randomUUID()}"
        val conversationId = "conversation-recovery-${UUID.randomUUID()}"
        NexoExecutionStore(context).use { store ->
            val run = request(requestId)
            val recorder = NexoExecutionRecorder(store, run)
            val controller = AgentRunController()
            controller.bindConversationId(conversationId)
            recorder.bindController(controller)
            recorder.start()
            val body = JSONObject()
                .put("request_id", requestId)
                .put("run_id", run.runId.value)
                .put("conversation_id", conversationId)
                .put("source", RunSource.CHAT.name)
                .put("question", "Choose the recovered report format")
                .put("options", JSONArray(listOf("PDF", "Markdown")))
                .put("allow_free_text", false)
            val reference = WorkflowRevisionStore(context).save(run.runId.value, "input", body)
            controller.recordUserInput(RunInputChange(requestId, RunInputPhase.REQUESTED, reference))
            recorder.finish(AgentRuntimeWire.RunResult(runId = run.runId.value, ok = false,
                content = "", error = "interrupted"), cancelled = false)

            RunUserInput.restore(context)
            val recovered = withTimeout(5000) {
                RunUserInput.pending.first { requests -> requests.any { it.part.requestId == requestId } }
                    .single { it.part.requestId == requestId }
            }
            assertTrue(recovered.recovered)
            assertEquals(conversationId, recovered.conversationId)
            assertEquals("Choose the recovered report format", recovered.part.question)
            assertEquals(listOf("PDF", "Markdown"), recovered.part.options)

            assertFalse(RunUserInput.answer(requestId, "Markdown"))
            assertFalse(RunUserInput.finishRecovered(context, requestId, RunInputPhase.ANSWERED))
            val originalDispatch = RecoveredRunInputStore(context).use { it.prepare(context, recovered, "Markdown") }
            assertTrue(RunUserInput.finishRecovered(context, requestId, RunInputPhase.ANSWERED))
            assertFalse(RunUserInput.pending.value.any { it.part.requestId == requestId })

            val restored = RunUserInput.restore(context).single { it.first.part.requestId == requestId }
            assertEquals("Markdown", restored.second)
            RecoveredRunInputStore(context).use {
                val retry = checkNotNull(it.retryPending(context, requestId, run.runId.value))
                assertNotEquals(originalDispatch.runId, retry.runId)
                assertThrows(IllegalStateException::class.java) { it.claimExecution(context, requestId, originalDispatch.runId) }
                assertEquals("Markdown", it.claimExecution(context, requestId, retry.runId).answerResult.getString("answer"))
                assertNull(it.retryPending(context, requestId, run.runId.value))
            }
            assertTrue(RunUserInput.restore(context).none { it.first.part.requestId == requestId })
            assertFalse(RunUserInput.pending.value.any { it.part.requestId == requestId })
        }
    }

    @Test fun restoredQuestionsStayConversationScopedAcrossMinimizeSwitchRestoreSkipAndCancel() = runBlocking {
        val firstId = "input-boundary-first-${UUID.randomUUID()}"
        val secondId = "input-boundary-second-${UUID.randomUUID()}"
        val firstConversation = "conversation-boundary-first-${UUID.randomUUID()}"
        val secondConversation = "conversation-boundary-second-${UUID.randomUUID()}"
        NexoExecutionStore(context).use { store ->
            suspend fun saveQuestion(id: String, conversationId: String) {
                val run = request(id)
                val recorder = NexoExecutionRecorder(store, run)
                val controller = AgentRunController().also { it.bindConversationId(conversationId) }
                recorder.bindController(controller)
                recorder.start()
                val body = JSONObject().put("request_id", id).put("run_id", run.runId.value)
                    .put("conversation_id", conversationId).put("source", RunSource.CHAT.name)
                    .put("question", "Question for $conversationId").put("options", JSONArray(listOf("Continue", "Skip")))
                    .put("allow_free_text", false)
                controller.recordUserInput(RunInputChange(id, RunInputPhase.REQUESTED,
                    WorkflowRevisionStore(context).save(run.runId.value, "input", body)))
                recorder.finish(AgentRuntimeWire.RunResult(runId = run.runId.value, ok = false,
                    content = "", error = "interrupted"), cancelled = false)
            }
            saveQuestion(firstId, firstConversation)
            saveQuestion(secondId, secondConversation)

            RunUserInput.restore(context)
            val first = withTimeout(5000) { RunUserInput.observeConversation(firstConversation).first { it.isNotEmpty() }.single() }
            assertEquals(firstId, first.part.requestId)
            assertTrue(first.recovered)
            assertTrue(RunUserInput.minimize(firstId))
            assertTrue(firstId in RunUserInput.minimized.value)
            assertTrue(RunUserInput.expand(firstId))
            assertFalse(firstId in RunUserInput.minimized.value)
            assertTrue(RunUserInput.observeConversation(secondConversation).first().single().part.requestId == secondId)
            assertFalse(RunUserInput.observeConversation("unrelated").first().isNotEmpty())

            // Leaving the conversation (including process/UI recreation) leaves the recovered prompt pending.
            assertTrue(RunUserInput.pending.value.any { it.part.requestId == firstId })
            assertTrue(RunUserInput.finishRecovered(context, firstId, RunInputPhase.DECLINED))
            assertFalse(RunUserInput.pending.value.any { it.part.requestId == firstId })
            assertTrue(RunUserInput.pending.value.any { it.part.requestId == secondId })
            assertFalse(RunUserInput.finishRecovered(context, firstId, RunInputPhase.CANCELLED))
            assertTrue(RunUserInput.finishRecovered(context, secondId, RunInputPhase.CANCELLED))
            assertTrue(RunUserInput.pending.value.none { it.part.requestId in setOf(firstId, secondId) })
        }
    }

    @Test fun meetingQuestionRestoresItsIndependentRoomTarget() = runBlocking {
        val requestId = "input-meeting-recovery-${UUID.randomUUID()}"
        val roomId = "meeting-room-${UUID.randomUUID()}"
        NexoExecutionStore(context).use { store ->
            val run = request(requestId, RunSource.MEETING_HOST)
            val recorder = NexoExecutionRecorder(store, run)
            val controller = AgentRunController()
            controller.bindConversationId("meeting-conversation-$roomId")
            controller.bindExecutionTargetId(roomId)
            recorder.bindController(controller)
            recorder.start()
            val body = JSONObject()
                .put("request_id", requestId)
                .put("run_id", run.runId.value)
                .put("conversation_id", "meeting-conversation-$roomId")
                .put("target_id", roomId)
                .put("source", RunSource.MEETING_HOST.name)
                .put("question", "Choose the meeting deliverable")
                .put("options", JSONArray(listOf("Report", "Slides")))
                .put("allow_free_text", false)
            val reference = WorkflowRevisionStore(context).save(run.runId.value, "input", body)
            controller.recordUserInput(RunInputChange(requestId, RunInputPhase.REQUESTED, reference))
            recorder.finish(AgentRuntimeWire.RunResult(runId = run.runId.value, ok = false,
                content = "", error = "interrupted"), cancelled = false)

            RunUserInput.restore(context)
            val recovered = withTimeout(5000) {
                RunUserInput.pending.first { requests -> requests.any { it.part.requestId == requestId } }
                    .single { it.part.requestId == requestId }
            }
            assertEquals(RunSource.MEETING_HOST, recovered.source)
            assertEquals(roomId, recovered.targetId)
            assertTrue(recovered.recovered)
            RecoveredRunInputStore(context).use { it.prepare(context, recovered, "Report") }
            assertTrue(RunUserInput.finishRecovered(context, requestId, RunInputPhase.ANSWERED))
        }
    }

    @Test fun subagentQuestionReturnsToItsParentConversationWithActorIdentity() = runBlocking {
        val requestId = "input-child-recovery-${UUID.randomUUID()}"
        val conversationId = "parent-conversation-${UUID.randomUUID()}"
        val actorId = "research-child-${UUID.randomUUID()}"
        NexoExecutionStore(context).use { store ->
            val run = request(requestId, RunSource.SUBAGENT)
            val recorder = NexoExecutionRecorder(store, run)
            val controller = AgentRunController()
            controller.bindConversationId(conversationId)
            controller.bindExecutionTargetId("""{"conversationId":"$conversationId"}""")
            controller.bindRecoverySurface(RunSource.CHAT)
            controller.bindRecoveryActorId(actorId)
            recorder.bindController(controller)
            recorder.start()
            val body = JSONObject()
                .put("request_id", requestId)
                .put("run_id", run.runId.value)
                .put("conversation_id", conversationId)
                .put("target_id", """{"conversationId":"$conversationId"}""")
                .put("source", RunSource.SUBAGENT.name)
                .put("recovery_surface", RunSource.CHAT.name)
                .put("actor_id", actorId)
                .put("question", "Choose the child task result")
                .put("options", JSONArray(listOf("Summary", "Full report")))
                .put("allow_free_text", false)
            val reference = WorkflowRevisionStore(context).save(run.runId.value, "input", body)
            controller.recordUserInput(RunInputChange(requestId, RunInputPhase.REQUESTED, reference))
            recorder.finish(AgentRuntimeWire.RunResult(runId = run.runId.value, ok = false,
                content = "", error = "interrupted"), cancelled = false)

            RunUserInput.restore(context)
            val recovered = withTimeout(5000) {
                RunUserInput.pending.first { requests -> requests.any { it.part.requestId == requestId } }
                    .single { it.part.requestId == requestId }
            }
            assertEquals(RunSource.CHAT, recovered.source)
            assertEquals(conversationId, recovered.conversationId)
            assertEquals(actorId, recovered.actorId)
            RecoveredRunInputStore(context).use { it.prepare(context, recovered, "Summary") }
            assertTrue(RunUserInput.finishRecovered(context, requestId, RunInputPhase.ANSWERED))
        }
    }

    @Test fun invalidAncestryDoesNotStrandAnAnswerInRunning() {
        val id = UUID.randomUUID().toString()
        val run = request("owner-$id")
        val owner = run.runId.value
        NexoExecutionStore.get(context).create(run, 100L)
        val question = RunInputRequest(owner, RunSource.CHAT, UserInputPart(id, id, "Ready?", emptyList(), true),
            recovered = true)
        val db = io.github.mangi.nexo.storage.NexoRunDatabase.get(context).openHelper.writableDatabase
        RecoveredRunInputStore(context).use { store ->
            val prepared = store.prepare(context, question, "yes")
            val original = db.query("SELECT request_json FROM execution_runs WHERE run_id=?", arrayOf(owner)).use {
                assertTrue(it.moveToFirst())
                it.getString(0)
            }
            val cyclic = JSONObject(original).put("parent_run_id", owner).toString()
            db.execSQL("UPDATE execution_runs SET request_json=? WHERE run_id=?", arrayOf(cyclic, owner))
            assertThrows(IllegalStateException::class.java) { store.claimExecution(context, id, prepared.runId) }
            assertEquals("yes", store.pendingAnswer(context, id, owner))
            db.execSQL("UPDATE execution_runs SET request_json=? WHERE run_id=?", arrayOf(original, owner))
            assertEquals(id, store.claimExecution(context, id, prepared.runId).requestId)
        }
    }

    @Test fun malformedReviewOnlyFlagCannotBecomeAnUnrestrictedContinuation() {
        val id = UUID.randomUUID().toString()
        val owner = "owner-$id"
        val ref = WorkflowRevisionStore(context).save(owner, "input", JSONObject()
            .put("request_id", id).put("run_id", owner).put("workflow_review_only", "broken"))
        val question = RunInputRequest(owner, RunSource.CHAT, UserInputPart(id, id, "Ready?", emptyList(), true),
            recovered = true, payloadRef = ref)
        RecoveredRunInputStore(context).use { store ->
            assertThrows(IllegalArgumentException::class.java) { store.prepare(context, question, "yes") }
            assertFalse(store.consumed(id))
        }
    }

    @Test fun damagedAnswerOrWrongOwnerCannotBeReadRetriedOrDispatched() {
        val id = UUID.randomUUID().toString()
        val owner = "owner-$id"
        val request = RunInputRequest(owner, RunSource.CHAT, UserInputPart(id, id, "Ready?", emptyList(), true),
            recovered = true)
        val db = io.github.mangi.nexo.storage.NexoRunDatabase.get(context).openHelper.writableDatabase
        RecoveredRunInputStore(context).use { store ->
            val prepared = store.prepare(context, request, "yes")
            assertEquals("yes", store.pendingAnswer(context, id, owner))
            db.execSQL("UPDATE input_outbox SET original_run_id='different' WHERE request_id=?", arrayOf(id))
            assertNull(store.pendingAnswer(context, id, owner))
            assertThrows(IllegalStateException::class.java) { store.claimExecution(context, id, prepared.runId) }
            db.execSQL("UPDATE input_outbox SET original_run_id=?, answer_digest='broken' WHERE request_id=?", arrayOf(owner, id))
            assertThrows(IllegalStateException::class.java) { store.pendingAnswer(context, id, owner) }
            assertThrows(IllegalStateException::class.java) { store.retryPending(context, id, owner) }
            assertThrows(IllegalStateException::class.java) { store.claimExecution(context, id, prepared.runId) }
            db.query("SELECT state FROM input_outbox WHERE request_id=?", arrayOf(id)).use {
                assertTrue(it.moveToFirst())
                assertEquals("claimed", it.getString(0))
            }
        }
    }

    @Test fun claimedContinuationReadsLateRestrictionOnlyFromItsOriginalRun() {
        val first = request("local-task-" + UUID.randomUUID())
        fun input(runId: String): RunInputRequest {
            val id = UUID.randomUUID().toString()
            return RunInputRequest(runId, RunSource.CHAT, UserInputPart(id, id, "仅本机处理？", listOf("仅本机处理"), true),
                recovered = true)
        }
        val original = input(first.runId.value)
        val other = input("independent-" + UUID.randomUUID())
        RecoveredRunInputStore(context).use { store ->
            val initial = store.prepare(context, original, "Markdown")
            assertFalse(initial.onDeviceOnly)
            store.requireLocalProcessing(first.runId.value)
            val retried = requireNotNull(store.retryPending(context, original.part.requestId, first.runId.value))
            assertTrue(retried.onDeviceOnly)
            assertTrue(store.claimExecution(context, original.part.requestId, retried.runId).onDeviceOnly)
            assertFalse(store.prepare(context, other, "仅本机处理").onDeviceOnly)
            assertTrue(store.prepare(context, input(other.runId), "请仅本机处理这份数据").onDeviceOnly)
        }
    }

    @Test fun degradedResumeKeepsOriginalTaskWhenCurrentChatHasMovedOn() {
        val run = request("old-task-" + UUID.randomUUID())
        val id = "question-" + UUID.randomUUID()
        val original = ConversationMessage("user", "Summarize the March invoices without editing them")
        val later = ConversationMessage("user", "Translate the email")
        val ref = WorkflowRevisionStore(context).save(run.runId.value, "input", JSONObject()
            .put("request_id", id).put("run_id", run.runId.value)
            .put("continuation_messages", AgentConversationCodec.encodeTranscriptForStorage(listOf(original))))
        val input = RunInputRequest(run.runId.value, RunSource.CHAT,
            UserInputPart(id, id, "Which format?", emptyList(), true), recovered = true, payloadRef = ref)
        RecoveredRunInputStore(context).use { store ->
            val prepared = store.prepare(context, input, "Markdown", listOf(later))
            val retry = requireNotNull(store.retryPending(context, id, run.runId.value))
            assertEquals(prepared.messages, retry.messages)
            assertFalse(retry.exact)
            assertTrue("*" in retry.uncertainTools)
            assertEquals(original.content, retry.messages.first().content)
            assertTrue(retry.messages.none { it.content == later.content })
            assertTrue(retry.messages.last().content.contains("Markdown"))
        }
    }

    @Test fun exactClaimRecognizesOnlyCorroboratedSettledCallsFromTheOriginalRun() {
        val legacyId = "input-recovery-${UUID.randomUUID()}"
        val run = request(NexoRunMapper.canonicalRunId(legacyId).value)
        val inputId = "question-${UUID.randomUUID()}"
        val inputCall = "ask"
        val tool = "write_file"
        val args = """{"path":"report.txt","content":"summary"}"""
        val canonicalMatch = """{ "content": "summary", "path": "report.txt" }"""
        fun call(id: String, name: String, raw: String) = JSONObject().put("id", id)
            .put("function", JSONObject().put("name", name).put("arguments", raw))
        fun assistant(id: String, vararg calls: JSONObject) = ConversationMessage(
            "assistant", messageId = id, toolCallsJson = JSONArray(calls.toList()).toString())
        fun result(id: String, content: String = """{"ok":true}""") =
            ConversationMessage("tool", content, toolCallId = id)
        val historyOnly = """{"path":"prior.txt"}"""
        val unverified = """{"path":"pending.txt"}"""
        val noLedger = """{"path":"no-ledger.txt"}"""
        val afterQuestion = """{"path":"late.txt"}"""
        val messages = listOf(
            assistant("assistant-other-run-1", call("write", tool, historyOnly)), result("write"),
            assistant("assistant-$legacyId-1", call("write", tool, args), call("pending", tool, unverified),
                call("unrecorded", tool, noLedger), call("late", tool, afterQuestion)),
            result("write"), result("pending", """{"ok":true,"status":"pending"}"""),
            result("unrecorded"), result("late"),
            assistant("assistant-$legacyId-2", call(inputCall, REQUEST_USER_INPUT_TOOL, "{}")),
        )
        val ref = WorkflowRevisionStore(context).save(run.runId.value, "input", JSONObject()
            .put("request_id", inputId).put("run_id", run.runId.value)
            .put("tool_call_id", inputCall).put("tool_name", REQUEST_USER_INPUT_TOOL)
            .put("workflow_goal_revision", "goal-id:3")
            .put("continuation_messages", AgentConversationCodec.encodeTranscriptForStorage(messages)))
        NexoExecutionStore(context).use { store ->
            val recorder = NexoExecutionRecorder(store, run)
            val controller = AgentRunController()
            recorder.bindController(controller)
            recorder.start()
            fun complete(id: String) {
                recorder.record(AgentEvent.ToolStarted(1, id, tool, ""))
                recorder.record(AgentEvent.ToolFinished(1, id, tool, "", 0, 0, success = true))
            }
            complete("write")
            complete("pending")
            controller.recordUserInput(RunInputChange(inputId, RunInputPhase.REQUESTED, ref))
            complete("late")
        }
        val input = RunInputRequest(run.runId.value, RunSource.CHAT,
            UserInputPart(inputId, inputId, "Continue?", emptyList(), true), recovered = true, payloadRef = ref)
        val dispatch = RecoveredRunInputStore(context).use { it.prepare(context, input, "Yes") }
        val claimed = RecoveredRunInputStore(context).use { it.claimExecution(context, inputId, dispatch.runId) }
        assertTrue(claimed.exact)
        assertEquals("goal-id:3", claimed.workflowGoalRevision)
        fun denial(raw: String, effect: EffectClass = EffectClass.REVERSIBLE_WRITE, name: String = tool) =
            claimed.settledReplayDenial(AgentToolProtocol.ToolCall("new-call", name, raw), effect)
        assertEquals("RECOVERY_EFFECT_ALREADY_SETTLED", JSONObject(checkNotNull(denial(canonicalMatch)).content).getString("code"))
        assertNull(denial(canonicalMatch, EffectClass.READ))
        assertNull(denial(canonicalMatch, name = "edit_file"))
        assertNull(denial(args.replace("summary", "revised")))
        assertNull(denial("$args []"))
        listOf(historyOnly, unverified, noLedger, afterQuestion, "").forEach { assertNull(denial(it)) }
    }

    @Test fun exactAnswerDoesNotEraseAnUnknownWriteWithATranscriptResult() {
        val run = request("effect-input-${UUID.randomUUID()}")
        // Match the production precondition so this test isolates the unknown ledger effect,
        // rather than tripping the separate missing-approval-snapshot safety fence.
        ApprovalLearningStore(context).rememberPolicy(RunPolicySnapshot(run.runId.value,
            System.currentTimeMillis(), 0, AgentPermissionMode.SMART_APPROVAL, AgentToolPolicy()))
        val inputId = "question-${UUID.randomUUID()}"
        fun assistant(round: Int, id: String, tool: String) = ConversationMessage(
            "assistant", messageId = "assistant-${run.runId.value}-$round",
            toolCallsJson = JSONArray().put(JSONObject().put("id", id).put("function",
                JSONObject().put("name", tool).put("arguments", "{}"))).toString())
        val messages = listOf(assistant(1, "write", "write_file"),
            ConversationMessage("tool", """{"ok":false,"outcome_unknown":true}""", toolCallId = "write"),
            assistant(2, "ask", REQUEST_USER_INPUT_TOOL))
        val ref = WorkflowRevisionStore(context).save(run.runId.value, "input", JSONObject()
            .put("request_id", inputId).put("run_id", run.runId.value)
            .put("tool_call_id", "ask").put("tool_name", REQUEST_USER_INPUT_TOOL).put("workflow_mode", "CHAT")
            .put("continuation_messages", AgentConversationCodec.encodeTranscriptForStorage(messages)))
        NexoExecutionStore(context).use { store ->
            val recorder = NexoExecutionRecorder(store, run)
            val controller = AgentRunController()
            recorder.bindController(controller)
            recorder.start()
            recorder.record(AgentEvent.ToolStarted(1, "write", "write_file", ""))
            recorder.record(AgentEvent.ToolFinished(1, "write", "write_file", "", 0, 0, success = false, effectUnknown = true))
            controller.recordUserInput(RunInputChange(inputId, RunInputPhase.REQUESTED, ref))
        }
        val question = RunInputRequest(run.runId.value, RunSource.CHAT,
            UserInputPart(inputId, inputId, "Continue?", emptyList(), true), recovered = true, payloadRef = ref)
        val prepared = RecoveredRunInputStore(context).use { it.prepare(context, question, "Yes") }
        assertTrue(prepared.exact)
        assertTrue(prepared.uncertainTools.isEmpty()) // Everything in the transcript has a reply.
        val claimed = RecoveredRunInputStore(context).use { it.claimExecution(context, inputId, prepared.runId) }
        assertTrue(claimed.exact)
        assertTrue("*" in claimed.uncertainTools) // The ledger, not the shape of the transcript, governs effects.
    }

    private fun request(id: String, source: RunSource = RunSource.CHAT) = RunRequest(RunId(id), source, RunMode.CHAT, HostId("native-android"),
        SessionId("input-session"), budget = RunBudget(hardRounds = 3, hardToolCalls = 2, hardDurationMs = 30_000))
}
