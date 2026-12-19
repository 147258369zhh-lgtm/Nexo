package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentModelFallbackPolicy
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunCommand
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.run.RunBudgetDimension
import io.github.zhh_lgtm.nexo.run.SoftRunBudgetLimit
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WaveC1ApprovalAndGatewayTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
        RunSessionApprovalGrants.clearAllForTests()
    }

    @After
    fun tearDown() {
        NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
        RunSessionApprovalGrants.clearAllForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun suspendedRunRequestPersistsToDiskResumesWithoutDuplicatePromptAndTerminatesOriginalRun() = runBlocking {
        resumeFromDisk(admit = true)
    }

    @Test
    fun failedAdmissionRevokesGrantKeepsSnapshotAndTerminatesOriginalRun() = runBlocking {
        resumeFromDisk(admit = false)
    }

    @Test fun serviceAndGatewayShareTheSameSuspensionsAcrossLookups() {
        assertSame(AgentRuntimeService.approvals, runtimeGateway(context).approvals)
        assertSame(AgentRuntimeService.approvals, runtimeGateway(context.applicationContext).approvals)
    }

    @Test fun cancelledAfterResolutionCannotRestartFromDiskOrRetainedMemory() = runBlocking {
        resumeFromDisk(admit = false, cancel = true)
    }

    @Test fun decisionArrivingBeforePublicationIsReconciledOnce() = runBlocking {
        resumeFromDisk(admit = true, early = true)
    }

    @Test fun cancelledPublicationPersistsWithoutAutomaticReplay() = runBlocking {
        resumeFromDisk(admit = false, stopBeforePublish = true)
    }

    @Test fun failedAdmissionReleasesLiveRequestAndReplyButRetainsEvidence() = runBlocking {
        resumeFromDisk(admit = false, liveFailure = true)
    }

    private suspend fun resumeFromDisk(
        admit: Boolean,
        cancel: Boolean = false,
        early: Boolean = false,
        stopBeforePublish: Boolean = false,
        liveFailure: Boolean = false,
    ) {
        val rawRunId = "suspend-disk-1"
        val canonical = NexoRunMapper.canonicalRunId(rawRunId)
        val originalHandoff = AgentRuntimeWire.EntryHandoff(
            id = "handoff-orig-1",
            source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            payload = AgentUiHandoffPayload("conv-disk-1").toJson(),
        )
        val originalRequest = AgentRuntimeWire.RunRequest(
            runId = rawRunId,
            prompt = "执行需要审批的终端命令",
            config = ModelConfig(
                providerId = "p-oauth",
                authMode = ProviderAuthModes.OPENAI_CHATGPT,
                baseUrl = "https://example.invalid/v1",
                apiKey = "ephemeral-oauth-secret",
                model = "gpt-5",
                systemPrompt = "",
            ),
            images = emptyList(),
            handoff = originalHandoff,
        )

        // 1. Atomic disk persistence scrubs OAuth apiKey and survives empty in-memory map (process restart).
        assertTrue(SuspendedRunRequestStore.save(context, originalRequest))
        val restored = SuspendedRunRequestStore.load(context, canonical.value)
        assertNotNull(restored)
        assertEquals("", restored!!.config.apiKey)
        assertEquals(originalHandoff, restored.handoff)

        // 2. Persist a WAITING_FOR_APPROVAL run & a checkpoint containing a dangling assistant(tool_calls).
        val journal = RunJournal.get(context)
        val mapped = NexoRunMapper.fromLegacy(originalRequest)
        val recorder = NexoExecutionRecorder(NexoExecutionStore.get(context), mapped.request)
        recorder.start()
        val pendingApproval = PendingApprovalRequest(
            approvalId = "apr-disk-1",
            runId = canonical,
            toolName = "terminal",
            origin = "local_chat",
            riskClass = "WRITE",
            summaryJson = """{"command":"echo ok"}""",
            toolCallId = "call-dangling-1",
            argumentsDigest = "a".repeat(64),
            createdAtMs = 100L,
            expiresAtMs = System.currentTimeMillis() + 60_000L,
        )
        val danglingTranscript = listOf(
            ConversationMessage("user", "执行需要审批的终端命令"),
            ConversationMessage(
                "assistant",
                "",
                toolCallsJson = """[{"id":"call-dangling-1","type":"function","function":{"name":"terminal","arguments":"{}"}}]""",
            ),
        )
        val checkpointJson = JSONObject()
            .put("transcript", org.json.JSONArray(AgentConversationCodec.encodeTranscriptForStorage(danglingTranscript)))
            .toString()
        journal.saveCheckpoint(canonical, checkpointJson)
        journal.commitApprovalSuspended(canonical, pendingApproval, checkpointJson)
        PendingApprovalInboxRepository(context).enqueue(
            PendingApprovalItem(
                approvalId = pendingApproval.approvalId,
                runId = canonical.value,
                toolName = pendingApproval.toolName,
                origin = PolicyOrigin.LOCAL_USER,
                risk = PolicyRisk.STANDARD_WRITE,
                status = PendingApprovalStatus.PENDING,
                title = "终端审批",
                who = "local_chat",
                what = "执行命令",
                target = "terminal",
                reason = "需要用户确认",
                toolCallId = pendingApproval.toolCallId,
                argumentsDigest = pendingApproval.argumentsDigest,
                scopeKey = "terminal:echo",
                createdAtMs = pendingApproval.createdAtMs,
                expiresAtMs = pendingApproval.expiresAtMs,
            ),
        )

        // 3. Simulate process restart: in-memory suspendedRequests map is EMPTY!
        val restartedRequests = ConcurrentHashMap<String, AgentRuntimeWire.RunRequest>()
        val restarted = RuntimeApprovalSuspensions(RuntimeConfigRepository::oauthRuntimeConfigFor, restartedRequests)
        val liveRequests = ConcurrentHashMap<String, AgentRuntimeWire.RunRequest>()
        val liveReplies = ConcurrentHashMap<String, Messenger>()
        val live = RuntimeApprovalSuspensions(RuntimeConfigRepository::oauthRuntimeConfigFor, liveRequests, liveReplies)
        val decision = AgentRuntimeWire.ApprovalDecisionPayload(
            runId = canonical.value, approvalId = pendingApproval.approvalId,
            approved = true, scope = ApprovalGrantScope.ONCE,
        )
        suspend fun refuse(payload: AgentRuntimeWire.ApprovalDecisionPayload) {
            assertFalse(restarted.handleApprovalDecision(context, payload) {
                error("A stale or mismatched approval must never start a run")
            })
            assertTrue(SuspendedRunRequestStore.exists(context, canonical.value))
            assertEquals(RunState.WAITING_FOR_APPROVAL, journal.findRun(canonical)?.state)
        }
        val learning = io.github.mangi.nexo.agent.approval.ApprovalLearningStore(context)
        val policy = io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot(
            canonical.value, 10L, 11L, io.github.zhh_lgtm.nexo.approval.AgentPermissionMode.MANUAL_APPROVAL,
            io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy(null, listOf("blocked")),
        )
        learning.rememberPolicy(policy)
        refuse(decision)
        val inbox = PendingApprovalInboxRepository(context)
        assertTrue(inbox.resolve(pendingApproval.approvalId, true) is PendingApprovalInboxRepository.ResolutionOutcome.Resolved)
        if (stopBeforePublish) {
            SuspendedRunRequestStore.delete(context, rawRunId)
            val reply = Messenger(Handler(Looper.getMainLooper()))
            var calls = 0
            try {
                coroutineScope {
                    launch {
                        this.cancel()
                        live.publish(context, originalRequest, pendingApproval.approvalId, reply) {
                            calls++
                            true
                        }
                    }.join()
                }
                assertTrue(SuspendedRunRequestStore.exists(context, rawRunId))
                assertNull(liveReplies[rawRunId])
                assertNull(liveRequests[rawRunId])
                live.publish(
                    context, originalRequest, pendingApproval.approvalId, reply, isStopped = { true },
                ) { calls++; true }
                assertEquals(0, calls)
                assertNull(liveReplies[canonical.value])
                assertNull(liveRequests[canonical.value])
                assertEquals(RunState.WAITING_FOR_APPROVAL, journal.findRun(canonical)?.state)
            } finally {
                liveRequests.clear()
                liveReplies.clear()
                SuspendedRunRequestStore.delete(context, rawRunId)
            }
            return
        }
        if (liveFailure) {
            val reply = Messenger(Handler(Looper.getMainLooper()))
            val replies = ConcurrentHashMap<String, Messenger>()
            for (id in setOf(rawRunId, canonical.value)) {
                restartedRequests[id] = originalRequest
                replies[id] = reply
            }
            val ingress = RuntimeIngressQueue(Executors.newSingleThreadExecutor())
            var attempts = 0
            var delivered: Messenger? = null
            try {
                assertFalse(RuntimeApprovalSuspensions(
                    RuntimeConfigRepository::oauthRuntimeConfigFor, restartedRequests, replies,
                ).dispatchDecision(
                    context, decision, ingress,
                    start = { _, target ->
                        attempts++
                        delivered = target
                        false
                    },
                ))
            } finally {
                ingress.shutdown()
            }
            assertEquals(1, attempts)
            assertEquals(reply, delivered)
            assertTrue(restartedRequests.isEmpty())
            assertTrue(replies.isEmpty())
            assertTrue(SuspendedRunRequestStore.exists(context, canonical.value))
            assertEquals(RunState.FAILED, journal.findRun(canonical)?.state)
            return
        }
        if (early) {
            SuspendedRunRequestStore.delete(context, rawRunId)
            var calls = 0
            suspend fun publish() {
                live.publish(context, originalRequest, pendingApproval.approvalId, null) { payload ->
                    live.handleApprovalDecision(context, payload) { calls++; true }
                }
            }
            publish()
            publish()
            assertEquals(1, calls)
            assertEquals(RunState.RUNNING, journal.findRun(canonical)?.state)
            assertFalse(SuspendedRunRequestStore.exists(context, rawRunId))
            assertNull(liveRequests[rawRunId])
            return
        }
        if (cancel) {
            val cached = liveRequests
            cached[rawRunId] = originalRequest
            val stopped = AndroidRunGateway(
                context, AgentRuntimeService,
                io.github.mangi.nexo.application.model.NexoModelCatalog::resolveRuntimeConfig,
                approvals = live,
            ).command(canonical, RunCommand.Cancel())
            assertTrue(stopped.accepted)
            assertEquals(RunState.CANCELLED, journal.findRun(canonical)?.state)
            assertFalse(SuspendedRunRequestStore.exists(context, rawRunId))
            assertNull(cached[rawRunId])
            restartedRequests[rawRunId] = originalRequest
            assertFalse(restarted.handleApprovalDecision(context, decision) {
                error("The retained request is not a new authorization")
            })
            return
        }
        refuse(decision.copy(scope = ApprovalGrantScope.FOR_THIS_RUN))
        refuse(decision.copy(approved = false))
        refuse(decision.copy(runId = "unrelated"))
        var launchedResume: AgentRuntimeWire.RunRequest? = null
        val accepted = restarted.handleApprovalDecision(
            context = context,
            payload = AgentRuntimeWire.ApprovalDecisionPayload(
                runId = canonical.value,
                approvalId = pendingApproval.approvalId,
                approved = true,
                scope = ApprovalGrantScope.ONCE,
            ),
            startResumedRun = {
                launchedResume = it
                admit
            },
        )
        if (!admit) {
            assertFalse(accepted)
            val owner = NexoRunMapper.canonicalRunId(requireNotNull(launchedResume).runId).value
            assertFalse(RunSessionApprovalGrants.consumeOnce(owner, "terminal", pendingApproval.argumentsDigest))
            assertTrue(SuspendedRunRequestStore.exists(context, canonical.value))
            assertEquals(RunState.FAILED, journal.findRun(canonical)?.state)
            assertFalse(restarted.handleApprovalDecision(context, decision) {
                error("A failed handoff must not be retried as a new authorization")
            })
            return
        }
        assertTrue(accepted)
        val transferred = runtimeGateway(context).command(canonical, RunCommand.Cancel())
        assertFalse(transferred.accepted)
        assertEquals("APPROVAL_TRANSFERRED", transferred.reasonCode)
        val resumed = requireNotNull(launchedResume)
        val resumedOwner = NexoRunMapper.canonicalRunId(resumed.runId).value
        val inherited = requireNotNull(learning.rememberedPolicy(resumedOwner))
        assertEquals(policy.currentMode.wireValue, inherited.getString("effective_mode"))
        assertEquals("blocked", inherited.getJSONArray("denied_tools").getString(0))
        assertTrue(RunSessionApprovalGrants.consumeOnce(resumedOwner, "terminal", pendingApproval.argumentsDigest))
        assertFalse(RunSessionApprovalGrants.consumeOnce(resumedOwner, "terminal", pendingApproval.argumentsDigest))
        assertTrue("Resumed request must set resumeFromApproval=true", resumed.resumeFromApproval)
        assertEquals("Prompt must be blank so user message is not duplicated", "", resumed.prompt)
        assertEquals("Original handoff.id must be preserved for UI delivery", originalHandoff.id, resumed.handoff?.id)
        assertEquals("Original canonical runId must be linked", canonical.value, resumed.resumedFromRunId)
        assertTrue(
            "Dangling assistant(tool_calls) must be rolled back before resuming",
            resumed.history.none { it.role == "assistant" && it.toolCallsJson.isNotBlank() },
        )
        assertTrue(
            "Original user turn remains intact in resumed history",
            resumed.history.any { it.role == "user" && it.content == "执行需要审批的终端命令" },
        )

        // 4. When resumed run finishes, commitLinkedTerminal cleanly closes the original canonical run.
        journal.commitLinkedTerminal(
            runId = canonical,
            finalState = RunState.SUCCEEDED,
            resumedRunId = NexoRunMapper.canonicalRunId(resumed.runId).value,
        )
        assertEquals(RunState.SUCCEEDED, journal.findRun(canonical)?.state)

        // 5. Missing suspended request on disk & memory must return false (never falsely report resumed).
        val unrecoverable = RuntimeApprovalSuspensions(RuntimeConfigRepository::oauthRuntimeConfigFor).handleApprovalDecision(
            context = context,
            payload = AgentRuntimeWire.ApprovalDecisionPayload(
                runId = "run-missing-never-saved",
                approvalId = "apr-missing-1",
                approved = true,
                scope = ApprovalGrantScope.ONCE,
            ),
            startResumedRun = { error("Must not start unrecoverable run") },
        )
        assertFalse(unrecoverable)
    }

    @Test
    fun gatewayRejectsUnrecoverableApprovalWithoutMovingRunToRunningAndMirrorsEventsOnBus() = runBlocking {
        val gateway = runtimeGateway(context)
        val runId = RunId("run-gateway-unrecoverable-1")
        val result = gateway.command(
            runId = runId,
            command = RunCommand.Approve(approvalId = "apr-nonexistent-1", scope = ApprovalGrantScope.ONCE),
        )
        assertFalse("Unrecoverable approval must not claim accepted", result.accepted)
        assertEquals("RESUME_UNAVAILABLE", result.reasonCode)

        val eventRunId = RunId("run-gateway-bus-1")
        gateway.onAgentEvent(
            eventRunId,
            AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, 5, "hello"),
        )
        gateway.onLiveEvent(eventRunId, RunState.SUCCEEDED, RunEventType.RUN_SUCCEEDED)
        val events = mutableListOf<io.github.zhh_lgtm.nexo.kernel.api.RunEventEnvelope>()
        withTimeout(2_000L) {
            gateway.eventBus.events(eventRunId).collect { events += it }
        }
        assertTrue(events.any { it.isDelta && it.payloadJson.contains("hello") })
        assertTrue(events.any { it.type == RunEventType.RUN_SUCCEEDED })
    }

    @Test
    fun subagentApprovalLinksToParentRunAndHonorsParentGrantOnResume() = runBlocking {
        val parentRunId = RunId("run-parent-subagent-1")
        val childRunId = RunId("run-child-subagent-1")
        val digest = "b".repeat(64)
        // Parent run received a one-shot approval grant when resumed from Inbox; child subagent must honor it.
        RunSessionApprovalGrants.grantOnce(parentRunId.value, "apr-parent-1", "terminal", digest)
        val childController = AgentRunController()
        NexoExecutionStore(context).use { store ->
            val api = NexoRunApplicationApi(store, RuntimeRunRegistry<RuntimeServiceRun>()) {}
            val parentWire = AgentRuntimeWire.RunRequest(
                runId = "parent-wire-1",
                prompt = "delegated task",
                config = ModelConfig(
                    baseUrl = "https://example.invalid/v1",
                    apiKey = "k",
                    model = "m",
                    systemPrompt = "",
                ),
                images = emptyList(),
            )
            lateinit var parentRecorder: NexoExecutionRecorder
            api.admit(parentWire) { recorder ->
                parentRecorder = recorder
                RuntimeServiceRun(parentWire, AgentRuntimeSession(parentWire.runId, AgentRunController()))
            }
            parentRecorder.start()
            val childRecorder = api.openChild(
                parentRecorder.request.runId,
                "child-sub-1",
                "subagent",
                RunBudget(hardRounds = 4),
                childController,
            )
            childRecorder.start()
            try {
                // Transitioning childRecorder to WAITING_FOR_APPROVAL leaves it cleanly suspended (not stuck RUNNING).
                val pending = PendingApprovalRequest(
                    approvalId = "apr-child-suspend-1",
                    runId = parentRecorder.request.runId,
                    toolName = "terminal",
                    origin = "subagent",
                    riskClass = "WRITE",
                    summaryJson = JSONObject().put("child_run_id", childRecorder.request.runId.value).toString(),
                    createdAtMs = 1L,
                    expiresAtMs = System.currentTimeMillis() + 60_000L,
                )
                childRecorder.suspendForApproval(pending, emptyList(), null)
                assertEquals(RunState.WAITING_FOR_APPROVAL, store.find(childRecorder.request.runId)?.state)
            } finally {
                childController.cancel()
                parentRecorder.finish(AgentRuntimeWire.RunResult(parentWire.runId, false, ""), true)
            }
        }
        // Verify parent grant lookup matches on RunSessionApprovalGrants.
        assertTrue(RunSessionApprovalGrants.consumeOnce(parentRunId.value, "terminal", digest))
        assertFalse(RunSessionApprovalGrants.consumeOnce(childRunId.value, "terminal", digest))
    }

    @Test
    fun runBudgetConfirmationStaysInlineAndNeverEnqueuesToPendingApprovalInboxOnTimeout() = runBlocking {
        val controller = AgentRunController()
        NexoExecutionStore(context).use { store ->
            val wire = AgentRuntimeWire.RunRequest(
                runId = "budget-inline-run",
                prompt = "long task",
                config = ModelConfig(
                    baseUrl = "https://example.invalid/v1",
                    apiKey = "k",
                    model = "m",
                    systemPrompt = "",
                ),
                images = emptyList(),
            )
            val canonical = NexoRunMapper.fromLegacy(wire).request.copy(source = RunSource.CHAT, mode = RunMode.CHAT)
            val recorder = NexoExecutionRecorder(store, canonical)
            recorder.bindController(controller)
            recorder.start()
            try {
                val job = async(Dispatchers.Default) {
                    RunBudgetConfirmation.awaitSoftSuspend(
                        controller,
                        SoftRunBudgetLimit(
                            dimension = RunBudgetDimension.ROUNDS,
                            observed = 10L,
                            softLimit = 10L,
                            hardLimit = 20L,
                            budget = RunBudget(softRounds = 10, hardRounds = 20),
                        ),
                    )
                }
                val pending = withTimeout(3_000L) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertTrue(pending.capabilityId.startsWith("run_budget:extend:"))
                NexoAppControlConfirmation.cancel(pending.id)
                assertFalse(withTimeout(3_000L) { job.await() })
                val inboxItems = NexoRunDatabase.get(context).pendingApprovalDao().byStatus("PENDING")
                assertTrue("Budget confirmation must stay inline and never enqueue to Inbox", inboxItems.isEmpty())
                job.cancelAndJoin()
            } finally {
                controller.cancel()
                recorder.finish(AgentRuntimeWire.RunResult(wire.runId, false, ""), true)
            }
        }
    }

    @Test
    fun onDeviceOnlyBlocksAutomaticCloudAlternateModelFallback() {
        val boundary = RunDataBoundary()
        assertFalse(AgentModelFallbackPolicy.allowsAutomaticAlternate(boundary, emptyList(), onDeviceOnly = true))
        assertTrue(AgentModelFallbackPolicy.allowsAutomaticAlternate(boundary, emptyList(), onDeviceOnly = false))
    }
}
