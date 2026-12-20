package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.CapabilityRoute
import io.github.mangi.nexo.agent.capability.NexoRunHosts
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.application.api.CapabilityActivation
import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import org.json.JSONObject

/** A single registration owns both the tool lookup and the executors used for this call. */
class BoundCapabilityCall private constructor(
    private val target: UnifiedCapabilityRegistration,
    private val bindings: List<RunHostBinding>,
    private val hosts: NexoRunHosts,
) : AutoCloseable {
    suspend fun execute(
        callId: String,
        capabilityId: String,
        action: String,
        args: JSONObject,
    ): Pair<String, String>? {
        val (name, payload) = resolveCapabilityToolCall(capabilityId, action, args) ?: return null
        val call = AgentToolProtocol.ToolCall(id = callId, name = name, argumentsJson = payload.toString())
        return name to hosts.execute(call).content
    }

    override fun close() = hosts.close()

    private fun resolveCapabilityToolCall(
        capabilityId: String,
        action: String,
        args: JSONObject,
    ): Pair<String, JSONObject>? {
        if (target.kind == CapabilityBusKind.MCP_HTTP || target.kind == CapabilityBusKind.MCP_STDIO) {
            val name = CapabilityRoute.mcpTool(target, bindings, action) ?: return null
            return name to args
        }
        val availableIds = CapabilityRoute.tools(target, bindings).map { it.id }
        val payload = JSONObject(args.toString())
        val normalizedAction = action.trim().lowercase()
        val candidateNames = buildList {
            if (capabilityId in availableIds) add(capabilityId)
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

    companion object {
        fun open(
            target: UnifiedCapabilityRegistration,
            bindings: List<RunHostBinding>,
            create: (CapabilityDirectory, List<RunHostBinding>) -> NexoRunHosts,
        ): BoundCapabilityCall? {
            if (bindings.isEmpty()) return null
            val hosts = try {
                create(EMPTY_CAPABILITY_DIRECTORY, bindings)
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
            return BoundCapabilityCall(target, bindings, hosts)
        }

        private val EMPTY_CAPABILITY_DIRECTORY = object : CapabilityDirectory {
            override fun list(query: String): List<CapabilitySummary> = emptyList()
            override fun describe(toolId: String): ToolDescriptor? = null
            override fun activate(toolId: String, expiresAt: Long): CapabilityActivation =
                error("No native capabilities in deterministic host dispatch")
        }
    }
}
