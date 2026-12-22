package io.github.mangi.nexo.fork.projects

import android.content.Context
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.mangi.nexo.agent.runtime.AgentRuntimePolicy
import io.github.mangi.nexo.agent.runtime.runProjectGit
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.repository.ToolBoundaryPreferencesStore
import io.github.mangi.nexo.agent.model.AutomaticTitleGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal suspend fun ProjectRepository.workspaceForConversation(context: Context, id: String): ProjectWorkspace? =
    ProjectWorkspaceRepository.forConversation(context, id, NexoCoreDatabase.get(context).projectDao())

internal suspend fun ProjectRepository.developmentProject(context: Context, draft: ProjectDraft): ProjectEntity =
    withContext(Dispatchers.IO) {
        val existing = projects(context).first().firstOrNull { it.rootIdentityKey == draft.rootIdentityKey }
        check(existing?.archivedAt == null) { "请先恢复已归档的项目" }
        val id = existing?.id ?: create(context, draft)
        checkNotNull(project(context, id).first())
    }

internal suspend fun ProjectRepository.prepareDevelopment(context: Context, project: ProjectEntity) =
    withContext(Dispatchers.IO) {
        val workspace = checkNotNull(ProjectWorkspaceRepository.forRun(context, project.id, "setup"))
        workspace.ensurePrepared()
        // Local projects can use files without a terminal. Git init is available in the workbench.
        if (project.source == "APP_WORKSPACE" && project.providerId == "github") {
            val root = java.io.File(workspace.binding.hostPath)
            val git = java.io.File(root, ".git")
            if (!git.isDirectory || !java.io.File(git, "HEAD").isFile) {
                val session = runProjectGit(context, workspace) {
                    AgentRuntimePolicy.permissions(Prefs.localAgentPreferences()).terminalTools
                }
                session.perform("clone", project.rootDisplayName)
            }
        }
    }

internal suspend fun ProjectGitSession.commitSubject(context: Context, selection: String?): String = withContext(Dispatchers.IO) {
    check(ToolBoundaryPreferencesStore.processingScope(context) != ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY) {
        "仅本机处理模式下请手动填写提交说明"
    }
    val config = checkNotNull(RuntimeConfigRepository.runtimeConfigForSelection(selection)) { "请先选择可用的模型" }
    val stat = perform("stat")
    check(stat.isNotBlank()) { "暂无可总结的变更，请先暂存新文件" }
    checkNotNull(AutomaticTitleGenerator().generate(config, "项目变更统计", stat, commitSubject = true)) {
        "当前模型未能生成提交说明，可手动填写"
    }
}
