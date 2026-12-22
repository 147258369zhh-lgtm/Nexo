package io.github.mangi.nexo.agent.memory

import androidx.room.RoomDatabase
import io.github.mangi.nexo.fork.learning.LearningKind
import io.github.mangi.nexo.fork.learning.LearningPolicy
import io.github.mangi.nexo.fork.learning.SedimentReviewPolicy
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import io.github.zhh_lgtm.nexo.memory.MemoryTaxonomy
import java.util.UUID
import kotlinx.coroutines.CancellationException

object MemoryDecisionWriter {
    /**
     * Selects query-relevant top-K existing memories via hybrid/keyword retrieval merged with recent
     * core/active entries so Mem0 UPDATE/INVALIDATE decisions see actual related facts instead of `take(12)`.
     */
    suspend fun selectRelevantExisting(
        repo: MemoryReviewStore,
        scopes: List<AgentMemoryScope>,
        queryText: String,
        semanticScorer: MemorySemanticScorer<MemoryEntry>? = null,
        limit: Int = 16,
    ): List<MemoryEntry> {
        if (scopes.isEmpty()) return emptyList()
        val query = queryText.trim().take(480)
        val relevant = if (query.isNotEmpty()) {
            try {
                repo.searchExplained(scopes, query, limit = 10, semanticScorer = semanticScorer)
                    .entries.map { it.entry }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the active entries below when optional hybrid search is unavailable.
                emptyList()
            }
        } else {
            emptyList()
        }
        val recent = repo.recent(scopes, limit)
        return (relevant + recent).distinctBy { it.id }.take(limit)
    }

    /** Return null when a restore or another owner has replaced the running job. */
    suspend fun commitExtractionInTx(
        db: RoomDatabase,
        dao: MemoryAutomationDao,
        writer: MemoryReviewStore,
        job: MemoryJob,
        working: MemoryJob,
        decisions: List<MemoryExtractionDecision>,
        settings: MemoryAutomationSettings,
        keys: List<String>,
        knownProjects: Map<String, String>,
        existing: List<MemoryEntry>,
    ): List<MemoryEntry>? {
        val savedEntries = mutableListOf<MemoryEntry>()
        if (dao.job(working.id) != working || job.source != working.source || job.text != working.text) return null
        val applyNow = System.currentTimeMillis()
        for (decision in decisions) {
            if (!grounded(job, decision)) continue
            val saved = applyDecisionInTx(
                db = db,
                dao = dao,
                repo = writer,
                decision = decision,
                settings = settings,
                scopeKeys = keys,
                knownProjects = knownProjects,
                jobSource = job.source,
                jobCreatedAt = job.createdAt,
                contextText = job.text,
                presentedTarget = existing.singleOrNull { it.id == decision.targetId },
                now = applyNow,
            )
            if (saved != null) savedEntries += saved
        }
        dao.updateJob(MemoryJobQueue.finish(working, savedEntries.size, System.currentTimeMillis()))
        return savedEntries
    }

    // The only production entry is commitExtractionInTx. Validate before any state change,
    // including invalidation. Older jobs mixed assistant history into the same text.
    internal fun grounded(job: MemoryJob, decision: MemoryExtractionDecision): Boolean {
        if (!job.source.startsWith(MemoryJobQueue.TRUSTED_USER_SOURCE_PREFIX)) return false
        val item = decision.item
        if (item.evidence.isBlank() || item.content.isBlank()) return false
        return job.text.split("\n---\n【后续用户原话】\n").any { turn ->
            MemoryJobQueue.isTrustedUserStatement(turn) &&
                MemoryAutomaticExtractor.matchesEvidence(item.evidence, turn) &&
                MemoryAutomaticExtractor.groundedSummary(item.content, turn) &&
                (decision.action != MemoryExtractionAction.INVALIDATE ||
                    MemoryAutomationPolicy.looksLikeCorrection(turn))
        }
    }

    /** Applies a single extraction decision inside an active Room transaction, honoring `targetId` and procedures. */
    suspend fun applyDecisionInTx(
        db: RoomDatabase,
        dao: MemoryAutomationDao,
        repo: MemoryReviewStore,
        decision: MemoryExtractionDecision,
        settings: MemoryAutomationSettings,
        scopeKeys: List<String>,
        knownProjects: Map<String, String>,
        jobSource: String,
        jobCreatedAt: Long,
        contextText: String,
        presentedTarget: MemoryEntry?,
        now: Long = System.currentTimeMillis(),
    ): MemoryEntry? {
        if (MemoryProvenance.external(jobSource)) return null
        val item = decision.item
        val target = MemoryExtractionRouting.resolveDecisionTarget(decision, scopeKeys, knownProjects, contextText) ?: return null
        val targetId = decision.targetId
        if (decision.action == MemoryExtractionAction.NOOP) return null
        val existing = if (decision.action == MemoryExtractionAction.ADD) null else {
            if (targetId.isNullOrBlank() || presentedTarget == null || presentedTarget.id != targetId) return null
            val entry = dao.entry(targetId) ?: return null
            // Usage counters can advance while the model runs. Any other change invalidates its decision.
            if (entry != presentedTarget.copy(
                    accessCount = entry.accessCount, lastAccessedAt = entry.lastAccessedAt,
                )
            ) return null
            if (entry.status != "active" || entry.scope !in scopeKeys ||
                entry.expiresAt?.let { it <= now } == true || entry.validTo?.let { it <= now } == true
            ) return null
            entry
        }

        if (decision.action == MemoryExtractionAction.INVALIDATE) {
            if (existing == null || existing.scope != target.scope.key || !(existing.confidence <= 0.75)) return null
            return repo.invalidate(existing.id, "auto_invalidate")
        }

        val kind = LearningKind.fromWire(item.kind) ?: LearningKind.FACT
        if (target.isExperience) {
            if (!settings.captureProcedures) return null
            val expKind = if (MemoryAutomaticExtractor.isExperience(kind)) kind else LearningKind.PROCEDURE
            val review = SedimentReviewPolicy.reviewLearning(
                kind = expKind,
                title = item.topic,
                content = item.content,
                evidence = item.evidence,
                sourceRef = jobSource,
                confidence = 0.72,
                hasConflict = false,
            )
            if (!review.approved) return null
        } else {
            if (kind == LearningKind.PREFERENCE && !settings.capturePreferences) return null
            if (kind == LearningKind.FACT && !settings.captureDecisions) return null
        }

        if (item.target !in setOf("memory", "learning")) return null

        val expiry = MemoryAutomationPolicy.layerExpiry(target.layer, target.scope, settings.retentionDays, jobCreatedAt)
        val explicitCorrection = decision.action == MemoryExtractionAction.UPDATE && item.correction &&
            MemoryAutomationPolicy.looksLikeCorrection(item.evidence)

        if (existing != null && existing.scope == target.scope.key) {
            return applyTargetedUpdateInTx(
                db = db,
                dao = dao,
                decision = decision,
                target = target,
                old = existing,
                jobSource = jobSource,
                expiry = expiry,
                explicitCorrection = explicitCorrection,
                now = now,
            )
        }

        // A new proposal in a different scope must never supersede unrelated entries there.
        return repo.propose(
            scope = target.scope,
            layer = target.layer,
            topic = item.topic,
            content = item.content,
            evidence = item.evidence,
            source = jobSource,
            expiresAt = expiry,
            correction = false,
            reaffirmedAt = jobCreatedAt.takeUnless { explicitCorrection },
            explicitTier = target.tier,
            explicitDomain = target.domain,
            importance = decision.importance,
            sourceRef = jobSource,
            extraTriples = decision.relations,
            autoActivateWhenUnconflicted = true,
        )
    }

    private suspend fun applyTargetedUpdateInTx(
        db: RoomDatabase,
        dao: MemoryAutomationDao,
        decision: MemoryExtractionDecision,
        target: ResolvedExtractionTarget,
        old: MemoryEntry,
        jobSource: String,
        expiry: Long?,
        explicitCorrection: Boolean,
        now: Long,
    ): MemoryEntry? {
        val item = decision.item
        val combined = "${item.topic}\n${item.content}\n${item.evidence}"
        if (!MemoryAutomationPolicy.allowed(combined) || MemoryAutomationPolicy.sensitive(combined) ||
            MemoryAutomationPolicy.attemptsContextOverride(combined)
        ) return null
        val safeTopic = sanitizeMemoryForStorage(item.topic.ifBlank { old.topic }, 100)
        val safeContent = sanitizeMemoryForStorage(item.content, 1200)
        val safeEvidence = sanitizeMemoryForStorage(item.evidence, 600)
        if (safeTopic.isBlank() || safeContent.length < 4) return null
        if (MemoryAutomationPolicy.equivalent(old.content, safeContent)) return old

        val review = SedimentReviewPolicy.reviewMemory(
            topic = safeTopic,
            content = safeContent,
            evidence = safeEvidence,
            source = jobSource,
            confidence = 0.72,
            hasConflict = false,
        )
        if (!review.approved) return null

        val updateTime = now.coerceAtLeast(old.updatedAt + 1)
        val effectiveLayer = target.layer.takeIf { it in LayeredMemoryRouting.storageLayers } ?: old.layer
        val resolvedTier = MemoryTaxonomy.resolveTier(old.scope, effectiveLayer, target.tier)
        val resolvedDomain = MemoryTaxonomy.resolveDomain(old.scope, effectiveLayer, target.domain, safeTopic, safeContent)
        val safeSource = sanitizeMemoryForStorage(jobSource, 256)
        val fingerprint = LearningPolicy.evidenceHash(old.scope + MemoryAutomationPolicy.dedupKey(safeContent))
        // Automatic updates, including conflict proposals, honor the same tombstones as new memories.
        if (dao.wasForgotten(old.scope, fingerprint)) return null

        // Updating a user-authored memory without explicit correction wording routes to Conflict Inbox.
        val canAutoSupersede = explicitCorrection || old.confidence < 0.95
        if (!canAutoSupersede) {
            val conflictEntry = MemoryEntry(
                id = UUID.randomUUID().toString(),
                scope = old.scope,
                layer = effectiveLayer,
                topic = safeTopic,
                content = safeContent,
                evidence = "${review.summary}\n$safeEvidence".take(800),
                source = safeSource,
                fingerprint = fingerprint,
                status = "conflict",
                confidence = review.score.coerceIn(0.0, 1.0),
                createdAt = updateTime,
                updatedAt = updateTime,
                expiresAt = old.expiresAt ?: expiry,
                conflictIds = "${old.id}@${old.updatedAt}",
                tier = resolvedTier.wire,
                domain = resolvedDomain.wire,
                importance = decision.importance.coerceIn(0.0, 1.0),
                stability = old.stability,
                validFrom = updateTime,
                sourceRef = safeSource,
            )
            dao.insert(conflictEntry)
            return conflictEntry
        }

        dao.update(old.copy(status = "superseded", validTo = old.validTo ?: updateTime, updatedAt = updateTime))
        dao.closeEdgesForEntry(old.id, updateTime)
        val successor = MemoryEntry(
            id = UUID.randomUUID().toString(),
            scope = old.scope,
            layer = effectiveLayer,
            topic = safeTopic,
            content = safeContent,
            evidence = safeEvidence,
            source = safeSource,
            fingerprint = fingerprint,
            status = "active",
            confidence = review.score.coerceIn(0.0, 1.0),
            createdAt = updateTime,
            updatedAt = updateTime,
            expiresAt = old.expiresAt ?: expiry,
            supersedes = old.id,
            tier = resolvedTier.wire,
            domain = resolvedDomain.wire,
            importance = maxOf(old.importance, decision.importance).coerceIn(0.0, 1.0),
            stability = maxOf(old.stability, 0.72),
            accessCount = old.accessCount,
            lastAccessedAt = old.lastAccessedAt,
            validFrom = updateTime,
            validTo = null,
            sourceRef = safeSource,
        )
        dao.insert(successor)
        val triples = graphTriples(successor, decision.relations)
        if (triples.isNotEmpty()) {
            MemoryGraphRepository(db, dao) { updateTime }.syncEntryInTransaction(successor, triples)
        }
        return successor
    }
}
