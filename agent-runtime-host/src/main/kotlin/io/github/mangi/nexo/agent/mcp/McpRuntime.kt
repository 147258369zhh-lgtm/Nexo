package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.capability.RunHostIdentity
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.repository.McpServerStore
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject

/** Each run uses one frozen directory. Recheck the live connection at dispatch. */
class McpRuntime(
    private val connections: McpServerStore<*>,
    private val ask: (Context, JSONObject, Long) -> JSONObject,
) {
    private val clients = connections.clients
    private val operations = connections.operations
    val recovery = McpContinuationRecovery(connections, clients, ask)

    suspend fun configuredHttpUrls(): List<String> = McpRunDirectory.configuredHttpUrls(connections)

    suspend fun load(): McpRunDirectory = McpRunDirectory.load(connections, operations)

    fun bindings(directory: McpRunDirectory): List<RunHostBinding> =
        directory.tools.groupBy { it.server.id }.map { (serverId, rows) ->
            val server = rows.first().server
            val snapshot = McpRunDirectory(rows)
            val descriptors = rows.map { tool ->
                ToolDescriptor(
                    id = tool.modelName,
                    namespace = "mcp",
                    shortDescription = "MCP ${server.name}: ${tool.definition.description.take(160)}",
                    modelDescription = tool.definition.description.ifBlank { "MCP tool ${tool.definition.name}" },
                    inputSchemaRef = "mcp://${server.id}/${tool.definition.name}",
                    effectClass = EffectClass.HIGH_RISK,
                    replayPolicy = ReplayPolicy.REQUIRE_USER,
                    timeoutMs = 120_000,
                    hostKind = HostKind.MCP,
                )
            }
            val schemas = JSONArray().also(snapshot::appendModelTools)
            RunHostBinding(RunHostIdentity.of("mcp", serverId), descriptors, schemas, executor(snapshot), available = { name ->
                snapshot.resolve(name)?.let {
                    kotlinx.coroutines.runBlocking(Dispatchers.IO) { operations.isAvailable(it) }
                } == true
            }, displayName = server.name, recipient = recipient@ { name ->
                val tool = snapshot.resolve(name) ?: return@recipient null
                val recipientServer = tool.server
                JSONArray(listOf(recipientServer.createdAt, recipientServer.url, recipientServer.transportType, recipientServer.protocolMode,
                    recipientServer.authorizationType, recipientServer.stdioCommand, JSONArray(recipientServer.stdioArguments), recipientServer.launchCommand,
                    recipientServer.workingDirectory, recipientServer.executionTarget, recipientServer.linuxBackend,
                    tool.credentialRevision, tool.oauthGrantRevision)).toString()
            })
        }

    fun requestRecovery(context: Context, tool: McpRunTool, call: AgentToolProtocol.ToolCall): McpRequestRecovery =
        McpRecoveryContext(context, tool, call)

    fun executor(
        snapshot: McpRunDirectory,
        available: suspend (McpRunTool) -> Boolean = operations::isAvailable,
    ): McpToolExecutor {
        fun contextOrNull(): Context? = try {
            connections.appContext()
        } catch (_: IllegalStateException) {
            null
        }
        return McpToolExecutor(
            snapshot = snapshot,
            available = available,
            refreshGrant = operations::refreshGrant,
            ensureReady = clients::ensureReady,
            awaitIfPaused = { RuntimeInvocationScope.controller?.awaitIfPaused() },
            recipientCurrent = RuntimeInvocationScope::isEgressRecipientCurrent,
            elicitation = { tool -> contextOrNull()?.let { McpElicitationBridge(it, tool.server, ask)::handle } },
            recovery = { tool, call -> contextOrNull()?.let { requestRecovery(it, tool, call) } },
            clientFactory = { tool, elicitation, recovery ->
                clients.create(tool.server, tool.bearerToken, elicitation, recovery, tool.credential)
            },
        )
    }
}
