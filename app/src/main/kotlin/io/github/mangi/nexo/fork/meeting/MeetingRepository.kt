package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.accessibility.textResource
import io.github.mangi.nexo.agent.model.AgentSensitiveToolPolicy
import io.github.mangi.nexo.agent.model.AutomaticTitleGenerator
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.mangi.nexo.fork.jobs.jobKernelForContext
import kotlinx.coroutines.flow.Flow

internal object MeetingRepository : MeetingStore<MeetingDatabase>(
    databaseFor = { MeetingDatabase.get(it) },
    meetingDao = MeetingDatabase::meetingDao,
    running = { MeetingRunCoordinator.isRunning(it) },
    backupActive = { NexoBackupOperations.dataOperationActive },
    sanitizeTitle = { AutomaticTitleGenerator.sanitize(it) },
    accessibilityText = { context, phase ->
        context.getString(R.string.accessibility_wait_title) + "\n" + context.getString(phase.textResource())
    },
    toolText = { context, tool ->
        val phaseLabel = context.getString(when (tool.phase) {
            MeetingToolPhase.RUNNING -> R.string.tool_status_running
            MeetingToolPhase.SUCCESS -> R.string.tool_status_success
            MeetingToolPhase.FAILED -> R.string.tool_status_failed
            MeetingToolPhase.UNKNOWN, MeetingToolPhase.INTERRUPTED -> R.string.tool_status_unknown
        })
        buildString {
            append(tool.name).append(" · ").append(phaseLabel)
            if (AgentSensitiveToolPolicy.isSensitive(tool.name)) append("\n").append(context.getString(R.string.meeting_tool_sensitive_hidden))
            tool.arguments.takeIf(String::isNotBlank)?.let { append("\n").append(it) }
            tool.command?.takeIf(String::isNotBlank)?.let { append("\n").append(it) }
            tool.result?.takeIf(String::isNotBlank)?.let { append("\n").append(it) }
            if (tool.phase == MeetingToolPhase.INTERRUPTED) append("\n").append(context.getString(R.string.meeting_tool_interrupted))
        }
    },
) {
    val activeRoomIds: Flow<Set<String>> get() = MeetingRunCoordinator.activeRoomIds

    suspend fun recoverInterruptedRuns(
        context: Context,
        jobKernel: NexoJobKernel = jobKernelForContext(context),
    ): Int = recoverInterruptedRooms(context, jobKernel)
}
