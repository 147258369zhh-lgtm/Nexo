package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.mangi.nexo.agent.capability.ApiConnectorService
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.CapabilityRoute
import io.github.mangi.nexo.agent.capability.NexoRunHosts
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry
import io.github.mangi.nexo.agent.capability.appSecretCustodian
import io.github.mangi.nexo.agent.cli.NexoCliBridgeRegistryImpl
import io.github.mangi.nexo.agent.connector.CloudDriveRunSnapshot
import io.github.mangi.nexo.agent.connector.connectorTool
import io.github.mangi.nexo.agent.connector.MailRunSnapshot
import io.github.mangi.nexo.agent.mcp.mcpRuntime
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2InvocationDenied
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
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
            failure.rethrowAutomationSignal()
            android.util.Log.w("TaskApproval", "Approval notification unavailable: ${failure.javaClass.simpleName}")
        }
    },
    protectedPackagesProvider: suspend () -> Set<String> = { AgentPermissionPolicy.protectedPackages() },
    runHostBindingsProvider: (suspend (UnifiedCapabilityRegistration) -> List<RunHostBinding>)? = null,
    genericConnectorInvoker: (suspend (JSONObject) -> JSONObject)? = null,
    clock: () -> Long = System::currentTimeMillis,
): DeterministicStepExecutor {
    val app = context.applicationContext ?: context
    val actions = DeterministicCapabilityActions<BoundCapabilityCall>(
        cliRegistry = cliRegistry,
        registration = { id -> CapabilityRoute.resolve(capabilityRegistrationsProvider(), id) },
        metadata = UnifiedCapabilityBusRegistry.Companion::toJson,
        route = CapabilityRoute::arguments,
        pluginInvoker = pluginInvoker,
        pluginDenial = { (it as? Plugin2InvocationDenied)?.code },
        genericConnectorInvoker = genericConnectorInvoker ?: { payload ->
            connectorTool(app.applicationContext ?: app).execute(payload)
        },
        openHost = { target ->
            val bindings = runHostBindingsProvider?.invoke(target) ?: loadRunHostBindings(app, target)
            BoundCapabilityCall.open(target, bindings) { native, tools -> NexoRunHosts(native, tools) }
        },
        invokeHost = BoundCapabilityCall::execute,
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
        executeCapability = capabilityInvoker ?: actions::executeCapability,
        executePlugin2 = actions::executePlugin2,
        clock = clock,
    )
}

private suspend fun loadRunHostBindings(
    context: Context,
    target: UnifiedCapabilityRegistration,
): List<RunHostBinding> {
    val app = context.applicationContext ?: context
    return when (target.kind) {
        CapabilityBusKind.MAIL -> appSecretCustodian(app).let { custodian ->
            MailRunSnapshot.load(custodian).bindings(app, custodian, RuntimeInvocationScope::isEgressRecipientCurrent)
        }
        CapabilityBusKind.CLOUD_DRIVE -> appSecretCustodian(app).let { custodian ->
            CloudDriveRunSnapshot.load(custodian).bindings(custodian, RuntimeInvocationScope::isEgressRecipientCurrent)
        }
        CapabilityBusKind.OPENAPI -> ApiConnectorService(app).let { service ->
            ApiConnectorSnapshot.load(service).bindings(service)
        }
        CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO -> mcpRuntime.bindings(mcpRuntime.load())
        else -> emptyList()
    }
}
