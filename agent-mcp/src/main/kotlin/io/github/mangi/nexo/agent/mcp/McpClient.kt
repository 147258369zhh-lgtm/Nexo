package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpToolDefinition
import org.json.JSONObject
import org.json.JSONArray

interface McpClient : AutoCloseable {
    val protocolVersion: String?
    fun discoverTools(): McpHttpClient.Discovery
    fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject
    /** Only a previously returned opaque MRTR state may reach this entry; no original-call replay. */
    fun resumeRequest(method: String, params: JSONObject): JSONObject = error("MCP_CONTINUATION_UNSUPPORTED")
    fun discoverCatalog(): McpHttpClient.Catalog
    fun readResource(uri: String): String
    fun readResourceContents(uri: String): JSONArray = error("MCP_RESOURCE_READ_UNSUPPORTED")
    fun readResourcePreview(uri: String): McpHttpClient.ContentPreview
    fun getPrompt(
        prompt: McpHttpClient.PromptSummary,
        arguments: Map<String, String>,
    ): McpHttpClient.ContentPreview
}
