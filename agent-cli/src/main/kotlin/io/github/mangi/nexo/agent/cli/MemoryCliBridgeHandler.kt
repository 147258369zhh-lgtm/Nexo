package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryGraphSnapshot
import org.json.JSONArray
import org.json.JSONObject

data class MemoryAppendInput(
    val text: String,
    val topic: String,
    val domain: String,
    val tags: List<String>,
    val layer: String,
    val scope: AgentMemoryScope = AgentMemoryScope.task("cli_notes"),
)

class MemoryCliBridgeHandler(
    private val reader: (query: String, maxChars: Int) -> JSONObject = { _, _ -> error("Memory context unavailable") },
    private val appender: suspend (MemoryAppendInput) -> JSONObject = { error("Memory context unavailable") },
    private val loadGraph: suspend (includeArchived: Boolean) -> MemoryGraphSnapshot = { error("Memory context unavailable") },
) : CliBridgeHandler {
    override val namespace: String = "memory"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("memory", "search", "Search local Nexo memory read-only", EffectClass.READ),
        CliBridgeCommand("memory", "append", "Append a structured entry to Nexo memory", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("memory", "graph", "Query Nexo 3-layer memory knowledge graph", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "search" -> handleSearch(request)
        "append" -> handleAppend(request)
        "graph" -> handleGraph(request)
        else -> CliBridgeResponse.error(
            "UNKNOWN_ACTION",
            "Unsupported memory action: ${request.action}",
            CliBridgeResponse.EXIT_NOT_FOUND,
        )
    }

    private fun handleSearch(request: CliBridgeRequest): CliBridgeResponse {
        val query = request.args["query"] ?: request.positional.joinToString(" ").trim()
        if (query.isBlank()) {
            return CliBridgeResponse.error("MISSING_QUERY", "Usage: nexo memory search <query>")
        }
        val limitLines = request.args["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 40
        val maxChars = (limitLines * 160).coerceIn(512, 16_000)
        return cliResult {
            CliBridgeResponse.ok(reader(query, maxChars).toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("MEMORY_UNAVAILABLE", err.message ?: "Memory repository unavailable")
        }
    }

    private suspend fun handleAppend(request: CliBridgeRequest): CliBridgeResponse {
        val text = (
            request.args["text"]
                ?: request.args["content"]
                ?: request.positional.joinToString(" ").trim().ifBlank { request.args["stdin"].orEmpty() }
            ).trim()
        if (text.isBlank()) {
            return CliBridgeResponse.error(
                "MISSING_TEXT",
                "Usage: nexo memory append <text> [--scope <project:id|conversation:id|global>] [--topic <t>] [--domain <d>] [--tags <a,b>]",
            )
        }
        val rawScope = request.args["scope"]?.trim().orEmpty()
        val resolvedScope = resolveMemoryScope(rawScope, request.sessionKey, request.runId)
            ?: return CliBridgeResponse.error(
                "INVALID_SCOPE",
                "Invalid --scope '$rawScope'. Expected global, project:<id>, conversation:<id>, task:<id>, or meeting:<id>",
            )
        val tags = request.args["tags"]
            ?.split(',', ';')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            ?.distinct()
            ?.take(12)
            .orEmpty()
        val domain = request.args["domain"]?.trim().orEmpty()
        val layer = request.args["layer"]?.trim()?.lowercase()?.takeIf { it in setOf("core", "long_term") } ?: "long_term"
        val topic = request.args["topic"]?.trim()?.take(100)?.ifBlank { null }
            ?: text.lineSequence().firstOrNull()?.trim()?.take(48)?.ifBlank { "CLI 记忆" }
            ?: "CLI 记忆"
        val input = MemoryAppendInput(
            text = text.take(1_200),
            topic = topic,
            domain = domain,
            tags = tags,
            layer = layer,
            scope = resolvedScope,
        )
        return cliResult {
            val payload = appender(input)
            if (payload.optBoolean("ok", true)) {
                CliBridgeResponse.ok(payload.toString())
            } else {
                CliBridgeResponse.error(
                    payload.optString("code").ifBlank { "MEMORY_APPEND_FAILED" },
                    payload.optString("message").ifBlank { "Failed to append memory" },
                )
            }
        }.getOrElse { err ->
            CliBridgeResponse.error("MEMORY_APPEND_FAILED", err.message ?: "Memory append unavailable")
        }
    }

    private suspend fun handleGraph(request: CliBridgeRequest): CliBridgeResponse {
        val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
        val limit = request.args["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 40
        val includeArchived = request.args["include_archived"].equals("true", ignoreCase = true) ||
            request.args["include-archived"].equals("true", ignoreCase = true)
        return cliResult {
            val payload = graphResult(loadGraph(includeArchived), query, limit)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("MEMORY_GRAPH_FAILED", err.message ?: "Memory graph unavailable")
        }
    }

    private fun graphResult(snapshot: MemoryGraphSnapshot, query: String, limit: Int): JSONObject {
        val matchedNodes = if (query.isBlank()) {
            snapshot.nodes.take(limit)
        } else {
            val direct = snapshot.nodes.filter { node ->
                node.label.contains(query, ignoreCase = true) ||
                    node.summary.contains(query, ignoreCase = true) ||
                    node.scope.contains(query, ignoreCase = true) ||
                    node.domain?.wire?.contains(query, ignoreCase = true) == true
            }
            val directIds = direct.mapTo(mutableSetOf()) { it.id }
            val neighborIds = buildSet {
                snapshot.edges.forEach { edge ->
                    if (edge.sourceId in directIds) add(edge.targetId)
                    if (edge.targetId in directIds) add(edge.sourceId)
                }
            }
            val expanded = snapshot.nodes.filter { it.id in directIds || it.id in neighborIds }
            expanded.take(limit)
        }
        val visibleIds = matchedNodes.mapTo(mutableSetOf()) { it.id }
        val visibleEdges = snapshot.edges.filter { it.sourceId in visibleIds && it.targetId in visibleIds }.take(limit * 2)
        val nodesJson = JSONArray().apply {
            matchedNodes.forEach { node ->
                put(
                    JSONObject()
                        .put("id", node.id)
                        .put("label", node.label)
                        .put("kind", node.kind.name.lowercase())
                        .put("scope", node.scope)
                        .put("importance", node.importance)
                        .put("degree", node.degree)
                        .put("summary", node.summary.take(240)),
                )
            }
        }
        val edgesJson = JSONArray().apply {
            visibleEdges.forEach { edge ->
                put(
                    JSONObject()
                        .put("id", edge.id)
                        .put("source", edge.sourceId)
                        .put("target", edge.targetId)
                        .put("relation", edge.relation)
                        .put("weight", edge.weight)
                        .put("active", edge.active),
                )
            }
        }
        return JSONObject()
            .put("query", query)
            .put("node_count", nodesJson.length())
            .put("edge_count", edgesJson.length())
            .put("nodes", nodesJson)
            .put("edges", edgesJson)
    }

    internal companion object {
        private val SCOPE_ID_SANITIZE = Regex("[^A-Za-z0-9_-]+")

        internal fun resolveMemoryScope(
            rawScope: String,
            sessionKey: String?,
            runId: String?,
        ): AgentMemoryScope? {
            if (rawScope.isNotBlank()) {
                val lowered = rawScope.trim().lowercase()
                if (lowered == "global") return AgentMemoryScope.GLOBAL
                val colon = rawScope.indexOf(':')
                if (colon <= 0 || colon >= rawScope.lastIndex) return null
                val type = rawScope.substring(0, colon).trim().lowercase()
                val id = rawScope.substring(colon + 1).trim()
                return AgentMemoryScope.fromPath(type, id)
            }
            val safeSession = sessionKey?.trim()?.replace(SCOPE_ID_SANITIZE, "_")?.trim('_')?.take(128)
            if (!safeSession.isNullOrBlank()) {
                AgentMemoryScope.fromPath("conversation", safeSession)?.let { return it }
            }
            val safeRun = runId?.trim()?.replace(SCOPE_ID_SANITIZE, "_")?.trim('_')?.take(128)
            if (!safeRun.isNullOrBlank()) {
                AgentMemoryScope.fromPath("task", safeRun)?.let { return it }
            }
            return AgentMemoryScope.task("cli_notes")
        }
    }
}
