package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.tasks.AgentTaskCoordinator.Companion.MATCH_WINDOW
import java.util.UUID
import org.json.JSONObject

internal suspend fun AutomationTriggerEngine.limitReached(db: AutomationEventStore, definition: AgentTaskDefinitionEntity, spec: AutomationSpec, now: Long) =
    db.tasks.runsForDefinition(definition.id).count { it.createdAt > now - 86400000 &&
        (it.idempotencyKey.startsWith("event:") || it.idempotencyKey.startsWith("and:")) } >= spec.maxEventRunsPerDay

/** Only AND; persist and consume one occurrence of each event in the same transaction as enqueue. */
internal suspend fun AutomationTriggerEngine.tryCombined(db: AutomationEventStore, definition: AgentTaskDefinitionEntity,
    schedule: AgentTaskScheduleEntity?, rows: List<AutomationTriggerEntity>, spec: AutomationSpec,
    state: AutomationState, now: Long) {
    val dao = db.tasks
    val rule = schedule?.toRule()
    val slot = rule?.let { TaskScheduleCalculator.nextOccurrence(it, now - MATCH_WINDOW - 1) }
        ?.takeIf { it <= now }
    if (schedule?.nextRunAt?.let { it <= now } == true && rule != null) {
        dao.updateSchedule(schedule.copy(nextRunAt = TaskScheduleCalculator.nextOccurrence(rule, now), updatedAt = now))
    }
    val reason = when {
        rows.any { it.matchedAt?.let { at -> now - at in 0..MATCH_WINDOW } != true } -> "等待全部所选事件在 5 分钟内发生"
        schedule != null && (slot == null || rows.any { kotlin.math.abs(it.matchedAt!! - slot) > MATCH_WINDOW }) -> "等待匹配的计划时间"
        else -> spec.condition.mismatch(state)
    }
    if (reason != null) {
        for (row in rows) {
            val at = row.matchedAt?.takeIf { now - it in 0..MATCH_WINDOW }
            if (row.detail != reason || row.matchedAt != at) db.triggers.save(row.copy(matchedAt = at, matchedPayload = row.matchedPayload.takeIf { at != null }, detail = reason))
        }
        return
    }
    if (limitReached(db, definition, spec, now)) {
        rows.forEach { db.triggers.save(it.copy(matchedAt = null, matchedPayload = null, detail = "已达到每日事件运行上限")) }
        return
    }
    val runId = UUID.randomUUID().toString()
    val key = if (schedule != null) "and:${schedule.id}:$slot" else "and:${definition.id}:" + eventDigest(
        org.json.JSONArray(rows.sortedBy { it.id }.map { org.json.JSONArray().put(it.id).put(it.cursor) }).toString().toByteArray(),
    )
    val inserted = dao.insertRunIfAbsent(AgentTaskRunEntity(id = runId, definitionId = definition.id,
        scheduleId = schedule?.id, scheduledFor = slot ?: now, attempt = 1, idempotencyKey = key,
        state = AgentTaskState.QUEUED, createdAt = now, updatedAt = now))
    if (inserted >= 0) {
        val byTime = rows.sortedByDescending { it.matchedAt }
        val data = byTime.map { row ->
            val payload = JSONObject(row.matchedPayload ?: "{}")
            AutomationNotificationPrivacy.upgradeStored(row.type, payload, spec).put("type", row.type)
        }
        // Keep the newest file event as the primary file input for the existing one-file importer.
        val primary = data.firstOrNull { it.has("fileUri") } ?: data.first()
        val receipt = JSONObject(primary.toString()).put("matchedEvents", org.json.JSONArray(rows.map { it.type }))
        if (data.size > 1) receipt.put("eventData", org.json.JSONArray(data))
        dao.appendEvent(runId, "TRIGGER", receipt.toString(), now)
    }
    rows.forEach { db.triggers.save(it.copy(matchedAt = null, matchedPayload = null, lastFiredAt = now, detail = "全部条件已匹配")) }
}
