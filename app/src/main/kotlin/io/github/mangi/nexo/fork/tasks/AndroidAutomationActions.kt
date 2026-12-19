package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.capability.appSecretCustodian
import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.CapabilityRoute
import io.github.mangi.nexo.agent.capability.NexoRunHosts
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry
import io.github.mangi.nexo.agent.cli.NexoCliBridgeRegistryImpl
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.CloudDriveRunSnapshot
import io.github.mangi.nexo.agent.connector.ConnectorTool
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailRunSnapshot
import io.github.mangi.nexo.agent.mcp.mcpRuntime
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2InvocationDenied
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.zhh_lgtm.nexo.application.api.CapabilityActivation
import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Compose platform effects with the deterministic executor and its durable approval store. */
internal fun DeterministicStepExecutor(
    context: Context,
    cliRegistry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
    permissionModeProvider: suspend () -> AgentPermissionMode = { AgentPermissionPolicy.effectiveMode() },
    capabilityRegistrationsProvider: suspend () -> List<UnifiedCapabilityRegistration> = {
        io.github.mangi.nexo.agent.capability.appCapabilityBus(context.applicationContext).registrationsSuspend()
    },
    capabilityInvoker: (suspend (WorkflowStep, JSONObject, String) -> AgentTaskExecutionResult)? = null,
    pluginInvoker: suspend (String, String, JSONObject, String) -> JSONObject = { pluginId, action, args, runId ->
        Plugin2RuntimeManager.get(context.applicationContext)
            .invocationBus
            .invokeScheduledAction(
                pluginId = pluginId,
                handlerOrTool = action,
                args = args,
                taskRunId = runId,
            )
    },
    notifyInvoker: suspend (String, String, String) -> Unit = { runId, title, text ->
        AutomationNotifications.show(context.applicationContext, runId, title, text)
    },
    pendingApprovalEnqueuer: suspend (PendingApprovalItem) -> Unit = { item ->
        val app = context.applicationContext ?: context
        PendingApprovalInboxRepository(app).enqueue(item)
        try {
            PendingApprovalNotifier.notifyPending(app, item)
        } catch (failure: Exception) {
            failure.rethrowControlSignal()
            android.util.Log.w("TaskApproval", "Approval notification unavailable: ${failure.javaClass.simpleName}")
        }
    },
    protectedPackagesProvider: suspend () -> Set<String> = { AgentPermissionPolicy.protectedPackages() },
    runHostBindingsProvider: (suspend (UnifiedCapabilityRegistration) -> List<RunHostBinding>)? = null,
    genericConnectorInvoker: (suspend (JSONObject) -> JSONObject)? = null,
    clock: () -> Long = System::currentTimeMillis,
): DeterministicStepExecutor {
    val app = context.applicationContext ?: context
    val actions = AndroidAutomationActions(
        app, cliRegistry, capabilityRegistrationsProvider, capabilityInvoker, pluginInvoker,
        runHostBindingsProvider, genericConnectorInvoker,
    )
    return DeterministicStepExecutor(
        cliRegistry = cliRegistry,
        permissionModeProvider = permissionModeProvider,
        protectedPackagesProvider = { AgentPermissionPolicy.loadProtectedPackages(protectedPackagesProvider) },
        protectedPackagesUnavailable = AgentPermissionPolicy.protectedPackagesUnavailable,
        approvals = AutomationApprovalStore(app, clock),
        pendingApprovalEnqueuer = pendingApprovalEnqueuer,
        notifyInvoker = notifyInvoker,
        capabilityMetadata = actions::capabilityMetadata,
        executeCapability = actions::executeCapability,
        executePlugin2 = actions::executePlugin2,
        clock = clock,
    )
}

private class AndroidAutomationActions(
    private val context: Context,
    private val cliRegistry: CliBridgeRegistry,
    private val capabilityRegistrationsProvider: suspend () -> List<UnifiedCapabilityRegistration>,
    private val capabilityInvoker: (suspend (WorkflowStep, JSONObject, String) -> AgentTaskExecutionResult)?,
    private val pluginInvoker: suspend (String, String, JSONObject, String) -> JSONObject,
    private val runHostBindingsProvider: (suspend (UnifiedCapabilityRegistration) -> List<RunHostBinding>)?,
    private val genericConnectorInvoker: (suspend (JSONObject) -> JSONObject)?,
) {
    private suspend fun registration(step: WorkflowStep) =
        CapabilityRoute.resolve(capabilityRegistrationsProvider(), step.capabilityId)

    private fun missingCapability(step: WorkflowStep) = AgentTaskExecutionResult.Failed(
        "CAPABILITY_NOT_FOUND",
        "统一能力总线未找到能力：${step.capabilityId}",
    )

    private fun unavailableCapability(target: UnifiedCapabilityRegistration) = AgentTaskExecutionResult.Failed(
        "CAPABILITY_NOT_READY",
        "能力 ${target.displayName} 当前不可用（状态：${target.healthStatus}）",
    )

    suspend fun capabilityMetadata(step: WorkflowStep, runId: String): AgentTaskExecutionResult {
        val target = registration(step) ?: return missingCapability(step)
        return if (target.readyForDispatch) capabilityMetadata(target, runId) else unavailableCapability(target)
    }

    private fun capabilityMetadata(target: UnifiedCapabilityRegistration, runId: String) =
        AgentTaskExecutionResult.Succeeded(
            resultRef = "capability:${target.registrationId}:$runId",
            output = UnifiedCapabilityBusRegistry.toJson(target).toString(),
        )

    suspend fun executeCapability(
        step: WorkflowStep,
        args: JSONObject,
        runId: String,
    ): AgentTaskExecutionResult {
        capabilityInvoker?.let { return it(step, args, runId) }
        val target = registration(step) ?: return missingCapability(step)
        if (!target.readyForDispatch) return unavailableCapability(target)
        val action = step.cliAction.ifBlank { "status" }
        if (action.equals("status", ignoreCase = true) || action.equals("inspect", ignoreCase = true)) {
            return capabilityMetadata(target, runId)
        }
        if (target.kind == CapabilityBusKind.PLUGIN2 || target.registrationId.startsWith("plugin2:")) {
            val pluginId = target.metadata["plugin_id"] ?: target.registrationId.removePrefix("plugin2:")
            return executePlugin2(step.copy(pluginId = pluginId, cliAction = action), args, runId)
        }
        val routed = CapabilityRoute.arguments(target, action, args)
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
        val bindings = loadRunHostBindings(target)
        if (bindings.isEmpty()) {
            return AgentTaskExecutionResult.Failed(
                "UNSUPPORTED_CAPABILITY_EXECUTION",
                "能力 ${target.displayName} 未提供可执行宿主绑定，无法执行动作：$action",
            )
        }
        val hosts = try {
            NexoRunHosts(native = EMPTY_CAPABILITY_DIRECTORY, bindings = bindings)
        } catch (failure: Throwable) {
            bindings.map { it.executor }.distinct().forEach { executor ->
                try {
                    executor.close()
                } catch (closing: Throwable) {
                    failure.addSuppressed(closing)
                }
            }
            throw failure
        }
        return try {
            val (resolvedToolName, payloadArgs) = resolveCapabilityToolCall(target, step, action, args, bindings)
                ?: return AgentTaskExecutionResult.Failed(
                    "UNSUPPORTED_CAPABILITY_EXECUTION",
                    "能力 ${target.displayName} 不支持确定性动作：$action",
                )
            val call = AgentToolProtocol.ToolCall(
                id = "det-cap-$runId-${step.id}",
                name = resolvedToolName,
                argumentsJson = payloadArgs.toString(),
            )
            val result = hosts.execute(call)
            val parsed = runCatching { JSONObject(result.content) }.getOrNull()
            if (parsed?.optBoolean("ok", true) == false) {
                AgentTaskExecutionResult.Failed(
                    code = parsed.optString("code").ifBlank { "CAPABILITY_EXECUTION_FAILED" },
                    message = parsed.optString("message")
                        .ifBlank { parsed.optString("error") }
                        .ifBlank { result.content.take(240) },
                )
            } else {
                AgentTaskExecutionResult.Succeeded(
                    resultRef = "capability:${target.registrationId}:$resolvedToolName:$runId",
                    output = result.content,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            err.rethrowControlSignal()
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
        val response = genericConnectorInvoker?.invoke(payload)
            ?: ConnectorTool.execute(context.applicationContext ?: context, payload)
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
        err.rethrowControlSignal()
        AgentTaskExecutionResult.Failed(
            code = "CONNECTOR_EXECUTION_FAILED",
            message = err.message ?: err.javaClass.simpleName,
        )
    }

    private suspend fun loadRunHostBindings(target: UnifiedCapabilityRegistration): List<RunHostBinding> {
        runHostBindingsProvider?.let { return it(target) }
        val app = context.applicationContext ?: context
        return when (target.kind) {
            CapabilityBusKind.MAIL -> appSecretCustodian(app).let { custodian ->
                MailRunSnapshot.load(custodian).bindings(app, custodian, RuntimeInvocationScope::isEgressRecipientCurrent)
            }
            CapabilityBusKind.CLOUD_DRIVE -> appSecretCustodian(app).let { custodian ->
                CloudDriveRunSnapshot.load(custodian).bindings(custodian, RuntimeInvocationScope::isEgressRecipientCurrent)
            }
            CapabilityBusKind.OPENAPI -> ApiConnectorSnapshot.load(app).bindings(app)
            CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO -> mcpRuntime.bindings(mcpRuntime.load())
            else -> emptyList()
        }
    }

    private fun resolveCapabilityToolCall(
        target: UnifiedCapabilityRegistration,
        step: WorkflowStep,
        action: String,
        args: JSONObject,
        bindings: List<RunHostBinding>,
    ): Pair<String, JSONObject>? {
        if (target.kind == CapabilityBusKind.MCP_HTTP || target.kind == CapabilityBusKind.MCP_STDIO) {
            val name = CapabilityRoute.mcpTool(target, bindings, action) ?: return null
            return name to args
        }
        val availableIds = CapabilityRoute.tools(target, bindings).map { it.id }
        val payload = JSONObject(args.toString())
        val normalizedAction = action.trim().lowercase()
        val candidateNames = buildList {
            if (step.capabilityId in availableIds) add(step.capabilityId)
            if (action.isNotBlank()) add(action.trim())
            when (target.kind) {
                CapabilityBusKind.MAIL -> {
                    when (normalizedAction) {
                        "list_accounts", "list", "accounts" -> add(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS)
                        "check_inbox", "check", "inbox" -> add(MailCapabilityBusAdapter.TOOL_CHECK_INBOX)
                        "send", "send_mail", "send_email" -> add(MailCapabilityBusAdapter.TOOL_SEND)
                    }
                }
                CapabilityBusKind.CLOUD_DRIVE -> {
                    when (normalizedAction) {
                        "status", "info" -> add(CloudDriveCapabilityBusAdapter.TOOL_STATUS)
                        "list_folder", "list", "files" -> add(CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER)
                    }
                }
                CapabilityBusKind.OPENAPI -> {
                    val connectorId = target.metadata["connector_id"]
                        ?: target.registrationId.removePrefix("openapi:")
                    if (connectorId.isNotBlank() && action.isNotBlank()) {
                        add(ApiConnectorSnapshot.modelToolName(connectorId, action))
                    }
                }
                else -> Unit
            }
        }
        val matched = candidateNames.firstOrNull { candidate ->
            availableIds.any { it.equals(candidate, ignoreCase = true) }
        }?.let { candidate ->
            availableIds.first { it.equals(candidate, ignoreCase = true) }
        } ?: return null
        return matched to payload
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
        err.rethrowControlSignal()
        val code = (err as? Plugin2InvocationDenied)?.code ?: "PLUGIN2_STEP_FAILED"
        AgentTaskExecutionResult.Failed(code = code, message = err.message ?: code)
    }

    companion object {
        private val EMPTY_CAPABILITY_DIRECTORY = object : CapabilityDirectory {
            override fun list(query: String): List<CapabilitySummary> = emptyList()
            override fun describe(toolId: String): ToolDescriptor? = null
            override fun activate(toolId: String, expiresAt: Long): CapabilityActivation =
                error("No native capabilities in deterministic host dispatch")
        }
    }
}

private fun Exception.rethrowControlSignal() {
    if (this is CancellationException || this is io.github.zhh_lgtm.nexo.run.RunStopSignal ||
        this is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
    ) throw this
}
