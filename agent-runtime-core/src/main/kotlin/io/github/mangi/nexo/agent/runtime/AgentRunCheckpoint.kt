package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage

data class AgentRunCheckpoint(
    val runId: String,
    val ownerInstanceId: String,
    val handoff: AgentRuntimeWire.EntryHandoff,
    val events: List<AgentEvent>,
    val createdAt: Long,
    val updatedAt: Long,
    val contextSnapshot: AgentContextSnapshot? = null,
    val operation: String = AgentRuntimeWire.OP_CHAT,
    val transcript: List<ConversationMessage> = emptyList(),
    val rewriteTargetMessageId: String? = null,
)
