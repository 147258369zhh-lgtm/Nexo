package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentTerminalToolCatalog
import io.github.mangi.nexo.agent.model.AgentFileToolCatalog
import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import org.json.JSONObject

/** Executes terminal and workspace tools through the controller selected for this run. */
class AgentTerminalFileToolDispatcher(
    private val enabled: () -> Boolean,
    private val checkRoot: suspend () -> String,
    private val prepareProject: () -> Unit,
    private val projectTool: (AgentToolProtocol.ToolCall, JSONObject) -> String,
    private val download: (AgentToolProtocol.ToolCall, JSONObject) -> AgentToolProtocol.ToolResult,
    private val projectArtifacts: suspend () -> Unit,
    private val deliverFile: (AgentToolProtocol.ToolCall, JSONObject) -> String,
    private val captureTerminal: (AgentToolProtocol.ToolCall, JSONObject, () -> String) -> String,
    private val captureFile: (AgentToolProtocol.ToolCall, JSONObject, () -> String) -> String,
    private val executeTool: (String, JSONObject) -> String,
    private val fileTool: (String, JSONObject) -> String,
    private val onDeviceRead: () -> ((String, JSONObject) -> String)?,
) {
    suspend fun execute(call: AgentToolProtocol.ToolCall, args: JSONObject): AgentToolProtocol.ToolResult {
        if (!enabled()) return AgentToolProtocol.ToolResult(terminalToolsDisabled())
        projectArtifacts()
        if (call.name == "download_media") {
            return download(call, args)
        }
        val raw = when {
            call.name == "deliver_file" -> deliverFile(call, args)
            call.name in AgentTerminalToolCatalog.names -> executeTerminal(call, args)
            call.name in AgentFileToolCatalog.names ->
                captureFile(call, args) { executeFileRaw(call.name, args) }
            call.name == "project_workspace_status" || call.name == "project_workspace_publish" -> projectTool(call, args)
            else -> return AgentToolProtocol.ToolResult(unknownTool(call.name))
        }
        val references = if (call.name == "terminal") runCatching {
            val payload = JSONObject(raw)
            val files = payload.optJSONArray("generated_files")
            (0 until (files?.length() ?: 0)).mapNotNull { index ->
                val item = files!!.getJSONObject(index)
                if (!item.optBoolean("delivery_verified") || !item.optBoolean("subject_verified")) null
                else RunArtifactReference(item.getString("artifact_id"), item.getString("label"), item.optString("mime_type"))
            }
        }.getOrDefault(emptyList()) else emptyList()
        return AgentToolProtocol.ToolResult(raw, artifacts = references)
    }

    private suspend fun executeTerminal(call: AgentToolProtocol.ToolCall, args: JSONObject): String {
        val name = call.name
        if (name == "terminal" && args.optString("action").equals("check_root", ignoreCase = true)) {
            return checkRoot()
        }
        if (name == "terminal" && args.optString("action", "exec") in setOf("open", "exec") ||
            name != "terminal" && args.optString("action") == "start") {
            prepareProject()
        }
        return captureTerminal(call, args) { executeTool(name, args) }
    }

    private fun executeFileRaw(name: String, args: JSONObject): String {
        onDeviceRead()?.let { read -> return read(name, args) }
        prepareProject()
        return fileTool(name, args)
    }

    private fun terminalToolsDisabled(): String = JSONObject()
        .put("ok", false).put("code", "TERMINAL_TOOLS_DISABLED").put("message", "请先启用终端/文件工具").toString()

    private fun unknownTool(name: String): String = JSONObject()
        .put("ok", false).put("code", "UNKNOWN_TOOL").put("message", "未知工具：$name").toString()

    companion object {
        val names = AgentTerminalToolCatalog.names + AgentFileToolCatalog.names +
            setOf("project_workspace_status", "project_workspace_publish")
    }
}
