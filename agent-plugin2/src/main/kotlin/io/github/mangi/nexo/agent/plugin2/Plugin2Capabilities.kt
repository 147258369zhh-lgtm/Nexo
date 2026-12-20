package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.net.Uri
import io.github.mangi.nexo.agent.web.WebHttpResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

data class Plugin2ResourceApprovalRequest(val id: String, val requesterId: String, val version: String, val url: String)

data class CapabilityAuditRecord(
    val id: Long,
    val timestamp: Long,
    val appId: String,
    val appName: String,
    val capability: String,
    val method: String,
    val allowed: Boolean,
    val durationMs: Long,
    val detail: String,
)

/**
 * Centralized capability broker mediating all Mini App host calls:
 * - Enforces operational state & Safe Mode
 * - Enforces per-app granular permission store (immediate revocation)
 * - Unconditionally blocks Root / Shell / ADB / Device Control / Host DB escapes
 * - Records every allowed & denied call in an observable ring-buffer audit log
 */
open class Plugin2Capabilities protected constructor(
    private val appContext: Context,
    private val store: Plugin2Store,
    private val storage: MiniAppStorageEngine,
    private val permissions: MiniAppPermissionStore,
    private val policy: MiniAppHostPolicy,
    private val locationTaintTracker: MiniAppLocationTaintTracker,
    private val workspaceTools: MiniAppWorkspaceTools,
    private val extensions: MiniAppBrokerExtensions,
    private val models: MiniAppModelCommands,
    private val locationProvider: MiniAppLocationProvider,
    private val mapLauncher: MiniAppMapLauncher,
    private val mediaCapabilities: MiniAppMediaCapabilities,
    currentRun: () -> RunExecutionScope?,
    appendAudit: (JSONObject) -> Unit,
    validateSchema: (JSONObject, JSONObject) -> Unit,
    toolInvoker: suspend (target: Plugin2ToolEntry, args: JSONObject, isolatedExport: Boolean) -> JSONObject,
    checkToolRuntime: suspend (Plugin2ToolEntry, isolatedExport: Boolean) -> Unit,
    fetchResource: suspend (HttpUrl) -> WebHttpResponse,
    fetchNetwork: (suspend (record: Plugin2Record, url: String, method: String, headers: Map<String, String>, body: String?) -> JSONObject)?,
) {
    private val authorization = MiniAppAuthorization(store, permissions, currentRun, appendAudit)
    private val sessions = Plugin2InvocationSessions(locationTaintTracker)
    private val network = MiniAppNetworkCommands(store, permissions, sessions, authorization, fetchResource, fetchNetwork)
    private val tools = MiniAppToolCalls(store, permissions, sessions, authorization, validateSchema, toolInvoker, checkToolRuntime)
    private val seq = AtomicLong(1L)
    private val auditBuffer = ArrayDeque<CapabilityAuditRecord>(MAX_AUDIT_RECORDS)
    private val _auditLogFlow = MutableStateFlow<List<CapabilityAuditRecord>>(emptyList())
    val auditLogFlow: StateFlow<List<CapabilityAuditRecord>> = _auditLogFlow.asStateFlow()

    fun clearPluginSessionState(pluginId: String) = sessions.clear(pluginId)

    fun invalidateSessions() = sessions.invalidateAll()

    private suspend fun ensureCurrent(
        record: Plugin2Record,
        session: Plugin2InvocationSessions.Session,
        capability: String?,
        version: Long?,
    ) {
        currentCoroutineContext().ensureActive()
        val controller = authorization.currentRun()
        controller?.throwIfStopped()
        if (controller?.isOnDeviceOnly == true) {
            throw Plugin2InvocationDenied("当前运行仅限本机", "PLUGIN2_ON_DEVICE_ONLY")
        }
        requirePlugin2InvocationRecord(store.findRecord(record.id), record, store.isSafeMode())
        sessions.requireActive(record.id, session)
        if (capability != null) {
            val granted = if (capability == MiniAppPermissions.NETWORK_FETCH) {
                Plugin2RuntimeFenceEnforcer.isNetworkFetchGranted(record, permissions)
            } else permissions.isGranted(record, capability)
            if (!granted || version != permissions.grantVersion(record.id, capability)) {
                throw Plugin2InvocationDenied("应用权限已变化，请重新发起请求", "PLUGIN2_GRANT_CHANGED")
            }
        }
    }

    suspend fun dispatch(
        pluginId: String,
        method: String,
        params: JSONObject = JSONObject(),
        expectedRecord: Plugin2Record? = null,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)? = null,
        approveResource: (suspend (Plugin2ResourceApprovalRequest) -> Boolean)? = null,
        fromPage: Boolean = false,
        pickImage: (suspend (JSONObject) -> JSONObject)? = null,
        captureWindow: (suspend (JSONObject) -> EncodedPluginImage?)? = null,
        launchShare: (suspend (Intent, String) -> Boolean)? = null,
        onStreamChunk: ((String) -> Unit)? = null,
    ): JSONObject {
        val started = System.currentTimeMillis()
        val current = store.findRecord(pluginId)
        val appName = current?.manifest?.name?.resolve() ?: pluginId

        if (MiniAppMethodPolicy.isForbiddenHostMethod(method)) {
            policy.checkAndEnforce(
                context = appContext,
                pluginId = pluginId,
                appName = appName,
                method = method,
                capability = "forbidden_host_privilege",
                params = params,
                permissionGranted = false,
                permissionDeclared = false,
            )
            deny(pluginId, appName, "forbidden_host_privilege", method, started, "PLUGIN2_HOST_PRIVILEGE_DENIED",
                "安全策略拦截：Mini App 禁止调用宿主底层能力")
        }

        val record = try {
            requirePlugin2InvocationRecord(current, expectedRecord, store.isSafeMode())
        } catch (denied: Plugin2InvocationDenied) {
            deny(pluginId, appName, "runtime", method, started, denied.code, "应用当前未处于可运行状态")
        }

        val session = sessions.open(record)
        val capability = MiniAppMethodPolicy.resolveEffectiveCapability(permissions, record, method, params)
        val version = capability?.let { permissions.grantVersion(pluginId, it) }
        suspend fun checkCurrent() = ensureCurrent(record, session, capability, version)
        val validatedNetworkUri = if (method == "network.fetch") {
            try {
                Plugin2RuntimeFenceEnforcer.enforceNetworkUrl(record, params.optString("url").trim(), permissions)
            } catch (t: Throwable) {
                recordAudit(pluginId, appName, MiniAppPermissions.NETWORK_FETCH, method, false, started, t.message ?: t.javaClass.simpleName)
                throw t
            }
        } else {
            null
        }
        val httpMethod = if (method == "network.fetch") {
            params.optString("method", "GET").trim().uppercase().ifBlank { "GET" }
        } else ""
        val rawTainted = locationTaintTracker.isTainted(record.id)
        val benignTileGet = rawTainted &&
            method == "network.fetch" &&
            validatedNetworkUri != null &&
            !locationTaintTracker.isClipboardOrOtherSensitiveTainted(record.id) &&
            MiniAppMapTilePolicy.isBenignMapTileGet(
                record = record,
                uri = validatedNetworkUri,
                httpMethod = httpMethod,
                params = params,
                lastLocation = locationTaintTracker.lastLocation(record.id),
            )
        val effectiveTainted = rawTainted && !benignTileGet
        val readNetworkScopeKey = if (method == "network.fetch" && validatedNetworkUri != null && !effectiveTainted) {
            val matchedPattern = Plugin2RuntimeFenceEnforcer.matchedDeclaredDomainPattern(record, validatedNetworkUri.host)
            if (httpMethod in setOf("GET", "HEAD") &&
                matchedPattern != null &&
                permissions.isGranted(record, MiniAppPermissions.NETWORK_FETCH)
            ) {
                "network:$matchedPattern"
            } else null
        } else null
        val localWriteScopeKey = if (MiniAppMethodPolicy.isLocalWrite(method) &&
            capability != null &&
            permissions.isGranted(record, capability)
        ) {
            "local:$capability"
        } else null
        val scopeKey = readNetworkScopeKey ?: localWriteScopeKey
        val sessionGranted = scopeKey != null && sessions.isApproved(pluginId, session, scopeKey, checkNotNull(version))
        val sensitivityOverride = if (effectiveTainted && MiniAppMethodPolicy.isExternalEgress(method)) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else null
        checkPermission(
            record = record,
            capability = capability,
            method = method,
            started = started,
            appName = appName,
            params = params,
            runSessionGranted = sessionGranted,
            dataSensitivityOverride = sensitivityOverride,
        )
        return try {
            checkCurrent()
            if (scopeKey != null) sessions.approve(pluginId, session, scopeKey, checkNotNull(version))
            val result = when (method) {
                "network.getResource" -> network.getResource(record, params, approveResource, session)
                "network.fetch" -> network.networkFetch(record, requireNotNull(validatedNetworkUri), params, ::checkCurrent)
                else -> executeAuthorized(record, method, params, approveToolCall, onStreamChunk, fromPage,
                    pickImage, captureWindow, launchShare, session, ::checkCurrent)
            }
            checkCurrent()
            recordAudit(pluginId, appName, capability ?: "introspection", method, true, started, "ok")
            result
        } catch (t: Throwable) {
            recordAudit(pluginId, appName, capability ?: "introspection", method, false, started, t.message ?: t.javaClass.simpleName)
            throw t
        }
    }

    /**
     * Checks the file grant before host-side I/O or dispatch to the document picker.
     */
    suspend fun authorizeHostFileAction(
        pluginId: String,
        capability: String,
        method: String,
        expectedRecord: Plugin2Record? = null,
        params: JSONObject = JSONObject(),
    ): Plugin2Record {
        val started = System.currentTimeMillis()
        val record = store.findRecord(pluginId)
        val appName = record?.manifest?.name?.resolve() ?: pluginId
        val authorizedRecord = try {
            requirePlugin2InvocationRecord(record, expectedRecord, store.isSafeMode())
        } catch (denied: Plugin2InvocationDenied) {
            deny(pluginId, appName, capability, method, started, denied.code, "应用当前未处于可运行状态")
        }
        val session = sessions.open(authorizedRecord)
        val version = permissions.grantVersion(pluginId, capability)
        checkPermission(authorizedRecord, capability, method, started, appName, params)
        ensureCurrent(authorizedRecord, session, capability, version)
        recordAudit(pluginId, appName, capability, method, true, started, "authorized")
        return authorizedRecord
    }

    suspend fun authorizeDocumentTransfer(
        requester: Plugin2Record,
        operation: Plugin2DocumentTransfer.Operation,
    ): Plugin2DocumentTransfer.Grant {
        val session = sessions.open(requester)
        val version = permissions.grantVersion(requester.id, operation.capability)
        authorizeHostFileAction(requester.id, operation.capability, operation.capability, requester)
        return Plugin2DocumentTransfer.Grant(operation) {
            sessions.requireActive(requester.id, session)
            val current = requirePlugin2InvocationRecord(store.findRecord(requester.id), requester, store.isSafeMode())
            if (permissions.grantedVersion(current, operation.capability) != version) {
                deny(current.id, current.manifest.name.resolve(), operation.capability, operation.capability,
                    System.currentTimeMillis(), "PLUGIN2_FILE_GRANT_CHANGED", "文件授权已变化，请重新选择文件")
            }
        }
    }

    suspend fun awaitDocumentSelection(grant: Plugin2DocumentTransfer.Grant, selection: Deferred<Uri?>): Uri? =
        authorization.whileAuthorized(grant::ensureCurrent) { selection.await() }

    private suspend fun checkPermission(
        record: Plugin2Record,
        capability: String?,
        method: String,
        started: Long,
        appName: String,
        params: JSONObject = JSONObject(),
        runSessionGranted: Boolean = false,
        dataSensitivityOverride: DataSensitivity? = null,
    ) {
        val granted = when (capability) {
            null -> true
            MiniAppPermissions.NETWORK_FETCH -> Plugin2RuntimeFenceEnforcer.isNetworkFetchGranted(record, permissions)
            else -> permissions.isGranted(record, capability)
        }
        val declared = when (capability) {
            null -> true
            MiniAppPermissions.NETWORK_FETCH ->
                permissions.isDeclared(record, capability) ||
                    (!record.trustTier.isThirdParty && record.manifest.miniApp == null)
            else -> permissions.isDeclared(record, capability)
        }
        val decision = policy.checkAndEnforce(
            context = appContext,
            pluginId = record.id,
            appName = appName,
            method = method,
            capability = capability,
            params = params,
            permissionGranted = granted,
            permissionDeclared = declared,
            trustTier = record.trustTier,
            runSessionGranted = runSessionGranted,
            dataSensitivityOverride = dataSensitivityOverride,
        )
        if (decision is io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision.Deny) {
            deny(record.id, appName, capability ?: "policy", method, started, decision.reasonCode, decision.message)
        }
    }

    private suspend fun deny(
        pluginId: String,
        appName: String,
        capability: String,
        method: String,
        started: Long,
        code: String,
        reason: String,
    ): Nothing {
        recordAudit(pluginId, appName, capability, method, false, started, reason)
        val runId = authorization.currentRun()?.executionIdentity?.runId?.value
        val auditMethod = method.takeIf { it.matches(Regex("[A-Za-z0-9_.]{1,80}")) } ?: "unknown"
        withContext(Dispatchers.IO) {
            try {
                authorization.appendAudit(JSONObject()
                    .put("type", "plugin_bridge_denied").put("request_id", UUID.randomUUID().toString())
                    .put("source_plugin_id", pluginId).put("run_id", runId)
                    .put("capability", capability).put("method", auditMethod)
                    .put("reason", code).put("at", started))
            } catch (failure: SQLiteException) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Plugin bridge denial audit unavailable")
            }
        }
        throw Plugin2InvocationDenied(reason, code)
    }

    private suspend fun executeAuthorized(
        record: Plugin2Record,
        method: String,
        params: JSONObject,
        approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)?,
        onStreamChunk: ((String) -> Unit)?,
        fromPage: Boolean,
        pickImage: (suspend (JSONObject) -> JSONObject)?,
        captureWindow: (suspend (JSONObject) -> EncodedPluginImage?)?,
        launchShare: (suspend (Intent, String) -> Boolean)?,
        session: Plugin2InvocationSessions.Session,
        checkCurrent: suspend () -> Unit,
    ): JSONObject {
        val pluginId = record.id
        return when (method) {
            in MiniAppStorageCommands.methods -> MiniAppStorageCommands.execute(storage, pluginId, method, params)
            "models.list" -> models.list()
            "models.generate", "models.stream" -> models.generate(params, onStreamChunk)
            "tools.list" -> {
                val arr = JSONArray()
                for (entry in store.activeTools()) {
                    if (entry.plugin.id != pluginId && entry.tool.export == null) continue
                    arr.put(
                        JSONObject()
                            .put("name", entry.qualifiedName)
                            .put("title", entry.tool.title.resolve())
                            .put("description", entry.tool.description.resolve())
                            .put("inputSchema", entry.schemaJson)
                            .put("providerId", entry.plugin.id)
                            .put("providerVersion", entry.plugin.version)
                            .put("contractVersion", entry.tool.export?.contractVersion),
                    )
                }
                JSONObject().put("tools", arr)
            }
            "tools.invoke" -> tools.invokeTool(record, params, approveToolCall, session)
            "permissions.list" -> {
                val arr = JSONArray()
                permissions.listStates(record).forEach { st ->
                    arr.put(
                        JSONObject()
                            .put("capability", st.capability)
                            .put("label", st.label)
                            .put("description", st.description)
                            .put("granted", st.granted)
                            .put("requiresExplicitConsent", st.requiresExplicitConsent),
                    )
                }
                JSONObject().put("permissions", arr)
            }
            "permissions.check" -> checkCapability(record, params, fromPage)
            "location.get" -> {
                val snapshot = locationProvider.getCurrentLocation(params)
                sessions.markLocation(record.id, session, snapshot)
                snapshot.toJson()
            }
            "maps.open" -> mapLauncher.open(params).toJson()
            "media.pickImage" -> {
                val picker = pickImage
                    ?: throw Plugin2InvocationDenied("图片选择器仅可在前台插件页面中使用", "PLUGIN2_UI_PICKER_UNAVAILABLE")
                picker(params)
            }
            "media.readLatestScreenshot" -> mediaCapabilities.readLatestScreenshot(params)
            "screen.capture" -> mediaCapabilities.captureScreen(record, params, permissions, captureWindow)
            "clipboard.read" -> mediaCapabilities.readClipboard().also { res ->
                if (res.optBoolean("hasText", false)) {
                    sessions.markClipboard(record.id, session)
                }
            }
            "clipboard.write" -> mediaCapabilities.writeClipboard(params)
            "notifications.notify" -> mediaCapabilities.notify(record, params)
            "share.send" -> mediaCapabilities.share(record, params, workspaceTools, permissions, launchShare)
            in MiniAppWorkspaceTools.METHODS -> workspaceTools.execute(method, params)
            in MiniAppBrokerExtensions.METHODS -> extensions.execute(record, method, params, checkCurrent) { requester, adapted ->
                tools.invokeTool(requester, adapted, approveToolCall, session)
            }
            "app.info" -> {
                val summary = storage.summary(pluginId)
                JSONObject()
                    .put("id", record.id)
                    .put("name", record.manifest.name.resolve())
                    .put("version", record.version)
                    .put("appType", record.manifest.appType)
                    .put("displayMode", record.manifest.miniApp?.displayMode ?: "standard")
                    .put("category", record.manifest.miniApp?.category.orEmpty())
                    .put("schemaVersion", summary.let { storage.dbSchemaVersion(pluginId) })
                    .put("dbBytes", summary.dbBytes)
                    .put("kvCount", summary.kvCount)
                    .put("trustTier", record.trustTier.wireValue)
                    .put("allowedDomains", JSONArray(record.manifest.network.allowedDomains))
                    .put("permissions", JSONArray(record.manifest.miniApp?.permissions.orEmpty()))
            }
            else -> error("不支持的 Broker 方法：$method")
        }
    }

    private suspend fun checkCapability(record: Plugin2Record, params: JSONObject, fromPage: Boolean): JSONObject {
        val capability = params.getString("capability").trim()
        val declared = permissions.isDeclared(record, capability)
        val granted = if (capability == MiniAppPermissions.NETWORK_FETCH) {
            Plugin2RuntimeFenceEnforcer.isNetworkFetchGranted(record, permissions)
        } else {
            permissions.isGranted(record, capability)
        }
        val result = JSONObject().put("capability", capability).put("declared", declared).put("granted", granted)
        val action = params.optString("action").trim()
        if (action.isEmpty()) return result
        val document = Plugin2DocumentTransfer.Operation.entries.firstOrNull { it.capability == action && fromPage }
        val media = Plugin2PageMediaCapability.entries.firstOrNull {
            it.action == action && (fromPage || it == Plugin2PageMediaCapability.LOCATION)
        }
        val requiredCapability = document?.capability ?: media?.capability ?: MiniAppMethodPolicy.requiredCapabilityFor(action)
        val reason = when {
            requiredCapability != capability -> "PLUGIN2_ACTION_UNSUPPORTED"
            !declared -> "PLUGIN2_PERMISSION_UNDECLARED"
            !granted -> "PLUGIN2_PERMISSION_NOT_GRANTED"
            action == "tools.invoke" -> tools.toolAvailability(record.id, params)
            action == "media.pickImage" && !fromPage -> "PLUGIN2_ACTION_UNSUPPORTED"
            action == "media.readLatestScreenshot" && !MiniAppMediaCapabilities.hasMediaReadPermission(appContext) ->
                "PLUGIN2_ANDROID_PERMISSION_REQUIRED"
            MiniAppMethodPolicy.isModelMethod(action) && !models.isAvailable() -> "PLUGIN2_MODEL_UNAVAILABLE"
            media != null && !media.isAndroidPermissionGranted(appContext) ->
                "PLUGIN2_ANDROID_PERMISSION_REQUIRED"
            else -> null
        }
        return result.put("action", action).put("available", reason == null).put("reason", reason ?: JSONObject.NULL)
            .apply {
                if ((document != null || action == "media.pickImage") && requiredCapability == capability) {
                    put("requiresUserSelection", true)
                }
            }
    }

    private fun recordAudit(
        appId: String,
        appName: String,
        capability: String,
        method: String,
        allowed: Boolean,
        startedAt: Long,
        detail: String,
    ) {
        val entry = CapabilityAuditRecord(
            id = seq.getAndIncrement(),
            timestamp = startedAt,
            appId = appId,
            appName = appName,
            capability = capability,
            method = method,
            allowed = allowed,
            durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L),
            detail = detail.take(160),
        )
        synchronized(auditBuffer) {
            if (auditBuffer.size >= MAX_AUDIT_RECORDS) auditBuffer.removeFirst()
            auditBuffer.addLast(entry)
            _auditLogFlow.value = auditBuffer.toList().asReversed()
        }
    }

    private companion object {
        const val MAX_AUDIT_RECORDS = 200
    }
}
