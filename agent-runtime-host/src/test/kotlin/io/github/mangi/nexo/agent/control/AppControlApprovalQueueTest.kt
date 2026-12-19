package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.approval.PendingApprovalNotifications
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppControlApprovalQueueTest {
    private val info = NexoControlCapabilityInfo(
        "fixture.send", "发送", "fixture", "确认", NexoControlDanger.CONFIRM, JSONObject(), false,
    )
    private val queue = AppControlApprovalQueue(
        effectiveMode = { AgentPermissionMode.FULL_ACCESS },
        notifications = PendingApprovalNotifications(0) { _, _ -> error("Unexpected notification") },
    )
    private val controller = AgentRunController(
        approvals = queue,
        resolveEffect = { _, _ -> error("Unexpected tool") },
        replayVerdict = { error("Unexpected replay") },
    )

    @Test
    fun fullAccessStillPromptsForRedLinesAndOwnerDecisions(): Unit = runBlocking {
        RuntimeInvocationScope.withControllerSuspend(controller) {
            withTimeout(3_000) {
                val financial = async(start = CoroutineStart.UNDISPATCHED) {
                    queue.awaitApproval(info, JSONObject(), redLine = HardRedLine.FINANCIAL_TRANSACTION)
                }
                val request = checkNotNull(queue.pending.value)
                assertTrue(controller.waitingForApproval)
                assertFalse(request.allowForThisRunOption)
                assertFalse(request.learnable)
                assertTrue(queue.reject(request.id))
                assertFalse(financial.await())
                val owner = async(start = CoroutineStart.UNDISPATCHED) {
                    queue.awaitApproval(info, JSONObject(), ownerDecisionOnly = true)
                }
                val next = checkNotNull(queue.pending.value)
                assertFalse(queue.approve(request.id))
                assertFalse(next.allowForThisRunOption)
                assertTrue(queue.cancel(next.id))
                assertFalse(owner.await())
                assertFalse(controller.waitingForApproval)
                assertEquals(0, queue.pendingCount.value)
            }
        }
    }

    @Test
    fun deferringOwnerPromptWithoutInboxEndsTheWait(): Unit = runBlocking {
        RuntimeInvocationScope.withControllerSuspend(controller) {
            withTimeout(3_000) {
                val result = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        queue.awaitApproval(info, JSONObject(), ownerDecisionOnly = true, suspendToInboxOnDefer = false)
                    }.exceptionOrNull()
                }
                val request = checkNotNull(queue.pending.value)
                assertTrue(queue.deferToInbox(request.id))
                assertEquals("CONFIRMATION_TIMEOUT", (result.await() as NexoControlException).code)
                assertFalse(controller.waitingForApproval)
                assertEquals(0, queue.pendingCount.value)
            }
        }
    }
}
