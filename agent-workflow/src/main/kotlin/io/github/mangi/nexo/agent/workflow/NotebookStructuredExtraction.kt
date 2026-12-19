package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.fork.tasks.AgentScheduleKind
import io.github.mangi.nexo.fork.tasks.AgentScheduleRule
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import org.json.JSONObject

data class NotebookExtractedMemory(
    val id: String,
    val layer: String,
    val topic: String,
    val content: String,
    val sourceNoteId: String = "",
) {
    val normalizedLayer: String get() = layer.takeIf { it in memoryLayers } ?: "long_term"

    val layerLabel: String
        get() = when (layer) {
            "core" -> "核心偏好"
            "project" -> "项目资料"
            "working" -> "近期动态"
            else -> "长期记忆"
        }
}

data class NotebookExtractedTask(
    val id: String,
    val title: String,
    val prompt: String,
    val scheduleKind: AgentScheduleKind,
    val hour: Int,
    val minute: Int,
    val weekdaysMask: Int = 0b0111111,
    val intervalMinutes: Long = 120L,
    val dueAtEpochMs: Long? = null,
) {
    // The saved time picker edits hour/minute via copy(), so keep the selected date but
    // use the edited time for both presentation and dispatch.
    fun explicitOnceTime(zone: ZoneId): ZonedDateTime? = dueAtEpochMs?.let {
        val original = Instant.ofEpochMilli(it).atZone(zone)
        ZonedDateTime.ofLocal(original.toLocalDate().atTime(hour, minute), zone, original.offset)
    }

    fun scheduleRule(now: ZonedDateTime): AgentScheduleRule {
        val zone = now.zone
        val nowMs = now.toInstant().toEpochMilli()
        val time = LocalTime.of(hour, minute)
        return when (scheduleKind) {
            AgentScheduleKind.DAILY -> AgentScheduleRule(
                kind = AgentScheduleKind.DAILY,
                startAt = nowMs,
                localHour = time.hour,
                localMinute = time.minute,
                timeZoneId = zone.id,
            )
            AgentScheduleKind.WEEKLY -> AgentScheduleRule(
                kind = AgentScheduleKind.WEEKLY,
                startAt = nowMs,
                localHour = time.hour,
                localMinute = time.minute,
                weekdaysMask = weekdaysMask,
                timeZoneId = zone.id,
            )
            AgentScheduleKind.INTERVAL -> AgentScheduleRule(
                kind = AgentScheduleKind.INTERVAL,
                startAt = nowMs + 60_000L,
                intervalMinutes = intervalMinutes.coerceIn(15L, 1440L),
                timeZoneId = zone.id,
            )
            AgentScheduleKind.ONCE -> {
                val due = explicitOnceTime(zone) ?: now.toLocalDate().atTime(time).atZone(zone)
                    .let { if (it.isAfter(now.plusSeconds(30))) it else it.plusDays(1) }
                require(due.isAfter(now.plusSeconds(15))) { "任务时间已过，请调整时间后重试" }
                AgentScheduleRule(AgentScheduleKind.ONCE, due.toInstant().toEpochMilli(), timeZoneId = zone.id)
            }
            AgentScheduleKind.MONTHLY -> error("不支持从记事本提取每月任务")
        }
    }

    fun scheduleSummary(): String {
        val hm = "%02d:%02d".format(hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        return when (scheduleKind) {
            AgentScheduleKind.DAILY -> "每天 $hm"
            AgentScheduleKind.WEEKLY -> "每周指定日 $hm"
            AgentScheduleKind.INTERVAL -> "每 ${intervalMinutes.coerceAtLeast(15)} 分钟"
            AgentScheduleKind.MONTHLY -> "每月 $hm"
            AgentScheduleKind.ONCE -> explicitOnceTime(ZoneId.systemDefault())?.let {
                it.format(DateTimeFormatter.ofPattern("MM-dd HH:mm")) + " 单次执行"
            } ?: "今天/明天 $hm"
        }
    }
}

data class NotebookExtractedReminder(
    val id: String,
    val content: String,
    val dueAtEpochMs: Long,
) {
    fun formattedDueTime(): String {
        val zone = ZoneId.systemDefault()
        val dt = Instant.ofEpochMilli(dueAtEpochMs).atZone(zone)
        val today = LocalDate.now(zone)
        val prefix = when (dt.toLocalDate()) {
            today -> "今天"
            today.plusDays(1) -> "明天"
            today.plusDays(2) -> "后天"
            else -> dt.format(DateTimeFormatter.ofPattern("MM月dd日"))
        }
        return "$prefix ${dt.format(DateTimeFormatter.ofPattern("HH:mm"))}"
    }
}

data class NotebookStructuredExtraction(
    val overview: String,
    val memories: List<NotebookExtractedMemory>,
    val tasks: List<NotebookExtractedTask>,
    val reminders: List<NotebookExtractedReminder>,
    val sources: List<NotebookAiSource>,
)

private val memoryLayers = setOf("core", "project", "long_term", "working")
private val extractionDateTime = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT)

fun parseStructuredExtraction(
    raw: String,
    sources: List<NotebookAiSource>,
    zone: ZoneId = ZoneId.systemDefault(),
    nowMs: Long = System.currentTimeMillis(),
): NotebookStructuredExtraction {
    val text = raw.trim()
    val start = text.indexOf('{')
    val end = text.lastIndexOf('}')
    val root = if (start in 0..<end) runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull() else null
    if (root == null) return NotebookStructuredExtraction(
        text.take(300).ifBlank { "已完成分析，未识别到结构化条目" }, emptyList(), emptyList(), emptyList(), sources,
    )

    val memories = root.extractedItems("memories", 10) { idx, obj ->
        val topic = obj.text("topic").take(60)
        val content = obj.text("content").take(800)
        if (topic.isBlank() || content.isBlank()) return@extractedItems null
        val layer = obj.text("layer").lowercase().takeIf { it in memoryLayers } ?: "long_term"
        val source = sources.getOrNull(obj.optInt("source", 0) - 1) ?: sources.singleOrNull()
        NotebookExtractedMemory("mem-$idx-${topic.hashCode()}", layer, topic, content, source?.id.orEmpty())
    }

    val tasks = root.extractedItems("tasks", 8) { idx, obj ->
        val title = obj.text("title").take(80)
        val prompt = obj.text("prompt").take(2000)
        if (title.isBlank() || prompt.isBlank()) return@extractedItems null
        val schedule = obj.text("schedule").uppercase()
        val kind = AgentScheduleKind.entries.firstOrNull { it.name == schedule && it != AgentScheduleKind.MONTHLY }
            ?: return@extractedItems null
        val hour = obj.optInt("hour", -1)
        val minute = obj.optInt("minute", -1)
        if (kind != AgentScheduleKind.INTERVAL && (hour !in 0..23 || minute !in 0..59)) return@extractedItems null
        val mask = obj.optInt("weekdaysMask", 0)
        if (kind == AgentScheduleKind.WEEKLY && mask !in 1..127) return@extractedItems null
        val interval = obj.optLong("intervalMinutes", 0L)
        if (kind == AgentScheduleKind.INTERVAL && interval !in 15L..1440L) return@extractedItems null
        val date = obj.text("date")
        val onceMs = if (kind == AgentScheduleKind.ONCE && date.isNotBlank()) {
            runCatching { LocalDate.parse(date).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli() }
                .getOrNull()?.takeIf { it > nowMs } ?: return@extractedItems null
        } else null
        NotebookExtractedTask("task-$idx-${title.hashCode()}", title, prompt, kind,
            hour.coerceIn(0, 23), minute.coerceIn(0, 59), mask, interval, onceMs)
    }

    val tomorrow = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().plusDays(1).atTime(9, 0)
    val reminders = root.extractedItems("reminders", 10) { idx, obj ->
        val content = obj.text("content").take(160)
        if (content.isBlank()) return@extractedItems null
        val textTime = obj.text("dateTime").replace('T', ' ')
        val due = if (textTime.isBlank()) tomorrow else {
            runCatching { LocalDateTime.parse(textTime, extractionDateTime) }.getOrNull()
                ?: return@extractedItems null
        }
        val dueMs = due.atZone(zone).toInstant().toEpochMilli()
        if (dueMs <= nowMs) return@extractedItems null
        NotebookExtractedReminder("rem-$idx-${content.hashCode()}", content, dueMs)
    }

    val overview = root.text("overview").take(300).ifBlank {
        if (memories.isEmpty() && tasks.isEmpty() && reminders.isEmpty()) "分析完成，暂未发现需要单独沉淀的记忆、定时任务或提醒"
        else "已提取 ${memories.size} 条记忆、${tasks.size} 项定时任务、${reminders.size} 条提醒"
    }
    return NotebookStructuredExtraction(overview, memories, tasks, reminders, sources)
}

private fun JSONObject.text(key: String): String = (opt(key) as? String)?.trim().orEmpty()

private inline fun <T : Any> JSONObject.extractedItems(
    key: String,
    limit: Int,
    parse: (Int, JSONObject) -> T?,
): List<T> {
    val array = optJSONArray(key) ?: return emptyList()
    return (0 until minOf(array.length(), limit)).mapNotNull { idx ->
        array.optJSONObject(idx)?.let { parse(idx, it) }
    }
}
