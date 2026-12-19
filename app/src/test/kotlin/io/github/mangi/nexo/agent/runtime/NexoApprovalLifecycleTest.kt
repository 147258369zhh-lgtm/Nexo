package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.RunApprovalSession
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.capability.NexoCapabilityDirectory
import io.github.mangi.nexo.agent.capability.NexoExecutionGate
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoControlException
import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.agent.control.SettingsControlSnapshots
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[36],application=Application::class)
class NexoApprovalLifecycleTest {
    @org.junit.Before fun initializePolicyStorage() {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(RuntimeEnvironment.getApplication())
        kotlinx.coroutines.runBlocking { io.github.mangi.nexo.data.datastore.SettingsDataStore.agentProtectedPackages() }
    }

    @Test fun outerCancellationIsNotReportedAsTheApprovalTimeout() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val request = legacy()
            val canonical = NexoRunMapper.fromLegacy(request).request
            val recorder = NexoExecutionRecorder(store, canonical)
            val controller = AgentRunController()
            recorder.bindController(controller)
            recorder.start()
            val failure = runCatching {
                withTimeout(25) {
                    NexoExecutionGate.authorize(context, request, "terminal", JSONObject().put("command", "echo fixture"), controller,
                        System.currentTimeMillis() + 60_000)
                }
            }.exceptionOrNull()
            assertTrue(failure is TimeoutCancellationException)
            val resolution = store.timeline(canonical.runId).single { it.event.type == RunEventType.APPROVAL_RESOLVED }
            assertEquals("APPROVAL_CANCELLED", resolution.fact.errorCode)
            assertEquals(RunState.CANCELLED, store.items(canonical.runId).single().state)
            assertNull(NexoAppControlConfirmation.pending.value)
            assertFalse(controller.waitingForApproval)
            recorder.finish(AgentRuntimeWire.RunResult(request.runId, false, "", "fixture stopped"), true)
        }
    }

    @Test fun failedApprovalResolutionCannotAuthorizeExecutionAndReleasesTheVisibleRequest() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val request = legacy()
            val canonical = NexoRunMapper.fromLegacy(request).request
            val recorder = NexoExecutionRecorder(store, canonical)
            val controller = AgentRunController()
            recorder.bindController(controller)
            recorder.start()
            store.writableDatabase.execSQL("""CREATE TRIGGER fail_resolution BEFORE INSERT ON execution_events
                WHEN NEW.type='APPROVAL_RESOLVED' BEGIN SELECT RAISE(ABORT,'fixture disk error'); END""")
            var executed = false
            val execution = async(Dispatchers.Default) { runCatching {
                val authorization = NexoExecutionGate.authorize(context, request, "terminal", JSONObject().put("command", "echo fixture"), controller,
                    System.currentTimeMillis() + 60_000)
                if (authorization == CapabilityAuthorization.Allowed) executed = true
            } }
            try {
                val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                NexoAppControlConfirmation.approve(approval.id)
                assertTrue(withTimeout(3_000) { execution.await() }.isFailure)
                assertFalse(executed)
                assertNull(NexoAppControlConfirmation.pending.value)
                assertFalse(controller.waitingForApproval)
                assertEquals(RunState.WAITING_AUTH, store.find(canonical.runId)?.state)
                recorder.finish(AgentRuntimeWire.RunResult(request.runId, false, "", "recording failed"), false)
                assertEquals(RunState.INTERRUPTED, store.items(canonical.runId).single().state)
            } finally {
                controller.cancel()
                execution.cancelAndJoin()
            }
        }
    }

    @Test fun approvingWhileUserPausedSettlesApprovalWithoutResumingExecution() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val request = legacy()
            val canonical = NexoRunMapper.fromLegacy(request).request
            val recorder = NexoExecutionRecorder(store, canonical)
            val controller = AgentRunController()
            recorder.bindController(controller)
            recorder.start()
            val resolved = CompletableDeferred<Unit>()
            val observer = controller.observeApprovals {
                if (it.phase == RunApprovalPhase.APPROVED) resolved.complete(Unit)
            }
            val execution = async(Dispatchers.Default) {
                NexoExecutionGate.authorize(context, request, "terminal", JSONObject().put("command", "echo fixture"), controller,
                    System.currentTimeMillis() + 60_000)
            }
            try {
                val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                controller.pause()
                assertEquals(RunState.WAITING_AUTH, store.find(canonical.runId)?.state)
                NexoAppControlConfirmation.approve(approval.id)
                withTimeout(3_000) { resolved.await() }
                assertEquals(RunState.PAUSED, store.find(canonical.runId)?.state)
                assertFalse(controller.waitingForApproval)
                assertFalse(execution.isCompleted)
                controller.resume()
                assertEquals(CapabilityAuthorization.Allowed, withTimeout(3_000) { execution.await() })
                assertEquals(RunState.RUNNING, store.find(canonical.runId)?.state)
                assertEquals(listOf(RunEventType.RUN_PAUSED, RunEventType.RUN_RESUMED),
                    store.timeline(canonical.runId).map { it.event.type }.filter {
                        it in setOf(RunEventType.RUN_PAUSED, RunEventType.RUN_RESUMED)
                    })
            } finally {
                controller.cancel()
                execution.cancelAndJoin()
                observer.close()
                recorder.finish(AgentRuntimeWire.RunResult(request.runId, false, "", "fixture stopped"), true)
            }
        }
    }

    @Test fun guiPauseAndResumeCommitBeforePublishingTheirStateAndDetachAtTerminal() {
        NexoExecutionStore(context).use { store ->
            val canonical = NexoRunMapper.fromLegacy(legacy()).request
            val recorder = NexoExecutionRecorder(store, canonical)
            val controller = AgentRunController()
            recorder.bindController(controller)
            recorder.start()
            val gui = GuiControlCoordinator()
            gui.openRun("approval-run", controller).use { run ->
                run.withAction {}
                assertTrue(gui.pauseForUser("approval-run"))
                assertEquals(RunState.PAUSED, store.find(canonical.runId)?.state)
                assertTrue(gui.resumeForUser())
                assertEquals(RunState.RUNNING, store.find(canonical.runId)?.state)
                store.writableDatabase.execSQL("""CREATE TRIGGER fail_pause BEFORE INSERT ON execution_events
                    WHEN NEW.type='RUN_PAUSED' BEGIN SELECT RAISE(ABORT,'fixture disk error'); END""")
                assertThrows(Exception::class.java) { gui.pauseForUser("approval-run") }
                assertFalse(controller.isPaused)
                assertFalse(gui.state.value.userPaused)
                assertEquals(RunState.RUNNING, store.find(canonical.runId)?.state)
                store.writableDatabase.execSQL("DROP TRIGGER fail_pause")
            }
            recorder.finish(AgentRuntimeWire.RunResult("approval-run", true, "fixture"), false)
            val terminal = store.find(canonical.runId)
            controller.pause(); controller.resume()
            assertEquals(terminal, store.find(canonical.runId))
        }
    }

    @Test fun nestedAppControlApprovalUsesTheToolInvocationOwnerAndRestoresScope()= runBlocking {
        NexoExecutionStore(context).use { store ->
            val canonical=NexoRunMapper.fromLegacy(legacy()).request
            val recorder=NexoExecutionRecorder(store,canonical);val controller=AgentRunController()
            recorder.bindController(controller);recorder.start()
            val execution=async(Dispatchers.Default) {
                assertNull(RuntimeInvocationScope.controller)
                try { RuntimeInvocationScope.withControllerSuspend(controller) {
                    NexoAppControlRegistry.tool.execute(context,JSONObject().put("action","execute")
                        .put("id","mcp_server.delete")
                        .put("parameters",JSONObject().put("serverId","approval-test-fixture")))
                } } finally { assertNull(RuntimeInvocationScope.controller) }
            }
            try {
                val approval=withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals("mcp_server.delete",approval.capabilityId)
                assertEquals(RunState.WAITING_AUTH,store.find(canonical.runId)?.state)
                NexoAppControlConfirmation.cancel(approval.id)
                assertFalse(JSONObject(withTimeout(3_000) { execution.await() }).getBoolean("ok"))
                assertEquals(RunState.RUNNING,store.find(canonical.runId)?.state)
                val resolved=store.timeline(canonical.runId).single { it.event.type==RunEventType.APPROVAL_RESOLVED }
                assertEquals("APPROVAL_REJECTED",resolved.fact.errorCode)
            } finally {
                execution.cancelAndJoin()
                NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
                recorder.finish(AgentRuntimeWire.RunResult("approval-run",false,"","fixture"),false)
            }
        }
    }

    @Test fun quietRunMustNotRequestElevationOrHideARealApproval() = runBlocking {
        val request = legacy().copy(quietProgress = true)
        val controller = AgentRunController()
        val forbidden = JSONObject(RuntimeInvocationScope.withControllerSuspend(controller) {
            NexoAppControlRegistry.tool.execute(context, JSONObject().put("action", "execute")
                .put("id", "settings.agent_permission").put("parameters", JSONObject().put("mode", "full_access")))
        })
        assertFalse(forbidden.getBoolean("ok"))
        assertEquals("PERMISSION_MODE_LOCAL_USER_ONLY", forbidden.getString("code"))
        assertNull(NexoAppControlConfirmation.pending.value)
        val execution = async(Dispatchers.Default) {
            NexoExecutionGate.authorize(context, request, "terminal", JSONObject().put("command", "echo fixture"), controller,
                System.currentTimeMillis() + 60_000)
        }
        try {
            val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
            NexoAppControlConfirmation.cancel(approval.id)
            assertFalse(withTimeout(3_000) { execution.await() } == CapabilityAuthorization.Allowed)
        } finally {
            controller.cancel()
            execution.cancelAndJoin()
        }
    }

    private val context get()=RuntimeEnvironment.getApplication()
    private fun legacy()=AgentRuntimeWire.RunRequest("approval-run","fixture",
        ModelConfig(baseUrl="https://fixture.invalid",apiKey="MODEL_SECRET",model="fixture",systemPrompt=""),
        images=emptyList())

    @Test fun visibleApprovalSharesItsIdWithDurableWaitAndLiveSnapshot()= runBlocking {
        NexoExecutionStore(context).use { store ->
            val request=legacy();val canonical=NexoRunMapper.fromLegacy(request).request
            val recorder=NexoExecutionRecorder(store,canonical);val controller=AgentRunController()
            recorder.bindController(controller);recorder.start()
            val run=RuntimeServiceRun(request,AgentRuntimeSession(request.runId,controller))
            run.prepared(request)
            val execution=async(Dispatchers.Default) {
                NexoExecutionGate.authorize(context,request,"terminal",JSONObject().put("command","PRIVATE_COMMAND"),
                    controller,System.currentTimeMillis()+60_000)
            }
            try {
                val approval=withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals(RunState.WAITING_AUTH,store.find(canonical.runId)?.state)
                assertEquals(AgentRuntimeWire.RunPhase.WaitingForAuthorization,run.snapshot().phase)
                val requested=store.timeline(canonical.runId).single { it.event.type==RunEventType.APPROVAL_REQUIRED }
                assertTrue(requested.fact.key.contains(approval.id))
                assertTrue(NexoAppControlConfirmation.approve(approval.id))
                assertEquals(CapabilityAuthorization.Allowed,withTimeout(3_000) { execution.await() })
                val resolved=store.timeline(canonical.runId).single { it.event.type==RunEventType.APPROVAL_RESOLVED }
                assertEquals(requested.event.itemId,resolved.event.itemId)
                assertEquals(true,resolved.fact.success)
                assertEquals(RunState.RUNNING,store.find(canonical.runId)?.state)
                assertFalse(controller.waitingForApproval)
                assertFalse(store.timeline(canonical.runId).toString().contains("PRIVATE_COMMAND"))
                assertFalse(store.timeline(canonical.runId).toString().contains("MODEL_SECRET"))
            } finally {
                execution.cancelAndJoin()
                NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
                recorder.finish(AgentRuntimeWire.RunResult(request.runId,false,"","fixture stopped"),false)
            }
        }
    }

    @Test fun timeoutSuspendsToDurableInboxZeroThreadAndResumesOnInboxApproval() = runBlocking {
        RunSessionApprovalGrants.clearAllForTests()
        PendingApprovalInboxService.resetForTests()
        try {
            NexoExecutionStore(context).use { store ->
                val request = legacy()
                val canonical = NexoRunMapper.fromLegacy(request).request
                val recorder = NexoExecutionRecorder(store, canonical)
                val controller = AgentRunController()
                recorder.bindController(controller)
                recorder.start()

                val args = JSONObject().put("command", "echo hello")
                val failure = runCatching {
                    NexoExecutionGate.authorize(
                        context, request, "terminal", args, controller,
                        System.currentTimeMillis() + 60_000, approvalTimeoutMillis = 25,
                    )
                }.exceptionOrNull()
                assertTrue("Expected RunSuspendedForApprovalException, got $failure", failure is RunSuspendedForApprovalException)
                val suspended = failure as RunSuspendedForApprovalException
                assertFalse(controller.waitingForApproval)
                assertNull(NexoAppControlConfirmation.pending.value)

                // Durable PendingApprovalEntity persisted in nexo_run.db with 0 held coroutines.
                val repo = PendingApprovalInboxRepository(context)
                val persisted = repo.find(suspended.request.approvalId)
                assertNotNull(persisted)
                assertEquals(PendingApprovalStatus.PENDING, persisted?.status)
                assertEquals("terminal", persisted?.toolName)

                // Approving from PendingApprovalInboxService resolves the DB row and authorizes resumed call cleanly.
                PendingApprovalInboxService.bindRunGatewayProvider { io.github.mangi.nexo.agent.runtime.InlineApprovalTestGateway }
                val approved = PendingApprovalInboxService.approve(
                    context = context,
                    approvalId = suspended.request.approvalId,
                    scope = ApprovalGrantScope.ONCE,
                )
                assertTrue(approved.accepted)
                assertEquals(PendingApprovalStatus.APPROVED_ONCE, repo.find(suspended.request.approvalId)?.status)

                val resumed = NexoExecutionGate.authorize(
                    context, request, "terminal", args, controller,
                    System.currentTimeMillis() + 60_000, approvalTimeoutMillis = 25,
                )
                assertEquals(CapabilityAuthorization.Allowed, resumed)
                assertNull(NexoAppControlConfirmation.pending.value)
                recorder.finish(AgentRuntimeWire.RunResult(request.runId, true, "resumed"), false)
            }
        } finally {
            RunSessionApprovalGrants.clearAllForTests()
            PendingApprovalInboxService.resetForTests()
            NexoRunDatabase.closeForTests()
        }
    }

    @Test fun cancellationSettlesOnlyThisRunsApprovalAndRetainsCanonicalCancel()= runBlocking {
        NexoExecutionStore(context).use { store ->
            val request=legacy();val canonical=NexoRunMapper.fromLegacy(request).request
            val recorder=NexoExecutionRecorder(store,canonical);val controller=AgentRunController()
            recorder.bindController(controller);recorder.start()
            val execution=async(Dispatchers.Default) { runCatching {
                NexoExecutionGate.authorize(context,request,"terminal",JSONObject().put("command", "echo fixture"),controller,System.currentTimeMillis()+60_000)
            } }
            try {
                withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                controller.cancel()
                val result=runCatching { withTimeout(3_000) { execution.await() } }
                assertTrue(result.isFailure || result.getOrNull()?.isFailure==true)
                assertNull(NexoAppControlConfirmation.pending.value)
                assertFalse(controller.waitingForApproval)
                val resolved=store.timeline(canonical.runId).single { it.event.type==RunEventType.APPROVAL_RESOLVED }
                assertEquals("APPROVAL_CANCELLED",resolved.fact.errorCode)
                recorder.finish(AgentRuntimeWire.RunResult(request.runId,false,"","stopped"),true)
                assertEquals(RunState.CANCELLED,store.find(canonical.runId)?.state)
            } finally { execution.cancelAndJoin() }
        }
    }

    @Test fun resolvingOneOfTwoPendingWaitsCannotResumeTheOther() {
        NexoExecutionStore(context).use { store ->
            val canonical=NexoRunMapper.fromLegacy(legacy()).request
            val recorder=NexoExecutionRecorder(store,canonical);val controller=AgentRunController()
            recorder.bindController(controller);recorder.start()
            val first=controller.beginApproval("terminal")
            val second=controller.beginApproval("app_state_control")
            first.resolve(RunApprovalPhase.APPROVED)
            assertEquals(RunState.WAITING_AUTH,store.find(canonical.runId)?.state)
            assertTrue(controller.waitingForApproval)
            second.resolve(RunApprovalPhase.REJECTED)
            first.close();second.close()
            assertEquals(RunState.RUNNING,store.find(canonical.runId)?.state)
            assertEquals(2,store.timeline(canonical.runId).count { it.event.type==RunEventType.APPROVAL_RESOLVED })
            recorder.finish(AgentRuntimeWire.RunResult("approval-run",true,"fixture"),false)
        }
    }

    @Test fun failedWaitRecordPreventsTheConfirmationUIFromOpening()= runBlocking {
        NexoExecutionStore(context).use { store ->
            val request=legacy();val canonical=NexoRunMapper.fromLegacy(request).request
            val recorder=NexoExecutionRecorder(store,canonical);val controller=AgentRunController()
            recorder.bindController(controller);recorder.start()
            store.writableDatabase.execSQL("""CREATE TRIGGER fail_approval BEFORE INSERT ON execution_events
                WHEN NEW.type='APPROVAL_REQUIRED' BEGIN SELECT RAISE(ABORT,'fixture disk error'); END""")
            assertTrue(runCatching { NexoExecutionGate.authorize(context,request,"terminal",JSONObject().put("command", "echo fixture"),controller,
                System.currentTimeMillis()+60_000) }.isFailure)
            assertNull(NexoAppControlConfirmation.pending.value)
            assertFalse(controller.waitingForApproval)
            assertEquals(RunState.RUNNING,store.find(canonical.runId)?.state)
            recorder.finish(AgentRuntimeWire.RunResult(request.runId,false,"","fixture"),false)
        }
    }

    @Test fun deterministicLearnedPreferenceAutoAllowsWithZeroLlmAndRedLineIsNeverLearned() = runBlocking {
        val settings = io.github.mangi.nexo.data.datastore.SettingsDataStore
        settings.init(context)
        val previous = settings.agentPermissionState().mode
        settings.setAgentPermissionMode(AgentPermissionMode.SMART_APPROVAL)
        try {
            val state = settings.agentPermissionState()
            val request = legacy()
            val controller = AgentRunController()
            val policy = RunPolicySnapshot(request.runId, System.currentTimeMillis(), state.revision, AgentPermissionMode.SMART_APPROVAL, request.toolPolicy)
            val session = RunApprovalSession(ApprovalLearningStore(context), "fixture", "project:fixture")
            controller.bindApprovalPolicy(policy, session = session)
            controller.bindExecutionIdentity(
                RunRequest(RunId("approval-run"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), projectId = "project:fixture"),
            )

            // 1. Seed 3 real user approvals for an exact learnable delete_file scope -> SMART auto-allows with 0 LLM.
            val deleteArgs = JSONObject()
                .put("environment", "android")
                .put("identity", "user")
                .put("path", "/data/local/tmp/fixture.txt")
            val schema = NexoCapabilityDirectory.get(context).schema("delete_file")!!
            val scope = ApprovalActionScope(
                tool = "delete_file",
                hostIdentity = "native-android",
                schemaDigest = SettingsControlSnapshots.hash(schema),
                effect = NexoCapabilityDirectory.get(context).describe("delete_file")!!.effectClass,
                project = "project:fixture",
                argumentsDigest = A2AToolCallIdentity.canonicalArgumentsDigest(deleteArgs),
                learnable = true,
                targetLabel = "environment=android · identity=user · path=/data/local/tmp/fixture.txt",
            )
            repeat(3) { idx ->
                session.store.recordLocalUserDecision(scope, true, "approval-run", "seed-$idx")
            }
            val autoAllowed = NexoExecutionGate.authorize(
                context, request, "delete_file", deleteArgs, controller, System.currentTimeMillis() + 60_000,
            )
            assertEquals(CapabilityAuthorization.Allowed, autoAllowed)
            assertNull(NexoAppControlConfirmation.pending.value)

            // 2. Hard Red Line (RL2: rm -rf /sdcard) ALWAYS prompts locally even in FULL_ACCESS and is NEVER learnable.
            settings.setAgentPermissionMode(AgentPermissionMode.FULL_ACCESS)
            val fullState = settings.agentPermissionState()
            val fullController = AgentRunController()
            fullController.bindApprovalPolicy(
                RunPolicySnapshot("rl-run", System.currentTimeMillis(), fullState.revision, AgentPermissionMode.FULL_ACCESS, request.toolPolicy),
                session = RunApprovalSession(ApprovalLearningStore(context), "fixture", "project:fixture"),
            )
            val execution = async(Dispatchers.Default) {
                NexoExecutionGate.authorize(
                    context, request.copy(runId = "rl-run"), "terminal",
                    JSONObject().put("command", "rm -rf /sdcard"),
                    fullController, System.currentTimeMillis() + 60_000,
                )
            }
            try {
                val pending = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals(HardRedLine.MASS_IRREVERSIBLE_DESTRUCTION, pending.redLine)
                assertFalse(pending.allowForThisRunOption)
                assertFalse(pending.learnable)
                assertTrue(NexoAppControlConfirmation.reject(pending.id))
                val denied = withTimeout(3_000) { execution.await() } as CapabilityAuthorization.Denied
                assertEquals("LOCAL_CONFIRMATION_DENIED", denied.code)
            } finally {
                execution.cancelAndJoin()
                NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
            }
        } finally {
            settings.setAgentPermissionMode(previous)
        }
    }

}
