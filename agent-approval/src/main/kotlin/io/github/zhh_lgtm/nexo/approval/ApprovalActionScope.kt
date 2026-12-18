package io.github.zhh_lgtm.nexo.approval

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONObject

/** Exact action identity; unknown account/server versions never become reusable preferences. */
data class ApprovalActionScope(
    val tool: String,
    val hostIdentity: String,
    val schemaDigest: String,
    val effect: EffectClass,
    val project: String,
    val argumentsDigest: String,
    val learnable: Boolean,
    val targetLabel: String = "",
    val recipientDigest: String? = null,
) {
    fun json(): JSONObject = JSONObject()
        .put("tool", tool)
        .put("host", hostIdentity)
        .put("schema", schemaDigest)
        .put("effect_version", 1)
        .put("effect", effect.name)
        .put("project", project)
        .put("arguments", argumentsDigest)
        .put("learnable", learnable)
        .put("target", targetLabel)
        .put("recipient_digest", recipientDigest)

    val key: String get() = ApprovalJsonDigest.hash(json())

    companion object {
        fun fromJson(raw: String): ApprovalActionScope? = runCatching {
            if (raw.isBlank()) return null
            val obj = JSONObject(raw)
            val tool = obj.optString("tool").takeIf(String::isNotBlank) ?: return null
            val host = obj.optString("host").takeIf(String::isNotBlank) ?: "native-android"
            val schema = obj.optString("schema")
            val effect = EffectClass.valueOf(obj.optString("effect"))
            val project = obj.optString("project")
            val args = obj.optString("arguments")
            val learnable = obj.optBoolean("learnable", false)
            val target = obj.optString("target")
            val recipient = obj.optString("recipient_digest").takeIf { it.isNotBlank() && it != "null" }
            ApprovalActionScope(tool, host, schema, effect, project, args, learnable, target, recipient)
        }.getOrNull()
    }
}

data class ApprovalPreferenceRecord(
    val key: String,
    val tool: String,
    val project: String,
    val effect: String,
    val approvals: Int,
    val refusals: Int,
    val expiresAt: Long,
    val revoked: Boolean,
    val lastEvidenceAt: Long,
    val targetLabel: String = "",
    val restoredPending: Boolean = false,
) {
    val isCandidate: Boolean get() = approvals >= 3 && refusals == 0 && !revoked && !restoredPending
}

fun JSONObject.linkApprovalToolCall(callId: String?): JSONObject =
    put("call_ref", callId?.let { ApprovalJsonDigest.hash(JSONObject().put("call_id", it)) })
