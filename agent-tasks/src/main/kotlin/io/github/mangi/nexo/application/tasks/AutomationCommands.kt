package io.github.mangi.nexo.application.tasks

import io.github.mangi.nexo.fork.tasks.AutomationDispatch
import io.github.mangi.nexo.fork.tasks.AutomationEventStore
import io.github.mangi.nexo.fork.tasks.TaskExecutionHistory
import android.content.Context
import io.github.mangi.nexo.fork.tasks.AgentScheduleRule
import io.github.mangi.nexo.fork.tasks.AgentTaskCoordinator
import io.github.mangi.nexo.fork.tasks.AgentTaskDefinitionEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskDraft
import io.github.mangi.nexo.fork.tasks.AgentTaskRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
import io.github.mangi.nexo.fork.tasks.AutomationDryRunEngine
import io.github.mangi.nexo.fork.tasks.AutomationDryRunReport
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.mangi.nexo.fork.tasks.AutomationTriggerEntity
import io.github.mangi.nexo.fork.tasks.ContinueInChatDraft
import io.github.mangi.nexo.fork.tasks.ContinueInChatResult
import io.github.mangi.nexo.fork.tasks.MissedRunPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class AutomationCommands<Operation>(
    private val storage: (Context) -> AutomationEventStore,
    private val dispatch: AutomationDispatch<Operation>,
    private val coordinator: (Context) -> AgentTaskCoordinator,
    private val resume: (Context, String, String) -> Boolean,
    private val preview: (Context) -> AutomationDryRunEngine,
    private val history: TaskExecutionHistory<*>,
    private val ensureMonitor: (Context) -> Boolean,
) {
    suspend fun save(context: Context, existing: AgentTaskDefinitionEntity?, title: String, prompt: String, spec: AutomationSpec,
        trigger: AutomationTriggerEntity?, schedule: AgentScheduleRule?, kind: AgentTaskRunKind, target: String, missed: MissedRunPolicy,
        additionalTriggers: List<AutomationTriggerEntity> = emptyList()): String {
        val saved = withContext(Dispatchers.IO) {
            val id = storage(context).repository().save(existing, title, prompt, spec, trigger, schedule, kind, target, missed, additionalTriggers = additionalTriggers)
            dispatch.refreshNextDeadline(context)
            dispatch.checkNow(context)
            id
        }
        if (trigger != null || additionalTriggers.isNotEmpty()) ensureMonitor(context)
        return saved
    }

    /** Null leaves the page's monitor state unchanged for scheduled tasks and disabling. */
    suspend fun setEnabled(context: Context, id: String, enabled: Boolean, hasTriggers: Boolean): Boolean? {
        withContext(Dispatchers.IO) {
            storage(context).repository().setEnabled(id, enabled)
            dispatch.refreshNextDeadline(context)
        }
        return if (enabled && hasTriggers) ensureMonitor(context) else null
    }

    suspend fun runNow(context: Context, id: String) = withContext(Dispatchers.IO) {
        val dao = storage(context).tasks
        val runId = checkNotNull(AgentTaskRepository(dao).runNow(id)) { "任务已暂停或已有运行" }
        dispatch.dispatchReady(context, "manual-$runId")
    }

    suspend fun queueMissedRun(context: Context, runId: String): Boolean {
        if (!coordinator(context).queueMissedRun(runId)) return false
        dispatch.dispatchReady(context, "missed-$runId")
        return true
    }

    suspend fun cancelRun(context: Context, runId: String): Boolean = coordinator(context).cancelRun(runId)

    suspend fun recordA2AReviewDecision(context: Context, runId: String, decision: String): Boolean =
        coordinator(context).recordA2AReviewDecision(runId, decision)

    fun resumeWaiting(context: Context, runId: String, input: String): Boolean =
        resume(context, runId, input)

    suspend fun delete(context: Context, id: String) = withContext(Dispatchers.IO) {
        storage(context).repository().delete(id)
        dispatch.refreshNextDeadline(context)
    }

    suspend fun createDraft(context: Context, draft: AgentTaskDraft) = withContext(Dispatchers.IO) {
        val dao = storage(context).tasks
        AgentTaskRepository(dao).create(draft)
        dispatch.refreshNextDeadline(context.applicationContext)
        dispatch.checkNow(context.applicationContext)
    }

    suspend fun setSchedulePaused(context: Context, scheduleId: String, paused: Boolean) = withContext(Dispatchers.IO) {
        val dao = storage(context).tasks
        AgentTaskRepository(dao).setPaused(scheduleId, paused)
        dispatch.refreshNextDeadline(context.applicationContext)
    }

    suspend fun deleteLegacyDefinition(context: Context, definitionId: String) = withContext(Dispatchers.IO) {
        val dao = storage(context).tasks
        AgentTaskRepository(dao).delete(definitionId)
        dispatch.refreshNextDeadline(context.applicationContext)
    }

    suspend fun runLegacyNow(context: Context, definitionId: String) = withContext(Dispatchers.IO) {
        val dao = storage(context).tasks
        AgentTaskRepository(dao).runNow(definitionId)?.let { runId ->
            dispatch.dispatchReady(context.applicationContext, "manual-$runId")
        }
    }

    suspend fun dryRun(
        context: Context,
        spec: AutomationSpec,
        taskPrompt: String = "",
        triggerPayload: JSONObject = JSONObject(),
    ): AutomationDryRunReport = withContext(Dispatchers.IO) {
        preview(context.applicationContext).dryRun(spec, taskPrompt, triggerPayload)
    }

    suspend fun buildContinueInChatDraft(context: Context, runId: String): ContinueInChatDraft? =
        history.buildContinueInChatDraft(context.applicationContext, runId)

    suspend fun continueInChat(context: Context, runId: String): ContinueInChatResult? =
        history.continueInChat(context.applicationContext, runId)
}
