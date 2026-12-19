package io.github.mangi.nexo.application.memory

import android.content.Context
import io.github.mangi.nexo.agent.memory.MemoryGraphRepository
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.MemorySkillBridge
import io.github.mangi.nexo.agent.memory.kb.KnowledgeDocumentGraph
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.MemoryGraphSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class MemorySkillSuggestion(
    val memoryId: String,
    val topic: String,
    val content: String,
    val scope: String,
    val accessCount: Int,
    val linkedRecipeId: String?,
)

/** Application-layer facade isolating UI screens from direct Memory/Learning database access. */
internal object MemoryGraphReads {
    fun observeKnowledgeGraph(context: Context) =
        KnowledgeDocumentGraph.observe(LearningDatabase.get(context).knowledgeBaseDao())

    suspend fun loadGraph(
        context: Context,
        scopeNames: Map<String, String>,
        includeArchived: Boolean = false,
    ): MemoryGraphSnapshot = withContext(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val graphRepo = MemoryGraphRepository(db, db.memoryDao())
        graphRepo.backfillMissingGraphData(scopeNames)
        graphRepo.buildGraphSnapshot(scopeNames = scopeNames, includeArchived = includeArchived)
    }

    suspend fun rebuildGraph(
        context: Context,
        scopeNames: Map<String, String>,
        includeArchived: Boolean = false,
    ): MemoryGraphSnapshot = withContext(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val reviewRepo = MemoryReviewRepository(db)
        val graphRepo = MemoryGraphRepository(db, db.memoryDao())
        val settings = io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore.read(context)
        reviewRepo.runLifecyclePass(retentionDays = settings.retentionDays, scopeNames = scopeNames)
        val active = db.memoryDao().entries().filter { it.status == "active" }
        active.forEach { entry ->
            graphRepo.syncEntry(entry, scopeLabel = scopeNames[entry.scope])
        }
        graphRepo.buildGraphSnapshot(scopeNames = scopeNames, includeArchived = includeArchived)
    }

    suspend fun loadSkillSuggestions(context: Context): List<MemorySkillSuggestion> = withContext(Dispatchers.IO) {
        MemorySkillBridge.recommendations(context).map {
            MemorySkillSuggestion(
                memoryId = it.memoryId,
                topic = it.topic,
                content = it.content,
                scope = it.scope,
                accessCount = it.accessCount,
                linkedRecipeId = it.linkedRecipeId,
            )
        }
    }
}
