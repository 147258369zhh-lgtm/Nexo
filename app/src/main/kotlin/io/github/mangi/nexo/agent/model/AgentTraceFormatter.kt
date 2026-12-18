package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.nexo.agent.subagent.SubagentActivitySnapshot
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.agent.context.PersonalSearchTools

internal class AgentTraceFormatter : AgentToolTraceFormatter by ModelToolTraceFormatter(
    AgentToolTraceEnvironment(
        terminalToolNames = AgentTerminalToolCatalog.names,
        historyToolName = AgentConversationToolCatalog.READ_HISTORY,
        subagentToolName = AgentSubagentToolCatalog.TOOL_NAME,
        subagentProfileToolName = AgentSubagentToolCatalog.PROFILE_TOOL_NAME,
        defaultSubagentType = SubagentProfile.DEFAULT_TYPE,
        phoneToolTitles = AgentPhoneToolCatalog.entries.associate { it.name to it.title },
        personalSearchToolTitles = PersonalSearchTools.searches.associate { it.name to it.title },
        subagentActivityJson = { raw -> SubagentActivitySnapshot.initialFromArguments(raw)?.encodeForWire() },
    ),
)
