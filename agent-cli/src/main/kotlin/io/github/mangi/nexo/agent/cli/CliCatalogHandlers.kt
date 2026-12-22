package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactFilter
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleIds
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

class CapabilitiesCliBridgeHandler(
    private val registry: CliBridgeRegistry,
    private val capabilityLister: (String) -> List<JSONObject>,
) : CliBridgeHandler {
    override val namespace: String = "capabilities"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("capabilities", "list", "List available Nexo host tools and CLI commands", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        val query = request.args["query"] ?: request.positional.firstOrNull().orEmpty()
        val tools = cliResult { capabilityLister(query) }.getOrElse {
            return CliBridgeResponse.error("CAPABILITIES_UNAVAILABLE", "Host capability directory unavailable")
        }

        val matchedCli = registry.listCommands()
            .filter { cmd ->
                query.isBlank() ||
                    cmd.fullName.contains(query, ignoreCase = true) ||
                    cmd.summary.contains(query, ignoreCase = true)
            }
        val cliCommands = matchedCli.map { cmd ->
            JSONObject()
                .put("command", "nexo ${cmd.namespace} ${cmd.action}")
                .put("namespace", cmd.namespace)
                .put("action", cmd.action)
                .put("summary", cmd.summary)
                .put("effect_class", cmd.effectClass.name)
        }
        val cliNamespaces = matchedCli.groupBy { it.namespace }.entries.sortedBy { it.key }.map { (ns, cmds) ->
            JSONObject()
                .put("namespace", ns)
                .put("actions", JSONArray(cmds.map { it.action }))
                .put("commands", JSONArray(cmds.map { "nexo ${it.namespace} ${it.action}" }))
        }
        val hostToolsArray = JSONArray(tools)
        val payload = JSONObject()
            .put("query", query)
            .put(
                "usage_hint",
                "Run CLI commands as 'nexo <namespace> <action> [--key value] [args...]' using cli_namespaces/cli_commands. " +
                    "Items in host_agent_tools are in-app Agent tools and CANNOT be invoked as 'nexo <tool_id>' (e.g., do NOT run 'nexo read_file').",
            )
            .put("cli_namespaces", JSONArray(cliNamespaces))
            .put("cli_commands", JSONArray(cliCommands))
            .put("host_agent_tools", hostToolsArray)
            .put("tools", hostToolsArray)
        return CliBridgeResponse.ok(payload.toString())
    }
}

class ArtifactCliBridgeHandler(
    private val bus: ArtifactBus,
    private val refreshVirtualDisplay: (() -> Unit)? = null,
) : CliBridgeHandler {
    override val namespace: String = "artifact"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("artifact", "list", "List registered cross-runtime artifact handles", EffectClass.READ),
        CliBridgeCommand("artifact", "get", "Inspect a single artifact handle by URI", EffectClass.READ),
        CliBridgeCommand("artifact", "route", "Resolve transfer route from a handle to a target runtime", EffectClass.READ),
        CliBridgeCommand("artifact", "register", "Register a workspace or local port handle on the bus", EffectClass.REVERSIBLE_WRITE),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        return when (request.action) {
            "list" -> {
                val kind = request.args["kind"]?.let(ArtifactHandleKind::fromWireValue)
                if (kind == null || kind == ArtifactHandleKind.VIRTUAL_DISPLAY) {
                    cliResult { refreshVirtualDisplay?.invoke() }.getOrElse {
                        return CliBridgeResponse.error("ARTIFACT_REFRESH_FAILED", "Virtual display refresh failed")
                    }
                }
                val limit = request.args["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
                val handles = bus.list(
                    ArtifactFilter(
                        kind = kind,
                        runId = request.args["run_id"],
                        query = request.args["query"] ?: request.positional.firstOrNull(),
                        limit = limit,
                    ),
                )
                val payload = JSONObject()
                    .put("count", handles.size)
                    .put("handles", NexoArtifactBus.listToJson(handles))
                CliBridgeResponse.ok(payload.toString())
            }

            "get" -> {
                val id = request.args["id"] ?: request.positional.firstOrNull().orEmpty()
                val handle = bus.get(id)
                    ?: return CliBridgeResponse.error("HANDLE_NOT_FOUND", "Artifact handle not found: $id", CliBridgeResponse.EXIT_NOT_FOUND)
                CliBridgeResponse.ok(NexoArtifactBus.toJson(handle).toString())
            }

            "route" -> {
                val id = request.args["id"] ?: request.positional.firstOrNull().orEmpty()
                val targetRaw = request.args["target"] ?: request.positional.getOrNull(1)
                val targetKind = ArtifactHandleKind.fromWireValue(targetRaw)
                    ?: return CliBridgeResponse.error("INVALID_TARGET", "Valid --target required (workspace_file|browser_tab|local_port|plugin_page|virtual_display)")
                val route = bus.resolveForTarget(id, targetKind)
                    ?: return CliBridgeResponse.error("ROUTE_NOT_FOUND", "No transfer route from $id to ${targetKind.wireValue}", CliBridgeResponse.EXIT_NOT_FOUND)
                CliBridgeResponse.ok(NexoArtifactBus.routeToJson(route).toString())
            }

            "register" -> {
                val kind = ArtifactHandleKind.fromWireValue(request.args["kind"])
                    ?: ArtifactHandleKind.WORKSPACE_FILE
                val uriOrPath = request.args["path"] ?: request.args["uri"] ?: request.positional.firstOrNull().orEmpty()
                if (uriOrPath.isBlank()) {
                    return CliBridgeResponse.error("MISSING_URI", "Usage: nexo artifact register <uri-or-path> [--kind workspace_file] [--label name]")
                }
                val label = request.args["label"]?.takeIf(String::isNotBlank) ?: uriOrPath.substringAfterLast('/').ifBlank { uriOrPath }
                val rawId = request.args["id"]?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString().take(12)
                val registered = bus.register(
                    ArtifactHandle(
                        id = ArtifactHandleIds.format(kind, rawId),
                        kind = kind,
                        label = label,
                        runId = request.runId,
                        uriOrPath = uriOrPath,
                        hostPath = request.args["host_path"],
                        guestPath = request.args["guest_path"],
                        mimeType = request.args["mime_type"],
                    ),
                )
                CliBridgeResponse.ok(NexoArtifactBus.toJson(registered).toString())
            }

            else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported artifact action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
    }
}

class NotifyCliBridgeHandler(
    private val listNotifications: (suspend (CliBridgeRequest) -> CliBridgeResponse)? = null,
    private val notifier: (title: String, body: String) -> Boolean,
) : CliBridgeHandler {
    override val namespace: String = "notify"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("notify", "send", "Post a local Android notification from CLI", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("notify", "list", "Search recent notification history", dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        if (request.action == "list") {
            return listNotifications?.invoke(request)
                ?: CliBridgeResponse.error("NOTIFICATION_HISTORY_UNAVAILABLE", "Notification history is unavailable")
        }
        val title = request.args["title"] ?: request.positional.getOrNull(0).orEmpty()
        val body = request.args["body"] ?: request.positional.drop(1).joinToString(" ").trim()
        if (title.isBlank()) {
            return CliBridgeResponse.error("MISSING_TITLE", "Usage: nexo notify <title> <body>")
        }
        val delivered = notifier(title, body)
        val payload = JSONObject()
            .put("delivered", delivered)
            .put("title", title)
            .put("body", body)
        if (!delivered) {
            return CliBridgeResponse.error(
                "NOTIFICATION_NOT_DELIVERED", "Local notification was not posted", payloadJson = payload.toString(),
            )
        }
        return CliBridgeResponse.ok(payload.toString())
    }
}

class PluginFallbackCliBridgeHandler : CliBridgeHandler {
    override val namespace: String = "plugin"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("plugin", "reload", "Reload a Nexo plugin runtime", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("plugin", "inspect", "Inspect a plugin page", EffectClass.READ),
        CliBridgeCommand("plugin", "invoke", "Invoke a plugin capability", EffectClass.HIGH_RISK),
        CliBridgeCommand("plugin", "list", "List installed plugins", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse =
        CliBridgeResponse.error(
            errorCode = "PLUGIN_BRIDGE_UNAVAILABLE",
            message = "Plugin CLI bridge handler has not been registered yet",
            exitCode = CliBridgeResponse.EXIT_ERROR,
        )
}
