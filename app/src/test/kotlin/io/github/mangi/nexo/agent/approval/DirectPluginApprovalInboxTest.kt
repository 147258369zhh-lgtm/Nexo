package io.github.mangi.nexo.agent.approval

import android.app.Application
import io.github.mangi.nexo.agent.control.AppControlApprovalQueue
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DirectPluginApprovalInboxTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val queue = AppControlApprovalQueue(
        effectiveMode = { AgentPermissionMode.MANUAL_APPROVAL },
        notifications = PendingApprovalNotifier,
    )
    private val info = NexoControlCapabilityInfo(
        "plugin2:fixture:write", "write", "plugin2", "confirm", NexoControlDanger.CONFIRM, JSONObject(), false,
    )

    @After fun cleanup() {
        PendingApprovalInboxService.resetForTests()
        NexoRunDatabase.closeForTests()
    }

    @Test fun dismissedOrDeferredPluginCallResumesOnlyOnInboxDecision() = runBlocking {
        withTimeout(10_000) {
            for ((dismiss, approved) in listOf(false to true, false to false, true to true, true to false)) {
                val result = async(start = CoroutineStart.UNDISPATCHED) {
                    queue.awaitApproval(
                        info, JSONObject(), controller = null, origin = PolicyOrigin.PLUGIN_RUNTIME,
                        redLine = HardRedLine.FINANCIAL_TRANSACTION, approvalContext = context,
                    )
                }
                val request = checkNotNull(queue.pending.value)
                assertTrue(if (dismiss) queue.dismiss(request.id) else queue.deferToInbox(request.id))
                val repository = PendingApprovalInboxRepository(context)
                while (repository.find(request.id) == null) delay(10)
                assertFalse(result.isCompleted)
                val decision = if (approved) PendingApprovalInboxService.approve(context, request.id)
                    else PendingApprovalInboxService.reject(context, request.id)
                assertTrue(decision.accepted)
                assertEquals(approved, result.await())
            }
        }
    }

    @Test fun orphanedPluginApprovalCannotResumeOrGrant() = runBlocking {
        val now = System.currentTimeMillis()
        val item = PendingApprovalItem(
            approvalId = UUID.randomUUID().toString(), runId = "direct-plugin:" + UUID.randomUUID(),
            toolName = info.id, origin = PolicyOrigin.PLUGIN_RUNTIME, risk = PolicyRisk.STANDARD_WRITE,
            status = PendingApprovalStatus.PENDING, title = "write", who = "plugin", what = "write",
            target = "file", reason = "confirm", createdAtMs = now, expiresAtMs = now + 60_000,
        )
        PendingApprovalInboxRepository(context).enqueue(item)
        val result = PendingApprovalInboxService.approve(context, item.approvalId)
        assertFalse(result.accepted)
        assertEquals("RESUME_UNAVAILABLE", result.code)
    }

    @Test fun inlineBudgetDecisionResumesOriginalWaiterAndCancellationKeepsOtherApproval() = runBlocking {
        withTimeout(10_000) {
            val controller = AgentRunController()
            controller.bindExecutionIdentity(RunRequest(RunId("budget-inline"), RunSource.CHAT, RunMode.CHAT,
                HostId("native-android"), SessionId("budget-session")))
            val budget = info.copy(id = "run_budget:rounds")
            val repository = PendingApprovalInboxRepository(context)
            val now = System.currentTimeMillis()
            val unrelated = PendingApprovalItem(
                approvalId = UUID.randomUUID().toString(), runId = "budget-inline", toolName = "other",
                origin = PolicyOrigin.LOCAL_USER, risk = PolicyRisk.STANDARD_WRITE,
                status = PendingApprovalStatus.PENDING, title = "other", who = "user", what = "other",
                target = "file", reason = "confirm", createdAtMs = now, expiresAtMs = now + 60_000,
            )
            repository.enqueue(unrelated)
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                queue.awaitApproval(budget, JSONObject(), controller = controller, ownerDecisionOnly = true,
                    suspendToInboxOnDefer = false, approvalContext = context)
            }
            val request = checkNotNull(queue.pending.value)
            assertTrue(queue.deferToInbox(request.id))
            while (repository.find(request.id) == null) delay(10)
            assertFalse(result.isCompleted)
            assertTrue(PendingApprovalInboxService.approve(context, request.id).accepted)
            assertTrue(result.await())
            assertEquals(PendingApprovalStatus.PENDING, repository.find(unrelated.approvalId)?.status)
        }
    }

    @Test fun cancellingInlineWaitRevokesOnlyItsOwnApproval() = runBlocking {
        withTimeout(10_000) {
            val controller = AgentRunController()
            controller.bindExecutionIdentity(RunRequest(RunId("cancel-inline"), RunSource.CHAT, RunMode.CHAT,
                HostId("native-android"), SessionId("cancel-session")))
            val repository = PendingApprovalInboxRepository(context)
            val now = System.currentTimeMillis()
            val other = PendingApprovalItem(
                approvalId = UUID.randomUUID().toString(), runId = "cancel-inline", toolName = "other",
                origin = PolicyOrigin.LOCAL_USER, risk = PolicyRisk.STANDARD_WRITE,
                status = PendingApprovalStatus.PENDING, title = "other", who = "user", what = "other",
                target = "file", reason = "confirm", createdAtMs = now, expiresAtMs = now + 60_000,
            )
            repository.enqueue(other)
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { queue.awaitApproval(info.copy(id = "run_budget:rounds"), JSONObject(),
                    controller = controller, ownerDecisionOnly = true, suspendToInboxOnDefer = false,
                    approvalContext = context) }
            }
            val request = checkNotNull(queue.pending.value)
            assertTrue(queue.deferToInbox(request.id))
            while (repository.find(request.id) == null) delay(10)
            controller.cancel()
            assertTrue(result.await().isFailure)
            assertEquals(PendingApprovalStatus.CANCELLED, repository.find(request.id)?.status)
            assertEquals(PendingApprovalStatus.PENDING, repository.find(other.approvalId)?.status)
        }
    }
}
