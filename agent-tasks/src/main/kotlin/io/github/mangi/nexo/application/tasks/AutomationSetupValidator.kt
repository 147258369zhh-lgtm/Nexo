package io.github.mangi.nexo.application.tasks

import android.content.Context
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.mangi.nexo.fork.tasks.WorkflowStepKind
import kotlinx.coroutines.CancellationException

/** Local configuration checks only. No model request or task is started. */
class AutomationSetupValidator(
    private val checkModel: suspend (profile: String, taskPrompt: String) -> Unit,
    private val agentEnabled: suspend (Context, String) -> Boolean,
    private val roomAvailable: suspend (Context, String) -> Boolean,
) {
    sealed interface Issue {
        data object MissingInput : Issue
        data class Model(val target: String) : Issue
        data object RemoteAgent : Issue
        data object Room : Issue
        data object Memory : Issue
    }

    suspend fun inspect(context: Context, title: String, prompt: String, spec: AutomationSpec,
        kind: AgentTaskRunKind, target: String, hasMemory: (String) -> Boolean): List<Issue> = buildList {
        val pureDeterministic = spec.isPureDeterministic()
        if (title.isBlank() || (!pureDeterministic && prompt.isBlank())) add(Issue.MissingInput)
        if ((kind == AgentTaskRunKind.CHAT || kind == AgentTaskRunKind.MAINTENANCE) && !pureDeterministic) {
            val targets = if (spec.steps.isEmpty()) listOf(target to prompt) else spec.steps
                .filter { it.kind == WorkflowStepKind.AGENT || it.kind == WorkflowStepKind.SKILL }
                .map { it.target.ifBlank { "default" } to (prompt + "\n" + it.prompt) }
            for ((profile, taskPrompt) in targets.distinct()) {
                try {
                    checkModel(profile, taskPrompt)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { add(Issue.Model(profile)) }
            }
        }
        if (kind == AgentTaskRunKind.A2A && !agentEnabled(context, target)) add(Issue.RemoteAgent)
        if (kind == AgentTaskRunKind.MEETING && !roomAvailable(context, target)) add(Issue.Room)
        spec.memorySubject?.let { if (!hasMemory(it)) add(Issue.Memory) }
    }
}
