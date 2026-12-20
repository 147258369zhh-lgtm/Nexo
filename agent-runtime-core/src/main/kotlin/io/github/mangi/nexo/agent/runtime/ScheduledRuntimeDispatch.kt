package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy

/** Route the exact scheduled input before the caller opens a Runtime client. */
class ScheduledRuntimeDispatch(
    private val primary: suspend () -> ModelConfig,
    private val route: suspend (ModelConfig, String, Int) -> ModelConfig,
) {
    sealed interface Result
    class Unavailable internal constructor(val message: String) : Result
    class Ready internal constructor(val request: AgentRuntimeWire.RunRequest) : Result

    suspend fun prepare(
        runId: String,
        definitionId: String,
        targetId: String,
        prompt: String,
        policy: AgentToolPolicy,
        quiet: Boolean,
        skill: AgentRuntimeWire.PreloadedWorkflowSkill?,
    ): Result {
        val config = primary()
        // No history or images are sent on this path.
        val tokens = ContextBudgetPolicy.estimateTextTokens(prompt) +
            ContextBudgetPolicy.estimateTextTokens(config.systemPrompt)
        val resolved = try {
            route(config, targetId.ifBlank { "default" }, tokens)
        } catch (failure: IllegalStateException) {
            return Unavailable(failure.message ?: "自动任务没有可用的候选模型")
        }
        return Ready(
            AgentRuntimeWire.RunRequest(
                runId = runId,
                prompt = prompt,
                config = resolved,
                images = emptyList(),
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = runId,
                    source = AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE,
                    payload = definitionId,
                ),
                modelSessionId = "scheduled-task:$definitionId",
                toolPolicy = policy,
                quietProgress = quiet,
                preloadedWorkflowSkill = skill,
            ),
        )
    }
}
