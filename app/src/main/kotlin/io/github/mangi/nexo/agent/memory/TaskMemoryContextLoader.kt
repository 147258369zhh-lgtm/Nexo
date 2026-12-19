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
        val routed = TaskMemoryRetriever(repository) { name, failure ->
            AndroidAgentLogger.warn("Memory $name source unavailable: type=${failure.safeLogType()}")
        }.route(allowed, query, contextWindow, includeCrossProject, now) {
            SqliteEmbeddingSemanticScorer.ifAvailable(context)
        }

        val app = context.applicationContext
        val memory = AgentMemoryContext(
            enabled = true,
            revision = "",
            byteSize = 0,
            coreContent = routed.boundedEntries.joinToString("\n\n") { it.renderedText },
            coreTruncated = routed.boundedEntries.size < routed.selected.size,
            headingIndex = routed.boundedHeadingIndex,
            composedHeadingIndex = routed.headingIndex,
            coreBudgetChars = routed.coreBudgetChars,
            selectedEntries = routed.selected.map { it.renderedText },
            selectedTrace = routed.selected.map { item ->
                val e = item.candidate.entry
                SelectedMemoryTrace(e.id, e.scope, e.layer, "reviewed", e.updatedAt.toString(), item.candidate.pinned)
            },
        )
        return memory.copy(recordConfirmedUsage = { operationId, request ->
            MemoryPromptUsage.recordConfirmedProviderRequest(app, operationId, request, memory)
        })
    }
}
