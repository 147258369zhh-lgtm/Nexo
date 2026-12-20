package io.github.mangi.nexo.agent.capability

import android.app.Application
import io.github.mangi.nexo.agent.approval.ApprovalAuditSink
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.storage.PendingApprovalDao
import io.github.mangi.nexo.storage.PendingApprovalEntity
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class A2APolicyAdapterTest {
    @Test
    fun authRequiredDoesNotReportAnInboxItemWhenPersistenceFails() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dao = pendingDao { throw IllegalStateException("storage unavailable") }
        var notified = false
        try {
            A2APolicyAdapter.enqueueInboxForAuthRequired(
                context = context,
                runId = "remote-run",
                toolName = "send_sms",
                decision = evaluateSend(setOf("send_sms")) as PolicyDecision.AskUser,
                effect = EffectClass.EXTERNAL_SIDE_EFFECT,
                argumentsDigest = "digest",
                inbox = { PendingApprovalInboxRepository(dao = { dao }, audit = {}) },
                learningStore = { error("An uncommitted approval must not be audited as persisted") },
                notifyPending = { _, _ -> notified = true },
            )
            fail("Persistence failure must propagate")
        } catch (failure: IllegalStateException) {
            assertEquals("storage unavailable", failure.message)
        }
        assertFalse(notified)
    }

    @Test
    fun peerAllowlistPrecedesRedLineAndHostMode() {
        val denied = evaluateSend(emptySet()) as PolicyDecision.Deny
        assertEquals("A2A_PEER_TOOL_NOT_ALLOWED", denied.reasonCode)

        val ask = evaluateSend(setOf("send_sms")) as PolicyDecision.AskUser
        assertEquals(HardRedLine.UNSOLICITED_SOCIAL_MESSAGE, ask.redLine)
        assertEquals("远端 A2A 对等体（peer-1）", ask.who)
        assertEquals("recipient", ask.target)
        assertFalse(ask.learnable)
        assertFalse(ask.allowForThisRunOption)
    }

    @Test
    fun authRequiredPersistsThenNotifiesThenAuditsTheSameRemoteRequest() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val events = mutableListOf<String>()
        lateinit var stored: PendingApprovalEntity
        lateinit var notified: PendingApprovalItem
        lateinit var audit: JSONObject
        val dao = pendingDao {
            stored = it
            events += "insert"
        }
        val sink = object : ApprovalAuditSink {
            override fun append(value: JSONObject, legacyAudit: String?) {
                audit = value
                events += value.getString("type")
            }

            override fun discardForRestore() = error("Unexpected restore")
        }
        val decision = evaluateSend(setOf("send_sms")) as PolicyDecision.AskUser
        val item = A2APolicyAdapter.enqueueInboxForAuthRequired(
            context = context,
            runId = "remote-run",
            toolName = "send_sms",
            decision = decision,
            effect = EffectClass.EXTERNAL_SIDE_EFFECT,
            argumentsDigest = "digest",
            toolCallId = "remote-call",
            inbox = { PendingApprovalInboxRepository(dao = { dao }, audit = { events += it.getString("type") }) },
            learningStore = { ApprovalLearningStore(it, sink) },
            notifyPending = { _, pending ->
                notified = pending
                events += "notify"
            },
        )
        assertEquals(listOf("insert", "pending_approval_enqueued", "notify", "unified_policy_decision"), events)
        assertSame(item, notified)
        assertEquals(item.approvalId, stored.approvalId)
        assertEquals(PendingApprovalStatus.PENDING.wireValue, stored.status)
        assertEquals(PolicyOrigin.A2A_REMOTE.wireValue, stored.origin)
        assertEquals(PolicyRisk.EXTERNAL_EGRESS.wireValue, stored.riskClass)
        assertEquals(PendingApprovalInboxRepository.DEFAULT_TTL_MS, stored.expiresAt - stored.createdAt)
        val summary = JSONObject(stored.summaryJson)
        assertEquals("remote-call", summary.getString("tool_call_id"))
        assertEquals("digest", summary.getString("arguments_digest"))
        assertFalse(summary.getBoolean("allow_for_this_run"))
        assertFalse(summary.getBoolean("learnable"))
        assertEquals(stored.runId, audit.getString("run_id"))
        assertEquals(stored.origin, audit.getString("origin"))
        assertEquals("ask_user", audit.getString("decision"))
        assertEquals(decision.reasonCode, audit.getString("reason_code"))
        assertEquals(HardRedLine.UNSOLICITED_SOCIAL_MESSAGE.wireValue, audit.getString("red_line"))
    }

    private fun evaluateSend(allowed: Set<String>) = A2APolicyAdapter.evaluate(
        peerId = "peer-1",
        toolName = "send_sms",
        effect = EffectClass.EXTERNAL_SIDE_EFFECT,
        arguments = JSONObject().put("target", " recipient "),
        peerAllowedTools = allowed,
        hostMode = AgentPermissionMode.FULL_ACCESS,
    )

    private fun pendingDao(insert: (PendingApprovalEntity) -> Unit): PendingApprovalDao =
        Proxy.newProxyInstance(
            PendingApprovalDao::class.java.classLoader,
            arrayOf(PendingApprovalDao::class.java),
        ) { _, method, args ->
            check(method.name == "insertPending") { "Unexpected DAO call: ${method.name}" }
            insert(requireNotNull(args).first() as PendingApprovalEntity)
            1L
        } as PendingApprovalDao
}
