package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.deferredForSteering
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** One run's current publication ceiling and the approval mode captured for each queued call. */
class RunToolAccess(
    private val request: AgentRuntimeWire.RunRequest,
    private val runController: AgentRunController,
    internal val approvalPolicy: RunPolicySnapshot,
    private val learningIsolation: AgentToolPolicy,
    internal val selectedSkillPolicy: AgentToolPolicy,
    internal val simpleChatMode: Boolean,
    private val currentPermissions: () -> AgentRuntimePolicy.Permissions,
    private val grantExpiresAt: () -> Long,
    private val loadBoundary: () -> AgentToolPolicy,
    private val effectiveMode: suspend (AgentRunController) -> AgentPermissionMode,
    private val visibleToRun: (String) -> Boolean,
    private val activeController: () -> AgentRunController?,
    private val adjustPolicy: (AgentToolPolicy, AgentRunController) -> AgentToolPolicy = { policy, _ -> policy },
) {
    private val authorizedModes = ConcurrentHashMap<String, AgentPermissionMode>()

    fun groupEnabled(name: String): Boolean = RuntimeToolGroups.allowed(name, request.config, currentPermissions)

    fun currentRunToolPolicy(controller: AgentRunController = activeController() ?: runController): AgentToolPolicy =
        adjustPolicy(OnDeviceToolBoundary.restrict(
            request.toolPolicy.intersect(approvalPolicy.toolPolicy).intersect(learningIsolation)
                .intersect(loadBoundary()).intersect(selectedSkillPolicy),
            controller,
        ), controller)

    fun modelToolAvailable(name: String): Boolean =
        groupEnabled(name) && visibleToRun(name)

    fun filterSchemas(schemas: JSONArray): JSONArray {
        if (simpleChatMode) return JSONArray()
        val selected = currentRunToolPolicy().filterSchemas(schemas)
        return JSONArray().also { visible ->
            for (i in 0 until selected.length()) {
                val schema = selected.getJSONObject(i)
                val name = schema.getJSONObject("function").getString("name")
                if (modelToolAvailable(name)) visible.put(schema)
            }
        }
    }

    internal suspend fun authorized(call: AgentToolProtocol.ToolCall, controller: AgentRunController) {
        authorizedModes[call.id] = effectiveMode(controller)
    }

    suspend fun beforeDispatch(call: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult? {
        if ((activeController() ?: runController).instructionsPending) {
            return deferredForSteering(call)
        }
        val code = when {
            System.currentTimeMillis() >= grantExpiresAt() -> "GRANT_EXPIRED"
            !modelToolAvailable(call.name) -> "TOOL_NOT_OFFERED"
            !currentRunToolPolicy().isAllowed(call.name) -> "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY"
            authorizedModes[call.id]?.let { it != effectiveMode(runController) } == true ->
                "APPROVAL_POLICY_CHANGED"
            else -> null
        }
        return code?.let {
            AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", it)
                .put("message", "等待期间工具授权已变化，本次未执行").toString())
        }
    }
}
