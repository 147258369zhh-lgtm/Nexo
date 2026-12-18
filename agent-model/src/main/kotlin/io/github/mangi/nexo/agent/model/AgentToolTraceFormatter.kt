package io.github.mangi.nexo.agent.model

import org.json.JSONObject

interface AgentToolTraceFormatter {
    fun summarizeArguments(toolCall: AgentToolProtocol.ToolCall): String
    fun displayCommand(toolCall: AgentToolProtocol.ToolCall): String?
    fun durableDisplayPreview(value: String, maxChars: Int): String
    fun summarizeOpenUriArguments(argumentsJson: String): String
    fun summarizeBrowserArguments(argumentsJson: String): String
    fun isSuccessResult(result: AgentToolProtocol.ToolResult): Boolean
    fun failureCode(result: AgentToolProtocol.ToolResult): String?
    fun isUnconfirmedResult(result: AgentToolProtocol.ToolResult): Boolean
    fun summarizeResult(toolName: String, result: AgentToolProtocol.ToolResult): String
    fun verifiedGuiDisplay(toolName: String, result: AgentToolProtocol.ToolResult): Int?
}

data class AgentToolTraceEnvironment(
    val terminalToolNames: Set<String>,
    val historyToolName: String,
    val subagentToolName: String,
    val subagentProfileToolName: String,
    val defaultSubagentType: String,
    val phoneToolTitles: Map<String, String> = emptyMap(),
    val personalSearchToolTitles: Map<String, String> = emptyMap(),
    val subagentActivityJson: (String) -> String? = { null },
) {
    companion object {
        val DEFAULT = AgentToolTraceEnvironment(
            terminalToolNames = AgentModelTerminalToolCatalog.names,
            historyToolName = AgentModelConversationToolCatalog.READ_HISTORY,
            subagentToolName = "subagent",
            subagentProfileToolName = "subagent_profile",
            defaultSubagentType = "subagent",
        )
    }
}
