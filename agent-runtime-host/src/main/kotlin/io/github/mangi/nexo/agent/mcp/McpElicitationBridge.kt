package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.model.McpServerSetting
import org.json.JSONObject

internal class McpElicitationBridge(
    private val context: Context,
    server: McpServerSetting,
    private val ask: (Context, JSONObject, Long) -> JSONObject,
) {
    val form = McpElicitationForm(server)

    fun handle(params: JSONObject): JSONObject {
        RuntimeInvocationScope.controller?.throwIfStopped() ?: error("MCP_INPUT_RUN_CONTEXT_REQUIRED")
        val binding = McpElicitationScope.current
        return form.handle(params, binding?.session, binding?.inputRequestId) { page, question ->
            McpElicitationScope.withPage(page) {
                ask(context, question, 5 * 60_000L)
            }
        }
    }
}
