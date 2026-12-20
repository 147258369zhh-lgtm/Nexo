package io.github.mangi.nexo.agent.plugin2

import android.database.sqlite.SQLiteException
import android.os.SystemClock
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal class MiniAppToolCalls(
    private val store: Plugin2Store,
    private val permissions: MiniAppPermissionStore,
    private val sessions: Plugin2InvocationSessions,
    private val authorization: MiniAppAuthorization,
    private val validateSchema: (JSONObject, JSONObject) -> Unit,
    private val toolInvoker: suspend (target: Plugin2ToolEntry, args: JSONObject, isolatedExport: Boolean) -> JSONObject,
    private val checkToolRuntime: suspend (Plugin2ToolEntry, isolatedExport: Boolean) -> Unit,
) {
    private fun activeTool(name: String, providerId: String): Plugin2ToolEntry? =
        store.activeTools().singleOrNull { it.qualifiedName == name && (providerId.isEmpty() || it.plugin.id == providerId) }

    suspend fun invokeTool(
        requester: Plugin2Record,
        params: JSONObject,
        approve: (suspend (MiniAppToolApprovalRequest) -> Boolean)?,
        session: Plugin2InvocationSessions.Session,
    ): JSONObject {
        val grantVersion = permissions.grantedVersion(requester, MiniAppPermissions.TOOLS_INVOKE)
            ?: throw Plugin2InvocationDenied("工具调用权限已撤销", "PLUGIN2_PERMISSION_NOT_GRANTED")
        val qualifiedName = params.getString("name").trim()
        val target = activeTool(qualifiedName, params.optString("providerId").trim())
            ?: throw Plugin2InvocationDenied("未找到唯一可用的目标工具", "PLUGIN2_TOOL_UNAVAILABLE")
        if (target.plugin.id == requester.id) {
            return JSONObject().put("result", toolInvoker(target, params.optJSONObject("args") ?: JSONObject(), false))
        }
        val export = requireExportContract(target, params)
        val checkedArgs = validateExportArguments(target, params)
        checkToolRuntime(target, true)
        val digest = A2AToolCallIdentity.canonicalArgumentsDigest(checkedArgs)
        if (digest.isEmpty()) throw Plugin2InvocationDenied("工具参数无法绑定", "PLUGIN2_TOOL_ARGUMENT_INVALID")
        val schemaDigest = A2AToolCallIdentity.canonicalArgumentsDigest(target.schemaJson)
        if (schemaDigest.isEmpty()) {
            throw Plugin2InvocationDenied("目标工具契约无法绑定", "PLUGIN2_TOOL_CONTRACT_MISMATCH")
        }
        val request = MiniAppToolApprovalRequest(UUID.randomUUID().toString(), requester.id, target.plugin.id,
            target.qualifiedName, target.plugin.version, export.contractVersion, schemaDigest, digest)
        var stage = "denied"
        var reason = "PLUGIN2_TOOL_APPROVAL_REQUIRED"
        val expiresAt = SystemClock.elapsedRealtime() + MiniAppAuthorization.APPROVAL_TIMEOUT_MS
        val runId = authorization.currentRun()?.executionIdentity?.runId?.value
        suspend fun checkParticipants() {
            currentCoroutineContext().ensureActive()
            val controller = authorization.currentRun()
            controller?.throwIfStopped()
            if (controller?.isOnDeviceOnly == true) {
                throw Plugin2InvocationDenied("当前运行仅限本机", "PLUGIN2_ON_DEVICE_ONLY")
            }
            sessions.requireActive(requester.id, session)
            validateToolParticipants(requester, target, request.schemaDigest, grantVersion, expiresAt)
        }
        try {
            checkParticipants()
            val approved = approve != null && withTimeoutOrNull(MiniAppAuthorization.APPROVAL_TIMEOUT_MS) {
                authorization.whileAuthorized(::checkParticipants) { approve(request) }
            } == true
            if (!approved) {
                throw Plugin2InvocationDenied("跨插件调用需要本次操作的独立授权", reason)
            }
            currentCoroutineContext().ensureActive()
            checkParticipants()
            auditToolCall(request, runId, "admitted", "local_single_call")
            // The audit write suspends, so check the same installations and permission again.
            checkParticipants()
            stage = "outcome_unknown"
            reason = "PLUGIN2_TOOL_EXECUTION_FAILED"
            val result = toolInvoker(target, checkedArgs, true)
            stage = "result_withheld"
            currentCoroutineContext().ensureActive()
            checkParticipants()
            val publicResult = JSONObject()
            for (field in export.resultFields) {
                val value = result.opt(field) ?: continue
                if (value == JSONObject.NULL || value is String || value is Number || value is Boolean) {
                    publicResult.put(field, value)
                }
            }
            if (publicResult.toString().toByteArray(Charsets.UTF_8).size > MAX_EXPORTED_RESULT_BYTES) {
                throw Plugin2InvocationDenied("工具返回超过跨插件大小上限", "PLUGIN2_TOOL_RESULT_TOO_LARGE")
            }
            stage = "result_ready"
            reason = "local_single_call"
            auditToolCall(request, runId, stage, reason)
            currentCoroutineContext().ensureActive()
            checkParticipants()
            return JSONObject().put("result", publicResult)
        } catch (denial: Plugin2InvocationDenied) {
            auditToolCall(request, runId, if (stage == "result_ready") "result_withheld" else stage, denial.code)
            throw denial
        } catch (failure: Exception) {
            auditToolCall(request, runId, stage, reason)
            throw failure
        }
    }

    private fun validateToolParticipants(
        requester: Plugin2Record, target: Plugin2ToolEntry, schemaDigest: String, grantVersion: Long, expiresAt: Long,
    ) {
        if (SystemClock.elapsedRealtime() >= expiresAt) {
            throw Plugin2InvocationDenied("跨插件调用授权已过期", "PLUGIN2_TOOL_APPROVAL_EXPIRED")
        }
        val safe = store.isSafeMode()
        val current = requirePlugin2InvocationRecord(store.findRecord(requester.id), requester, safe)
        val currentVersion = permissions.grantedVersion(current, MiniAppPermissions.TOOLS_INVOKE)
            ?: throw Plugin2InvocationDenied("跨插件调用权限已撤销", "PLUGIN2_PERMISSION_NOT_GRANTED")
        if (currentVersion != grantVersion) {
            throw Plugin2InvocationDenied("跨插件调用权限已变化，请重新发起调用", "PLUGIN2_TOOL_GRANT_CHANGED")
        }
        requirePlugin2InvocationRecord(store.findRecord(target.plugin.id), target.plugin, safe)
        val active = activeTool(target.qualifiedName, target.plugin.id)
        if (active == null || active.tool != target.tool || !boundedToolJson(active.schemaJson) ||
            A2AToolCallIdentity.canonicalArgumentsDigest(active.schemaJson) != schemaDigest) {
            throw Plugin2InvocationDenied("目标工具契约已变更", "PLUGIN2_TOOL_CONTRACT_MISMATCH")
        }
    }

    private fun boundedToolJson(root: JSONObject): Boolean {
        var remaining = 4_096
        fun visit(value: Any?, depth: Int): Boolean {
            if (--remaining < 0 || depth > 24) return false
            return when (value) {
                is JSONObject -> value.keys().asSequence().all { visit(value.opt(it), depth + 1) }
                is JSONArray -> (0 until value.length()).all { visit(value.opt(it), depth + 1) }
                else -> true
            }
        }
        return visit(root, 0)
    }

    private suspend fun auditToolCall(request: MiniAppToolApprovalRequest, runId: String?, stage: String, reason: String) =
        withContext(Dispatchers.IO + NonCancellable) {
            try {
                authorization.appendAudit(JSONObject()
                    .put("type", "plugin_tool_call").put("request_id", request.id)
                    .put("source_plugin_id", request.requesterId).put("target_plugin_id", request.providerId)
                    .put("run_id", runId).put("tool", request.toolName).put("version", request.providerVersion)
                    .put("contract_version", request.contractVersion).put("schema_digest", request.schemaDigest)
                    .put("arguments_digest", request.argumentsDigest)
                    .put("route", "isolated_quickjs").put("stage", stage).put("reason", reason)
                    .put("at", System.currentTimeMillis()))
            } catch (_: SQLiteException) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Plugin tool call audit unavailable")
            }
        }

    suspend fun toolAvailability(requesterId: String, params: JSONObject): String? {
        val name = params.optString("target").trim()
        if (name.isEmpty()) return "PLUGIN2_TARGET_REQUIRED"
        val target = activeTool(name, params.optString("providerId").trim()) ?: return "PLUGIN2_TOOL_UNAVAILABLE"
        val isolatedExport = target.plugin.id != requesterId
        try {
            if (isolatedExport) {
                requireExportContract(target, params)
                if (params.has("args")) validateExportArguments(target, params)
            }
            checkToolRuntime(target, isolatedExport)
        } catch (denial: Plugin2InvocationDenied) {
            return denial.code
        }
        return if (isolatedExport) "PLUGIN2_TOOL_APPROVAL_REQUIRED" else null
    }

    private fun requireExportContract(target: Plugin2ToolEntry, params: JSONObject): Plugin2ToolExport {
        val export = target.tool.export
            ?: throw Plugin2InvocationDenied("目标工具未声明跨插件调用", "PLUGIN2_TOOL_NOT_EXPORTED")
        if (params.opt("providerId") != target.plugin.id || params.opt("providerVersion") != target.plugin.version ||
            params.opt("contractVersion") != export.contractVersion) {
            throw Plugin2InvocationDenied("目标工具契约已变更或未指定", "PLUGIN2_TOOL_CONTRACT_MISMATCH")
        }
        return export
    }

    private fun validateExportArguments(target: Plugin2ToolEntry, params: JSONObject): JSONObject {
        val args = params.optJSONObject("args")
        if (params.has("args") && args == null) {
            throw Plugin2InvocationDenied("工具参数必须为对象", "PLUGIN2_TOOL_ARGUMENT_INVALID")
        }
        val input = args ?: JSONObject()
        if (!boundedToolJson(input) || !boundedToolJson(target.schemaJson)) {
            throw Plugin2InvocationDenied("工具参数或契约结构超出限制", "PLUGIN2_TOOL_ARGUMENT_INVALID")
        }
        val argsJson = input.toString()
        if (argsJson.length > MAX_EXPORTED_ARGUMENT_CHARS) {
            throw Plugin2InvocationDenied("工具参数超过跨插件大小上限", "PLUGIN2_TOOL_ARGUMENT_INVALID")
        }
        val checkedArgs = JSONObject(argsJson)
        validateSchema(target.schemaJson, checkedArgs)
        return checkedArgs
    }

    private companion object {
        const val MAX_EXPORTED_ARGUMENT_CHARS = 24_000
        const val MAX_EXPORTED_RESULT_BYTES = 64 * 1024
    }
}
