package io.github.mangi.nexo.agent.runtime

/** 用持久 checkpoint、终态 outbox 与 Runtime 活跃状态共同判定恢复动作。 */
object AgentRunRecoveryCoordinator {
    fun owner(handoff: AgentRuntimeWire.EntryHandoff): AgentUiHandoffPayload? =
        if (handoff.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) AgentUiHandoffPayload.from(handoff.payload)
        else RuntimeDirectMediaActions.chatSubjectId(handoff)?.let { AgentUiHandoffPayload(conversationId = it) }

    fun plan(
        checkpoints: List<AgentRunCheckpoint>,
        completedRuns: List<AgentRuntimeWire.CompletedRun>,
        activeStateKnown: Boolean,
        terminalStateKnown: Boolean,
        activeRunIds: Set<String>,
        locallyObservedRunIds: Set<String>,
    ): ChatRunRecovery.Plan<AgentRunCheckpoint, AgentRuntimeWire.CompletedRun> =
        ChatRunRecovery.plan(
            checkpoints = checkpoints.filter { owner(it.handoff) != null },
            results = completedRuns.filter { owner(it.handoff) != null },
            activeRunIds = activeRunIds.takeIf { activeStateKnown }, terminalKnown = terminalStateKnown,
            localRunIds = locallyObservedRunIds, checkpointId = { it.runId }, checkpointTime = { it.createdAt },
            resultId = { it.stableRunId }, resultTime = { it.createdAt },
        )

    private val AgentRuntimeWire.CompletedRun.stableRunId: String
        get() = result.runId.ifBlank { handoff.id }
}
