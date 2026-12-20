package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.TaskMemorySelector

/** Main and child runs use the same ownership, retrieval, deduplication, routing, and total budget. */
internal object TaskMemoryContextLoader {

    suspend fun build(
        context: Context,
        scopes: List<AgentMemoryScope>,
        query: String,
        contextWindow: Int?,
        includeCrossProject: Boolean = true,
    ): AgentMemoryContext {
        val memoryEnabled = AgentMemoryRepository.isEnabled()
        val allowed = MemoryExtractionApplier.resolveEffectiveScopes(context, scopes)
        if (!memoryEnabled) {
            return AgentMemoryContext(
                enabled = false,
                revision = "",
                byteSize = 0,
                coreContent = "",
                coreTruncated = false,
                headingIndex = "",
                coreBudgetChars = TaskMemorySelector.coreBudget(contextWindow),
                selectedEntries = emptyList(),
                selectedTrace = emptyList(),
            )
        }

        val db = LearningDatabase.get(context)
        val now = System.currentTimeMillis()
        val repository = MemoryReviewRepository(db) { now }
        val memory = TaskMemoryRetriever(repository) { name, failure ->
            AndroidAgentLogger.warn("Memory $name source unavailable: type=${failure.safeLogType()}")
        }.loadContext(allowed, query, contextWindow, includeCrossProject, now) {
            SqliteEmbeddingSemanticScorer.ifAvailable(context)
        }

        val app = context.applicationContext
        return memory.copy(recordConfirmedUsage = { operationId, request ->
            MemoryPromptProjection.recordConfirmedProviderRequest(operationId, request, memory) { receipts, ids, time ->
                MemoryPromptUsage.record(app, receipts, ids, time)
            }
        })
    }
}
