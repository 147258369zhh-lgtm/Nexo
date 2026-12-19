package io.github.mangi.nexo.agent.approval

import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import android.app.Application
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.ApprovalEvidence
import io.github.zhh_lgtm.nexo.approval.ApprovalReviewCause
import io.github.zhh_lgtm.nexo.approval.ApprovalReviewRouter
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocalApprovalEvidenceTest {
    @Test fun damagedLegacyAuditRollsBackItsMarkerAndPreservesTheSource() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("nexo_execution_approval_v1", 0)
        val store = ApprovalLearningStore(context)
        val broken = """[{"at":1}, false]"""
        assertTrue(prefs.edit().putString("audit", broken).commit())
        assertThrows(org.json.JSONException::class.java) {
            store.executionResult("failed", "read_file", "digest", "success")
        }
        assertEquals(broken, prefs.getString("audit", null))
        assertTrue(executionAudit(context).records().isEmpty())
        assertTrue(prefs.edit().putString("audit", """[{"at":1}]""").commit())
        store.executionResult("retried", "read_file", "digest", "success")
        val records = executionAudit(context).records()
        assertEquals(2, records.size)
        assertEquals(1, records.first().getInt("at"))
        assertFalse(prefs.contains("audit"))
    }

    @Test fun restoreCannotActivateEvidenceIfTheAuditCannotBeCleared() {
        val context = RuntimeEnvironment.getApplication()
        val store = ApprovalLearningStore(context)
        store.executionResult("old", "read_file", "digest", "success")
        val db = io.github.mangi.nexo.storage.NexoRunDatabase.get(context).openHelper.writableDatabase
        db.execSQL("CREATE TRIGGER refuse_discard BEFORE DELETE ON approval_audit BEGIN SELECT RAISE(ABORT, 'locked'); END")
        try {
            assertThrows(android.database.sqlite.SQLiteException::class.java) {
                store.restoreEvidence(ApprovalPreferenceBackup(exportedAt = 1), clearRuntimeState = true)
            }
            assertTrue(store.learningEnabled())
            assertEquals("old", executionAudit(context).records().single().getString("run_id"))
        } finally {
            db.execSQL("DROP TRIGGER refuse_discard")
        }
    }

    @Test fun damagedPolicyCannotBeSilentlyIgnoredOnResume() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("nexo_execution_approval_v1", 0)
        assertTrue(prefs.edit().putString("policies", """{"source":false}""").commit())
        val store = ApprovalLearningStore(context)
        assertThrows(org.json.JSONException::class.java) { store.inheritPolicy("source", "target") }
        assertNull(store.rememberedPolicy("target"))
    }

    @Test fun localApprovalClearsOnlyItsExactBlockAndDoesNotRecoverOldEvidence() {
        val context = RuntimeEnvironment.getApplication()
        val store = ApprovalLearningStore(context)
        val scope = ApprovalActionScope("write_file", "native-android", "schema", EffectClass.REVERSIBLE_WRITE,
            "project", "file-one-arguments", true)
        val other = scope.copy(argumentsDigest = "file-two-arguments")
        repeat(3) { store.recordLocalUserDecision(scope, true, "run", "previous-$it") }
        store.recordLocalUserDecision(scope, false, "run", "first-denial")
        store.recordLocalUserDecision(other, false, "run", "other-denial")
        assertEquals(1, store.matching(scope)?.refusals)
        assertEquals(0, store.matching(scope)?.approvals)

        store.recordLocalUserDecision(scope, true, "run", "new-approval")
        assertEquals(0, store.matching(scope)?.refusals)
        assertEquals(1, store.matching(scope)?.approvals)
        assertFalse(store.matching(scope)?.isCandidate ?: true)
        assertEquals(1, store.matching(other)?.refusals)

        val denial = executionAudit(context).records().single { it.optString("request_id") == "first-denial" }
        assertFalse(denial.getBoolean("approved"))

        assertTrue(store.revokeFromUi(scope.key))
        assertTrue(store.matching(scope)?.revoked ?: false)
        assertEquals(0, store.matching(scope)?.approvals)
    }

    @Test fun legacyAuditMigratesOnceAndAuditOnlyWritesDoNotInvalidatePreferences() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("nexo_execution_approval_v1", 0)
        val legacy = JSONArray((0..503).map { JSONObject().put("at", it) }).toString()
        assertTrue(prefs.edit().putString("audit", legacy).putInt("validity_days", 30).commit())
        val revision = ApprovalLearningStore.changes.value
        val store = ApprovalLearningStore(context)
        store.executionResult("run", "read_file", "digest", "success")
        assertFalse(prefs.contains("audit"))

        // Simulate a restart after the SQLite commit but before removing the legacy XML key.
        assertTrue(prefs.edit().putString("audit", legacy).commit())
        io.github.mangi.nexo.storage.NexoRunDatabase.closeForTests()
        ApprovalLearningStore(context).executionResult("next", "read_file", "digest", "success")
        val rows = executionAudit(context).records()
        assertEquals(500, rows.size)
        assertEquals(6, rows.first().getInt("at"))
        assertEquals(listOf("run", "next"), rows.takeLast(2).map { it.getString("run_id") })
        assertFalse(prefs.contains("audit"))
        assertEquals(30, store.validityDays())
        assertEquals(revision, ApprovalLearningStore.changes.value)
    }

    @Test fun restoreNeverActivatesAuditFromEitherStorage() {
        val context = RuntimeEnvironment.getApplication()
        val store = ApprovalLearningStore(context)
        store.executionResult("old", "read_file", "digest", "success")
        val prefs = context.getSharedPreferences("nexo_execution_approval_v1", 0)
        assertTrue(prefs.edit().putString("audit", """[{"type":"grant_consumed","run_id":"imported"}]""").commit())
        store.restoreEvidence(ApprovalPreferenceBackup(exportedAt = 1), clearRuntimeState = true)
        val rows = executionAudit(context).records()
        assertEquals(listOf("evidence_restored_pending_review"), rows.map { it.getString("type") })
        assertFalse(prefs.contains("audit"))
        assertFalse(store.learningEnabled())
    }

    @Test fun toolDecisionAndExecutionRemainLinkedAfterReopeningJournal() {
        val context = RuntimeEnvironment.getApplication()
        val store = ApprovalLearningStore(context)
        val scope = ApprovalActionScope("read_file", "native-android", "schema", EffectClass.READ,
            "project", "arguments-digest", false)
        store.auditDecision(scope, "run", "ask_user", "manual_approval", callId = "provider-call")
        store.recordLocalUserDecision(scope, true, "run", "fixture-approval", callId = "provider-call")
        store.consumeSingleActionGrant(scope, "run", "local_user", System.currentTimeMillis() + 60_000L,
            callId = "provider-call")
        store.executionResult("run", scope.tool, scope.argumentsDigest, "returned",
            "provider-call", "native-android", setOf("fixture.plugin"), listOf(
                DeviceExecutionTrace.Observation(DeviceExecutionChannel.ACCESSIBILITY, DeviceExecutionStage.REPLY_RECEIVED),
                DeviceExecutionTrace.Observation(DeviceExecutionChannel.ROOT, DeviceExecutionStage.ROOT_VERIFIED),
            ))
        store.executionResult("run", scope.tool, "other-digest", "not_dispatched", callId = "different-call")

        io.github.mangi.nexo.storage.NexoRunDatabase.closeForTests()
        val (decision, approval, grant, executed, denied) = executionAudit(context).records()
        assertEquals(1, listOf(decision, approval, grant, executed).map { it.getString("call_ref") }.distinct().size)
        assertNotEquals(decision.getString("call_ref"), denied.getString("call_ref"))
        assertEquals("native-android", executed.getString("handler_host"))
        assertEquals("handler_handoff", executed.getString("dispatch_state"))
        assertEquals("fixture.plugin", executed.getJSONArray("source_plugin_ids").getString(0))
        val channels = executed.getJSONArray("device_execution")
        assertEquals("accessibility", channels.getJSONObject(0).getString("channel"))
        assertEquals("reply_received", channels.getJSONObject(0).getString("stage"))
        assertEquals("root", channels.getJSONObject(1).getString("channel"))
        assertEquals("root_verified", channels.getJSONObject(1).getString("stage"))
        assertEquals("not_dispatched", denied.getString("dispatch_state"))
        assertFalse(denied.has("handler_host"))
        assertFalse(denied.has("device_execution"))
        assertFalse(executed.toString().contains("provider-call"))
    }

    @Test fun deterministicLocalRouterAndRedLineNeverLearnGuard() {
        val context = RuntimeEnvironment.getApplication()
        val store = ApprovalLearningStore(context)
        val scope = ApprovalActionScope("bank_transfer", "native-android", "schema", EffectClass.EXTERNAL_SIDE_EFFECT,
            "project", "redline-args", learnable = true)
        repeat(5) {
            store.recordLocalUserDecision(
                scope = scope,
                approved = true,
                runId = "run-rl",
                requestId = "rl-$it",
                redLine = HardRedLine.FINANCIAL_TRANSACTION,
            )
        }
        // Hard red lines MUST be audited, NEVER learned into automatic preferences.
        assertNull(store.matching(scope))
        assertTrue(executionAudit(context).records().any { it.optString("red_line") == HardRedLine.FINANCIAL_TRANSACTION.wireValue })

        val qualified = ApprovalEvidence(approvals = 3, refusals = 0, expiresAt = Long.MAX_VALUE, revoked = false, isCandidate = true)
        val autoAllowed = ApprovalReviewRouter.review(AgentPermissionMode.SMART_APPROVAL, true, { qualified }, redLine = null)
        assertEquals("allow", autoAllowed.decision)
        assertEquals(ApprovalReviewCause.LEARNED_PREFERENCE, autoAllowed.cause)

        val redLineAsk = ApprovalReviewRouter.review(AgentPermissionMode.SMART_APPROVAL, true, { qualified }, redLine = HardRedLine.FINANCIAL_TRANSACTION)
        assertEquals("ask_user", redLineAsk.decision)
        assertEquals(ApprovalReviewCause.HARD_RED_LINE, redLineAsk.cause)
    }

    @Test fun pluginPageDraftAndToolResultStayLinkedAcrossAuditReopen() {
        val context = RuntimeEnvironment.getApplication()
        val requestId = PluginChatAudit.begin(context, "fixture.plugin", "1.0.0")
        val other = PluginChatAudit.begin(context, "fixture.plugin", "1.0.0")
        PluginChatAudit.draftResult(context, requestId, "draft_saved")
        PluginChatAudit.draftResult(context, other, "draft_not_admitted")
        PluginChatAudit.linkRun(context, "run", setOf(requestId), "prompt")
        PluginChatAudit.linkRun(context, "resumed", setOf(requestId), "recovered_input")
        val store = ApprovalLearningStore(context)
        val scope = ApprovalActionScope("read_file", "native-android", "schema", EffectClass.READ,
            "project", "arguments-digest", false)
        store.auditDecision(scope, "run", "allow", "fixture", callId = "provider-call")
        store.executionResult("run", scope.tool, scope.argumentsDigest, "returned", "provider-call",
            "native-android", setOf("fixture.plugin"))

        io.github.mangi.nexo.storage.NexoRunDatabase.closeForTests()
        val bridgeRows = pluginBridgeAudit(context).records()
        val request = bridgeRows.single { it.optString("request_id") == requestId &&
            it.optString("type") == "plugin_chat_requested" }
        assertEquals("fixture.plugin", request.getString("source_plugin_id"))
        assertEquals("draft_saved", bridgeRows.single { it.optString("request_id") == requestId &&
            it.optString("type") == "plugin_chat_draft_result" }.getString("outcome"))
        val links = bridgeRows.filter { it.optJSONArray("request_ids")?.optString(0) == requestId }
        assertEquals(listOf("run", "resumed"), links.map { it.getString("run_id") })
        assertFalse(bridgeRows.any { it.optJSONArray("request_ids")?.optString(0) == other })
        val toolRows = executionAudit(context).records().filter { it.getString("run_id") == links.first().getString("run_id") }
        assertEquals(listOf("decision", "execution_result"), toolRows.map { it.getString("type") })
        assertEquals(toolRows[0].getString("call_ref"), toolRows[1].getString("call_ref"))
    }
}
