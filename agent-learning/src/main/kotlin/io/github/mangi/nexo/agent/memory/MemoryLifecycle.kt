package io.github.mangi.nexo.agent.memory

import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryLifecycleScorer

internal object MemoryLifecycle {
    /** Zero-token Hindsight lifecycle consolidation: promotes high-utility events and archives stale noise. */
    suspend fun run(
        db: RoomDatabase,
        dao: MemoryAutomationDao,
        graphRepository: MemoryGraphRepository,
        now: Long,
        retentionDays: Int = 30,
        scopeNames: Map<String, String> = emptyMap(),
    ): LifecyclePassReport {
        var promoted = 0
        var archived = 0
        db.withTransaction {
            val activeRows = dao.entries().filter { it.status == "active" }
            for (row in activeRows) {
                if (row.expiresAt != null && row.expiresAt <= now || row.validTo != null && row.validTo <= now) {
                    val closedAt = row.validTo ?: now
                    dao.update(row.copy(status = "archived", validTo = closedAt, updatedAt = now.coerceAtLeast(row.updatedAt + 1)))
                    dao.closeEdgesForEntry(row.id, closedAt)
                    archived++
                    continue
                }
                val tier = row.resolvedTier()
                val domain = row.resolvedDomain()
                val skipEventPromotion = domain == io.github.zhh_lgtm.nexo.memory.MemoryDomain.EVENT ||
                    (row.scope == AgentMemoryScope.GLOBAL.key && row.layer == LayeredMemoryRouting.EPISODIC)
                val nextTier = if (skipEventPromotion) null else MemoryLifecycleScorer.shouldPromote(tier, row.accessCount, row.confidence, row.importance)
                if (nextTier != null) {
                    val promotedLayer = io.github.zhh_lgtm.nexo.memory.MemoryTaxonomy.toLegacyLayer(nextTier, domain)
                    dao.update(
                        row.copy(
                            tier = nextTier.wire,
                            layer = promotedLayer,
                            stability = maxOf(row.stability, 0.78),
                            updatedAt = now.coerceAtLeast(row.updatedAt + 1),
                        ),
                    )
                    promoted++
                    continue
                }
                if (MemoryLifecycleScorer.shouldDemoteToArchive(
                        tier = tier,
                        accessCount = row.accessCount,
                        lastAccessedAt = row.lastAccessedAt,
                        updatedAt = row.updatedAt,
                        importance = row.importance,
                        now = now,
                        retentionDays = retentionDays,
                    )
                ) {
                    dao.update(row.copy(status = "archived", validTo = now, updatedAt = now.coerceAtLeast(row.updatedAt + 1)))
                    dao.closeEdgesForEntry(row.id, now)
                    archived++
                }
            }
        }
        val graphIndexed = graphRepository.backfillMissingGraphData(scopeNames)
        return LifecyclePassReport(promoted = promoted, archived = archived, graphIndexed = graphIndexed)
    }
}
