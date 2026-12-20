package io.github.mangi.nexo.agent.approval

import android.content.Context
import io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceBackup
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.zhh_lgtm.nexo.approval.ApprovalJsonDigest
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceEngine
import io.github.zhh_lgtm.nexo.approval.ApprovalPreferenceRecord
import io.github.zhh_lgtm.nexo.approval.ActiveRunPolicies
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.AgentPermissionState
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.zhh_lgtm.nexo.approval.linkApprovalToolCall
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

interface ApprovalAuditSink {
    fun append(value: JSONObject, legacyAudit: String?)
    fun discardForRestore()
}

/** Separate from model-writable learning_feedback and from settings grants. */
class ApprovalLearningStore(
    context: Context,
    private val audit: ApprovalAuditSink,
) {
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

    fun list(): List<ApprovalPreferenceRecord> = synchronized(lock) {
        ApprovalPreferenceEngine.list(rows())
    }

    fun matching(scope: ApprovalActionScope): ApprovalPreferenceRecord? = synchronized(lock) {
        ApprovalPreferenceEngine.matching(rows(), scope, System.currentTimeMillis(), learningEnabled())
    }

    /** Called only by the visible local confirmation host's successful button resolution. */
    fun recordLocalUserDecision(
        scope: ApprovalActionScope,
        approved: Boolean,
        runId: String,
        requestId: String,
        callId: String? = null,
        redLine: HardRedLine? = null,
        onApprovalPreferenceFailure: ((Exception) -> Unit)? = null,
    ) = synchronized(lock) {
        val now = System.currentTimeMillis()
        appendAuditLocked(
            JSONObject().put("type", "local_user_decision").put("run_id", runId)
                .linkApprovalToolCall(callId).put("request_id", requestId).put("scope", scope.json())
                .put("approved", approved)
                .put("red_line", redLine?.wireValue ?: JSONObject.NULL)
                .put("at", now),
        )
        // Option B invariant: Hard red lines NEVER enter automatic preference learning.
        if (redLine != null || !scope.learnable) return@synchronized
        try {
            if (!learningEnabled()) return@synchronized
            val updated = ApprovalPreferenceEngine.applyLocalUserDecision(rows(), scope, approved, now, validityDays())
            commit(prefs.edit().putString("preferences", updated.toString()))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // The audit above and any refusal/tombstone remain mandatory.
            if (!approved || onApprovalPreferenceFailure == null) throw error
            onApprovalPreferenceFailure(error)
        }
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

    /** Only the runtime may transfer the policy of a verified suspended run to its continuation. */
    fun inheritPolicy(sourceRunId: String, targetRunId: String) = synchronized(lock) {
        val policies = JSONObject(prefs.getString("policies", "{}").orEmpty())
        if (!policies.has(sourceRunId)) return@synchronized
        val source = policies.getJSONObject(sourceRunId)
        decodePolicy(source, sourceRunId)
        val copy = JSONObject(source.toString()).put("run_id", targetRunId)
        if (policies.has(targetRunId)) {
            check(policies.getJSONObject(targetRunId).toString() == copy.toString()) { "RESUME_POLICY_CONFLICT" }
        } else {
            policies.put(targetRunId, copy)
            commit(prefs.edit().putString("policies", policies.toString()), preferenceChanged = false)
        }
    }

    fun rememberedPolicy(runId: String): JSONObject? = synchronized(lock) {
        val policies = JSONObject(prefs.getString("policies", "{}").orEmpty())
        if (!policies.has(runId)) return@synchronized null
        policies.getJSONObject(runId).also { decodePolicy(it, runId) }
    }

    /** Both chat and direct media must keep restrictions imposed before or during suspension. */
    fun activatePolicy(
        runId: String,
        requested: AgentToolPolicy,
        boundary: AgentToolPolicy,
        permissions: AgentPermissionState,
        recoveredRunId: String? = null,
        resumed: Boolean = false,
    ): RunPolicySnapshot = synchronized(lock) {
        val policies = JSONObject(prefs.getString("policies", "{}").orEmpty())
        val owner = when {
            policies.has(runId) -> runId
            recoveredRunId != null && policies.has(recoveredRunId) -> recoveredRunId
            else -> null
        }
        check(!resumed || owner == runId) { "RESUME_POLICY_MISSING" }
        val previous = owner?.let { decodePolicy(policies.getJSONObject(it), it) }
        val policy = RunPolicySnapshot(
            runId,
            previous?.capturedAt ?: System.currentTimeMillis(),
            previous?.capturedRevision ?: permissions.revision,
            previous?.capturedMode ?: permissions.mode,
            (previous?.let { requested.intersect(it.toolPolicy) } ?: requested).intersect(boundary),
            rememberedRestriction = previous?.currentMode ?: permissions.mode,
        )
        policy.effectiveMode(permissions)
        policy.persistRestriction = { rememberPolicy(policy) }
        rememberPolicy(policy)
        ActiveRunPolicies.register(policy)
        policy
    }

    /** A damaged deny list must never decode as no restrictions. Only explicit null means no allow list. */
    private fun decodePolicy(row: JSONObject, owner: String): RunPolicySnapshot {
        check(owner.isNotBlank() && row.opt("run_id") == owner) { "RESUME_POLICY_OWNER_MISMATCH" }
        fun long(key: String): Long {
            val value = row.get(key)
            check(value is Int || value is Long) { "RESUME_POLICY_INVALID" }
            return (value as Number).toLong().also { check(it >= 0L) { "RESUME_POLICY_INVALID" } }
        }
        fun mode(key: String) = AgentPermissionMode.entries.firstOrNull { it.wireValue == row.opt(key) }
            ?: error("RESUME_POLICY_INVALID")
        fun rules(key: String): List<String> {
            val items = row.getJSONArray(key)
            return List(items.length()) { index ->
                (items.get(index) as? String)?.takeIf(String::isNotBlank) ?: error("RESUME_POLICY_INVALID")
            }
        }
        val allowed = if (row.get("allowed_tools") === JSONObject.NULL) null else rules("allowed_tools")
        val effective = mode("effective_mode")
        val policy = RunPolicySnapshot(
            owner, long("captured_at"), long("captured_revision"), mode("mode"),
            AgentToolPolicy(allowed, rules("denied_tools")), rememberedRestriction = effective,
        )
        check(policy.currentMode == effective) { "RESUME_POLICY_INVALID" }
        return policy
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
            audit.discardForRestore()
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
        scope: ApprovalActionScope,
        runId: String,
        basis: String,
        validUntil: Long,
        callId: String? = null,
    ): String = synchronized(lock) {
        check(System.currentTimeMillis() < validUntil) { "APPROVAL_GRANT_EXPIRED" }
        val id = UUID.randomUUID().toString()
        appendAuditLocked(
            JSONObject().put("type", "grant_consumed").put("grant_id", id)
                .put("run_id", runId).linkApprovalToolCall(callId).put("scope", scope.json()).put("basis", basis)
                .put("valid_until", validUntil).put("at", System.currentTimeMillis()),
        )
        id
    }

    fun auditDecision(
        scope: ApprovalActionScope,
        runId: String,
        decision: String,
        reason: String,
        parameters: JSONObject? = null,
        callId: String? = null,
        redLine: HardRedLine? = null,
    ) = synchronized(lock) {
        appendAuditLocked(
            JSONObject().put("type", "decision").put("run_id", runId).put("scope", scope.json())
                .linkApprovalToolCall(callId).put("decision", decision)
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
                .linkApprovalToolCall(callId)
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
        audit.append(value, legacyAudit)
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
