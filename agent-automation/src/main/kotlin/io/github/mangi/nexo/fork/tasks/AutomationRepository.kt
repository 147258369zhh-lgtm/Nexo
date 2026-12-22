package io.github.mangi.nexo.fork.tasks

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import org.json.JSONObject
import java.util.UUID

class AutomationRepository(
    private val db: RoomDatabase,
    private val tasks: AgentTaskDao,
    private val triggers: AutomationTriggerDao,
    private val syncActiveTriggerHints: (List<AutomationTriggerEntity>) -> Unit,
    private val readOutput: (android.content.Context, String, String) -> String?,
) {
    suspend fun delete(definitionId: String) {
        tasks.deleteDefinitionIfIdle(definitionId)
        syncActiveTriggerHints(triggers.all())
    }
    suspend fun savedOutput(context: android.content.Context, taskRunId: String): String? {
        val run = tasks.run(taskRunId) ?: return null
        if (run.state != AgentTaskState.SUCCEEDED) return null
        val id = run.resultRef?.takeIf(String::isNotBlank) ?: return null
        return readOutput(context, id, taskRunId)
    }

    suspend fun save(existing: AgentTaskDefinitionEntity?, title: String, prompt: String, spec: AutomationSpec,
        trigger: AutomationTriggerEntity?, schedule: AgentScheduleRule?, kind: AgentTaskRunKind = AgentTaskRunKind.CHAT, target: String = "default",
        missedRunPolicy: MissedRunPolicy = MissedRunPolicy.RUN_ONCE, newId: String? = null,
        additionalTriggers: List<AutomationTriggerEntity> = emptyList()): String = db.withTransaction {
        require(title.isNotBlank() && title.length <= 100 && prompt.isNotBlank())
        // Keep ordinary task limits. A meeting carries the full user-reviewable summary in
        // prompt_template. Reject oversized records explicitly instead of dropping the tail.
        if (spec.meetingSource != null) {
            require(prompt.length <= 262_144) { "会议交接内容超过 262144 字符，请拆分后再保存" }
        } else {
            require(prompt.length <= 12_000) { "任务提示词超过 12000 字符" }
        }
        spec.validate()
        require(spec.steps.isEmpty() || kind in setOf(AgentTaskRunKind.CHAT, AgentTaskRunKind.MAINTENANCE)) {
            "多步骤流程仅支持本地 Agent 任务；会议和 A2A 任务请使用独立任务与完成触发链"
        }
        val eventTriggers = listOfNotNull(trigger) + additionalTriggers
        require(eventTriggers.size <= 12 && eventTriggers.distinctBy { it.type }.size == eventTriggers.size) {
            "每种事件触发只可选择一次"
        }
        require(eventTriggers.none { it.type == AutomationTrigger.STATE.name } || eventTriggers.size == 1 && schedule == null) {
            "独立状态触发不能和其他事件重复选择"
        }
        val dao = tasks; val now = System.currentTimeMillis()
        val id = existing?.id ?: newId ?: UUID.randomUUID().toString()
        require(dao.activeCount(id) == 0) { "请先结束该任务的运行再修改" }
        if (existing != null) require(dao.definition(id) == existing) { "任务已变化，请重新打开" }
        // Keep legacy policy fields verbatim on unrelated edits. An unrecognised workflow must never
        // be overwritten by the editor's empty fallback.
        val policy = if (existing != null && AutomationSpec.parse(existing.policyJson) == spec) existing.policyJson else spec.json()
        val definition = AgentTaskDefinitionEntity(id, title.trim(), kind, target,
            if (spec.meetingSource != null || prompt == existing?.promptTemplate) prompt else prompt.trim(),
            existing?.participantConfigJson ?: "{}", policy, existing?.enabled ?: true,
            existing?.createdAt ?: now, maxOf(now, (existing?.updatedAt ?: 0L) + 1), existing?.memo.orEmpty())
        if (existing == null) dao.insertDefinition(definition) else dao.updateDefinition(definition)
        val oldSchedule = dao.schedulesNow().firstOrNull { it.definitionId == id }
        if (schedule == null) dao.deleteSchedules(id)
        else if (oldSchedule == null || oldSchedule.toRule() != schedule || oldSchedule.missedRunPolicy != missedRunPolicy) {
            val next = TaskScheduleCalculator.nextOccurrence(schedule, maxOf(now - 1, schedule.startAt - 1))
            val value = AgentTaskScheduleEntity(oldSchedule?.id ?: UUID.randomUUID().toString(), id, schedule.kind, schedule.startAt, schedule.endAt,
                schedule.intervalMinutes, schedule.localHour, schedule.localMinute, schedule.weekdaysMask, schedule.timeZoneId, missedRunPolicy,
                null, next, !definition.enabled, (oldSchedule?.revision ?: -1) + 1, oldSchedule?.createdAt ?: now, now, schedule.monthDay, calendarJson = schedule.calendar.toJson())
            if (oldSchedule == null) dao.insertSchedule(value) else dao.updateSchedule(value)
        }
        val previousTriggers = triggers.forDefinition(id)
        // Do not recreate matching triggers and erase the pending portion of a combined event.
        if (eventTriggers.size == previousTriggers.size && eventTriggers.all { event ->
                previousTriggers.any { old -> old.type == event.type && old.source == event.source &&
                    old.extension == event.extension && old.cooldownSeconds == event.cooldownSeconds && old.enabled == event.enabled }
            }) return@withTransaction id
        val other = triggers.all().filter { it.definitionId != id }
        val values = eventTriggers.mapIndexed { index, event -> event.copy(
            id = if (index == 0) "trigger:$id" else "trigger:$id:extra:${event.type}", definitionId = id, matchedAt = null, matchedPayload = null,
        ) }
        for (value in values) {
            require(value.cooldownSeconds in 60..86400)
            AutomationTriggerConfig.validate(AutomationTrigger.valueOf(value.type), value.source)
            if (value.type in setOf(AutomationTrigger.TASK_FAILED.name, AutomationTrigger.TASK_SUCCEEDED.name)) {
                val sources = dependencySources(value.source)
                require(sources.all { dao.definition(it) != null }) { "来源任务不存在" }
                require(id !in sources) { "任务不能触发自己" }
            }
        }
        TaskDependencyConfig.requireAcyclic(other + values)
        triggers.deleteFor(id)
        for (value in values) {
            val baseline = if (value.type in setOf(AutomationTrigger.TASK_FAILED.name, AutomationTrigger.TASK_SUCCEEDED.name)) {
                val desired = if (value.type == AutomationTrigger.TASK_FAILED.name) AgentTaskState.FAILED else AgentTaskState.SUCCEEDED
                val sourceIds = dependencySources(value.source)
                if (sourceIds.size == 1 && !TaskDependencyConfig.isConfig(value.source)) {
                    TaskCompletionCursor.baseline(dao.runsForDefinition(sourceIds.single()).filter { it.state == desired }, now).encode()
                } else {
                    JSONObject().put("config", if (TaskDependencyConfig.isConfig(value.source)) TaskDependencyConfig.parse(value.source).encode() else value.source).put("sources", JSONObject().apply {
                        sourceIds.forEach { sourceId ->
                            put(sourceId, TaskCompletionCursor.baseline(dao.runsForDefinition(sourceId).filter { it.state == desired }, now).encode())
                        }
                    }).toString()
                }
            } else ""
            val previous = previousTriggers.firstOrNull { it.id == value.id && it.type == value.type && it.source == value.source && it.extension == value.extension }
            triggers.save(if (previous != null) value.copy(cursor = previous.cursor, lastFiredAt = previous.lastFiredAt, detail = previous.detail)
                else value.copy(cursor = baseline))
        }
        syncActiveTriggerHints(triggers.all())
        id
    }

    suspend fun createReminder(id: String, quote: String, dueAt: Long, zoneId: String): Boolean = db.withTransaction {
        if (tasks.definition(id) != null) return@withTransaction true
        if (dueAt <= System.currentTimeMillis()) return@withTransaction false
        // Literal notification only. Braces must not become workflow template variables.
        val literal = quote.replace('{', '｛').replace('}', '｝')
        val title = "提醒 · " + literal.take(70)
        save(existing = null, title = title, prompt = literal,
            spec = AutomationSpec(steps = listOf(WorkflowStep("notify", WorkflowStepKind.NOTIFY, "提醒", literal)), allowedTools = emptyList()),
            trigger = null, schedule = AgentScheduleRule(AgentScheduleKind.ONCE, dueAt, timeZoneId = zoneId),
            kind = AgentTaskRunKind.MAINTENANCE, newId = id)
        true
    }

    private fun dependencySources(source: String): List<String> =
        if (TaskDependencyConfig.isConfig(source)) TaskDependencyConfig.parse(source).taskIds else listOf(source)

    suspend fun setEnabled(id: String, enabled: Boolean) = db.withTransaction {
        val dao = tasks; val definition = dao.definition(id) ?: return@withTransaction
        dao.updateDefinition(definition.copy(enabled = enabled, updatedAt = System.currentTimeMillis()))
        triggers.forDefinition(id).filter { it.matchedAt != null }.forEach { triggers.save(it.copy(matchedAt = null, matchedPayload = null)) }
        dao.schedulesNow().filter { it.definitionId == id }.forEach { schedule ->
            AgentTaskRepository(dao).setPaused(schedule.id, !enabled)
        }
        syncActiveTriggerHints(triggers.all())
    }
}
