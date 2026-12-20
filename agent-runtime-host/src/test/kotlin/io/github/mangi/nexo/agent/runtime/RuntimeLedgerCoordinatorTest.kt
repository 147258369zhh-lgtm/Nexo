package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeLedgerCoordinatorTest {
    private class Run(request: AgentRuntimeWire.RunRequest, reply: Messenger?) :
        RuntimeRunHandle<AgentRuntimeSession>(
            request, AgentRuntimeSession(request.runId, testRunController(), approvalReply = reply), null, {},
        )

    private val runs = RuntimeRunRegistry<Run>()

    @Test
    fun duplicateObserversAndReusedIdsCannotRedirectApprovalReplies() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "original", prompt = "text", images = emptyList(),
            config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "test", systemPrompt = ""),
            handoff = AgentRuntimeWire.EntryHandoff("original", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"),
        )
        val reply = Messenger(Handler(Looper.getMainLooper()))
        val first = (runs.admit(request) { Run(request, reply) } as RuntimeRunRegistry.Admission.Accepted).run
        val duplicate = runs.admit(request) { error("unexpected replacement") } as RuntimeRunRegistry.Admission.Duplicate
        assertTrue(duplicate.run.session.attach({}, {}))
        assertSame(reply, duplicate.run.session.approvalReply)
        val ledger = RuntimeLedgerCoordinator(runs) { _, _, _ -> error("unexpected recovery") }
        val canonical = NexoRunMapper.canonicalRunId(request.runId)
        assertSame(first, ledger.findLive(canonical, "alias"))
        assertSame(first, runs.finish(request.runId, first.session))
        val next = (runs.admit(request) { Run(request, null) } as RuntimeRunRegistry.Admission.Accepted).run
        assertSame(next, ledger.findLive(canonical, request.runId))
        assertNull(next.session.approvalReply)
        assertSame(reply, first.session.approvalReply)
    }

    @Test
    fun onlyInitialRecoveryReplaysAfterReconciliationWithMatchingLiveBinder() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val events = mutableListOf<String>()
        val ledger = RuntimeLedgerCoordinator(runs) { _, _, roots ->
            assertTrue(roots.isEmpty())
            events += "reconcile"
        }
        val binder = Binder()
        val executor = Executors.newSingleThreadExecutor()
        val ingress = RuntimeIngressQueue(executor)
        val payload = AgentRuntimeWire.ApprovalDecisionPayload("run", "approval", true)
        val target = RuntimeRecoveryTarget(binder, ingress) {
            assertSame(payload, it)
            events += "dispatch"
            true
        }
        try {
            ledger.reconcileAbandoned(context)
            assertEquals(listOf("reconcile"), events)
            var active: RuntimeRecoveryTarget? = null
            ledger.restore(context, { _, send ->
                assertFalse(send(binder, payload))
                active = target
                assertFalse(send(Binder(), payload))
                executor.execute { events += "queued" }
                assertTrue(send(binder, payload))
                ingress.shutdown()
                assertFalse(send(binder, payload))
            }) { active }
            assertEquals(listOf("reconcile", "reconcile", "queued", "dispatch"), events)
        } finally {
            ingress.shutdown()
        }
    }
}
