package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.capability.appSecretCustodian
import android.content.Context
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseTools
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.tool.AgentStructuredDeviceTools
import io.github.mangi.nexo.agent.web.AgentWebTools
import io.github.mangi.nexo.agent.web.WebHttpTransport
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.agent.workflow.WorkflowToolExecutor
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.WebToolsSettingsRepository
import io.github.mangi.nexo.fork.tasks.AgentAutomationTools
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Registers expanded Nexo CLI namespaces covering web, notes, calendar, knowledge base,
 * app control, workflow state, automation, personal context (RL4 tracked), mail, and cloud drive.
 * All commands pass through [NexoCliBridgeServer]'s unified PolicyEngine before invocation.
 */
internal object NexoCliExpandedHandlers {
    fun registerAll(
        context: Context,
        registry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
    ) {
        val app = context.applicationContext
        if (registry.resolve("web") == null) {
            registry.register(WebCliBridgeHandler { tool, args -> executeWeb(app, tool, args) })
        }
        val device: suspend (String, JSONObject, String?) -> JSONObject = { tool, args, runId ->
            CliStructuredDeviceHost.execute(app, tool, args, runId)
        }
        if (registry.resolve("note") == null) registry.register(NoteCliBridgeHandler(execute = device))
        if (registry.resolve("calendar") == null) registry.register(CalendarCliBridgeHandler(execute = device))
        if (registry.resolve("knowledge") == null) {
            registry.register(KnowledgeCliBridgeHandler { tool, args ->
                withContext(Dispatchers.IO) { JSONObject(KnowledgeBaseTools.execute(app, tool, args)) }
            })
        }
        if (registry.resolve("control") == null) {
            registry.register(ControlCliBridgeHandler { args ->
                withContext(Dispatchers.IO) { CliDeviceResponse.parseJsonOrWrap(NexoAppControlRegistry.tool.execute(app, args)) }
            })
        }
        if (registry.resolve("workflow") == null) {
            registry.register(
                WorkflowCliBridgeHandler(
                    runner = { scope, tool, args ->
                        withContext(Dispatchers.IO) { WorkflowToolExecutor.execute(app, scope, tool, args) }
                    },
                    notepadRevision = { scope ->
                        withContext(Dispatchers.IO) {
                            GoalPlanNotepadStore.get(app).executionSnapshot(scope).notepadRevision?.revision ?: 0L
                        }
                    },
                ),
            )
        }
        if (registry.resolve("automation") == null) {
            registry.register(AutomationCliBridgeHandler { args ->
                withContext(Dispatchers.IO) { CliDeviceResponse.parseJsonOrWrap(AgentAutomationTools.execute(app, args, writesAllowed = true)) }
            })
        }
        if (registry.resolve("personal") == null) registry.register(PersonalCliBridgeHandler(execute = device))
        if (registry.resolve("mail") == null) {
            registry.register(MailCliBridgeHandler(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS, MailCapabilityBusAdapter.TOOL_CHECK_INBOX) { tool, args ->
                executeConnector("mail", tool, args) {
                    MailCapabilityBusAdapter.binding(app, appSecretCustodian(app), RuntimeInvocationScope::isEgressRecipientCurrent)
                }
            })
        }
        if (registry.resolve("drive") == null) {
            registry.register(DriveCliBridgeHandler(CloudDriveCapabilityBusAdapter.TOOL_STATUS, CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER) { tool, args ->
                executeConnector("drive", tool, args) {
                    CloudDriveCapabilityBusAdapter.binding(appSecretCustodian(app), RuntimeInvocationScope::isEgressRecipientCurrent)
                }
            })
        }
    }

    private suspend fun executeConnector(
        namespace: String,
        toolName: String,
        args: JSONObject,
        bind: () -> RunHostBinding,
    ): JSONObject = withContext(Dispatchers.IO) {
        val executor = bind().executor
        try {
            val id = "cli-$namespace-${UUID.randomUUID().toString().take(10)}"
            val result = executor.execute(AgentToolProtocol.ToolCall(id, toolName, args.toString()))
            CliDeviceResponse.parseJsonOrWrap(result.content)
        } finally {
            executor.close()
        }
    }

    private suspend fun executeWeb(ctx: Context, toolName: String, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val webTools = AgentWebTools(
            transport = WebHttpTransport(AgentHttpClient.client),
            localNetworkAccess = { LocalNetworkPermission.accessState(ctx).name.lowercase(Locale.ROOT) },
            runtimeConfig = { WebToolsSettingsRepository.resolveRuntimeConfig(ctx) },
        )
        webTools.use {
            JSONObject(it.execute(toolName, args))
        }
    }
}

/** Shared helper that executes a structured device/phone/personal tool on the host IO pool. */
internal object CliStructuredDeviceHost {
    suspend fun execute(
        context: Context,
        toolName: String,
        args: JSONObject,
        runId: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val result = BoundedRootCommandExecutor(AndroidAgentLogger).use { root ->
            AgentStructuredDeviceTools(
                context = app,
                logger = AndroidAgentLogger,
                root = root,
                runIdProvider = { runId?.trim()?.takeIf(String::isNotEmpty) ?: "cli" },
            ).execute(toolName, args)
        } ?: return@withContext JSONObject()
                .put("ok", false)
                .put("code", "UNSUPPORTED_TOOL")
                .put("message", "Device tool unavailable: $toolName")
        CliDeviceResponse.parseJsonOrWrap(result.content)
    }
}
