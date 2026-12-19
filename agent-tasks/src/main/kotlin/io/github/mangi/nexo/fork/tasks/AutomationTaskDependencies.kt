package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONObject

internal suspend fun AutomationTriggerEngine.pollTaskDependencies(
    context: Context,
    trigger: AutomationTriggerEntity,
    state: AutomationState,
    config: TaskDependencyConfig,
    desired: AgentTaskState,
) {
    val db = storage(context)
    val dao = db.tasks
    val currentConfig = runCatching { JSONObject(trigger.cursor).optString("config") }.getOrNull()
    val cursors = runCatching { JSONObject(trigger.cursor).optJSONObject("sources") }.getOrNull()
    // If a configuration was changed outside the repository, establish a safe baseline first.
    if (currentConfig != config.encode() || cursors == null) {
        val sources = JSONObject()
        config.taskIds.forEach { id ->
            val completed = dao.runsForDefinition(id).filter { it.state == desired }
            sources.put(id, TaskCompletionCursor.baseline(completed, System.currentTimeMillis()).encode())
        }
        val baselineCursor = JSONObject().put("config", config.encode()).put("sources", sources).toString()
        db.owner.withTransaction {
            val live = db.triggers.get(trigger.id)
            if (live != null && live == trigger) db.triggers.save(live.copy(cursor = baselineCursor,
                detail = "已建立任务依赖基线，等待新的完成事件"))
        }
        return
    }
    val frontiers = linkedMapOf<String, TaskCompletionCursor>()
    val candidates = linkedMapOf<String, AgentTaskRunEntity>()
    for (sourceId in config.taskIds) {
        val completed = dao.runsForDefinition(sourceId).filter { it.state == desired }
        val raw = cursors.optString(sourceId)
        val frontier = TaskCompletionCursor.parse(raw)
            ?: completed.firstOrNull { it.id == raw }?.let { TaskCompletionCursor.legacy(it, completed) }
            ?: run {
                val reset = JSONObject().put("config", config.encode()).put("sources", JSONObject().apply {
                    config.taskIds.forEach { id -> put(id, TaskCompletionCursor.baseline(
                        dao.runsForDefinition(id).filter { it.state == desired }, System.currentTimeMillis()).encode()) }
                }).toString()
                db.owner.withTransaction {
                    val live = db.triggers.get(trigger.id)
                    if (live != null && live == trigger) db.triggers.save(live.copy(cursor = reset, detail = "已重建任务链基线，等待新的完成事件"))
                }
                return
            }
        frontiers[sourceId] = frontier
        completed.filter(frontier::accepts).minWithOrNull(compareBy<AgentTaskRunEntity> { it.finishedAt }.thenBy { it.id })
            ?.let { candidates[sourceId] = it }
    }
    val consumed = TaskDependencyConfig.selectCompletions(config.taskIds, candidates, config.mode)
    if (consumed != null) {
        val runIds = consumed.entries.associate { it.key to it.value.id }
        val advanced = JSONObject(cursors.toString()).apply {
            consumed.forEach { (sourceId, run) -> put(sourceId, frontiers.getValue(sourceId).advance(run).encode()) }
        }
        val next = JSONObject().put("config", config.encode()).put("sources", advanced).toString()
        val eventKey = runIds.toSortedMap().entries.joinToString("|") { "${it.key}:${it.value}" }
        val payload = JSONObject().put("sourceRuns", JSONObject(runIds)).put("mode", config.mode.name)
        fire(context, trigger, eventKey, payload, state, next)
    } else {
        val encoded = JSONObject().put("config", config.encode()).put("sources", JSONObject().apply {
            frontiers.forEach { (id, cursor) -> put(id, cursor.encode()) }
        }).toString()
        if (encoded != trigger.cursor) db.owner.withTransaction {
            val live = db.triggers.get(trigger.id)
            if (live != null && live == trigger) db.triggers.save(live.copy(cursor = encoded))
        }
    }
}
