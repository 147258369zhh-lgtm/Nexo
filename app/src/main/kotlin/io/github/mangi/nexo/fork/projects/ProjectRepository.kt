package io.github.mangi.nexo.fork.projects

import android.content.Context
import io.github.mangi.nexo.agent.runtime.ProjectGitAccounts
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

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

    /** Settings-only binding; credentials are validated by the vault and never stored here. */
    suspend fun bindGithubAccount(context: Context, projectId: String, entryId: String?,
        vault: CredentialVaultRepository = CredentialVaultRepository(context)) = withContext(Dispatchers.IO) {
        val project = NexoCoreDatabase.get(context).projectDao().project(projectId)
            ?: throw ProjectException("PROJECT_NOT_FOUND")
        if (project.archivedAt != null) throw ProjectException("PROJECT_NOT_ACTIVE")
        ProjectGitAccounts.bind(context, projectId, entryId, vault)
    }
}

internal suspend fun ProjectWorkspaceRepository.forRun(context: Context, projectId: String?, runId: String): ProjectWorkspace? {
    if (projectId == null) return null
    return forRun(context, projectId, runId, NexoCoreDatabase.get(context).projectDao())
}

/** Resolve the live binding and permission again for every UI action, including undo. */
internal suspend fun ProjectRepository.gitForConversation(context: Context, id: String, expectedProjectId: String? = null) =
    withContext(Dispatchers.IO) {
        val workspace = ProjectWorkspaceRepository.forConversation(context, id, NexoCoreDatabase.get(context).projectDao())
            ?: return@withContext null
        check(expectedProjectId == null || workspace.binding.projectId == expectedProjectId) { "项目关联已变更" }
        io.github.mangi.nexo.agent.runtime.runProjectGit(context, workspace) {
            io.github.mangi.nexo.agent.runtime.AgentRuntimePolicy.permissions(
                io.github.mangi.nexo.config.Prefs.localAgentPreferences(),
            ).terminalTools
        }
    }
