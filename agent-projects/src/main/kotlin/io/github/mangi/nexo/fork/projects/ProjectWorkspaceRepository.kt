package io.github.mangi.nexo.fork.projects

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

object ProjectWorkspaceRepository {
    data class Copy(val projectId: String, val runId: String, val relativePath: String, val createdAt: Long)
    fun copies(context: Context, projectId: String): List<Copy> {
        val workspace = WorkspaceLayout.workspace(context.filesDir).canonicalFile
        val directory = ProjectWorkspace.projectDirectory(workspace, projectId)
        if (!directory.exists()) return emptyList()
        val roots = checkNotNull(directory.listFiles()) { "项目工作副本目录无法读取" }
        return roots.mapNotNull { root -> runCatching {
            if (!root.isDirectory || java.nio.file.Files.isSymbolicLink(root.toPath()) || root.name.startsWith('.')) return@runCatching null
            val manifest = java.io.File(root, "binding.json")
            val files = java.io.File(root, "files")
            if (!manifest.isFile || !files.isDirectory || manifest.length() > 2 * 1024 * 1024 ||
                java.nio.file.Files.isSymbolicLink(manifest.toPath()) || java.nio.file.Files.isSymbolicLink(files.toPath()) ||
                root.canonicalFile.parentFile != directory.canonicalFile || files.canonicalFile.parentFile != root.canonicalFile) return@runCatching null
            val record = org.json.JSONObject(manifest.readText())
            val runId = record.opt("run_id") as? String ?: return@runCatching null
            if (record.optString("project_id") != projectId || runId.isBlank() ||
                root.name != ProjectWorkspace.hash(runId)) return@runCatching null
            Copy(projectId, runId, files.relativeTo(workspace).invariantSeparatorsPath, manifest.lastModified())
        }.getOrNull()
        }.sortedByDescending { it.createdAt }.take(64)
    }
    suspend fun forConversation(context: Context, conversationId: String, dao: ProjectDao): ProjectWorkspace? =
        withContext(Dispatchers.IO) {
            require(conversationId.isNotBlank())
            val type = ProjectSubjectType.CONVERSATION
            val binding = dao.activeBinding(type, conversationId) ?: return@withContext null
            val project = dao.project(binding.projectId)?.takeIf { it.source == "SAF" && it.archivedAt == null }
                ?: return@withContext null
            ProjectWorkspace.open(context, project, "conversation:$conversationId", projectAvailable = {
                runBlocking(Dispatchers.IO) {
                    dao.activeBinding(type, conversationId) == binding &&
                        dao.project(binding.projectId)?.let {
                            it.archivedAt == null && it.source == project.source && it.rootIdentityKey == project.rootIdentityKey
                        } == true
                }
            })
        }

    suspend fun forRun(context: Context, projectId: String?, runId: String, dao: ProjectDao): ProjectWorkspace? {
        if (projectId == null) return null
        val project = withContext(Dispatchers.IO) { dao.project(projectId) } ?: error("项目已不存在")
        check(project.archivedAt == null) { "项目已归档" }
        return ProjectWorkspace.open(context, project, runId, projectAvailable = {
            runBlocking(Dispatchers.IO) { dao.project(projectId) }?.let { current ->
                current.archivedAt == null && current.rootIdentityKey == project.rootIdentityKey && current.source == project.source
            } == true
        })
    }
}
