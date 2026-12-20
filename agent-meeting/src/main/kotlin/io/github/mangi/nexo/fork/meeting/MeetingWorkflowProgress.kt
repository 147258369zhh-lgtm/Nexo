package io.github.mangi.nexo.fork.meeting

import org.json.JSONObject

class MeetingWorkflowProgress internal constructor(
    val workflow: MeetingWorkflowTemplate,
    val activeStage: MeetingWorkflowStage,
    val completedStageIds: Set<String>,
    val skippedStageIds: Set<String>,
    val failedStageIds: Set<String>,
    val hasFailure: Boolean,
    val allCompleted: Boolean,
    val workflowCompleted: Boolean,
)

fun MeetingRoomUiState.workflowTemplate(): MeetingWorkflowTemplate? =
    room.workflowSnapshotJson?.takeIf(String::isNotBlank)
        ?.let { raw -> runCatching { MeetingWorkflowTemplate.decode(raw) }.getOrNull() }

fun MeetingRoomUiState.workflowProgress(): MeetingWorkflowProgress? {
    val workflow = workflowTemplate()?.takeIf { it.stages.isNotEmpty() } ?: return null
    val resetBarrierId = timelineEvents
        .asSequence()
        .filter { it.roomId == room.id && it.type in setOf("workflow_template_changed", "workflow_round_reset") }
        .maxOfOrNull { it.id } ?: Long.MIN_VALUE
    val checkpoints = parseLatestRunCheckpoints(timelineEvents, room.id, afterEventId = resetBarrierId)
    val totalStages = workflow.stages.size
    val validStageIds = workflow.stages.mapTo(hashSetOf()) { it.id }
    val completedStageIds = checkpoints
        .filter { it.stageId in validStageIds && it.state in COMPLETED_STATES }
        .mapTo(linkedSetOf()) { it.stageId }
    val skippedStageIds = checkpoints
        .filter { it.stageId in validStageIds && it.state in SKIPPED_STATES }
        .mapTo(linkedSetOf()) { it.stageId }
    val failedStageIds = checkpoints
        .filter { it.stageId in validStageIds && it.state in FAILED_STATES }
        .mapTo(linkedSetOf()) { it.stageId }
    val latestStageCheckpoint = checkpoints.lastOrNull { cp ->
        cp.stageId in validStageIds
    }
    val failedCheckpoint = checkpoints.lastOrNull {
        it.state in FAILED_STATES
    }
    val runFinishedCompleted = checkpoints.any { it.stageId == "run" && it.state == "completed" }
    val runDelivered = checkpoints.any { it.stageId == "run" && it.state in setOf("completed", "partial") }
    val activeStage = latestStageCheckpoint?.let { cp ->
        workflow.stages.firstOrNull { it.id == cp.stageId }
    } ?: workflow.stages.firstOrNull { it.id !in completedStageIds } ?: workflow.stages.last()

    val allCompleted = completedStageIds.size >= totalStages ||
        runFinishedCompleted ||
        (latestSummary != null && !isRunning && !isFailed && failedCheckpoint == null && checkpoints.isNotEmpty())
    return MeetingWorkflowProgress(
        workflow, activeStage, completedStageIds, skippedStageIds, failedStageIds,
        hasFailure = failedCheckpoint != null,
        allCompleted = allCompleted,
        workflowCompleted = !isRunning && (allCompleted || runDelivered),
    )
}

private const val CHECKPOINT_PREFIX = "workflow_checkpoint:"
private val COMPLETED_STATES = setOf(
    "committed",
    "completed",
    "done",
    "skipped",
    "skipped_not_needed",
    "passed",
)
private val SKIPPED_STATES = setOf("skipped", "skipped_not_needed")
private val FAILED_STATES = setOf(
    "failed",
    "interrupted",
    "cancelled",
    "blocked",
    "blocked_missing_input",
    "blocked_dependency",
    "blocked_invalid_graph",
)

private data class WorkflowCheckpoint(
    val runId: String,
    val stageId: String,
    val state: String,
)

private fun parseLatestRunCheckpoints(
    events: List<MeetingEventEntity>,
    roomId: String,
    afterEventId: Long = Long.MIN_VALUE,
): List<WorkflowCheckpoint> {
    val parsed = events
        .asSequence()
        .filter { it.roomId == roomId && it.id > afterEventId && it.type.startsWith(CHECKPOINT_PREFIX) }
        .sortedBy { it.id }
        .mapNotNull { event ->
            val payload = runCatching { JSONObject(event.payloadJson) }.getOrNull()
            val parts = event.type.removePrefix(CHECKPOINT_PREFIX).split(':')
            val runId = payload?.optString("run_id").orEmpty().ifBlank { parts.getOrNull(0).orEmpty() }
            val stageId = payload?.optString("stage_id").orEmpty().ifBlank { parts.getOrNull(1).orEmpty() }
            val state = payload?.optString("state").orEmpty().ifBlank { parts.getOrNull(3).orEmpty() }
            if (runId.isBlank() || stageId.isBlank()) null
            else WorkflowCheckpoint(runId = runId, stageId = stageId, state = state.lowercase())
        }
        .toList()
    val latestRunId = parsed.lastOrNull()?.runId ?: return emptyList()
    return parsed.filter { it.runId == latestRunId }
}
