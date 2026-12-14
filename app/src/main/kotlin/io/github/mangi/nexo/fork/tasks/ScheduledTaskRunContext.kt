package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 自动任务运行触发来源，用于运行期系统引导与通知展示。 */
internal enum class ScheduledTaskTriggerSource(val wire: String, val label: String) {
    SCHEDULE("schedule", "按计划定时触发"),
    MANUAL("manual", "用户手动触发"),
    EVENT("event", "设备或应用事件触发"),
    CONDITION("condition", "条件组合触发"),
    UNKNOWN("unknown", "自动触发");

    companion object {
        fun fromRun(idempotencyKey: String, scheduleId: String?): ScheduledTaskTriggerSource {
            val base = idempotencyKey.substringBefore(":retry:")
            return when {
                base.startsWith("manual:") -> MANUAL
                base.startsWith("schedule:") -> SCHEDULE
                base.startsWith("event:") -> EVENT
                base.startsWith("and:") -> CONDITION
                scheduleId != null -> SCHEDULE
                else -> UNKNOWN
            }
        }

        fun fromWire(raw: String?): ScheduledTaskTriggerSource =
            entries.firstOrNull { it.wire == raw?.trim()?.lowercase() } ?: UNKNOWN
    }
}

/** 运行期注入到模型侧的任务上下文；以 adapterPayload 形式存进外部归档负载。 */
internal data class ScheduledTaskRunContext(
    val taskId: String,
    val taskName: String,
    val runId: String,
    val triggerSource: ScheduledTaskTriggerSource,
    val deliveryMode: AutomationDeliveryMode,
    val sessionMode: AutomationSessionMode,
    val memo: String = "",
    val scheduledForAt: Long = 0L,
    val startedAt: Long = 0L,
) {
    fun toAdapterPayload(): JSONObject = JSONObject()
        .put("scheduled_task", true)
        .put("task_id", taskId)
        .put("task_name", taskName)
        .put("run_id", runId)
        .put("trigger_source", triggerSource.wire)
        .put("delivery_mode", deliveryMode.wire)
        .put("session_mode", sessionMode.wire)
        .put("memo", memo)
        .put("scheduled_for_at", scheduledForAt)
        .put("started_at", startedAt)

    fun buildSystemGuidance(nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEE)", Locale.CHINA))
        val delivery = when (deliveryMode) {
            AutomationDeliveryMode.ALWAYS ->
                "本次完成后会自动把结果通知给用户。请直接输出简洁、完整、面向用户的结论；如需补充一句通知摘要，可调用 scheduled_task_report(outcome=\"deliver\", summary=\"…\")。"
            AutomationDeliveryMode.ON_CHANGE ->
                "只有在结果发生变化或需要用户知晓时才通知用户。若本次检查/执行没有发现需要告知用户的变化，请调用 scheduled_task_report(outcome=\"no_change\", summary=\"…\") 说明检查了什么、为何无变化；若有变化，调用 scheduled_task_report(outcome=\"deliver\", summary=\"…\") 给出一句面向用户的摘要。"
            AutomationDeliveryMode.SILENT ->
                "本次结果只归档、不发送通知；仍可调用 scheduled_task_report(outcome=\"deliver\", summary=\"…\") 记录一句结论摘要，方便用户回看。"
        }
        val output = when (sessionMode) {
            AutomationSessionMode.ISOLATED -> "本次结果会作为一次独立运行归档，不会打断用户的当前对话。"
            AutomationSessionMode.DEDICATED -> "本次结果会写入该任务的专属对话，用户可在对话列表中回看历次结果。"
        }
        val memoBlock = memo.trim().takeIf { it.isNotEmpty() }
            ?.let { "\n\n<scheduled_task_memo>\n${it.take(ScheduledTaskContext.MAX_MEMO_CHARS)}\n</scheduled_task_memo>" }
            .orEmpty()
        val reportHint = if (deliveryMode == AutomationDeliveryMode.ON_CHANGE) {
            "scheduled_task_report(outcome: deliver|no_change, summary 不超过 300 字)"
        } else {
            "scheduled_task_report(outcome: deliver, summary 不超过 300 字)"
        }
        return buildString {
            append("【无人值守自动任务模式】\n")
            append("你正在执行自动任务「${taskName.ifBlank { "未命名任务" }}」（任务 ID: $taskId），触发方式：${triggerSource.label}。\n")
            append("当前本地时间：$now\n")
            append(delivery).append("\n")
            append(output).append("\n")
            append("可用工具：$reportHint 上报本次结论；")
            append("scheduled_task_update_memo(content 不超过 ${ScheduledTaskContext.MAX_MEMO_CHARS} 字) 维护任务小记事本，用于记录长期关注的线索、上次结论或下次要对比的基线；不需要更新时不要调用。\n")
            append("运行期间不能创建、修改、暂停或触发其它自动任务；不要向用户提问或等待确认，无法完成时直接说明原因。")
            append(memoBlock)
        }
    }

    companion object {
        fun fromAdapterPayload(payload: JSONObject?): ScheduledTaskRunContext? {
            val json = payload ?: return null
            if (!json.optBoolean("scheduled_task")) return null
            val taskId = json.optString("task_id").trim()
            if (taskId.isEmpty()) return null
            return ScheduledTaskRunContext(
                taskId = taskId,
                taskName = json.optString("task_name"),
                runId = json.optString("run_id"),
                triggerSource = ScheduledTaskTriggerSource.fromWire(json.optString("trigger_source")),
                deliveryMode = AutomationDeliveryMode.fromWire(json.optString("delivery_mode"))
                    ?: AutomationDeliveryMode.ALWAYS,
                sessionMode = AutomationSessionMode.fromWire(json.optString("session_mode"))
                    ?: AutomationSessionMode.ISOLATED,
                memo = json.optString("memo"),
                scheduledForAt = json.optLong("scheduled_for_at"),
                startedAt = json.optLong("started_at"),
            )
        }

        fun fromAdapterPayload(raw: String?): ScheduledTaskRunContext? =
            raw?.trim()?.takeIf { it.startsWith("{") }
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?.let(::fromAdapterPayload)

        fun archiveKey(definitionId: String, taskRunId: String, sessionMode: AutomationSessionMode): String =
            if (sessionMode == AutomationSessionMode.DEDICATED) "task-$definitionId" else taskRunId
    }
}

internal object ScheduledTaskContext {
    const val MAX_MEMO_CHARS = 16_000
    const val MAX_REPORT_SUMMARY_CHARS = 300
}

/**
 * 兼容旧 handoff.payload（纯 definitionId）与新的外部归档负载：
 * 归档负载的 adapterPayload.task_id 才是任务定义 ID。
 */
internal fun scheduledTaskIdFromHandoffPayload(raw: String?): String {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return ""
    if (!value.startsWith("{")) return value
    val archive = AgentExternalArchivePayload.from(value) ?: return ""
    return ScheduledTaskRunContext.fromAdapterPayload(archive.adapterPayload)?.taskId.orEmpty()
}
