package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.zhh_lgtm.nexo.application.api.*
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal const val BUTLER_UNDO = "software_butler_rollback"

/** One application facade over Nexo's existing settings registry, snapshots and audit. */
internal class NexoSettingsControlPlane(private val context: Context) : SettingsControlPlane {
    private val appContext = context.applicationContext
    private val grantStore = SettingsGrantStore(appContext)

    override fun list(category: String?): List<SettingsDescriptor> = NexoAppControlRegistry.list(category.orEmpty())
        .filter { it.id.startsWith("settings.") }.map(::descriptor)

    override fun describe(settingId: String): SettingsDescriptor? = infoOrNull(settingId)?.let(::descriptor)

    override suspend fun read(settingId: String, actor: SettingsActorKind): SettingsReadResult {
        val descriptor = describe(settingId) ?: throw NexoControlException("UNKNOWN_SETTING", "设置不存在")
        val result = readJson(settingId, actor)
        val value = if (descriptor.sensitive) SettingsValue.SecretState(result.optBoolean("configured", false),
            result.optString("fingerprint").takeIf(String::isNotBlank), result.optLong("updatedAt").takeIf { it > 0 })
        else SettingsValue.Text(result.toString())
        return SettingsReadResult(descriptor, value)
    }

    suspend fun readJson(settingId: String, actor: SettingsActorKind): JSONObject {
        requireLocal(actor)
        checkNotNull(infoOrNull(settingId)) { "UNKNOWN_SETTING" }
        return NexoAppControlRegistry.get(appContext, settingId)
    }

    override suspend fun apply(request: SettingsChangeRequest, actor: SettingsActorKind): SettingsChangeResult {
        if (request.clearSecret) throw NexoControlException("SECRET_CHANGE_UNSUPPORTED", "该设置没有声明清除凭据接口")
        val result = applyJson(request.settingId, parseParameters(request.requestedValue), actor, request.sourceAgent,
            request.sourceRunId, request.reason)
        return SettingsChangeResult(request.settingId, result.optBoolean("changed", true), result.getString("auditId"),
            NexoAppControlRegistry.canUndo(request.settingId))
    }

    suspend fun applyJson(settingId: String, parameters: JSONObject, actor: SettingsActorKind,
        sourceAgent: String = "local_user", sourceRunId: RunId? = null, reason: String = "settings_change"): JSONObject {
        checkNotNull(infoOrNull(settingId)) { "UNKNOWN_SETTING" }
        if (settingId == "settings.agent_permission" && actor != SettingsActorKind.LOCAL_USER) {
            throw NexoControlException("PERMISSION_MODE_LOCAL_USER_ONLY", "审批模式只能由用户在本机设置中更改，Agent 不能自行提权")
        }
        val grant = authorizeChange(settingId, actor, sourceAgent, sourceRunId?.value)
        val claimed = grant?.singleUse == true
        if (claimed && !grantStore.consume(checkNotNull(grant).id)) {
            throw NexoControlException("SETTINGS_GRANT_ALREADY_USED", "这次单次设置授权已失效或被其他操作领取")
        }
        return withContext(SettingsControlOrigin(actor, sourceAgent, sourceRunId?.value, reason, grant?.id, claimed)) {
            NexoAppControlRegistry.execute(appContext, settingId, parameters)
        }
    }

    /** Internal optimistic write for delayed local warm-ups; never accepted from a tool payload. */
    suspend fun applyAfterWarmup(settingId: String, parameters: JSONObject, expectedRevision: Long): JSONObject {
        require(settingId == "settings.current_model" || settingId == "settings.speech")
        return withContext(SettingsWarmupRevision(settingId, expectedRevision)) {
            applyJson(settingId, parameters, SettingsActorKind.LOCAL_USER, reason = "local_model_warmup")
        }
    }

    fun listGrants(): List<SettingsGrantSnapshot> = grantStore.list()

    fun grantsFor(subject: SettingsGrantSubject): List<SettingsGrantSnapshot> = grantStore.listFor(subject)

    fun grantVersion(subject: SettingsGrantSubject): Long = grantStore.currentVersionFor(subject)

    /** Only the local user may widen authority; agents must ask through the normal request path. */
    fun issueGrant(
        subject: SettingsGrantSubject,
        scope: List<String>,
        validUntil: Long,
        singleUse: Boolean = false,
        actor: SettingsActorKind = SettingsActorKind.LOCAL_USER,
    ): SettingsGrantSnapshot {
        requireLocalOwner(actor)
        return grantStore.issue(subject, scope, validUntil, singleUse)
    }

    fun revokeGrant(grantId: String, actor: SettingsActorKind = SettingsActorKind.LOCAL_USER): Boolean {
        requireLocalOwner(actor)
        return grantStore.revoke(grantId)
    }

    /** Revokes every live grant for the subject and advances its version. */
    fun revokeGrantsFor(
        subject: SettingsGrantSubject,
        actor: SettingsActorKind = SettingsActorKind.LOCAL_USER,
    ): Int {
        requireLocalOwner(actor)
        return grantStore.revokeSubject(subject)
    }

    fun grantDecision(
        settingId: String,
        actor: SettingsActorKind,
        sourceAgent: String,
        sourceRunId: String? = null,
    ): SettingsGrantEvaluation = grantStore.authorize(SettingsGrantSubject(actor, sourceAgent, sourceRunId), settingId)

    suspend fun updateAppearance(transform: (AppearanceSettings) -> AppearanceSettings): JSONObject =
        withContext(SettingsControlOrigin(SettingsActorKind.LOCAL_USER, "appearance_settings")) {
            NexoAppControlRegistry.updateAppearance(appContext, transform)
        }

    suspend fun saveModel(providerId: String, draft: io.github.mangi.nexo.data.model.Model): io.github.mangi.nexo.data.model.Model =
        withContext(SettingsControlOrigin(SettingsActorKind.LOCAL_USER, "model_settings")) {
            NexoAppControlRegistry.saveModel(appContext, providerId, draft)
        }

    suspend fun setRuntimePreferenceFromUi(key: String, enabled: Boolean): JSONObject =
        withContext(SettingsControlOrigin(SettingsActorKind.LOCAL_USER, "runtime_settings")) {
            NexoAppControlRegistry.setRuntimePreferenceFromUi(appContext, key, enabled)
        }

    internal suspend fun mutateOwnedSettingsFromUi(id: String, parameters: JSONObject, source: String,
        execute: suspend () -> JSONObject): JSONObject = withContext(SettingsControlOrigin(SettingsActorKind.LOCAL_USER, source)) {
        NexoAppControlRegistry.mutateOwnedSettingsFromUi(appContext, id, parameters, execute)
    }

    fun butlerReceipts(runId: String, receiptIds: Collection<String>): List<String> =
        NexoAppControlAuditStore(appContext).butlerReceipts(runId, receiptIds)

    suspend fun rollbackButlerReceipt(runId: String, auditId: String): JSONObject {
        requireLocalOwner(SettingsActorKind.LOCAL_USER)
        val store = NexoAppControlAuditStore(appContext)
        store.verifyButlerUndo(runId, auditId)
        return withContext(SettingsControlOrigin(SettingsActorKind.LOCAL_USER, BUTLER_UNDO, runId, "rollback:$auditId")) {
            NexoAppControlRegistry.undo(appContext, auditId, butlerRunId = runId)
        }
    }

    suspend fun rollbackJson(auditId: String, actor: SettingsActorKind, sourceAgent: String = "local_user",
        sourceRunId: RunId? = null): JSONObject {
        requireLocal(actor)
        val entry = NexoAppControlAuditStore(appContext).find(auditId) ?: error("AUDIT_NOT_FOUND")
        checkNotNull(infoOrNull(entry.optString("capabilityId"))) { "NOT_A_SETTINGS_CHANGE" }
        return withContext(SettingsControlOrigin(actor, sourceAgent, sourceRunId?.value, "rollback:$auditId")) {
            NexoAppControlRegistry.undo(appContext, auditId)
        }
    }

    override suspend fun rollback(auditId: String, actor: SettingsActorKind): SettingsChangeResult {
        val result = rollbackJson(auditId, actor)
        return SettingsChangeResult(result.getString("id"), true, result.getString("auditId"), false)
    }

    fun audit(limit: Int = 100): List<JSONObject> = NexoAppControlAuditStore(appContext).list(limit)
        .filter { it.optString("capabilityId").startsWith("settings.") }

    private fun infoOrNull(id: String) = NexoAppControlRegistry.list().firstOrNull { it.id == id && id.startsWith("settings.") }

    private fun authorizeChange(
        settingId: String,
        actor: SettingsActorKind,
        sourceAgent: String,
        sourceRunId: String?,
    ): SettingsGrantSnapshot? {
        if (actor == SettingsActorKind.LOCAL_USER) return null
        val evaluation = grantStore.authorize(SettingsGrantSubject(actor, sourceAgent, sourceRunId), settingId)
        val decision = evaluation.decision
        if (decision is SettingsGrantDecision.Denied) throw NexoControlException(decision.code, decision.reason)
        return evaluation.grant
    }
    private fun requireLocal(actor: SettingsActorKind) {
        if (actor == SettingsActorKind.REMOTE_AGENT) throw NexoControlException("REMOTE_SETTINGS_REQUEST_ONLY", "远端 Agent 只能提出设置修改请求")
    }
    private fun requireLocalOwner(actor: SettingsActorKind) {
        if (actor != SettingsActorKind.LOCAL_USER || io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.controller != null) {
            throw NexoControlException("LOCAL_USER_AUTHORITY_REQUIRED", "只有本机用户可以签发或撤销授权")
        }
    }

    private fun descriptor(info: NexoControlCapabilityInfo) = SettingsDescriptor(info.id, info.title,
        info.parameters.optString("type", "object"), info.category, when {
            info.id.endsWith(".clear") -> SettingRisk.DESTRUCTIVE
            info.danger == NexoControlDanger.CONFIRM -> SettingRisk.SECURITY
            info.danger == NexoControlDanger.WRITE -> SettingRisk.WRITE
            else -> SettingRisk.SAFE
        }, sensitive = Regex("token|secret|credential|password|api.?key", RegexOption.IGNORE_CASE).containsMatchIn(info.id),
        requiresRemoteApproval = true, undoable = NexoAppControlRegistry.canUndo(info.id))

    private fun parseParameters(raw: String?): JSONObject {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return JSONObject()
        return if (value.startsWith("{")) JSONObject(value) else JSONObject().put("value", when {
            value == "true" || value == "false" -> value.toBooleanStrict()
            value.toDoubleOrNull() != null -> value.toDouble()
            value.startsWith("[") -> JSONArray(value)
            else -> value
        })
    }

    companion object {
        @Volatile private var instance: NexoSettingsControlPlane? = null
        fun get(context: Context): NexoSettingsControlPlane = synchronized(this) {
            instance?.takeIf { it.appContext === context.applicationContext }
                ?: NexoSettingsControlPlane(context).also { instance = it }
        }
    }
}
