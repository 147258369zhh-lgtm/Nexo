package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import org.json.JSONObject

object ToolReceiptEvidence {
    private val settledStatuses = setOf("", "ok", "success", "succeeded", "complete", "completed", "done")

    private val completedTaskStatuses = settledStatuses - ""
    private val unresolvedStatuses = setOf(
        "pending", "queued", "submitted", "waiting", "running", "waiting_for_approval", "in_progress",
        "unconfirmed", "failed", "unknown", "cancelled", "canceled", "timed_out", "not_executed",
    )

    fun confirmedResult(result: AgentToolProtocol.ToolResult): Boolean =
        verified(result, forSkill = true)

    internal fun verifiedForWorkflow(result: AgentToolProtocol.ToolResult): Boolean =
        verified(result, forSkill = false)

    private fun verified(result: AgentToolProtocol.ToolResult, forSkill: Boolean): Boolean {
        // A local artifact can prove a non-JSON result, but cannot settle a pending remote task.
        val localProof = !forSkill && result.artifacts.isNotEmpty()
        val json = runCatching { JSONObject(result.content) }.getOrNull() ?: return localProof
        if (!json.optBoolean("ok", localProof && !json.has("ok")) ||
            json.optBoolean("outcome_unknown") || json.optBoolean("pending") || json.optBoolean("running")
        ) return false
        if (json.has("exit_code") && json.optInt("exit_code", -1) != 0) return false
        if (json.has("task_status") && json.optString("task_status").trim().lowercase() !in completedTaskStatuses) {
            return false
        }
        val status = json.optString("status").trim().lowercase()
        return if (forSkill) status in settledStatuses else status !in unresolvedStatuses
    }

    fun settingsReceipt(arguments: String, result: String): String? = runCatching {
        val args = JSONObject(arguments)
        val setting = args.optString("id").trim()
        if (!args.optString("action").trim().equals("execute", ignoreCase = true) || !setting.startsWith("settings.")) {
            return@runCatching null
        }
        val response = JSONObject(result)
        response.optString("auditId").takeIf {
            it.length == 36 && response.optBoolean("ok") && response.optString("id") == setting
        }
    }.getOrNull()
}

internal fun AgentToolTraceFormatter.finishedEvent(
    round: Int,
    toolCall: AgentToolProtocol.ToolCall,
    result: AgentToolProtocol.ToolResult,
): AgentEvent.ToolFinished {
    val artifact = if (toolCall.name in setOf("write_file", "edit_file", "copy_file", "move_file", "voice_synthesize", "deliver_file")) runCatching { JSONObject(result.content) }
        .getOrNull()?.takeIf { it.optBoolean("ok") && it.optString("artifact_id").matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")) }
        else null
    val artifacts = result.artifacts.ifEmpty { artifact?.let {
        listOf(io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference(it.getString("artifact_id"),
            it.optString("path").substringAfterLast('/').substringAfterLast('\\').take(255).ifBlank { "文件" },
            io.github.mangi.nexo.data.repository.NexoArtifactMedia.mimeType(it.optString("mime_type"), it.optString("path"))))
    }.orEmpty() }
    val workflow = if (toolCall.name in setOf("plan_manage", "goal_manage", "notepad_manage"))
        runCatching { JSONObject(result.content) }.getOrNull()?.takeIf { it.optBoolean("ok") }
            ?.optString("execution_reference")?.takeIf {
                it.matches(Regex("nexo-workflow://[a-f0-9]{64}/(?:plan|goal|notepad)/[a-f0-9]{64}"))
            } else null
    return AgentEvent.ToolFinished(
            round = round,
            toolCallId = toolCall.id,
            name = toolCall.name,
            resultSummary = summarizeResult(toolCall.name, result),
            imageCount = result.images.size,
            imageBytes = result.images.sumOf { it.bytes },
            success = isSuccessResult(result),
            effectUnknown = isUnconfirmedResult(result),
            failureCode = failureCode(result),
            command = result.command,
            artifactId = artifacts.firstOrNull()?.id,
            artifactName = artifacts.firstOrNull()?.name,
            artifacts = artifacts,
            workflowReference = workflow,
            settingsAuditId = if (toolCall.name == "nexo_control") {
                ToolReceiptEvidence.settingsReceipt(toolCall.argumentsJson, result.content)
            } else null,
            verifiedGuiDisplay = verifiedGuiDisplay(toolCall.name, result),
            confirmedForSkill = ToolReceiptEvidence.confirmedResult(result),
            verifiedCsvTotals = toolCall.name == "read_file" && result.content.length <= 32_768 &&
                runCatching { JSONObject(toolCall.argumentsJson).optJSONObject("csv_summary") != null &&
                    AgentFileResultFormatter.balancedCsvSummary(JSONObject(result.content)) }.getOrDefault(false),
        )
}
