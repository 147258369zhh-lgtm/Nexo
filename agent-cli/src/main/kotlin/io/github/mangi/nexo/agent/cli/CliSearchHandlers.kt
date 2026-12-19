package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONObject

class WebCliBridgeHandler(
    private val runner: suspend (toolName: String, args: JSONObject) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "web"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("web", "search", "Search the public web via Nexo's configured search backend", EffectClass.READ),
        CliBridgeCommand("web", "fetch", "Fetch and extract readable content from a public URL", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        return when (request.action) {
            "search" -> {
                val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
                if (query.isBlank()) {
                    return CliBridgeResponse.error("MISSING_QUERY", "Usage: nexo web search <query> [--limit N]")
                }
                val limit = (request.args["limit"] ?: request.args["max_results"])?.toIntOrNull()?.coerceIn(1, 20) ?: 5
                val args = JSONObject().put("query", query).put("max_results", limit)
                dispatch("web_search", args, "WEB_SEARCH_FAILED")
            }

            "fetch" -> {
                val url = (request.args["url"] ?: request.positional.firstOrNull().orEmpty()).trim()
                if (url.isBlank()) {
                    return CliBridgeResponse.error("MISSING_URL", "Usage: nexo web fetch <url> [--max-chars N]")
                }
                val args = JSONObject().put("url", url)
                (request.args["max_chars"] ?: request.args["max-chars"])?.toIntOrNull()?.let {
                    args.put("max_chars", it.coerceIn(500, 50_000))
                }
                dispatch("fetch_url", args, "WEB_FETCH_FAILED")
            }

            else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported web action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse =
        cliToolResult(errorCode) { runner(toolName, args) }
}

class KnowledgeCliBridgeHandler(
    private val runner: suspend (toolName: String, args: JSONObject) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "knowledge"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("knowledge", "search", "Search Nexo's local knowledge base documents", EffectClass.READ),
        CliBridgeCommand("knowledge", "read", "Read chunks of a knowledge base document by ID", EffectClass.READ),
        CliBridgeCommand("knowledge", "tables", "List structured micro-tables in Nexo's knowledge base", EffectClass.READ),
        CliBridgeCommand("knowledge", "query", "Query rows in a Nexo knowledge base micro-table", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        return when (request.action) {
            "search" -> {
                val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
                if (query.isBlank()) {
                    return CliBridgeResponse.error("MISSING_QUERY", "Usage: nexo knowledge search <query> [--limit N]")
                }
                val args = JSONObject()
                    .put("query", query)
                    .put("limit", request.args["limit"]?.toIntOrNull()?.coerceIn(1, 15) ?: 6)
                dispatch("knowledge_search", args, "KNOWLEDGE_SEARCH_FAILED")
            }

            "read" -> {
                val docId = (request.args["document_id"] ?: request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
                if (docId.isBlank()) {
                    return CliBridgeResponse.error("MISSING_DOCUMENT_ID", "Usage: nexo knowledge read <document_id> [--start-chunk N] [--chunk-count N]")
                }
                val startChunk = (request.args["start_chunk"] ?: request.args["start-chunk"])?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val chunkCount = (request.args["chunk_count"] ?: request.args["chunk-count"])?.toIntOrNull()?.coerceIn(1, 10) ?: 4
                val args = JSONObject()
                    .put("document_id", docId)
                    .put("start_chunk", startChunk)
                    .put("chunk_count", chunkCount)
                dispatch("knowledge_read_section", args, "KNOWLEDGE_READ_FAILED")
            }

            "tables", "list" -> dispatch("knowledge_table_query", JSONObject(), "KNOWLEDGE_TABLE_FAILED")

            "query" -> {
                val table = (request.args["table"] ?: request.positional.getOrNull(0).orEmpty()).trim()
                val query = (request.args["query"] ?: request.positional.drop(1).joinToString(" ")).trim()
                val args = JSONObject()
                    .put("table", table)
                    .put("query", query)
                    .put("limit", request.args["limit"]?.toIntOrNull()?.coerceIn(1, 80) ?: 25)
                dispatch("knowledge_table_query", args, "KNOWLEDGE_QUERY_FAILED")
            }

            else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported knowledge action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse =
        cliToolResult(errorCode) { runner(toolName, args) }
}

internal inline fun cliToolResult(errorCode: String, execute: () -> JSONObject): CliBridgeResponse =
    cliResult { execute() }.fold(
        onSuccess = { payload ->
            if (payload.opt("ok") == true) {
                CliBridgeResponse.ok(payload.toString())
            } else {
                CliBridgeResponse.error(
                    errorCode = payload.optString("code").ifBlank { errorCode },
                    message = payload.optString("message").ifBlank { "Operation failed" },
                    payloadJson = payload.toString(),
                )
            }
        },
        onFailure = { CliBridgeResponse.error(errorCode, "Operation failed") },
    )
