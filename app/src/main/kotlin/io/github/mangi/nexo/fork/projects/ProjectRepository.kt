package io.github.mangi.nexo.fork.projects

import android.content.Context
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.flow.first

internal object ProjectRepository : ProjectStore<NexoCoreDatabase>(
    databaseFor = { NexoCoreDatabase.get(it) },
    projectDao = NexoCoreDatabase::projectDao,
    conversationDao = NexoCoreDatabase::conversationDao,
) {
    override suspend fun meetingOptions(context: Context, activeOnly: Boolean): List<ProjectSubjectOption> =
        MeetingRepository.rooms(context).first().asSequence()
            .filter { !activeOnly || it.archivedAt == null }
            .map { ProjectSubjectOption(ProjectSubjectType.MEETING, it.id, it.title, it.updatedAt, null, null) }
            .toList()

    override suspend fun meetingExists(context: Context, id: String): Boolean =
        MeetingRepository.room(context, id).first() != null
}

internal suspend fun ProjectWorkspaceRepository.forRun(context: Context, projectId: String?, runId: String): ProjectWorkspace? {
    if (projectId == null) return null
    return forRun(context, projectId, runId, NexoCoreDatabase.get(context).projectDao())
}
