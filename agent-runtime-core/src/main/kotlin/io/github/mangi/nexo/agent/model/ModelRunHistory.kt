package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.RunLifecycle

/** Records the history actually seen by this provider and gates durable context offsets. */
class ModelRunHistory(
    history: List<ConversationMessage>,
    embedded: Boolean,
    runController: RunLifecycle,
    approvalRunId: () -> String?,
    compactOnly: Boolean,
    private val rewriteReply: Boolean,
    resumeToolResult: Boolean,
    project: (List<ConversationMessage>, Boolean) -> List<ConversationMessage>,
) {
    val messages = project(history, embedded)
    private val filtered: Boolean

    init {
        runController.dataBoundary.recordTranscript(
            messages,
            activeRunId = runController.executionIdentity?.runId?.value ?: approvalRunId(),
        )
        if (embedded && messages !== history) runController.requireOnDeviceProcessing()
        filtered = messages.size != history.size
        if (filtered && (compactOnly || rewriteReply || resumeToolResult)) {
            throw AgentModelFailure("PRIVATE_HISTORY_REQUIRES_LOCAL_MODEL", false, "此操作依赖原始历史，请使用设备上的内置模型。")
        }
    }

    fun durableSnapshot(snapshot: AgentContextSnapshot?): AgentContextSnapshot? {
        // A cloud projection's turn counts and selection offsets refer to a different history.
        if (snapshot == null || filtered || rewriteReply) return null
        return snapshot
    }
}
