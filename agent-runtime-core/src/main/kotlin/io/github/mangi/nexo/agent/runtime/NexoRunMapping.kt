package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.AgentRunBudgets
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import io.github.zhh_lgtm.nexo.kernel.api.TaskId
import io.github.zhh_lgtm.nexo.kernel.api.intersect

/** Canonical metadata bridge for the existing Runtime wire request. */
data class NexoRunMapping(
    val request: RunRequest,
    val legacySource: String,
)

object NexoRunMapper {
    fun canonicalRunId(legacyId: String): RunId = LegacyRunIds.runId(legacyId)
    fun canonicalSessionId(conversationId: String): SessionId = SessionId(LegacyRunIds.stableId("session", conversationId))
    private const val CONVERSATION_COMPACTION_SOURCE = "conversation_compaction"

    fun fromLegacy(
        legacy: AgentRuntimeWire.RunRequest,
        budget: RunBudget? = null,
        context: NexoRunContext = NexoRunContext(),
    ): NexoRunMapping {
        val source = source(legacy)
        val mode = mode(legacy, source)
        val conversationId = if (legacy.operation == AgentRuntimeWire.OP_MODEL_TASK || legacy.handoff?.source in setOf(AgentRuntimeWire.MEETING_HANDOFF_SOURCE, AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE, AgentRuntimeWire.A2A_HANDOFF_SOURCE)) {
            legacy.modelSessionId.takeIf(String::isNotBlank)
                ?: AgentConversationIdentity.fromHandoff(legacy.handoff, legacy.runId)
        } else AgentConversationIdentity.fromHandoff(legacy.handoff, legacy.runId)
        val taskId = legacy.handoff?.payload
            ?.takeIf { source == RunSource.AUTOMATION }
            ?.let { io.github.mangi.nexo.fork.tasks.scheduledTaskIdFromHandoffPayload(it) }
            ?.takeIf(String::isNotBlank)
            ?.let { TaskId(LegacyRunIds.stableId("task", it)) }
        val goalBudget = context.goalBudget
        val sourceBudget = budget ?: context.interactiveBudget ?: when (source) {
            RunSource.GOAL -> AgentRunBudgets.forInteractiveGoal()
            else -> AgentRunBudgets.forSource(legacy.handoff?.source)
        }
        val taskBudget = when (legacy.operation) {
            AgentRuntimeWire.OP_MODEL_TASK -> {
                val kind = RuntimeModelTaskKind.from(legacy)
                sourceBudget.intersect(RunBudget(
                    hardRounds = if (kind == RuntimeModelTaskKind.SKILL_TRANSLATION) 1 else null,
                    hardDurationMs = kind.timeoutMs,
                ))
            }
            AgentRuntimeWire.OP_DIRECT_MEDIA -> sourceBudget.intersect(RunBudget(hardRounds = 1, hardToolCalls = 1, hardDurationMs = 15 * 60_000L))
            else -> sourceBudget
        }
        val effectiveBudget = when {
            goalBudget == null -> taskBudget
            budget == null && source == RunSource.GOAL && context.ownerApprovedBudget -> goalBudget.copy(
                hardRounds = goalBudget.hardRounds ?: taskBudget.hardRounds?.let { maxOf(it, goalBudget.softRounds ?: it) },
                hardToolCalls = goalBudget.hardToolCalls ?: taskBudget.hardToolCalls?.let { maxOf(it, goalBudget.softToolCalls ?: it) },
                hardDurationMs = goalBudget.hardDurationMs ?: taskBudget.hardDurationMs?.let { maxOf(it, goalBudget.softDurationMs ?: it) },
            )
            else -> taskBudget.intersect(goalBudget)
        }
        val request = RunRequest(
            runId = canonicalRunId(legacy.runId),
            source = source,
            mode = mode,
            hostId = HostId("native-android"),
            sessionId = canonicalSessionId(conversationId),
            taskId = taskId,
            projectId = context.projectId,
            goalId = context.goalId,
            budget = effectiveBudget,
        )
        return NexoRunMapping(request, legacy.handoff?.source.orEmpty())
    }

    fun source(legacy: AgentRuntimeWire.RunRequest): RunSource {
        val directMedia = legacy.operation == AgentRuntimeWire.OP_DIRECT_MEDIA
        require(directMedia == (legacy.handoff?.source == RuntimeDirectMediaActions.SOURCE)) { "DIRECT_MEDIA_SOURCE_MISMATCH" }
        if (directMedia) return RunSource.CHAT
        if (legacy.operation == AgentRuntimeWire.OP_MODEL_TASK) return when (RuntimeModelTaskKind.from(legacy)) {
            RuntimeModelTaskKind.MEMORY, RuntimeModelTaskKind.SKILL -> RunSource.NOTE_CONSOLIDATION
            RuntimeModelTaskKind.TRANSCRIPT, RuntimeModelTaskKind.PROMPT_OPTIMIZATION,
            RuntimeModelTaskKind.SKILL_TRANSLATION -> RunSource.CHAT
        }
        val handoff = legacy.handoff
        return when (handoff?.source) {
        AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE ->
            if (AgentUiHandoffPayload.from(handoff.payload).workflowMode.equals("GOAL", ignoreCase = true)) RunSource.GOAL
            else RunSource.CHAT
        AgentRuntimeWire.MEETING_HANDOFF_SOURCE ->
            if (legacy.promptScope.meetingHost ||
                (legacy.promptScope.stage == io.github.mangi.nexo.agent.prompt.PromptStage.AUTO &&
                    legacy.promptScope.meetingParticipant.isBlank())) RunSource.MEETING_HOST
            else RunSource.MEETING_PARTICIPANT
        AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE -> RunSource.CHAT
        AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE -> RunSource.AUTOMATION
        AgentRuntimeWire.A2A_HANDOFF_SOURCE -> RunSource.A2A_INBOUND
        CONVERSATION_COMPACTION_SOURCE -> RunSource.NOTE_CONSOLIDATION
        else -> RunSource.CHAT
        }
    }

    fun mode(legacy: AgentRuntimeWire.RunRequest, source: RunSource = source(legacy)): RunMode = when (source) {
        RunSource.MEETING_HOST -> RunMode.MEETING_HOST
        RunSource.MEETING_PARTICIPANT -> RunMode.MEETING_PARTICIPANT
        RunSource.SUBAGENT -> RunMode.TASK
        RunSource.AUTOMATION -> RunMode.TASK
        RunSource.A2A_INBOUND, RunSource.A2A_OUTBOUND -> RunMode.A2A
        RunSource.GOAL -> RunMode.GOAL
        RunSource.NOTE_CONSOLIDATION -> RunMode.TASK
        RunSource.PLUGIN -> RunMode.TASK
        RunSource.CHAT -> when {
            legacy.operation in setOf(AgentRuntimeWire.OP_COMPACT, AgentRuntimeWire.OP_MODEL_TASK, AgentRuntimeWire.OP_DIRECT_MEDIA) -> RunMode.TASK
            legacy.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE -> {
                val wfMode = AgentUiHandoffPayload.from(requireNotNull(legacy.handoff).payload).workflowMode
                when {
                    wfMode.equals("PLAN", ignoreCase = true) -> RunMode.PLAN
                    wfMode.equals("SIMPLE", ignoreCase = true) -> RunMode.SIMPLE
                    else -> RunMode.CHAT
                }
            }
            else -> RunMode.CHAT
        }
    }
}
