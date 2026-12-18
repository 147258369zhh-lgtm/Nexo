package io.github.zhh_lgtm.nexo.approval

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject

/** Portable evidence only. There is deliberately no Run policy, grant or executable outbox. */
@Serializable
data class ApprovalPreferenceBackup(
    val version: Int = 1,
    val exportedAt: Long,
    val validityDays: Int = 7,
    val records: List<ApprovalPreferenceEvidence> = emptyList(),
) {
    fun validate() {
        require(version == 1 && exportedAt >= 0 && validityDays in setOf(1, 7, 30) && records.size <= 200) {
            "审批证据备份格式无效"
        }
        require(records.map { it.key }.distinct().size == records.size) { "审批证据范围重复" }
        records.forEach { it.validate() }
    }
}

@Serializable
data class ApprovalPreferenceEvidence(
    val key: String,
    val tool: String,
    val project: String,
    val effect: String,
    val scopeJson: String,
    val target: String = "",
    val approvals: Int = 0,
    val historicalApprovals: Int = 0,
    val refusals: Int = 0,
    val expiresAt: Long,
    val revoked: Boolean = false,
    val lastEvidenceAt: Long,
) {
    fun validate() {
        val digest = Regex("[a-f0-9]{64}")
        require(
            digest.matches(key) && tool.matches(Regex("[A-Za-z0-9][A-Za-z0-9_./:-]{0,127}")) &&
                project.length <= 1_000 && target.length <= 1_000 && scopeJson.length <= 8_192 &&
                approvals in 0..1_000_000 && historicalApprovals in 0..1_000_000 && refusals in 0..1_000_000 &&
                expiresAt >= 0 && lastEvidenceAt >= 0 && EffectClass.entries.any { it.name == effect },
        ) { "审批证据范围无效" }
        val scope = JSONObject(scopeJson)
        require(
            scope.optString("tool") == tool && scope.optString("project") == project && scope.optString("effect") == effect &&
                scope.optInt("effect_version") == 1 && digest.matches(scope.optString("schema")) &&
                digest.matches(scope.optString("arguments")) && scope.optString("host").length in 1..256 &&
                scope.optString("target") == target && ApprovalJsonDigest.hash(scope) == key,
        ) { "审批证据身份校验失败" }
    }

    fun json(pending: Boolean): JSONObject = JSONObject()
        .put("key", key)
        .put("tool", tool)
        .put("project", project)
        .put("effect", effect)
        .put("scope", JSONObject(scopeJson))
        .put("target", target)
        .put("approvals", if (pending) 0 else approvals)
        .put("historical_approvals", if (pending) maxOf(historicalApprovals, approvals) else historicalApprovals)
        .put("refusals", refusals)
        .put("expires_at", expiresAt)
        .put("revoked", revoked)
        .put("last_evidence_at", lastEvidenceAt)
        .put("restored_pending", pending)

    companion object {
        fun fromJson(row: JSONObject) = ApprovalPreferenceEvidence(
            key = row.getString("key"),
            tool = row.getString("tool"),
            project = row.getString("project"),
            effect = row.getString("effect"),
            scopeJson = row.getJSONObject("scope").toString(),
            target = row.optString("target"),
            approvals = row.optInt("approvals"),
            historicalApprovals = row.optInt("historical_approvals"),
            refusals = row.optInt("refusals"),
            expiresAt = row.getLong("expires_at"),
            revoked = row.optBoolean("revoked"),
            lastEvidenceAt = row.getLong("last_evidence_at"),
        )
    }
}

/** Pure deterministic preference-learning and restore-merge rules (zero Android dependencies). */
object ApprovalPreferenceEngine {
    const val MAX_PREFERENCES = 200
    const val DAY_MILLIS = 86_400_000L

    fun decode(row: JSONObject): ApprovalPreferenceRecord = ApprovalPreferenceRecord(
        key = row.getString("key"),
        tool = row.getString("tool"),
        project = row.getString("project"),
        effect = row.getString("effect"),
        approvals = row.optInt("approvals"),
        refusals = row.optInt("refusals"),
        expiresAt = row.optLong("expires_at"),
        revoked = row.optBoolean("revoked"),
        lastEvidenceAt = row.optLong("last_evidence_at"),
        targetLabel = row.optString("target"),
        restoredPending = row.optBoolean("restored_pending"),
    )

    fun list(rows: JSONArray): List<ApprovalPreferenceRecord> =
        (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::decode) }
            .sortedByDescending { it.lastEvidenceAt }

    fun matching(
        rows: JSONArray,
        scope: ApprovalActionScope,
        nowMs: Long,
        learningEnabled: Boolean,
    ): ApprovalPreferenceRecord? {
        if (!scope.learnable) return null
        val key = scope.key
        return (0 until rows.length()).asSequence()
            .mapNotNull(rows::optJSONObject)
            .filter { it.optString("key") == key && it.optLong("expires_at") > nowMs }
            .maxByOrNull { it.optLong("last_evidence_at") }
            ?.let(::decode)
            ?.takeIf { (learningEnabled && !it.restoredPending) || it.revoked || it.refusals > 0 }
    }

    fun applyLocalUserDecision(
        rows: JSONArray,
        scope: ApprovalActionScope,
        approved: Boolean,
        nowMs: Long,
        validityDays: Int,
    ): JSONArray {
        val key = scope.key
        val entries = (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let { row -> JSONObject(row.toString()) } }.toMutableList()
        val existing = entries.firstOrNull { it.optString("key") == key }
        val current = existing?.takeIf { !it.optBoolean("revoked") && it.optLong("expires_at") > nowMs }
            ?: JSONObject()
                .put("key", key)
                .put("tool", scope.tool)
                .put("project", scope.project)
                .put("scope", scope.json())
                .put("effect", scope.effect.name)
                .put("target", scope.targetLabel)
                .put("approvals", 0)
                .put("refusals", 0)
        // Refusals block reuse until a new local decision for this exact scope.
        // Never revive older positive evidence after a block.
        val hadBlock = current.optInt("refusals") > 0 || current.optBoolean("restored_pending")
        if (approved) {
            current.put("approvals", if (hadBlock) 1 else current.optInt("approvals") + 1)
                .put("refusals", 0)
        } else {
            current.put("approvals", 0).put("refusals", current.optInt("refusals") + 1)
        }
        current.put("revoked", false)
            .put("restored_pending", false)
            .put("last_evidence_at", nowMs)
            .put("expires_at", nowMs + validityDays * DAY_MILLIS)
        entries.removeAll { it.optString("key") == key }
        entries.add(current)
        return JSONArray(entries.takeLast(MAX_PREFERENCES))
    }

    fun revoke(rows: JSONArray, key: String, nowMs: Long): Pair<Boolean, JSONArray> {
        val copy = JSONArray(rows.toString())
        var found = false
        for (index in 0 until copy.length()) {
            copy.optJSONObject(index)?.takeIf { it.optString("key") == key }?.let {
                it.put("revoked", true).put("approvals", 0).put("last_evidence_at", nowMs)
                found = true
            }
        }
        return found to copy
    }

    fun exportEvidence(rows: JSONArray, validityDays: Int, nowMs: Long): ApprovalPreferenceBackup =
        ApprovalPreferenceBackup(
            exportedAt = nowMs,
            validityDays = validityDays,
            records = (0 until rows.length()).map { ApprovalPreferenceEvidence.fromJson(rows.getJSONObject(it)) },
        ).also { it.validate() }

    /** Imported positive evidence never supplies approval counts for automatic candidate reuse. */
    fun mergeRestoreEvidence(
        existing: JSONArray,
        backup: ApprovalPreferenceBackup,
        clearRuntimeState: Boolean = false,
        localBlockers: ApprovalPreferenceBackup? = null,
    ): JSONArray {
        backup.validate()
        localBlockers?.validate()
        val merged = linkedMapOf<String, JSONObject>()
        for (i in 0 until existing.length()) {
            val raw = existing.getJSONObject(i)
            val record = ApprovalPreferenceEvidence.fromJson(raw).also { it.validate() }
            merged[record.key] = if (clearRuntimeState) record.json(pending = true) else JSONObject(raw.toString())
        }
        fun importEvidence(record: ApprovalPreferenceEvidence) {
            val previous = merged[record.key]
            val next = record.json(pending = true)
            if (previous != null) {
                next.put("revoked", previous.optBoolean("revoked") || record.revoked)
                    .put("refusals", maxOf(previous.optInt("refusals"), record.refusals))
                    .put("historical_approvals", maxOf(previous.optInt("historical_approvals"), record.historicalApprovals, record.approvals))
                if (!clearRuntimeState && !previous.optBoolean("restored_pending")) {
                    // Genuine evidence already on this device is never inflated by an import.
                    next.put("approvals", previous.optInt("approvals")).put("restored_pending", false)
                }
                if (next.optBoolean("revoked") || next.optInt("refusals") > 0) {
                    next.put("expires_at", maxOf(previous.optLong("expires_at"), record.expiresAt))
                }
            }
            merged[record.key] = next
        }
        backup.records.forEach(::importEvidence)
        localBlockers?.records?.forEach(::importEvidence)
        require(merged.values.count { it.optBoolean("revoked") || it.optInt("refusals") > 0 } <= MAX_PREFERENCES) {
            "审批拒绝或撤销范围超过恢复限额，未删除任何负偏好"
        }
        // Local denials/revocations win retention too; imported evidence cannot evict them.
        val retained = merged.values.sortedWith(
            compareByDescending<JSONObject> { it.optBoolean("revoked") || it.optInt("refusals") > 0 }
                .thenByDescending { it.optLong("last_evidence_at") },
        ).take(MAX_PREFERENCES)
        return JSONArray(retained)
    }
}
