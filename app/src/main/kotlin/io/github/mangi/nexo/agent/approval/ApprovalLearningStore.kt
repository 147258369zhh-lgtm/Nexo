package io.github.mangi.nexo.agent.approval

import android.content.Context
import io.github.mangi.nexo.agent.runtime.DeviceExecutionTrace
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.zhh_lgtm.nexo.approval.ApprovalJsonDigest
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceEngine
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceRecord
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.approval.linkApprovalToolCall
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal typealias ActionScope = ApprovalActionScope
internal typealias ApprovalPreference = ApprovalPreferenceRecord

internal fun JSONObject.linkToolCall(callId: String?): JSONObject = linkApprovalToolCall(callId)

/** Separate from model-writable learning_feedback and from settings grants. */
internal class ApprovalLearningStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("nexo_execution_approval_v1", Context.MODE_PRIVATE)

    fun learningEnabled(): Boolean = prefs.getBoolean("learning_enabled", true)
    fun validityDays(): Int = prefs.getInt("validity_days", 7).coerceIn(1, 30)

    fun setLearningEnabledFromUi(enabled: Boolean) = synchronized(lock) {
        commit(prefs.edit().putBoolean("learning_enabled", enabled))
    }

    fun setValidityDaysFromUi(days: Int) = synchronized(lock) {
        require(days in setOf(1, 7, 30))
        commit(prefs.edit().putInt("validity_days", days))
    }

    fun list(): List<ApprovalPreference> = synchronized(lock) {
        ApprovalPreferenceEngine.list(rows())
    }

    fun matching(scope: ActionScope): ApprovalPreference? = synchronized(lock) {
        ApprovalPreferenceEngine.matching(rows(), scope, System.currentTimeMillis(), learningEnabled())
    }

    /** Called only by the visible local confirmation host's successful button resolution. */
    internal fun recordLocalUserDecision(
        scope: ActionScope,
        approved: Boolean,
        runId: String,
        requestId: String,
        callId: String? = null,
        redLine: HardRedLine? = null,
    ) = synchronized(lock) {
        val now = System.currentTimeMillis()
        appendAuditLocked(
            JSONObject().put("type", "local_user_decision").put("run_id", runId)
                .linkToolCall(callId).put("request_id", requestId).put("scope", scope.json())
                .put("approved", approved)
                .put("red_line", redLine?.wireValue ?: JSONObject.NULL)
                .put("at", now),
        )
        // Option B invariant: Hard red lines NEVER enter automatic preference learning.
        if (redLine != null || !scope.learnable || !learningEnabled()) return@synchronized
        val updated = ApprovalPreferenceEngine.applyLocalUserDecision(rows(), scope, approved, now, validityDays())
        commit(prefs.edit().putString("preferences", updated.toString()))
    }

    /** Revocation is retained as a tombstone; deleting a row must not resurrect automatic reuse. */
    fun revokeFromUi(key: String): Boolean = synchronized(lock) {
        val now = System.currentTimeMillis()
        val (found, updated) = ApprovalPreferenceEngine.revoke(rows(), key, now)
        if (found) {
            commit(prefs.edit().putString("preferences", updated.toString()))
            appendAuditLocked(JSONObject().put("type", "local_user_revocation").put("scope_key", key).put("at", now))
        }
        found
    }

    fun rememberPolicy(policy: RunPolicySnapshot) = synchronized(lock) {
        val policies = JSONObject(prefs.getString("policies", "{}").orEmpty())
        policies.put(policy.runId, policy.toJson())
        // Do not evict policy identities while persistent goals/checkpoints may still resume them.
        commit(prefs.edit().putString("policies", policies.toString()), preferenceChanged = false)
    }

    fun rememberedPolicy(runId: String): JSONObject? = synchronized(lock) {
        JSONObject(prefs.getString("policies", "{}").orEmpty()).optJSONObject(runId)
    }

    fun exportEvidence(): ApprovalPreferenceBackup = synchronized(lock) {
        ApprovalPreferenceEngine.exportEvidence(rows(), validityDays(), System.currentTimeMillis())
    }

    /** Imported positive evidence never supplies approval counts for automatic candidate reuse. */
    fun restoreEvidence(
        backup: ApprovalPreferenceBackup,
        clearRuntimeState: Boolean = false,
        localBlockers: ApprovalPreferenceBackup? = null,
    ) = synchronized(lock) {
        val retained = ApprovalPreferenceEngine.mergeRestoreEvidence(rows(), backup, clearRuntimeState, localBlockers)
        val editor = prefs.edit().putString("preferences", retained.toString())
            .putBoolean("learning_enabled", false).putInt("validity_days", backup.validityDays)
        if (clearRuntimeState) {
            // Raw history is never activated on restore, including when opening an older archive.
            ApprovalAuditJournal.discardForRestore(appContext)
            editor.remove(LEGACY_AUDIT_KEY)
        }
        commit(editor)
        appendAuditLocked(
            JSONObject().put("type", "evidence_restored_pending_review")
                .put("records", backup.records.size)
                .put("at", System.currentTimeMillis()),
        )
    }

    /** Mint and atomically spend exactly one decision for exactly one action; never a wildcard. */
    fun consumeSingleActionGrant(
        scope: ActionScope,
        runId: String,
        basis: String,
        validUntil: Long,
        callId: String? = null,
    ): String = synchronized(lock) {
        check(System.currentTimeMillis() < validUntil) { "APPROVAL_GRANT_EXPIRED" }
        val id = UUID.randomUUID().toString()
        appendAuditLocked(
            JSONObject().put("type", "grant_consumed").put("grant_id", id)
                .put("run_id", runId).linkToolCall(callId).put("scope", scope.json()).put("basis", basis)
                .put("valid_until", validUntil).put("at", System.currentTimeMillis()),
        )
        id
    }

    fun auditDecision(
        scope: ActionScope,
        runId: String,
        decision: String,
        reason: String,
        parameters: JSONObject? = null,
        callId: String? = null,
        redLine: HardRedLine? = null,
    ) = synchronized(lock) {
        appendAuditLocked(
            JSONObject().put("type", "decision").put("run_id", runId).put("scope", scope.json())
                .linkToolCall(callId).put("decision", decision)
                .put("reason", ApprovalJsonDigest.protectReason(reason, parameters))
                .put("red_line", redLine?.wireValue ?: JSONObject.NULL)
                .put("at", System.currentTimeMillis()),
        )
    }

    fun auditUnifiedPolicy(
        origin: String,
        action: String,
        decision: String,
        reasonCode: String,
        runId: String? = null,
        actor: String? = null,
        target: String? = null,
        redLine: HardRedLine? = null,
    ) = synchronized(lock) {
        appendAuditLocked(
            JSONObject()
                .put("type", "unified_policy_decision")
                .put("origin", origin)
                .put("action", action)
                .put("decision", decision)
                .put("reason_code", reasonCode)
                .put("run_id", runId ?: JSONObject.NULL)
                .put("actor", actor ?: JSONObject.NULL)
                .put("target", target ?: JSONObject.NULL)
                .put("red_line", redLine?.wireValue ?: JSONObject.NULL)
                .put("at", System.currentTimeMillis()),
        )
    }

    fun executionResult(
        runId: String,
        tool: String,
        argumentsDigest: String,
        outcome: String,
        callId: String? = null,
        handlerHost: String? = null,
        sourcePluginIds: Set<String> = emptySet(),
        deviceExecution: List<DeviceExecutionTrace.Observation> = emptyList(),
    ) = synchronized(lock) {
        appendAuditLocked(
            JSONObject().put("type", "execution_result").put("run_id", runId).put("tool", tool)
                .linkToolCall(callId)
                .put("handler_host", handlerHost)
                .put("dispatch_state", callId?.let { if (handlerHost == null) "not_dispatched" else "handler_handoff" })
                .put("source_plugin_ids", sourcePluginIds.takeIf { it.isNotEmpty() }?.let { JSONArray(it.sorted()) })
                .put("device_execution", deviceExecution.takeIf { it.isNotEmpty() }?.let { observations ->
                    JSONArray(observations.map { observation ->
                        JSONObject().put("channel", observation.channel.wireName).put("stage", observation.stage.wireName)
                    })
                })
                .put("arguments", argumentsDigest).put("outcome", outcome).put("at", System.currentTimeMillis()),
        )
    }

    private fun rows(): JSONArray = JSONArray(prefs.getString("preferences", "[]").orEmpty())

    private fun appendAuditLocked(value: JSONObject) {
        val legacyAudit = prefs.getString(LEGACY_AUDIT_KEY, null)
        ApprovalAuditJournal.get(appContext).append(value, legacyAudit)
        // The SQLite marker makes a restart between these two commits safe.
        if (legacyAudit != null) commit(prefs.edit().remove(LEGACY_AUDIT_KEY), preferenceChanged = false)
    }

    private fun commit(editor: android.content.SharedPreferences.Editor, preferenceChanged: Boolean = true) {
        check(editor.commit()) { "APPROVAL_STORAGE_UNAVAILABLE" }
        if (preferenceChanged) revision.value += 1L
    }

    companion object {
        private const val LEGACY_AUDIT_KEY = "audit"
        private val lock = Any()
        private val revision = MutableStateFlow(0L)
        val changes = revision.asStateFlow()
    }
}
