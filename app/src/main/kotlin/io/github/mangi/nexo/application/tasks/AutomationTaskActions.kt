package io.github.mangi.nexo.application.tasks

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.mangi.nexo.fork.tasks.AgentScheduleRule
import io.github.mangi.nexo.fork.tasks.AutomationDelivery
import io.github.mangi.nexo.fork.tasks.AutomationResultNotificationManager
import io.github.mangi.nexo.fork.tasks.AgentTaskBackgroundExecutor
import io.github.mangi.nexo.fork.tasks.AgentTaskCoordinator
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AgentTaskDefinitionEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskDraft
import io.github.mangi.nexo.fork.tasks.AgentTaskRemoteCanceller
import io.github.mangi.nexo.fork.tasks.AgentTaskRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskResultStore
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
import io.github.mangi.nexo.fork.tasks.AgentTaskRuntimeCanceller
import io.github.mangi.nexo.fork.tasks.AgentTaskWorkScheduler
import io.github.mangi.nexo.fork.tasks.AutomationDryRunEngine
import io.github.mangi.nexo.fork.tasks.AutomationDryRunReport
import io.github.mangi.nexo.fork.tasks.AutomationRepository
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.mangi.nexo.fork.tasks.AutomationTriggerEntity
import io.github.mangi.nexo.fork.tasks.ContinueInChatDraft
import io.github.mangi.nexo.fork.tasks.ContinueInChatResult
import io.github.mangi.nexo.fork.tasks.TaskExecutionTrace
import io.github.mangi.nexo.fork.tasks.cancelRemoteA2ATask
import io.github.mangi.nexo.fork.tasks.DefaultAgentTaskRunner
import io.github.mangi.nexo.fork.tasks.MissedRunPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object AutomationTaskActions {
    suspend fun save(context: Context, existing: AgentTaskDefinitionEntity?, title: String, prompt: String, spec: AutomationSpec,
        trigger: AutomationTriggerEntity?, schedule: AgentScheduleRule?, kind: AgentTaskRunKind, target: String, missed: MissedRunPolicy,
        additionalTriggers: List<AutomationTriggerEntity> = emptyList()) =
        withContext(Dispatchers.IO) {
            val id = repository(context).save(existing, title, prompt, spec, trigger, schedule, kind, target, missed, additionalTriggers = additionalTriggers)
            AgentTaskWorkScheduler.refreshNextDeadline(context)
            AgentTaskWorkScheduler.checkNow(context)
            id
        }

    suspend fun setEnabled(context: Context, id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        repository(context).setEnabled(id, enabled)
        AgentTaskWorkScheduler.refreshNextDeadline(context)
    }

    suspend fun runNow(context: Context, id: String) = withContext(Dispatchers.IO) {
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        val runId = checkNotNull(AgentTaskRepository(dao).runNow(id)) { "任务已暂停或已有运行" }
        AgentTaskWorkScheduler.dispatchReady(context, "manual-$runId")
    }

    suspend fun queueMissedRun(context: Context, runId: String): Boolean {
        if (!coordinator(context).queueMissedRun(runId)) return false
        AgentTaskWorkScheduler.dispatchReady(context, "missed-$runId")
        return true
    }

    suspend fun cancelRun(context: Context, runId: String): Boolean = coordinator(context).cancelRun(runId)

    suspend fun recordA2AReviewDecision(context: Context, runId: String, decision: String): Boolean =
        coordinator(context).recordA2AReviewDecision(runId, decision)

    fun resumeWaiting(context: Context, runId: String, input: String): Boolean =
        AgentTaskBackgroundExecutor.resumeWaiting(context, runId, input)

    suspend fun delete(context: Context, id: String) = withContext(Dispatchers.IO) {
        repository(context).delete(id)
        AgentTaskWorkScheduler.refreshNextDeadline(context)
    }

    suspend fun createDraft(context: Context, draft: AgentTaskDraft) = withContext(Dispatchers.IO) {
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        AgentTaskRepository(dao).create(draft)
        AgentTaskWorkScheduler.refreshNextDeadline(context.applicationContext)
        AgentTaskWorkScheduler.checkNow(context.applicationContext)
    }

    suspend fun setSchedulePaused(context: Context, scheduleId: String, paused: Boolean) = withContext(Dispatchers.IO) {
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        AgentTaskRepository(dao).setPaused(scheduleId, paused)
        AgentTaskWorkScheduler.refreshNextDeadline(context.applicationContext)
    }

    suspend fun deleteLegacyDefinition(context: Context, definitionId: String) = withContext(Dispatchers.IO) {
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        AgentTaskRepository(dao).delete(definitionId)
        AgentTaskWorkScheduler.refreshNextDeadline(context.applicationContext)
    }

    suspend fun runLegacyNow(context: Context, definitionId: String) = withContext(Dispatchers.IO) {
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        AgentTaskRepository(dao).runNow(definitionId)?.let { runId ->
            AgentTaskWorkScheduler.dispatchReady(context.applicationContext, "manual-$runId")
        }
    }

    suspend fun dryRun(
        context: Context,
        spec: AutomationSpec,
        taskPrompt: String = "",
        triggerPayload: JSONObject = JSONObject(),
    ): AutomationDryRunReport = withContext(Dispatchers.IO) {
        AutomationDryRunEngine(context.applicationContext).dryRun(spec, taskPrompt, triggerPayload)
    }

    suspend fun buildContinueInChatDraft(context: Context, runId: String): ContinueInChatDraft? =
        TaskExecutionTrace.buildContinueInChatDraft(context.applicationContext, runId)

    suspend fun continueInChat(context: Context, runId: String): ContinueInChatResult? =
        TaskExecutionTrace.continueInChat(context.applicationContext, runId)

    private fun coordinator(context: Context): AgentTaskCoordinator {
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        return AgentTaskCoordinator(
            dao, DefaultAgentTaskRunner(context),
            runtimeCanceller = AgentTaskRuntimeCanceller(AgentRuntimeClient(context, AndroidAgentLogger)::cancelRun),
            remoteCanceller = AgentTaskRemoteCanceller { agentId, remoteTaskId -> cancelRemoteA2ATask(context, agentId, remoteTaskId) },
            resultStore = AgentTaskResultStore(context),
            jobKernel = NexoJobKernel.forContext(context) { agentId, remoteTaskId ->
                cancelRemoteA2ATask(context, agentId, remoteTaskId)
            },
            delivery = AutomationDelivery(dao, AutomationResultNotificationManager(context.applicationContext)),
        )
    }

    private fun repository(context: Context) = AutomationRepository(AgentTaskDatabase.get(context))
}
