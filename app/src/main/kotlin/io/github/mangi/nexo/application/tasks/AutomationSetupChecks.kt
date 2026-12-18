package io.github.mangi.nexo.application.tasks

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.mangi.nexo.fork.tasks.WorkflowStepKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** Local configuration checks only. No model request or task is started. */
internal object AutomationSetupChecks {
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
                    val config = io.github.mangi.nexo.application.model.NexoModelCatalog.currentPrimaryRuntimeConfig()
                        ?: AgentModelClient.loadConfig()
                    val tokens = ContextBudgetPolicy.estimateTextTokens(taskPrompt) + ContextBudgetPolicy.estimateTextTokens(config.systemPrompt)
                    val resolved = RuntimeConfigRepository.automationRuntimeConfig(config, profileName = profile, estimatedInputTokens = tokens)
                    resolved.config.validate()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { add(Issue.Model(profile)) }
            }
        }
        if (kind == AgentTaskRunKind.A2A && A2ADatabase.get(context).dao().agent(target)?.enabled != true) add(Issue.RemoteAgent)
        if (kind == AgentTaskRunKind.MEETING) {
            val room = MeetingRepository.room(context, target).first()
            if (room == null || room.archivedAt != null) add(Issue.Room)
        }
        spec.memorySubject?.let { if (!hasMemory(it)) add(Issue.Memory) }
    }
}
