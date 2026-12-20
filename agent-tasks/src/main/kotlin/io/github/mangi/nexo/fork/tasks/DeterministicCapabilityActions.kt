package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Policy and approval checks stay in DeterministicStepExecutor before any action is dispatched. */
class DeterministicCapabilityActions<Host : AutoCloseable>(
    private val cliRegistry: CliBridgeRegistry,
    private val registration: suspend (String) -> UnifiedCapabilityRegistration?,
    private val metadata: (UnifiedCapabilityRegistration) -> JSONObject,
    private val route: (UnifiedCapabilityRegistration, String, JSONObject) -> JSONObject?,
    private val pluginInvoker: suspend (String, String, JSONObject, String) -> JSONObject,
    private val pluginDenial: (Exception) -> String?,
    private val genericConnectorInvoker: suspend (JSONObject) -> JSONObject,
    private val openHost: suspend (UnifiedCapabilityRegistration) -> Host?,
    private val invokeHost: suspend Host.(String, String, String, JSONObject) -> Pair<String, String>?,
) {
    private fun missingCapability(step: WorkflowStep) = AgentTaskExecutionResult.Failed(
        "CAPABILITY_NOT_FOUND",
        "统一能力总线未找到能力：${step.capabilityId}",
    )

    private fun unavailableCapability(target: UnifiedCapabilityRegistration) = AgentTaskExecutionResult.Failed(
        "CAPABILITY_NOT_READY",
        "能力 ${target.displayName} 当前不可用（状态：${target.healthStatus}）",
    )

    suspend fun capabilityMetadata(step: WorkflowStep, runId: String): AgentTaskExecutionResult {
        val target = registration(step.capabilityId) ?: return missingCapability(step)
        return if (target.readyForDispatch) capabilityMetadata(target, runId) else unavailableCapability(target)
    }

    private fun capabilityMetadata(target: UnifiedCapabilityRegistration, runId: String) =
        AgentTaskExecutionResult.Succeeded(
            resultRef = "capability:${target.registrationId}:$runId",
            output = metadata(target).toString(),
        )

    suspend fun executeCapability(
        step: WorkflowStep,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult {
        val target = registration(step.capabilityId) ?: return missingCapability(step)
        if (!target.readyForDispatch) return unavailableCapability(target)
        val action = step.cliAction.ifBlank { "status" }
        if (action.equals("status", ignoreCase = true) || action.equals("inspect", ignoreCase = true)) {
            return capabilityMetadata(target, runId)
        }
        if (target.kind == CapabilityBusKind.PLUGIN2 || target.registrationId.startsWith("plugin2:")) {
            val pluginId = target.metadata["plugin_id"] ?: target.registrationId.removePrefix("plugin2:")
            return executePlugin2(step.copy(pluginId = pluginId, cliAction = action), args, runId)
        }
        val routed = route(target, action, args)
            ?: return AgentTaskExecutionResult.Failed("CAPABILITY_TARGET_MISMATCH", "步骤参数与目标能力不一致")
        val cliHandler = cliRegistry.resolve(target.namespace)
        if (cliHandler != null && cliHandler.commands().any { it.action.equals(action, ignoreCase = true) }) {
            return invokeDeterministicCli(cliHandler, step.copy(cliNamespace = target.namespace, cliAction = action), routed, runId)
        }
        return executeRegisteredCapability(target, step, action, routed, runId)
    }

    private suspend fun executeRegisteredCapability(
        target: UnifiedCapabilityRegistration,
        step: WorkflowStep,
        action: String,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult {
        if (target.kind == CapabilityBusKind.GENERIC_CONNECTOR) {
            return executeGenericConnector(target, action, args, runId)
        }
        val hosts = openHost(target)
        if (hosts == null) {
            return AgentTaskExecutionResult.Failed(
                "UNSUPPORTED_CAPABILITY_EXECUTION",
                "能力 ${target.displayName} 未提供可执行宿主绑定，无法执行动作：$action",
            )
        }
        return try {
            val (resolvedToolName, content) = hosts.invokeHost(
                "det-cap-$runId-${step.id}", step.capabilityId, action, args,
            ) ?: return AgentTaskExecutionResult.Failed(
                "UNSUPPORTED_CAPABILITY_EXECUTION",
                "能力 ${target.displayName} 不支持确定性动作：$action",
            )
            val parsed = runCatching { JSONObject(content) }.getOrNull()
            if (parsed?.optBoolean("ok", true) == false) {
                AgentTaskExecutionResult.Failed(
                    code = parsed.optString("code").ifBlank { "CAPABILITY_EXECUTION_FAILED" },
                    message = parsed.optString("message")
                        .ifBlank { parsed.optString("error") }
                        .ifBlank { content.take(240) },
                )
            } else {
                AgentTaskExecutionResult.Succeeded(
                    resultRef = "capability:${target.registrationId}:$resolvedToolName:$runId",
                    output = content,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            err.rethrowAutomationSignal()
            AgentTaskExecutionResult.Failed(
                code = "CAPABILITY_EXECUTION_FAILED",
                message = err.message ?: err.javaClass.simpleName,
            )
        } finally {
            hosts.close()
        }
    }

    private suspend fun executeGenericConnector(
        target: UnifiedCapabilityRegistration,
        action: String,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult = try {
        val payload = JSONObject(args.toString())
        target.metadata["protocol"]?.takeIf(String::isNotBlank)?.let { proto ->
            if (!payload.has("protocol")) payload.put("protocol", proto)
        }
        if (!payload.has("capability") && action.isNotBlank()) {
            payload.put("capability", action)
        }
        val response = genericConnectorInvoker(payload)
        if (response.optBoolean("ok", true)) {
            AgentTaskExecutionResult.Succeeded(
                resultRef = "capability:${target.registrationId}:$action:$runId",
                output = response.toString(),
            )
        } else {
            AgentTaskExecutionResult.Failed(
                code = response.optString("code").ifBlank { "CONNECTOR_EXECUTION_FAILED" },
                message = response.optString("message").ifBlank { response.optString("error").ifBlank { response.toString() } },
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Exception) {
        err.rethrowAutomationSignal()
        AgentTaskExecutionResult.Failed(
            code = "CONNECTOR_EXECUTION_FAILED",
            message = err.message ?: err.javaClass.simpleName,
        )
    }

    suspend fun executePlugin2(
        step: WorkflowStep,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult = try {
        val out = pluginInvoker(step.pluginId, step.cliAction, args, runId)
        AgentTaskExecutionResult.Succeeded(
            resultRef = "plugin2:${step.pluginId}:${step.cliAction}:$runId",
            output = out.optString("text").ifBlank { out.toString() },
        )
    } catch (err: Exception) {
        err.rethrowAutomationSignal()
        val code = pluginDenial(err) ?: "PLUGIN2_STEP_FAILED"
        AgentTaskExecutionResult.Failed(code = code, message = err.message ?: code)
    }
}

fun Exception.rethrowAutomationSignal() {
    if (this is CancellationException || this is io.github.zhh_lgtm.nexo.run.RunStopSignal ||
        this is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
    ) throw this
}
