package io.github.mangi.nexo.agent.model

/** A failed run may still carry safely persisted reasoning, transcript, and a compaction checkpoint. */
class AgentModelExecutionException(
    cause: Throwable,
    val reasoningContent: String,
    val transcript: List<ConversationMessage>,
    val contextSnapshot: AgentContextSnapshot? = null,
) : RuntimeException(cause.message ?: cause.javaClass.simpleName, cause)
