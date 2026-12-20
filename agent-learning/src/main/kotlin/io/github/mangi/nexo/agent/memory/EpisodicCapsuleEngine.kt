package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Local synthesis and timeline retrieval share the same repository, clock and embedding selection. */
abstract class EpisodicCapsuleEngine(
    private val repository: MemoryReviewStore,
    private val graphRepository: MemoryGraphRepository,
    private val dao: MemoryAutomationDao,
    private val sources: List<EpisodicSignalSource>,
    private val isMemoryEnabled: suspend () -> Boolean,
    private val clock: () -> Long,
    private val zoneId: ZoneId,
    private val exclusive: suspend (suspend () -> MemoryEntry?) -> MemoryEntry?,
    private val provider: () -> MemoryEmbeddingProvider?,
) {
    abstract fun isEnabled(): Boolean
    protected abstract fun recordRun(at: Long, count: Int)

    private companion object {
        const val DEFAULT_LOOKBACK_MS: Long = 36L * 3_600_000L
    }

    suspend fun synthesizeWindow(
        fromMs: Long = clock() - DEFAULT_LOOKBACK_MS,
        toMs: Long = clock(),
    ): EpisodicSynthesisReport = withContext(Dispatchers.IO) {
        if (!isEnabled() || !isMemoryEnabled()) {
            return@withContext EpisodicSynthesisReport(false, 0, 0, 0, 0, 0)
        }
        val windowStart = minOf(fromMs, toMs)
        val windowEnd = maxOf(fromMs, toMs)
        val rawSignals = sources.flatMap { source ->
            ensureActive()
            episodicResult { source.collect(windowStart, windowEnd) }.getOrDefault(emptyList())
        }.filter {
            it.timestampMs in windowStart..windowEnd && (it.title.isNotBlank() || it.text.isNotBlank()) &&
                it.category != EpisodicSignalCategory.NOTIFICATION_DIGEST &&
                !MemoryProvenance.external(it.id, it.sourceLabel)
        }
        ensureActive()
        if (rawSignals.isEmpty()) {
            recordRun(clock(), 0)
            return@withContext EpisodicSynthesisReport(true, 0, 0, 0, 0, 0)
        }

        val plan = EpisodicCapsuleSynthesis(zoneId).plan(rawSignals)
        val createdCapsules = mutableListOf<EpisodicCapsule>()
        var skippedDup = 0
        var embeddedCount = 0
        for ((capsule, evidence, triples) in plan.drafts) {
            ensureActive()
            if (!isEnabled() || !isMemoryEnabled()) break
            val capsuleKey = capsule.capsuleKey
            val saved = exclusive write@{
                if (repository.findBySourceRef(capsuleKey) != null) {
                    skippedDup++
                    return@write null
                }
                repository.writeActive(
                    scope = AgentMemoryScope.GLOBAL,
                    layer = LayeredMemoryRouting.EPISODIC,
                    topic = capsule.topic,
                    content = capsule.summary,
                    evidence = evidence,
                    source = capsuleKey,
                    origin = MemoryWriteOrigin.VERIFIED,
                    expiresAt = null,
                    explicitTier = MemoryTier.L3_EVENT.wire,
                    explicitDomain = MemoryDomain.EVENT.wire,
                    importance = 0.60,
                    sourceRef = capsuleKey,
                    extraTriples = triples,
                )
            }
            if (saved != null) {
                val activeProvider = provider()
                if (activeProvider != null && SqliteEmbeddingSemanticScorer.indexEntryIfAvailable(dao, saved, activeProvider)) {
                    embeddedCount++
                }
                createdCapsules += capsule.copy(topic = saved.topic, summary = saved.content, entryId = saved.id)
            }
        }
        ensureActive()
        val created = createdCapsules.size
        recordRun(clock(), created)
        EpisodicSynthesisReport(true, rawSignals.size, created, skippedDup, plan.redactedCount, embeddedCount, createdCapsules)
    }

    /**
     * Queries episodic `L3_EVENT` capsules overlapping `[fromMs, toMs]`, ranked by lexical overlap,
     * temporal knowledge graph boost ([MemoryGraphRepository]), and Int8 embeddings when ready.
     */
    suspend fun queryTimeline(
        fromMs: Long,
        toMs: Long,
        query: String = "",
        limit: Int = 10,
    ): List<EpisodicCapsule> = withContext(Dispatchers.IO) {
        val start = minOf(fromMs, toMs)
        val end = maxOf(fromMs, toMs)
        val active = repository.active(listOf(AgentMemoryScope.GLOBAL)).filter { entry ->
            val ref = entry.effectiveSourceRef()
            ref.startsWith(EpisodicCapsuleSynthesis.CAPSULE_KEY_PREFIX) && entry.resolvedTier() == MemoryTier.L3_EVENT
        }
        if (active.isEmpty()) return@withContext emptyList()

        val timeline = EpisodicTimeline(zoneId)
        val timeMatched = active.mapNotNull { entry ->
            val capsule = timeline.restore(entry, entry.effectiveSourceRef(), entry.createdAt)
            if (capsule.rangeEndMs >= start && capsule.rangeStartMs <= end) entry to capsule else null
        }
        if (timeMatched.isEmpty()) return@withContext emptyList()

        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return@withContext timeline.rank(timeMatched.map { it.second }, cleanQuery, limit, emptyMap(), emptyMap())
        }

        val graphBoosts = episodicResult {
            graphRepository.temporalGraphBoost(cleanQuery, setOf(AgentMemoryScope.GLOBAL.key), atMs = clock())
        }.getOrDefault(emptyMap())
        val activeProvider = provider()
        val semanticScores = if (activeProvider != null && episodicResult { activeProvider.isReady() }.getOrDefault(false)) {
            episodicResult {
                SqliteEmbeddingSemanticScorer(dao, activeProvider).scores(cleanQuery, timeMatched.map { it.first })
            }.getOrDefault(emptyMap())
        } else emptyMap()

        timeline.rank(timeMatched.map { it.second }, cleanQuery, limit, graphBoosts, semanticScores)
    }
}

/** An unavailable local source can be skipped. A cancelled run must stop before any further writes. */
inline fun <T> episodicResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    android.util.Log.w("EpisodicMemory", "Local operation failed (${error.javaClass.simpleName})")
    Result.failure(error)
}
