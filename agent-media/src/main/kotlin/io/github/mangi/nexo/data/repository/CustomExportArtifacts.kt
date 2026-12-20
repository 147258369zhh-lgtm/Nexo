package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.util.UUID

/** Records files created by explicit export operations, never input media. */
object CustomExportArtifacts {
    fun record(context: Context, path: String, label: String, kind: String, location: String,
        mediaType: String, sizeBytes: Long?): String {
        val owner = RunExecutionScope.current()?.executionIdentity
        val session = owner?.sessionId?.value
        val task = owner?.taskId?.value
        val subject = when {
            session != null && owner?.source in setOf(RunSource.MEETING_HOST, RunSource.MEETING_PARTICIPANT) -> "meeting" to session
            session != null -> "conversation" to session
            task != null -> "task" to task
            else -> null
        }
        val now = System.currentTimeMillis()
        return NexoArtifactLedger(context).register(ArtifactRecord(
            id = "export-${UUID.randomUUID()}", runId = owner?.runId?.value ?: "manual-export-${UUID.randomUUID()}",
            path = path, label = label, kind = kind, status = ArtifactStatus.VERIFIED,
            createdAt = now, verifiedAt = now, projectId = owner?.projectId,
            subjectType = subject?.first, subjectId = subject?.second, location = location,
            mediaType = mediaType, sizeBytes = sizeBytes,
        ), exported = true).id
    }

    fun markExported(context: Context, id: String): Boolean = WorkspaceArtifactStore(context).markExported(id)
}
