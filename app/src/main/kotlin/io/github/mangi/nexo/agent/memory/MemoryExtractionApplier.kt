package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.fork.projects.ProjectSubjectType
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** Resolves active projects and legacy project bindings for memory requests. */
internal object MemoryExtractionApplier {

    suspend fun resolveEffectiveScopes(
        context: Context,
        scopes: List<AgentMemoryScope>,
    ): List<AgentMemoryScope> {
        val distinct = scopes.distinctBy { it.key }
        if (distinct.any { it.type == AgentMemoryScopeType.PROJECT }) return distinct
        val subject = distinct.lastOrNull {
            it.type == AgentMemoryScopeType.CONVERSATION || it.type == AgentMemoryScopeType.MEETING
        } ?: return distinct
        val projectId = resolveRepoProjectId(context, subject) ?: return distinct
        val projectScope = AgentMemoryScope.fromPath("project", projectId) ?: return distinct
        return (distinct + projectScope).distinctBy { it.key }
    }

    suspend fun resolveEffectiveScopeKeys(
        context: Context,
        scopeKeys: List<String>,
    ): List<String> {
        val scopes = scopeKeys.mapNotNull { runCatching { MemoryAutomationPolicy.parseScope(it) }.getOrNull() }
        return resolveEffectiveScopes(context, scopes).map { it.key }
    }

    suspend fun resolveRepoProjectId(
        context: Context,
        subject: AgentMemoryScope,
    ): String? {
        val subjectType = when (subject.type) {
            AgentMemoryScopeType.CONVERSATION -> ProjectSubjectType.CONVERSATION
            AgentMemoryScopeType.MEETING -> ProjectSubjectType.MEETING
            else -> return null
        }
        val subjectId = subject.id?.takeIf(String::isNotBlank) ?: return null
        val repoProjectId = try {
            ProjectRepository.bindingForSubject(context, subjectType, subjectId)?.projectId?.takeIf(String::isNotBlank)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (repoProjectId != null) return repoProjectId
        return runCatching {
            NexoMemoryWorkspace.projectBinding(context, subject).projectId?.takeIf(String::isNotBlank)
        }.getOrNull()
    }

    /** Returns active `projectId -> projectName` from both UI [ProjectRepository] and legacy memory projects. */
    suspend fun loadKnownProjects(context: Context): Map<String, String> {
        val projects = linkedMapOf<String, String>()
        try {
            ProjectRepository.projects(context).first()
                .filter { it.archivedAt == null && it.name.isNotBlank() }
                .forEach { projects[it.id] = it.name.trim() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best-effort when project database is unavailable in isolated unit tests.
        }
        runCatching { NexoMemoryWorkspace.memoryProjectNames(context) }.getOrDefault(emptyMap())
            .forEach { (scopeKey, name) ->
                val id = scopeKey.removePrefix("project:")
                if (id.isNotBlank() && name.isNotBlank()) projects.putIfAbsent(id, name.trim())
            }
        return projects
    }
}
