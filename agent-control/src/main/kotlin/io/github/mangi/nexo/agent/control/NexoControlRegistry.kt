package io.github.mangi.nexo.agent.control

import android.content.Context
import android.os.SystemClock
import io.github.zhh_lgtm.nexo.application.api.AppControlCapabilityCatalog
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.run.ControlMutationSettlement
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

interface ControlAuthorization {
    fun hasActiveController(): Boolean
    suspend fun effectiveMode(): AgentPermissionMode
    suspend fun authorizeAppControl(
        context: Context,
        info: NexoControlCapabilityInfo,
        parameters: JSONObject,
        permissionMode: AgentPermissionMode,
        settingsOrigin: SettingsControlOrigin?,
        isUndo: Boolean = false,
    ): Boolean
}

/** The host registers concrete capabilities. This module owns the ordering of validation, approval and audit. */
abstract class NexoControlRegistry(internal val authorization: ControlAuthorization) {
    protected val settingsMutationLock = Mutex()
    private val catalog = AppControlCapabilityCatalog<NexoControlRegistration> { definition ->
        val info = definition.info
        AppControlCapabilityCatalog.Key(info.id, info.category, info.title, info.summary)
    }

    /**
     * Registers a feature-owned group of capabilities once. Providers may call this during
     * application startup; duplicate provider ids are ignored and duplicate capability ids fail
     * closed so two modules cannot silently overwrite each other's public contract.
     */
    fun registerProvider(provider: NexoControlProvider) = catalog.registerProvider(provider.providerId) {
        provider.capabilities()
    }

    fun list(category: String = ""): List<NexoControlCapabilityInfo> = catalog.list(category).map(NexoControlRegistration::info)

    fun search(query: String): List<NexoControlCapabilityInfo> = catalog.search(query).map(NexoControlRegistration::info)

    fun canUndo(id: String): Boolean = catalog.find(id)?.reversible == true

    fun isSafeReadOnly(id: String): Boolean =
        id.isNotBlank() && catalog.find(id)?.info?.let { it.danger == NexoControlDanger.SAFE && it.canRead } == true

    suspend fun get(context: Context, id: String): JSONObject {
        val definition = definition(id)
        val reader = definition.read ?: throw NexoControlException(
            "CAPABILITY_NOT_READABLE",
            "能力 ${definition.info.title} 只能执行，不能读取当前值",
        )
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            val result = reader(context.applicationContext)
                .put("ok", true)
                .put("id", definition.info.id)
            audit(context, "get", definition.info.id, JSONObject(), startedAt)
                ?.let { result.put("auditId", it) }
            result
        } catch (failure: Throwable) {
            audit(context, "get", definition.info.id, JSONObject(), startedAt, failure.auditCode())
            throw failure
        }
    }

    internal suspend fun mutateOwnedSettingsFromUi(context: Context, id: String, parameters: JSONObject,
        execute: suspend () -> JSONObject): JSONObject = settingsMutationLock.withLock {
        check(currentCoroutineContext()[SettingsControlOrigin]?.actor == SettingsActorKind.LOCAL_USER) { "LOCAL_UI_REQUIRED" }
        check(id in setOf("settings.connector.configure", "settings.provider.configure", "settings.web_tools", "settings.backup.automatic")) { "OWNED_SETTING_UNSUPPORTED" }
        executeDefinition(context, definition(id).copy(execute = { _, _ -> execute() }), parameters,
            currentCoroutineContext()[SettingsControlOrigin], durable = true,
            approvedMode = authorization.effectiveMode())
    }

    suspend fun execute(
        context: Context,
        id: String,
        parameters: JSONObject,
    ): JSONObject {
        val definition = definition(id)
        val origin = currentCoroutineContext()[SettingsControlOrigin]
        requireLocalPermissionOwner(definition.info.id, origin)
        // Remote agents reach a settings write only through an explicit, live grant issued by the
        // local owner; the plane stamps that grant id on the origin after checking scope and expiry.
        if (definition.info.id.startsWith("settings.") && origin?.actor == SettingsActorKind.REMOTE_AGENT && origin?.grantId == null) {
            throw NexoControlException("REMOTE_SETTINGS_REQUEST_ONLY", "远端 Agent 只能提出设置修改请求")
        }
        requireLiveSettingsGrant(context, origin, definition.info.id)
        NexoControlSchema.validate(definition.info.parameters, parameters)
        val permissionMode = authorization.effectiveMode()
        requireApproved(authorization.authorizeAppControl(context, definition.info, parameters, permissionMode, origin))
        return if (definition.info.id.startsWith("settings.")) settingsMutationLock.withLock {
            executeDefinition(context, definition, parameters, origin, durable = true, approvedMode = permissionMode)
        } else executeDefinition(context, definition, parameters, origin, durable = false, approvedMode = permissionMode)
    }

    private fun requireApproved(approved: Boolean) {
        if (!approved) throw NexoControlException("USER_CANCELLED", "用户已取消操作，未修改任何数据")
    }

    private fun requireLocalPermissionOwner(id: String, origin: SettingsControlOrigin?) {
        if (id == "settings.agent_permission" && (origin?.actor != SettingsActorKind.LOCAL_USER ||
            authorization.hasActiveController())) {
            throw NexoControlException("PERMISSION_MODE_LOCAL_USER_ONLY", "审批模式只能由用户在本机设置中更改，Agent 不能自行提权")
        }
    }

    private fun requireLiveSettingsGrant(context: Context, origin: SettingsControlOrigin?, id: String) {
        if (origin?.grantId == null) return
        if (!SettingsGrantStore(context).isLiveFor(origin, id)) {
            throw NexoControlException("SETTINGS_GRANT_REVOKED", "该设置授权已失效，请重新申请")
        }
    }

    protected suspend fun executeDefinition(context: Context, definition: NexoControlRegistration, parameters: JSONObject,
        origin: SettingsControlOrigin?, durable: Boolean, approvedMode: AgentPermissionMode): JSONObject = withContext(Dispatchers.IO) {
        val startedAt = SystemClock.elapsedRealtime()
        val auditStore = NexoAppControlAuditStore(context)
        var prepared: PreparedControlMutation? = null
        var committed: ControlCommit? = null
        ControlMutationSettlement.execute(
            durable = durable,
            reversible = definition.reversible,
            requireLiveGrant = { requireLiveSettingsGrant(context, origin, definition.info.id) },
            requireUnchangedApproval = {
                if (authorization.effectiveMode() != approvedMode) {
                    throw NexoControlException("APPROVAL_POLICY_CHANGED", "等待期间审批规则已收紧，请按当前规则重新请求")
                }
            },
            snapshot = {
                val prepare = definition.prepare
                when {
                    committed != null -> checkNotNull(committed).after
                    prepare != null && prepared == null -> prepare(parameters, null).also { prepared = it }.before
                    else -> snapshotOrRead(definition, context, parameters)
                }
            },
            appendPending = { before ->
                auditStore.append("execute", definition.info.id, parameters, false, durationMs = 0,
                    before = before, origin = origin, phase = "PENDING").getString("id")
            },
            effect = {
                checkActive()
                prepared?.commit?.invoke()?.also { committed = it }?.result
                    ?: definition.execute(context.applicationContext, parameters)
            },
            normalizeResult = { result ->
                if (result.has("ok") && !result.optBoolean("ok")) {
                    throw NexoControlException(result.optString("code", "CAPABILITY_FAILED"), result.optString("message", "设置未保存"))
                }
                result.put("ok", true).put("id", definition.info.id)
            },
            decoration = { result, before, after ->
                before?.let { result.put("before", it) }
                result.put("after", after)
            },
            skipChange = { result -> result.optBoolean("warmupSkipped") &&
                currentCoroutineContext()[SettingsWarmupRevision]?.settingId == definition.info.id },
            equalSnapshots = SettingsControlSnapshots::equal,
            settle = { record ->
                auditStore.settleMutation(record.auditId, record.phase.name, record.observed,
                    SystemClock.elapsedRealtime() - startedAt, record.failure?.auditCode().orEmpty())
            },
            appendAudit = { before, after, failure ->
                audit(context, "execute", definition.info.id, parameters, startedAt, failure?.auditCode().orEmpty(), before, after)
            },
            addAuditResult = { result, id, changed ->
                result.put("auditId", id)
                changed?.let { result.put("changed", it) }
            },
        )
    }

    suspend fun audit(context: Context, limit: Int = 50): JSONObject = withContext(Dispatchers.IO) {
        val store = NexoAppControlAuditStore(context)
        JSONObject()
            .put("ok", true)
            .put("summary", store.summary())
            .put("entries", JSONArray(store.list(limit)))
    }

    suspend fun undo(context: Context, auditId: String, butlerRunId: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val store = NexoAppControlAuditStore(context)
        val entry = store.find(auditId)
            ?: throw NexoControlException("AUDIT_NOT_FOUND", "未找到可撤销的审计记录")
        if (!entry.optBoolean("success") || entry.optBoolean("undone")) {
            throw NexoControlException("AUDIT_NOT_UNDOABLE", "该审计记录已失败或已撤销")
        }
        val definition = definition(entry.optString("capabilityId"))
        requireLocalPermissionOwner(definition.info.id, currentCoroutineContext()[SettingsControlOrigin])
        if (!definition.reversible) throw NexoControlException("ROLLBACK_UNSUPPORTED", "该能力没有声明可逆回滚")
        val before = entry.optJSONObject("before")
            ?: throw NexoControlException("ROLLBACK_SNAPSHOT_MISSING", "审计中没有变更前状态")
        check(entry.optBoolean("rollbackSafe")) { "ROLLBACK_SNAPSHOT_UNVERIFIED" }
        if (currentCoroutineContext()[SettingsControlOrigin]?.actor == SettingsActorKind.REMOTE_AGENT) {
            throw NexoControlException("REMOTE_SETTINGS_REQUEST_ONLY", "远端 Agent 不能撤销本机设置")
        }
        val permissionMode = authorization.effectiveMode()
        requireApproved(authorization.authorizeAppControl(
            context,
            definition.info,
            JSONObject().put("auditId", auditId).put("restore", before),
            permissionMode,
            currentCoroutineContext()[SettingsControlOrigin],
            isUndo = true,
        ))
        settingsMutationLock.withLock {
            if (authorization.effectiveMode() != permissionMode) {
                throw NexoControlException("APPROVAL_POLICY_CHANGED", "等待期间审批规则已收紧，请按当前规则重新请求")
            }
            if (butlerRunId != null) store.verifyButlerUndo(butlerRunId, auditId)
            val parameters = entry.optJSONObject("parameters") ?: JSONObject()
            val prepared = definition.prepare?.invoke(parameters, before)
            val current = prepared?.before ?: snapshotOrRead(definition, context, parameters)
                ?: throw NexoControlException("ROLLBACK_SNAPSHOT_MISSING", "当前设置不可读取")
            check(SettingsControlSnapshots.hash(current) == entry.optString("afterHash")) { "SETTINGS_CHANGED_SINCE_AUDIT" }
            check(store.find(auditId)?.optBoolean("undone") == false) { "AUDIT_ALREADY_UNDONE" }
            val startedAt = SystemClock.elapsedRealtime()
            val pendingId = store.append("undo", definition.info.id, entry.optJSONObject("parameters") ?: JSONObject(), false,
                durationMs = 0, before = current, origin = currentCoroutineContext()[SettingsControlOrigin], phase = "PENDING").getString("id")
            try {
                checkActive()
                val committed = prepared?.commit?.invoke()
                val restored = committed?.result
                    ?: checkNotNull(definition.rollback)(context.applicationContext, before)
                val result = restored
                    .put("ok", true)
                    .put("id", definition.info.id)
                    .put("undoneAuditId", auditId)
                val after = committed?.after ?: snapshotOrRead(definition, context, parameters)
                check(after != null && SettingsControlSnapshots.equal(before, after)) { "ROLLBACK_VERIFICATION_FAILED" }
                withContext(NonCancellable) {
                    store.settleMutation(pendingId, "APPLIED", after, SystemClock.elapsedRealtime() - startedAt)
                    check(store.markUndone(auditId)) { "AUDIT_MARK_UNDONE_FAILED" }
                }
                result.put("after", after)
                result.put("auditId", pendingId)
                result
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    val observed = runCatching {
                        snapshotOrRead(definition, context, entry.optJSONObject("parameters") ?: JSONObject())
                    }.onFailure { if (it !== failure) failure.addSuppressed(it) }.getOrNull()
                    runCatching {
                        store.settleMutation(pendingId, "UNCERTAIN", observed,
                            SystemClock.elapsedRealtime() - startedAt, failure.auditCode())
                    }.onFailure { if (it !== failure) failure.addSuppressed(it) }
                }
                throw failure
            }
        }
    }

    private suspend fun audit(
        context: Context,
        operation: String,
        capabilityId: String,
        parameters: JSONObject,
        startedAt: Long,
        errorCode: String = "",
        before: JSONObject? = null,
        after: JSONObject? = null,
    ): String? = withContext(NonCancellable + Dispatchers.IO) {
        runCatching {
                NexoAppControlAuditStore(context).append(
                    operation = operation,
                    capabilityId = capabilityId,
                    parameters = parameters,
                    success = errorCode.isBlank(),
                    errorCode = errorCode,
                    durationMs = SystemClock.elapsedRealtime() - startedAt,
                    before = before,
                    after = after,
                ).optString("id").takeIf(String::isNotBlank)
        }.onFailure { android.util.Log.w("NexoControl", "Audit unavailable: ${it.javaClass.simpleName}") }.getOrNull()
    }

    private suspend fun checkActive() {
        currentCoroutineContext().ensureActive()
        RunExecutionScope.current()?.throwIfStopped()
    }

    private suspend fun snapshotOrRead(
        definition: NexoControlRegistration,
        context: Context,
        parameters: JSONObject,
    ): JSONObject? {
        val app = context.applicationContext
        return try {
            val snapshot = definition.snapshot
            if (snapshot != null) snapshot(app, parameters) else definition.read?.invoke(app)
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException ||
                failure is io.github.zhh_lgtm.nexo.run.RunStopSignal ||
                failure is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) throw failure
            checkActive()
            if (definition.reversible) throw failure
            // Non-reversible capabilities may have optional diagnostics unavailable before creation.
            android.util.Log.w("NexoControl", "Optional snapshot unavailable: ${failure.javaClass.simpleName}")
            null
        }
    }

    private fun Throwable.auditCode(): String = when (this) {
        is NexoControlException -> code
        is kotlinx.coroutines.CancellationException -> "CANCELLED"
        is org.json.JSONException -> "INVALID_ARGUMENT"
        is IllegalArgumentException -> "INVALID_ARGUMENT"
        else -> "CAPABILITY_FAILED"
    }

    protected fun definition(id: String): NexoControlRegistration = catalog.find(id) ?: throw NexoControlException(
        "UNKNOWN_CAPABILITY",
        "未知软件能力：${id.trim().ifBlank { "(empty)" }}",
    )

    protected fun register(definition: NexoControlRegistration) = catalog.register(definition)

}
