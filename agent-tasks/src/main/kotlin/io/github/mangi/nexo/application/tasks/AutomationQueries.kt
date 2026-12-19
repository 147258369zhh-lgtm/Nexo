package io.github.mangi.nexo.application.tasks

import android.content.Context
import io.github.mangi.nexo.fork.tasks.AutomationEventStore
import io.github.mangi.nexo.fork.tasks.TaskExecutionHistory
import io.github.mangi.nexo.fork.projects.ProjectSubjectOption
import io.github.mangi.nexo.fork.tasks.AutomationTrigger
import io.github.mangi.nexo.fork.tasks.AgentTaskAttentionEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskDefinitionEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskEventEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskRunEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskScheduleEntity
import io.github.mangi.nexo.fork.tasks.AutomationTriggerEntity
import io.github.mangi.nexo.fork.tasks.TaskExecutionTraceReport
import io.github.mangi.nexo.fork.tasks.TaskWakeupPlan
import kotlinx.coroutines.flow.Flow

/** Read streams for the automation center and run details, kept independent of Compose. */
class AutomationQueries(
    private val storage: (Context) -> AutomationEventStore,
    private val trace: TaskExecutionHistory<*>,
    private val wakeupPlan: (Context) -> TaskWakeupPlan,
    private val subjects: suspend (Context) -> List<ProjectSubjectOption>,
    private val skills: (Context) -> List<SkillOption>,
    private val groups: () -> Map<String, List<String>>,
) {
    data class Center(
        val definitions: Flow<List<AgentTaskDefinitionEntity>>,
        val recentRuns: Flow<List<AgentTaskRunEntity>>,
        val latestRuns: Flow<List<AgentTaskRunEntity>>,
        val attentionRuns: Flow<List<AgentTaskRunEntity>>,
        val openAttention: Flow<List<AgentTaskAttentionEntity>>,
        val reviewRuns: Flow<List<AgentTaskRunEntity>>,
        val schedules: Flow<List<AgentTaskScheduleEntity>>,
        val triggers: Flow<List<AutomationTriggerEntity>>,
    )

    data class History(val run: Flow<AgentTaskRunEntity?>, val events: Flow<List<AgentTaskEventEntity>>)

    data class Editor(val definitions: List<AgentTaskDefinitionEntity>, val schedule: AgentTaskScheduleEntity?,
        val events: List<AutomationTriggerEntity>)
    data class SkillOption(val id: String, val name: String)
    data class MemoryOption(val type: String, val id: String, val title: String)

    suspend fun editor(context: Context, sourceId: String?, excludedId: String?): Editor {
        val database = storage(context)
        val dao = database.tasks
        return Editor(
            dao.definitionsNow().filter { it.id != excludedId },
            sourceId?.let { id -> dao.schedulesNow().firstOrNull { it.definitionId == id } },
            sourceId?.let { id -> database.triggers.forDefinition(id).filter { it.enabled && it.type != AutomationTrigger.STATE.name } }.orEmpty(),
        )
    }

    suspend fun memoryOptions(context: Context): List<MemoryOption> =
        subjects(context).map { MemoryOption(it.type, it.id, it.title) }

    fun enabledSkills(context: Context): List<SkillOption> = skills(context)

    val toolGroups: Map<String, List<String>> get() = groups()

    fun center(context: Context): Center {
        val database = storage(context)
        val dao = database.tasks
        return Center(
            definitions = dao.observeDefinitions(),
            recentRuns = dao.observeRecentRuns(),
            latestRuns = dao.observeLatestRuns(),
            attentionRuns = dao.observeAttentionRuns(),
            openAttention = dao.observeOpenAttention(),
            reviewRuns = dao.observeReviewRuns(),
            schedules = dao.observeSchedules(),
            triggers = database.triggers.observe(),
        )
    }

    fun history(context: Context, runId: String): History {
        val dao = storage(context).tasks
        return History(dao.runFlow(runId), dao.observeEvents(runId))
    }

    suspend fun savedOutput(context: Context, runId: String): String? =
        storage(context).repository().savedOutput(context, runId)

    suspend fun executionTrace(context: Context, runId: String): TaskExecutionTraceReport? =
        trace.build(context, runId)

    fun currentWakeupPlan(context: Context): TaskWakeupPlan =
        wakeupPlan(context)

    suspend fun definitionsNow(context: Context): List<AgentTaskDefinitionEntity> =
        storage(context).tasks.definitionsNow()
}
