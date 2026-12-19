package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.AgentPermissionState
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DirectMediaApprovalResumeTest {
    private val requests = ConcurrentHashMap<String, AgentRuntimeWire.RunRequest>()
    private val replies = ConcurrentHashMap<String, android.os.Messenger>()
    private val approvals = RuntimeApprovalSuspensions(RuntimeConfigRepository::oauthRuntimeConfigFor, requests, replies)
    private val context get() = RuntimeEnvironment.getApplication()
    private val relaxed = AgentPermissionState(AgentPermissionMode.FULL_ACCESS, 15L, 9L, 13L)
    private val tools = AgentToolPolicy(allowedTools = listOf("voice_synthesize", "read_file"))

    @Before
    fun setUp() {
        RunJournal.resetForTests()
        NexoExecutionStore.closeForTests()
        requests.clear()
        replies.clear()
        SuspendedRunRequestStore.delete(context, speech().runId)
        DatabaseRegistry.deleteAllForTests(context)
        RunSessionApprovalGrants.clearAllForTests()
    }

    @After
    fun tearDown() {
        RunSessionApprovalGrants.clearAllForTests()
        RunJournal.resetForTests()
        NexoExecutionStore.closeForTests()
        requests.clear()
        replies.clear()
        SuspendedRunRequestStore.delete(context, speech().runId)
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun inheritedPolicyKeepsHistoricalRestrictionsAndCurrentToolBounds() {
        val store = ApprovalLearningStore(context)
        val initial = RunPolicySnapshot(
            "source", 5L, 10L, AgentPermissionMode.FULL_ACCESS,
            AgentToolPolicy(disallowedTools = listOf("voice_synthesize")),
        )
        store.rememberPolicy(initial)
        store.inheritPolicy("source", "continued")
        val active = store.activatePolicy(
            "continued", tools, AgentToolPolicy(disallowedTools = listOf("read_file")), relaxed, resumed = true,
        )
        assertEquals(5L, active.capturedAt)
        assertEquals(10L, active.capturedRevision)
        assertEquals(AgentPermissionMode.MANUAL_APPROVAL, active.currentMode)
        assertFalse(active.toolPolicy.isAllowed("voice_synthesize"))
        assertFalse(active.toolPolicy.isAllowed("read_file"))
        assertFalse(active.toolPolicy.isAllowed("other"))
        assertEquals("manual_approval", store.rememberedPolicy("continued")!!.getString("effective_mode"))
    }

    @Test
    fun damagedPolicyFieldsDoNotActivateOrTransfer() {
        val store = ApprovalLearningStore(context)
        val prefs = context.getSharedPreferences("nexo_execution_approval_v1", 0)
        val original = RunPolicySnapshot("source", 2L, 1L, AgentPermissionMode.MANUAL_APPROVAL, tools)
        for ((field, invalid) in listOf(
            "mode" to "unknown", "effective_mode" to "full_access",
            "captured_at" to 1.5, "captured_revision" to -1,
            "allowed_tools" to "bad", "denied_tools" to JSONArray().put(7), "run_id" to "other",
        )) {
            val broken = original.toJson().put(field, invalid)
            assertTrue(prefs.edit().putString("policies", JSONObject().put("source", broken).toString()).commit())
            assertThrows(Exception::class.java) { store.inheritPolicy("source", "continued") }
            assertNull(store.rememberedPolicy("continued"))
            assertThrows(Exception::class.java) { store.activatePolicy("source", tools, tools, relaxed) }
        }
        assertThrows(IllegalStateException::class.java) {
            store.activatePolicy("continued", tools, tools, relaxed, resumed = true)
        }
    }

    private fun speech(provider: TtsProvider = TtsProvider.MINIMAX) = RuntimeDirectMediaActions.request(
        RuntimeDirectMediaActions.Action.Speech(provider), "hello", ConversationSubject.chat("chat-1"), "command-001",
    )

    @Test
    fun onlyPrivateApprovalRetainsMediaArgumentsAndBothSnapshotsKeepDeviceLock() {
        val request = speech()
        val run = RuntimeServiceRun(request, AgentRuntimeSession(request.runId, AgentRunController()))
        run.prepared(request)
        run.session.controller.requireOnDeviceProcessing()
        val privateSnapshot = run.approvalSnapshot()
        assertEquals(request.directMediaArguments, privateSnapshot.directMediaArguments)
        assertTrue(privateSnapshot.onDeviceOnly)
        assertTrue(run.snapshotRequest().onDeviceOnly)
        assertNull(run.snapshotRequest().directMediaArguments)
        assertNull(run.snapshotRequest(privateSnapshot).directMediaArguments)
        val handoff = checkNotNull(run.snapshotRequest().handoff)
        assertNull(AgentExternalArchivePayload.from(handoff.payload))
        assertFalse(handoff.payload.contains("tts_provider"))
    }

    private suspend fun suspendSpeech(
        request: AgentRuntimeWire.RunRequest,
        withFingerprint: Boolean = true,
        clock: Long = System.currentTimeMillis(),
    ) {
        val owner = NexoRunMapper.fromLegacy(request).request
        val call = RuntimeDirectMediaActions.command(request).call
        val inbox = PendingApprovalInboxRepository(context)
        val pending = inbox.enqueue(
            PendingApprovalItem(
                approvalId = "media-auth", runId = owner.runId.value, toolName = call.name,
                origin = PolicyOrigin.LOCAL_USER, risk = PolicyRisk.STANDARD_WRITE, status = PendingApprovalStatus.PENDING,
                title = "speech", who = "user", what = "speech", target = "audio", reason = "confirm",
                toolCallId = call.id, argumentsDigest = A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson),
                createdAtMs = clock, expiresAtMs = clock + 60_000L,
            ),
        )
        val recorder = NexoExecutionRecorder(NexoExecutionStore.get(context), owner)
        recorder.start()
        recorder.prepareInput(emptyList(), request.prompt, 0)
        recorder.suspendForApproval(pending, emptyList(), null, request.takeIf { withFingerprint })
        ApprovalLearningStore(context).rememberPolicy(
            RunPolicySnapshot(owner.runId.value, clock, 1L, AgentPermissionMode.MANUAL_APPROVAL, request.toolPolicy),
        )
        val run = RuntimeServiceRun(request, AgentRuntimeSession(request.runId, AgentRunController()))
        run.prepared(request)
        approvals.publish(context, run.approvalSnapshot(), pending.approvalId, null) {
            error("Undecided ticket dispatched")
        }
        val privateDir = context.noBackupFilesDir.resolve("suspended-runs")
        assertTrue(privateDir.listFiles().orEmpty().any { it.extension == "json" })
        assertFalse(context.filesDir.resolve("suspended-runs").exists())
        assertFalse(context.getExternalFilesDir(null)?.resolve("suspended-runs")?.exists() == true)
        requests.clear()
        val persisted = checkNotNull(SuspendedRunRequestStore.load(context, owner.runId.value))
        assertEquals(request.directMediaArguments, persisted.directMediaArguments)
        assertNull(run.snapshotRequest().directMediaArguments)
    }

    private suspend fun resolveSpeech(approved: Boolean = true, at: Long = System.currentTimeMillis()) {
        val inbox = PendingApprovalInboxRepository(context) { at }
        assertTrue(inbox.resolve("media-auth", approved) is PendingApprovalInboxRepository.ResolutionOutcome.Resolved)
    }

    private suspend fun recover(start: suspend (AgentRuntimeWire.RunRequest) -> Boolean) {
        RuntimeApprovalRecovery.restore(context) { payload ->
            approvals.handleApprovalDecision(
                context, payload, recovering = true, startResumedRun = start,
            )
        }
    }

    @Test
    fun localSpeechSurvivesProcessLossAndConcurrentRecoveryClaimsOnlyOnce() = runBlocking {
        val request = speech(TtsProvider.LOCAL)
        suspendSpeech(request)
        resolveSpeech()
        RunJournal.resetForTests()
        NexoExecutionStore.closeForTests()
        val started = java.util.concurrent.ConcurrentLinkedQueue<AgentRuntimeWire.RunRequest>()
        List(2) { async(Dispatchers.IO) { recover { started.add(it) } } }.awaitAll()
        recover { error("A committed ticket cannot be consumed twice") }
        val resumed = started.single()
        val continuation = NexoRunMapper.canonicalRunId(resumed.runId)
        val link = checkNotNull(DirectMediaApproval.verifyOwner(context, resumed, continuation))
        val ticket = checkNotNull(PendingApprovalInboxRepository(context).find("media-auth"))
        assertEquals(ticket.expiresAtMs, link.deadline(Long.MAX_VALUE))
        assertTrue(link.validAt(ticket.expiresAtMs - 1))
        assertFalse(link.validAt(ticket.expiresAtMs))
        assertFalse(link.validAt(checkNotNull(ticket.decidedAtMs) - 1))
        assertEquals(TtsProvider.LOCAL, link.command(resumed).speechProvider)
        assertFalse(SuspendedRunRequestStore.exists(context, request.runId))
    }

    @Test
    fun rejectedDecisionSettlesWithoutPrivateRequestOrToolExecution() = runBlocking {
        val request = speech()
        suspendSpeech(request)
        resolveSpeech(approved = false)
        SuspendedRunRequestStore.delete(context, request.runId)
        recover { error("Rejection cannot start a tool") }
        val owner = NexoRunMapper.canonicalRunId(request.runId)
        assertEquals(RunState.FAILED, RunJournal.get(context).findRun(owner)?.state)
        val decisions = RunJournal.get(context).timeline(owner).filter { it.fact.key == "approval:reject:media-auth" }
        assertEquals(1, decisions.size)
    }

    private suspend fun assertStillWaiting(request: AgentRuntimeWire.RunRequest) {
        recover { error("No verified authorization to resume") }
        val owner = NexoRunMapper.canonicalRunId(request.runId)
        assertEquals(RunState.WAITING_FOR_APPROVAL, RunJournal.get(context).findRun(owner)?.state)
        assertTrue(SuspendedRunRequestStore.exists(context, request.runId))
    }

    @Test
    fun undecidedAndRemoteSpeechCannotAutoResume() = runBlocking {
        val request = speech(TtsProvider.MINIMAX)
        suspendSpeech(request)
        assertStillWaiting(request)
        resolveSpeech()
        assertStillWaiting(request)
    }

    @Test
    fun missingFingerprintCannotAutoResumeEvenLocalSpeech() = runBlocking {
        val request = speech(TtsProvider.LOCAL)
        suspendSpeech(request, withFingerprint = false)
        resolveSpeech()
        assertStillWaiting(request)
    }

    @Test
    fun expiredApprovalCannotAutoResume() = runBlocking {
        val request = speech(TtsProvider.LOCAL)
        val past = System.currentTimeMillis() - 120_000L
        suspendSpeech(request, clock = past)
        resolveSpeech(at = past + 100L)
        assertStillWaiting(request)
    }

    @Test
    fun futureDecisionCannotAutoResume() = runBlocking {
        val request = speech(TtsProvider.LOCAL)
        val now = System.currentTimeMillis()
        suspendSpeech(request, clock = now)
        resolveSpeech(at = now + 55_000L)
        assertStillWaiting(request)
    }

    @Test
    fun swappedProviderCannotConvertACloudTicketIntoLocalAuthorization() = runBlocking {
        val request = speech()
        suspendSpeech(request)
        resolveSpeech()
        assertTrue(SuspendedRunRequestStore.save(context, speech(TtsProvider.LOCAL)))
        assertStillWaiting(request)
    }

    @Test
    fun restoredOAuthConfigurationCannotTriggerAccountRefreshOrResume() = runBlocking {
        val request = speech(TtsProvider.LOCAL)
        suspendSpeech(request)
        resolveSpeech()
        val account = request.config.copy(
            authMode = io.github.mangi.nexo.data.model.ProviderAuthModes.OPENAI_CHATGPT,
            providerId = "unbound-account",
        )
        assertTrue(SuspendedRunRequestStore.save(context, request.copy(config = account)))
        assertStillWaiting(request)
    }

    @Test
    fun changedSubjectCannotReceiveAnotherConversationsApproval() = runBlocking {
        val request = speech(TtsProvider.LOCAL)
        suspendSpeech(request)
        resolveSpeech()
        val other = RuntimeDirectMediaActions.request(
            RuntimeDirectMediaActions.Action.Speech(TtsProvider.LOCAL), "hello",
            ConversationSubject.chat("chat-2"), "command-001",
        )
        assertTrue(SuspendedRunRequestStore.save(context, other))
        assertStillWaiting(request)
    }


    private suspend fun approveSpeech(withFingerprint: Boolean = true): AgentRuntimeWire.RunRequest? {
        val request = speech()
        suspendSpeech(request, withFingerprint)
        resolveSpeech()
        val restarted = RuntimeApprovalSuspensions(RuntimeConfigRepository::oauthRuntimeConfigFor)
        val payload = AgentRuntimeWire.ApprovalDecisionPayload(request.runId, "media-auth", approved = true)
        var captured: AgentRuntimeWire.RunRequest? = null
        val accepted = restarted.handleApprovalDecision(context, payload) {
            captured = it
            true
        }
        assertEquals(withFingerprint, accepted)
        return captured
    }

    @Test
    fun approvedContinuationValidatesOriginalHandoffAndSettlesBothOwners() = runBlocking {
        val request = checkNotNull(approveSpeech())
        val current = NexoRunMapper.canonicalRunId(request.runId)
        val owner = NexoRunMapper.canonicalRunId(speech().runId)
        val link = checkNotNull(DirectMediaApproval.verifyOwner(context, request, current))
        val command = link.command(request)
        assertEquals(TtsProvider.MINIMAX, command.speechProvider)
        assertEquals("command-001", command.requestId)
        val wrongProvider = request.copy(directMediaArguments = speech(TtsProvider.QWEN).directMediaArguments)
        assertThrows(IllegalStateException::class.java) { runBlocking { link.command(wrongProvider) } }
        val spoofed = request.copy(runId = request.runId + "-other")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { DirectMediaApproval.verifyOwner(context, spoofed, NexoRunMapper.canonicalRunId(spoofed.runId)) }
        }
        val recorder = NexoExecutionRecorder(NexoExecutionStore.get(context), NexoRunMapper.fromLegacy(request).request)
        recorder.start()
        recorder.finish(AgentRuntimeWire.RunResult(request.runId, true, "done"), cancelled = false)
        link.finish(runtimeGateway(context), RunState.SUCCEEDED, RunEventType.RUN_SUCCEEDED, null)
        assertEquals(RunState.SUCCEEDED, RunJournal.get(context).findRun(owner)?.state)
        assertEquals(RunState.SUCCEEDED, RunJournal.get(context).findRun(current)?.state)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { DirectMediaApproval.verifyOwner(context, request, current) }
        }
        Unit
    }

    @Test
    fun oldSpeechTicketCannotAuthorizeAnUnboundProvider() = runBlocking {
        assertNull(approveSpeech(withFingerprint = false))
        val owner = NexoRunMapper.canonicalRunId(speech().runId)
        assertEquals(RunState.WAITING_FOR_APPROVAL, RunJournal.get(context).findRun(owner)?.state)
    }
}
