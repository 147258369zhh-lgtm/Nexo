package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload

/**
 * 兼容旧 handoff.payload（纯 definitionId）与新的外部归档负载：
 * 归档负载的 adapterPayload.task_id 才是任务定义 ID。
 */
fun scheduledTaskIdFromHandoffPayload(raw: String?): String {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return ""
    if (!value.startsWith("{")) return value
    val archive = AgentExternalArchivePayload.from(value) ?: return ""
    val payload = archive.adapterPayload
    if (!payload.optBoolean("scheduled_task") || payload.isNull("task_id")) return ""
    return payload.optString("task_id").trim()
}
