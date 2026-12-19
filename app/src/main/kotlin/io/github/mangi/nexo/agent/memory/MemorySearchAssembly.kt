package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.data.repository.AgentMemoryReadResult
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalResult
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import java.time.ZoneId

internal fun createMemorySearchTool(
    context: Context,
    scopes: List<AgentMemoryScope>,
    semanticScorer: MemorySemanticScorer<MemoryEntry>? = null,
    searchReviewed: suspend (List<AgentMemoryScope>, String, Int) -> MemoryRetrievalResult<MemoryEntry> = { allowed, query, limit ->
        MemoryReviewRepository(LearningDatabase.get(context)).searchExplained(
            allowed,
            query,
            limit,
            semanticScorer ?: SqliteEmbeddingSemanticScorer.ifAvailable(context),
        )
    },
    readDocument: suspend (AgentMemoryScope, String, Int) -> AgentMemoryReadResult = { scope, query, maxChars ->
        AgentMemoryRepository.read(scope, query = query, maxChars = maxChars)
    },
    isEnabled: suspend () -> Boolean = { AgentMemoryRepository.isEnabled() },
    includeArchivedDocuments: Boolean = false,
    queryEpisodicTimeline: (suspend (fromMs: Long, toMs: Long, query: String, limit: Int) -> List<EpisodicCapsule>)? = null,
    clock: () -> Long = System::currentTimeMillis,
    zoneId: ZoneId = ZoneId.systemDefault(),
): MemorySearchTool = MemorySearchTool(
    resolveScopes = { MemoryExtractionApplier.resolveEffectiveScopes(context, scopes) },
    reviewStore = { MemoryReviewRepository(LearningDatabase.get(context)) },
    searchReviewed = searchReviewed,
    readDocument = readDocument,
    isEnabled = isEnabled,
    includeArchivedDocuments = includeArchivedDocuments,
    queryEpisodicTimeline = queryEpisodicTimeline ?: { from, to, query, limit ->
        EpisodicMemoryCapsuleService(
            context = context, database = LearningDatabase.get(context), clock = clock, zoneId = zoneId,
        ).queryTimeline(from, to, query, limit)
    },
    clock = clock,
    zoneId = zoneId,
)
