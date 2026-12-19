package io.github.mangi.nexo.agent.cli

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
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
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
        if (registry.resolve("mail") == null) registry.register(MailCliBridgeHandler(context = app))
        if (registry.resolve("drive") == null) registry.register(DriveCliBridgeHandler(context = app))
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

internal class MailCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "mail"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("mail", "accounts", "List configured Nexo mail accounts", EffectClass.READ),
        CliBridgeCommand(
            namespace = "mail",
            action = "inbox",
            summary = "Inspect inbox status for a configured Nexo mail account (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "accounts", "list" -> dispatch(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS, JSONObject(), "MAIL_ACCOUNTS_FAILED")

        "inbox" -> {
            val accountId = (request.args["account_id"] ?: request.args["account"] ?: request.positional.firstOrNull().orEmpty()).trim()
            val args = JSONObject()
            if (accountId.isNotBlank()) args.put("account_id", accountId)
            dispatch(MailCapabilityBusAdapter.TOOL_CHECK_INBOX, args, "MAIL_INBOX_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported mail action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse = cliResult {
        val payload = runner?.invoke(toolName, args) ?: withContext(Dispatchers.IO) {
            val ctx = requireNotNull(context) { "Mail context unavailable" }
            val binding = MailCapabilityBusAdapter.binding(ctx, appSecretCustodian(ctx), RuntimeInvocationScope::isEgressRecipientCurrent)
            try {
                val res = binding.executor.execute(
                    AgentToolProtocol.ToolCall("cli-mail-${UUID.randomUUID().toString().take(10)}", toolName, args.toString()),
                )
                CliDeviceResponse.parseJsonOrWrap(res.content)
            } finally {
                binding.executor.close()
            }
        }
        CliDeviceResponse.toCliResponse(payload, errorCode)
    }.getOrElse {
        CliBridgeResponse.error(errorCode, "Mail operation failed")
    }
}

internal class DriveCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "drive"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("drive", "status", "Inspect configured 115 / 123 cloud drive connection status", EffectClass.READ),
        CliBridgeCommand("drive", "list", "List files and folders in a configured 115 / 123 cloud drive", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "status" -> {
            val provider = (request.args["provider"] ?: request.positional.firstOrNull().orEmpty()).trim()
            val args = JSONObject()
            if (provider.isNotBlank()) args.put("provider", provider)
            dispatch(CloudDriveCapabilityBusAdapter.TOOL_STATUS, args, "DRIVE_STATUS_FAILED")
        }

        "list" -> {
            val provider = (request.args["provider"] ?: request.positional.getOrNull(0).orEmpty()).trim()
            val folderId = (request.args["folder_id"] ?: request.args["folder-id"] ?: request.positional.getOrNull(1).orEmpty()).trim()
            val args = JSONObject()
            if (provider.isNotBlank()) args.put("provider", provider)
            if (folderId.isNotBlank()) args.put("folder_id", folderId)
            request.args["limit"]?.toIntOrNull()?.let { args.put("limit", it.coerceIn(1, 200)) }
            dispatch(CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, args, "DRIVE_LIST_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported drive action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse = cliResult {
        val payload = runner?.invoke(toolName, args) ?: withContext(Dispatchers.IO) {
            val ctx = requireNotNull(context) { "Cloud drive context unavailable" }
            val binding = CloudDriveCapabilityBusAdapter.binding(appSecretCustodian(ctx), RuntimeInvocationScope::isEgressRecipientCurrent)
            try {
                val res = binding.executor.execute(
                    AgentToolProtocol.ToolCall("cli-drive-${UUID.randomUUID().toString().take(10)}", toolName, args.toString()),
                )
                CliDeviceResponse.parseJsonOrWrap(res.content)
            } finally {
                binding.executor.close()
            }
        }
        CliDeviceResponse.toCliResponse(payload, errorCode)
    }.getOrElse {
        CliBridgeResponse.error(errorCode, "Cloud drive operation failed")
    }
}
