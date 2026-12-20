package io.github.mangi.nexo.fork.projects

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

object ProjectWorkspaceRepository {
    data class Copy(val projectId: String, val runId: String, val relativePath: String, val createdAt: Long)
    private val sharedWorkspaceLock = Any()

    fun needsLegacyCopySelection(context: Context, projectId: String): Boolean = synchronized(sharedWorkspaceLock) {
        !context.getSharedPreferences("project_shared_workspaces", Context.MODE_PRIVATE).contains(projectId) &&
            copies(context, projectId).size > 1
    }

    /** Keep an existing single working copy in place so its files and Git history remain reachable. */
    internal fun sharedRunId(context: Context, projectId: String): String = synchronized(sharedWorkspaceLock) {
        val prefs = context.getSharedPreferences("project_shared_workspaces", Context.MODE_PRIVATE)
        prefs.getString(projectId, null)?.let { return@synchronized it }
        val existing = copies(context, projectId)
        check(existing.size <= 1) { "项目存在多个旧工作副本，请先选择需要保留的副本" }
        val selected = existing.singleOrNull()?.runId ?: "project:shared"
        check(prefs.edit().putString(projectId, selected).commit()) { "无法保存项目工作目录" }
        selected
    }
    /** Resolve an ambiguous legacy project without moving or deleting any working copy. */
    fun selectLegacyCopy(context: Context, projectId: String, runId: String) = synchronized(sharedWorkspaceLock) {
        val prefs = context.getSharedPreferences("project_shared_workspaces", Context.MODE_PRIVATE)
        check(!prefs.contains(projectId)) { "项目工作目录已经确定" }
        require(copies(context, projectId).any { it.runId == runId }) { "工作副本不存在" }
        check(prefs.edit().putString(projectId, runId).commit()) { "无法保存项目工作目录" }
    }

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
            val project = dao.project(binding.projectId)?.takeIf { it.source in setOf("SAF", "APP_WORKSPACE") && it.archivedAt == null }
                ?: return@withContext null
            ProjectWorkspace.open(context, project, sharedRunId(context, project.id), projectAvailable = {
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
        val shared = withContext(Dispatchers.IO) { sharedRunId(context, projectId) }
        return ProjectWorkspace.open(context, project, shared, projectAvailable = {
            runBlocking(Dispatchers.IO) { dao.project(projectId) }?.let { current ->
                current.archivedAt == null && current.rootIdentityKey == project.rootIdentityKey && current.source == project.source
            } == true
        })
    }
}
