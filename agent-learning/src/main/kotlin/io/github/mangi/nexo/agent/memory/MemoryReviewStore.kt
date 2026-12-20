package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemoryHybridRetriever
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalResult
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import io.github.zhh_lgtm.nexo.memory.SubjectMemory
import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.zhh_lgtm.nexo.kernel.api.MemoryConflictResolution
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import io.github.zhh_lgtm.nexo.memory.MemoryGraphTriple
import io.github.zhh_lgtm.nexo.memory.MemoryTaxonomy
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import io.github.mangi.nexo.fork.learning.LearningPolicy
import io.github.mangi.nexo.fork.learning.SedimentReviewPolicy
import java.util.UUID
import kotlinx.coroutines.flow.map

internal val memoryReviewStatuses = setOf("butler_approved", "pending", "butler_review", "conflict")

data class LifecyclePassReport(
    val promoted: Int,
    val archived: Int,
    val graphIndexed: Int,
)

/** SQLite owns effective memories. Legacy candidate rows are not part of the live write path. */
abstract class MemoryReviewStore(
    private val db: RoomDatabase,
    protected val dao: MemoryAutomationDao,
    private val searchIndex: MemorySearchIndex,
    private val clock: () -> Long,
) {
    internal val graphRepository = MemoryGraphRepository(db, dao, clock)

    internal suspend fun recordSearchAccess(ids: List<String>, at: Long) = dao.incrementAccess(ids, at)

    protected abstract suspend fun withBackupLock(block: suspend () -> Unit)
    protected abstract suspend fun memoryEnabled(): Boolean
    protected abstract suspend fun backfillEmbeddings()
    protected abstract fun emitMemoryUpdated(entry: MemoryEntry, reason: String)

    suspend fun entry(id: String) = dao.entry(id)
    /** One atomic update of effective value and its history, never a candidate. */
    suspend fun writeActive(scope: AgentMemoryScope, layer: String, topic: String, content: String,
        evidence: String, source: String, origin: MemoryWriteOrigin, expiresAt: Long? = null,
        expectedVersion: String? = null, preserveExistingRetention: Boolean = false,
        explicitTier: String = "", explicitDomain: String = "", importance: Double? = null,
        sourceRef: String = "", extraTriples: List<MemoryGraphTriple> = emptyList(),
    ): MemoryEntry? {
        val saved = writeActiveInTransaction(
            scope, layer, topic, content, evidence, source, origin, expiresAt, expectedVersion,
            preserveExistingRetention, explicitTier, explicitDomain, importance, sourceRef, extraTriples,
        )
        if (saved != null && saved.status == "active") emitMemoryUpdated(saved, "write_active")
        return saved
    }

    private suspend fun writeActiveInTransaction(scope: AgentMemoryScope, layer: String, topic: String, content: String,
        evidence: String, source: String, origin: MemoryWriteOrigin, expiresAt: Long? = null,
        expectedVersion: String? = null, preserveExistingRetention: Boolean = false,
        explicitTier: String = "", explicitDomain: String = "", importance: Double? = null,
        sourceRef: String = "", extraTriples: List<MemoryGraphTriple> = emptyList(),
    ): MemoryEntry? {
        if (MemoryProvenance.external(source, sourceRef) && origin != MemoryWriteOrigin.USER) return null
        return db.withTransaction {
            val combined = "$topic\n$content\n$evidence"
            if (!MemoryAutomationPolicy.allowed(combined) || MemoryAutomationPolicy.sensitive(combined) ||
                MemoryAutomationPolicy.attemptsContextOverride(combined) || layer !in LayeredMemoryRouting.storageLayers ||
                topic.trim().length !in 1..100 || content.trim().length !in 1..1200 || evidence.isBlank()) return@withTransaction null
            val safeTopic = sanitizeMemoryForStorage(topic, 100)
            val safeContent = sanitizeMemoryForStorage(content, 1200)
            if (safeTopic.isBlank() || safeContent.isBlank()) return@withTransaction null
            val key = topicKey(safeTopic)
            val now = clock()
            if (expiresAt != null && expiresAt <= now) return@withTransaction null
            val all = dao.entriesInScope(scope.key)
            val fingerprint = LearningPolicy.evidenceHash(scope.key + MemoryAutomationPolicy.dedupKey(safeContent))
            if (origin != MemoryWriteOrigin.USER && all.any { it.status == "forgotten" && it.fingerprint == fingerprint }) return@withTransaction null
            val sameKind = all.filter {
                (it.layer == LayeredMemoryRouting.EXPERIENCE) == (layer == LayeredMemoryRouting.EXPERIENCE) &&
                    (it.layer == LayeredMemoryRouting.EPISODIC) == (layer == LayeredMemoryRouting.EPISODIC)
            }
            val current = sameKind.filter { it.status == "active" && (it.expiresAt == null || it.expiresAt > now) }
            val sameTopic = current.filter { topicKey(it.topic) == key }
            val expected = expectedVersion?.let { id -> current.singleOrNull { it.id == id } ?: return@withTransaction null }
            val replaced = (listOfNotNull(expected) + sameTopic).distinctBy { it.id }
            val profileEdit = origin == MemoryWriteOrigin.USER && source == "local-profile-editor"
            if (profileEdit && replaced.any { it.id != expectedVersion }) return@withTransaction null
            val matchingCandidate = if (!profileEdit && origin == MemoryWriteOrigin.USER && replaced.isEmpty()) {
                all.firstOrNull { candidate ->
                    candidate.status in memoryReviewStatuses &&
                        (candidate.layer == LayeredMemoryRouting.EXPERIENCE) == (layer == LayeredMemoryRouting.EXPERIENCE) &&
                        topicKey(candidate.topic) == key &&
                        MemoryAutomationPolicy.equivalent(candidate.content, safeContent)
                }
            } else null
            if (matchingCandidate != null) {
                val updatedAt = maxOf(now, matchingCandidate.updatedAt + 1)
                val supersededIds = replaced.filterNot { it.id == matchingCandidate.id }.map { it.id }.sorted()
                val resolvedTier = MemoryTaxonomy.resolveTier(scope.key, layer, explicitTier)
                val resolvedDomain = MemoryTaxonomy.resolveDomain(scope.key, layer, explicitDomain, safeTopic, safeContent)
                val computedImportance = (importance ?: defaultImportanceFor(resolvedTier, origin)).coerceIn(0.0, 1.0)
                val safeRef = sanitizeMemoryForStorage(sourceRef.ifBlank { source }, 256)
                val promoted = matchingCandidate.copy(
                    layer = layer,
                    topic = safeTopic,
                    content = safeContent,
                    evidence = sanitizeMemoryForStorage(evidence, 600),
                    source = sanitizeMemoryForStorage(source, 256),
                    fingerprint = fingerprint,
                    status = "active",
                    confidence = origin.confidence,
                    updatedAt = updatedAt,
                    expiresAt = expiresAt,
                    conflictIds = "",
                    supersedes = supersededIds.joinToString(","),
                    tier = resolvedTier.wire,
                    domain = resolvedDomain.wire,
                    importance = maxOf(matchingCandidate.importance, computedImportance),
                    stability = maxOf(matchingCandidate.stability, defaultStabilityFor(resolvedTier)),
                    validFrom = matchingCandidate.effectiveValidFrom(),
                    validTo = null,
                    sourceRef = safeRef,
                )
                replaced.filterNot { it.id == matchingCandidate.id }.forEach {
                    dao.update(it.copy(status = "superseded", validTo = it.validTo ?: updatedAt, updatedAt = updatedAt))
                    dao.closeEdgesForEntry(it.id, updatedAt)
                }
                dao.update(promoted)
                syncGraphInTx(promoted, extraTriples)
                return@withTransaction promoted
            }
            val retentionBase = if (preserveExistingRetention) expected ?: sameTopic.maxByOrNull { it.updatedAt } else null
            val storedLayer = retentionBase?.layer ?: layer
            val storedExpiry = if (retentionBase == null) expiresAt else retentionBase.expiresAt
            val equivalent = replaced.singleOrNull()?.takeIf { MemoryAutomationPolicy.equivalent(it.content, safeContent) &&
                topicKey(it.topic) == key && it.confidence >= origin.confidence && it.layer == storedLayer && it.expiresAt == storedExpiry }
            if (equivalent != null && (origin != MemoryWriteOrigin.USER ||
                    MemoryAutomationPolicy.equivalent(equivalent.evidence, sanitizeMemoryForStorage(evidence, 600)) &&
                    equivalent.source == sanitizeMemoryForStorage(source, 256))) {
                return@withTransaction equivalent
            }
            if (replaced.any { it.confidence > origin.confidence ||
                    origin != MemoryWriteOrigin.USER && it.updatedAt > now }) return@withTransaction null
            // An equivalent fact under a different heading need not be inserted twice.
            if (replaced.isEmpty()) current.firstOrNull { MemoryAutomationPolicy.equivalent(it.content, safeContent) &&
                it.confidence >= origin.confidence && it.layer == storedLayer && it.expiresAt == storedExpiry }?.let { return@withTransaction it }
            val revisionTime = maxOf(now, (replaced.maxOfOrNull { it.updatedAt } ?: (now - 1)) + 1)
            val resolvedTier = MemoryTaxonomy.resolveTier(scope.key, storedLayer, explicitTier)
            val resolvedDomain = MemoryTaxonomy.resolveDomain(scope.key, storedLayer, explicitDomain, safeTopic, safeContent)
            val safeSource = sanitizeMemoryForStorage(source, 256)
            val safeRef = sanitizeMemoryForStorage(sourceRef.ifBlank { source }, 256)
            val entry = MemoryEntry(
                id = UUID.randomUUID().toString(),
                scope = scope.key,
                layer = storedLayer,
                topic = safeTopic,
                content = safeContent,
                evidence = sanitizeMemoryForStorage(evidence, 600),
                source = safeSource,
                fingerprint = fingerprint,
                status = "active",
                confidence = origin.confidence,
                createdAt = revisionTime,
                updatedAt = revisionTime,
                expiresAt = storedExpiry,
                supersedes = replaced.sortedBy { it.id }.joinToString(",") { it.id },
                tier = resolvedTier.wire,
                domain = resolvedDomain.wire,
                importance = (importance ?: defaultImportanceFor(resolvedTier, origin)).coerceIn(0.0, 1.0),
                stability = defaultStabilityFor(resolvedTier),
                validFrom = revisionTime,
                validTo = null,
                sourceRef = safeRef,
            )
            replaced.forEach {
                dao.update(it.copy(status = "superseded", validTo = it.validTo ?: revisionTime, updatedAt = revisionTime))
                dao.closeEdgesForEntry(it.id, revisionTime)
            }
            dao.insert(entry)
            syncGraphInTx(entry, extraTriples)
            entry
        }
    }

    suspend fun propose(scope: AgentMemoryScope, layer: String, topic: String, content: String,
        evidence: String, source: String, expiresAt: Long? = null, correction: Boolean = false,
        explicitlyRequested: Boolean = false, exactTopicCorrection: Boolean = false,
        reaffirmedAt: Long? = null, trustedPreference: Boolean = false, verifiedExperience: Boolean = false,
        userCuratedImport: Boolean = false, explicitTier: String = "", explicitDomain: String = "",
        importance: Double? = null, sourceRef: String = "", extraTriples: List<MemoryGraphTriple> = emptyList(),
        autoActivateWhenUnconflicted: Boolean = false,
    ): MemoryEntry? {
        val saved = db.withTransaction {
            val combined = "$topic\n$content\n$evidence"
            if (!MemoryAutomationPolicy.allowed(combined) || MemoryAutomationPolicy.sensitive(combined) ||
                MemoryAutomationPolicy.attemptsContextOverride(combined)) return@withTransaction null
            val safeTopic = sanitizeMemoryForStorage(topic, 100)
            val safeContent = sanitizeMemoryForStorage(content, 1200)
            val safeEvidence = sanitizeMemoryForStorage(evidence, 600)
            val workingCommand = if (explicitlyRequested && layer == "working") LayeredMemoryRouting.workingNote(evidence, listOf(scope)) else null
            val command = if (explicitlyRequested) (SubjectMemory.command(evidence, listOf(scope)) as? SubjectMemory.Command.Write)
                ?: workingCommand else null
            val humanCommand = userCuratedImport || trustedPreference || command != null && command.topic == topic && command.content == content && command.correction == correction
            if (MemoryProvenance.external(source, sourceRef) && !userCuratedImport && command == null) return@withTransaction null
            if (safeTopic.isBlank() || safeContent.length < (if (humanCommand) 1 else 4)) return@withTransaction null
            val now = clock()
            val all = dao.entriesInScope(scope.key)
            val fingerprint = LearningPolicy.evidenceHash(scope.key + MemoryAutomationPolicy.dedupKey(safeContent))
            if (!explicitlyRequested && all.any { it.status == "forgotten" && it.fingerprint == fingerprint }) return@withTransaction null
            val entries = all.filterNot { it.status == "forgotten" }.filter {
                (layer == LayeredMemoryRouting.EXPERIENCE) == (it.layer == LayeredMemoryRouting.EXPERIENCE)
            }
            // An explicit named revision versions the value, not its retention policy. Keep even
            // an equal active value as a predecessor so the new human source isn't lost to dedup.
            val namedRevision = explicitlyRequested && correction && exactTopicCorrection
            val requestedTopic = topicKey(safeTopic)
            val predecessors = if (namedRevision) entries.filter {
                it.status == "active" && (it.expiresAt == null || it.expiresAt > now) && topicKey(it.topic) == requestedTopic &&
                    (workingCommand == null || it.layer == "working")
            } else emptyList()
            val prior = predecessors.firstOrNull()
            val storedLayer = prior?.layer ?: layer
            val storedExpiry = if (prior != null && workingCommand == null) prior.expiresAt else expiresAt
            fun peers() = if (namedRevision) predecessors else conflicts(entries, safeTopic, safeContent, now, exactTopicCorrection)
            val duplicate = entries.firstOrNull { entry ->
                if (!MemoryAutomationPolicy.equivalent(entry.content, safeContent)) return@firstOrNull false
                if (explicitlyRequested && topicKey(entry.topic) != requestedTopic) return@firstOrNull false
                if (namedRevision && entry.status == "active") return@firstOrNull false
                if (explicitlyRequested && entry.status != "active") {
                    entry.status in memoryReviewStatuses && (entry.expiresAt == null || entry.expiresAt > now)
                } else if (correction) {
                    // 纠正可以重提曾被替代或拒绝的值，但只与仍生效且未过期的条目视为重复。
                    entry.status == "active" && (entry.expiresAt == null || entry.expiresAt > now)
                } else {
                    entry.expiresAt == null || entry.expiresAt > now || entry.status in setOf("rejected", "archived", "superseded")
                }
            }
            if (duplicate != null && duplicate.status in memoryReviewStatuses && explicitlyRequested) {
                val collisions = peers()
                if (correction || collisions.isEmpty()) {
                    val promoted = duplicate.copy(layer = storedLayer, evidence = safeEvidence, source = sanitizeMemoryForStorage(source, 256),
                        status = "active", expiresAt = storedExpiry, updatedAt = now.coerceAtLeast(duplicate.updatedAt + 1), conflictIds = "",
                        supersedes = if (correction) collisions.sortedBy { it.id }.joinToString(",") { it.id } else "",
                        validTo = null)
                    dao.update(promoted)
                    syncGraphInTx(promoted, extraTriples)
                    if (correction) collisions.forEach {
                        val supersededAt = now.coerceAtLeast(it.updatedAt + 1)
                        dao.update(it.copy(status = "superseded", validTo = it.validTo ?: supersededAt, updatedAt = supersededAt))
                        dao.closeEdgesForEntry(it.id, supersededAt)
                    }
                    return@withTransaction promoted
                }
            }
            if (duplicate != null) {
                // A newer human source can keep a confirmed long-term fact fresh. Neither a model
                // suggestion with a different value nor a replay can replace or revive a record.
                if (reaffirmedAt != null && reaffirmedAt > duplicate.updatedAt && reaffirmedAt <= now &&
                    !correction && !explicitlyRequested &&
                    duplicate.status == "active" && duplicate.layer == "long_term" && layer == "long_term" &&
                    duplicate.expiresAt != null && duplicate.expiresAt > now && expiresAt != null &&
                    expiresAt > duplicate.expiresAt && scope.type in setOf(
                        AgentMemoryScopeType.CONVERSATION,
                        AgentMemoryScopeType.MEETING,
                        AgentMemoryScopeType.TASK,
                    ) && MemoryAutomationPolicy.normalize(duplicate.topic) == MemoryAutomationPolicy.normalize(safeTopic) &&
                    safeEvidence.length >= 4 && source.isNotBlank() &&
                    duplicate.source != sanitizeMemoryForStorage(source, 256)
                ) {
                    val humanProvenance = duplicate.supersedes.isNotBlank() || SubjectMemory.isCommand(duplicate.evidence)
                    val renewed = duplicate.copy(expiresAt = expiresAt, updatedAt = now.coerceAtLeast(duplicate.updatedAt + 1),
                        evidence = if (humanProvenance) duplicate.evidence else safeEvidence,
                        source = if (humanProvenance) duplicate.source else sanitizeMemoryForStorage(source, 256))
                    dao.update(renewed)
                    return@withTransaction renewed
                }
                // 用户纠正到已生效的原值：保留该条目，同时撤回同作用域内仍生效的旧冲突值。
                if (correction) peers().forEach {
                    val supersededAt = now.coerceAtLeast(it.updatedAt + 1)
                    dao.update(it.copy(status = "superseded", validTo = it.validTo ?: supersededAt, updatedAt = supersededAt))
                    dao.closeEdgesForEntry(it.id, supersededAt)
                }
                return@withTransaction duplicate
            }
            val conflicts = peers()
            val review = SedimentReviewPolicy.reviewMemory(
                topic = safeTopic,
                content = safeContent,
                evidence = safeEvidence,
                source = source,
                confidence = 0.7,
                hasConflict = conflicts.isNotEmpty(),
            )
            // A direct, syntactically valid human command is not an inferred candidate.
            // Always enforce storage safety above; don't make a short human preference pass the model-candidate quality gate.
            if (!review.approved && !verifiedExperience && !userCuratedImport && !(humanCommand && (correction || conflicts.isEmpty()))) return@withTransaction null
            // 明确纠正直接生效，但旧值完整保留为 superseded；无冲突且开启自动生效的高质量提取直接激活；冲突仍停在候选队列等待确认。
            val appliedCorrection = correction && conflicts.isNotEmpty()
            val activate = appliedCorrection || ((explicitlyRequested || verifiedExperience || autoActivateWhenUnconflicted) && conflicts.isEmpty())
            val reviewedEvidence = if (activate) safeEvidence else buildString {
                append(review.summary)
                if (safeEvidence.isNotBlank()) append('\n').append(safeEvidence)
            }.take(800)
            val resolvedLayer = storedLayer.takeIf { it in LayeredMemoryRouting.storageLayers } ?: "long_term"
            val resolvedTier = MemoryTaxonomy.resolveTier(scope.key, resolvedLayer, explicitTier)
            val resolvedDomain = MemoryTaxonomy.resolveDomain(scope.key, resolvedLayer, explicitDomain, safeTopic, safeContent)
            val safeSource = sanitizeMemoryForStorage(source, 256)
            val safeRef = sanitizeMemoryForStorage(sourceRef.ifBlank { source }, 256)
            val entry = MemoryEntry(
                id = UUID.randomUUID().toString(),
                scope = scope.key,
                layer = resolvedLayer,
                topic = safeTopic,
                content = safeContent,
                evidence = reviewedEvidence,
                source = safeSource,
                fingerprint = fingerprint,
                status = when {
                    activate -> "active"
                    autoActivateWhenUnconflicted && conflicts.isNotEmpty() -> "conflict"
                    else -> "butler_approved"
                },
                confidence = review.score.coerceIn(0.0, 1.0),
                createdAt = now,
                updatedAt = now,
                expiresAt = storedExpiry,
                conflictIds = if (appliedCorrection) "" else signature(conflicts),
                supersedes = if (appliedCorrection) conflicts.sortedBy { it.id }.joinToString(",") { it.id } else "",
                tier = resolvedTier.wire,
                domain = resolvedDomain.wire,
                importance = (importance ?: defaultImportanceFor(resolvedTier, if (explicitlyRequested) MemoryWriteOrigin.USER else MemoryWriteOrigin.INFERRED)).coerceIn(0.0, 1.0),
                stability = defaultStabilityFor(resolvedTier),
                validFrom = now,
                validTo = null,
                sourceRef = safeRef,
            )
            dao.insert(entry)
            if (activate) syncGraphInTx(entry, extraTriples)
            if (appliedCorrection) conflicts.forEach {
                val supersededAt = now.coerceAtLeast(it.updatedAt + 1)
                dao.update(it.copy(status = "superseded", validTo = it.validTo ?: supersededAt, updatedAt = supersededAt))
                dao.closeEdgesForEntry(it.id, supersededAt)
            }
            entry
        }
        if (saved != null && saved.status == "active") {
            emitMemoryUpdated(saved, "propose_active")
        }
        return saved
    }

    suspend fun forget(scope: AgentMemoryScope, target: String): Int = db.withTransaction {
        val now = clock()
        val key = topicKey(target)
        if (key.isBlank()) return@withTransaction 0
        val matched = dao.entriesInScope(scope.key).filter { it.status != "forgotten" &&
            (topicKey(it.topic) == key || MemoryAutomationPolicy.equivalent(it.content, target)) }
        matched.forEach { entry ->
            dao.update(entry.copy(topic = "", content = "", evidence = "", source = "", status = "forgotten",
                updatedAt = now.coerceAtLeast(entry.updatedAt + 1), expiresAt = null, conflictIds = "", supersedes = "",
                validTo = now, tier = "", domain = "", sourceRef = ""))
            dao.deleteEdgesForEntry(entry.id)
        }
        matched.size
    }

    suspend fun forgetVersion(id: String, expectedUpdatedAt: Long): String? = db.withTransaction {
        val entry = dao.entry(id) ?: return@withTransaction "这条记忆已不存在"
        if (entry.status != "active" || entry.updatedAt != expectedUpdatedAt) return@withTransaction "记忆已更新，请重新打开"
        val scope = MemoryAutomationPolicy.parseScope(entry.scope)
        forget(scope, entry.topic)
        null
    }

    suspend fun versions(id: String): List<MemoryEntry> = db.withTransaction {
        val entry = dao.entry(id)?.takeUnless { it.status == "forgotten" } ?: return@withTransaction emptyList()
        val entries = dao.entriesInScope(entry.scope).filter { it.status != "forgotten" }.associateBy { it.id }
        val pending = ArrayDeque(entry.supersedes.split(',').filter(String::isNotBlank))
        val seen = mutableSetOf(entry.id)
        buildList {
            while (pending.isNotEmpty() && seen.size <= 100) {
                val predecessorId = pending.removeFirst()
                if (!seen.add(predecessorId)) continue
                val predecessor = entries[predecessorId] ?: continue
                add(predecessor)
                pending.addAll(predecessor.supersedes.split(',').filter(String::isNotBlank))
            }
        }.sortedByDescending { it.createdAt }
    }

    /** User edit creates an immutable predecessor; never overwrites a different active topic. */
    suspend fun correct(id: String, expectedUpdatedAt: Long, content: String): String? {
        var createdEntry: MemoryEntry? = null
        val error = db.withTransaction {
            val entry = dao.entry(id) ?: return@withTransaction "条目已不存在"
            if (entry.updatedAt != expectedUpdatedAt || entry.status != "active") return@withTransaction "记忆已变化，请关闭后重新查看"
            val now = clock().coerceAtLeast(entry.updatedAt + 1)
            if (entry.expiresAt?.let { it <= now } == true) return@withTransaction "此记忆已过期，不能更正为生效版本"
            if (content.trim().length !in 1..1200 || !MemoryAutomationPolicy.allowed(content) ||
                MemoryAutomationPolicy.sensitive(content) || MemoryAutomationPolicy.attemptsContextOverride(content)) {
                return@withTransaction "内容无效或含敏感信息、伪装指令"
            }
            val safe = sanitizeMemoryForStorage(content, 1200)
            if (safe.isBlank()) return@withTransaction "记忆正文不能为空"
            if (safe == entry.content) return@withTransaction "正文未变化"
            dao.update(entry.copy(status = "superseded", validTo = entry.validTo ?: now, updatedAt = now))
            dao.closeEdgesForEntry(entry.id, now)
            val corrected = entry.copy(
                id = UUID.randomUUID().toString(),
                content = safe,
                evidence = "",
                source = "${entry.scope}/manual_edit",
                createdAt = now,
                updatedAt = now,
                supersedes = entry.id,
                confidence = 1.0,
                conflictIds = "",
                fingerprint = LearningPolicy.evidenceHash(entry.scope + MemoryAutomationPolicy.dedupKey(safe)),
                tier = entry.resolvedTier().wire,
                domain = entry.resolvedDomain().wire,
                validFrom = now,
                validTo = null,
                sourceRef = "${entry.scope}/manual_edit",
            )
            dao.insert(corrected)
            syncGraphInTx(corrected, emptyList())
            createdEntry = corrected
            null
        }
        if (error == null) {
            createdEntry?.let {
                emitMemoryUpdated(it, "correct")
            }
        }
        return error
    }

    /** Full-note editor applies changed sections and newly added `## Heading` sections; missing/stale sections never erase data. */
    suspend fun saveNotebook(original: List<MemoryEntry>, markdown: String): String? {
        val plan = MemoryNotebookDocument.editPlan(markdown, original) ?: return "请保留每个段落的标记和标题；删除记忆请在条目详情操作"
        val changes = plan.changes
        val additions = plan.additions
        val saved = mutableListOf<MemoryEntry>()
        return try {
            withBackupLock { db.withTransaction {
                if ((changes.isNotEmpty() || additions.isNotEmpty()) && !memoryEnabled())
                    throw NotebookSaveException("记忆已关闭")
                val anchors = changes.map { it.entry } + additions.map { it.anchor }
                for (entry in anchors.distinctBy { it.id }) {
                    val current = dao.entry(entry.id)
                    if (current?.updatedAt != entry.updatedAt || current.status != "active" ||
                        current.scope != entry.scope || current.layer != entry.layer || current.expiresAt != entry.expiresAt
                    ) throw NotebookSaveException("有条目已更新。请返回并重新打开笔记")
                }
                for ((entry, topic, body) in changes) {
                    val target = MemoryAutomationPolicy.parseScope(entry.scope)
                    val duplicate = dao.entriesInScope(entry.scope).any { it.id != entry.id && it.status == "active" &&
                        it.layer == entry.layer && topicKey(it.topic) == topicKey(topic) }
                    if (duplicate) throw NotebookSaveException("标题已存在：$topic")
                    saved += writeActiveInTransaction(target, entry.layer, topic, body, "用户编辑完整笔记", "${entry.scope}/manual_edit",
                        MemoryWriteOrigin.USER, entry.expiresAt, entry.id)
                        ?: throw NotebookSaveException("条目未保存：$topic")
                }
                for ((baseEntry, topic, body) in additions) {
                    val target = MemoryAutomationPolicy.parseScope(baseEntry.scope)
                    val duplicate = dao.entriesInScope(baseEntry.scope).any { it.status == "active" &&
                        it.layer == baseEntry.layer && topicKey(it.topic) == topicKey(topic) }
                    if (duplicate) throw NotebookSaveException("标题已存在：$topic")
                    saved += writeActiveInTransaction(target, baseEntry.layer, topic, body, "用户编辑完整笔记新增段落", "${baseEntry.scope}/manual_edit",
                        MemoryWriteOrigin.USER, baseEntry.expiresAt)
                        ?: throw NotebookSaveException("条目未保存：$topic")
                }
            } }
            // A later invalid section rolls the whole transaction back. Publish only after commit.
            saved.forEach { emitMemoryUpdated(it, "write_active") }
            null
        } catch (e: NotebookSaveException) { e.message }
    }

    private class NotebookSaveException(message: String) : Exception(message)

    fun observeEntries() = dao.observeEntries()

    /** Unlike the activity feed, the notebook must see all active entries, including older scopes. */
    fun observeActiveEntries() = dao.observeActiveEntries().map { entries ->
        val now = clock()
        entries.filter { it.expiresAt == null || it.expiresAt > now }
    }
    fun observeConflicts() = dao.observeConflictEntries().map { entries ->
        val now = clock()
        entries.filter { it.expiresAt == null || it.expiresAt > now }
    }
    suspend fun conflictInbox(): List<MemoryEntry> {
        val now = clock()
        return dao.conflictEntries().filter { it.expiresAt == null || it.expiresAt > now }
    }
    suspend fun findBySourceRef(sourceRef: String): MemoryEntry? = dao.entryBySourceRef(sourceRef)
    fun observeJobs() = dao.observeJobs()
    fun observeQueueSize() = dao.observeQueueSize()

    suspend fun pin(id: String, pinned: Boolean): MemoryEntry? = db.withTransaction {
        val entry = dao.entry(id) ?: return@withTransaction null
        if (entry.status != "active") return@withTransaction null
        val now = clock().coerceAtLeast(entry.updatedAt + 1)
        val domain = entry.resolvedDomain()
        val targetTier = if (pinned) {
            MemoryTier.L0_CORE
        } else if (entry.scope.startsWith("project:") || domain == io.github.zhh_lgtm.nexo.memory.MemoryDomain.EXPERIENCE) {
            MemoryTier.L2_SPECIALIZED
        } else {
            MemoryTier.L1_LONG_TERM
        }
        val targetLayer = if (pinned) "core" else MemoryTaxonomy.toLegacyLayer(targetTier, domain)
        val targetImportance = if (pinned) maxOf(entry.importance, 0.95) else entry.importance.coerceAtMost(0.85)
        dao.updatePinTier(entry.id, targetTier.wire, targetLayer, targetImportance, now)
        dao.entry(entry.id)
    }

    /**
     * Resolves an item in the Layer 2 Conflict Inbox using one of the 4 canonical
     * [MemoryConflictResolution] actions, enforcing conflict status/signature CAS and
     * expiration checks before closing temporal edges rather than deleting history.
     */
    suspend fun resolveConflict(
        candidateId: String,
        resolution: MemoryConflictResolution,
        mergedContent: String? = null,
        mergedTopic: String? = null,
        expectedUpdatedAt: Long? = null,
        expectedConflictIds: String? = null,
    ): String? {
        var activatedForIndex: MemoryEntry? = null
        val error = db.withTransaction {
            val candidate = dao.entry(candidateId) ?: return@withTransaction "冲突条目已不存在"
            if (candidate.status != "conflict") return@withTransaction "该冲突条目已处理或状态已变化，请刷新后重试"
            if (expectedUpdatedAt != null && candidate.updatedAt != expectedUpdatedAt) {
                return@withTransaction "冲突条目已更新，请刷新后重新选择"
            }
            if (expectedConflictIds != null && candidate.conflictIds != expectedConflictIds) {
                return@withTransaction "关联冲突已变化，请刷新后重新选择"
            }
            val now = clock().coerceAtLeast(candidate.updatedAt + 1)
            if (candidate.expiresAt != null && candidate.expiresAt <= now) {
                return@withTransaction "冲突条目已过期，无法处理"
            }
            val peers = dao.entriesInScope(candidate.scope).filter { it.id != candidate.id }
            val activeConflicts = conflicts(peers, candidate.topic, candidate.content, now)
            val actualSignature = signature(activeConflicts)
            if (candidate.conflictIds.isNotBlank() && actualSignature != candidate.conflictIds) {
                dao.update(candidate.copy(conflictIds = actualSignature, updatedAt = now))
                return@withTransaction "关联记忆已变化，请刷新对比后重新选择"
            }
            when (resolution) {
                MemoryConflictResolution.KEEP_EXISTING -> {
                    dao.update(candidate.copy(status = "rejected", conflictIds = "", validTo = now, updatedAt = now))
                    dao.closeEdgesForEntry(candidate.id, now)
                    null
                }
                MemoryConflictResolution.REPLACE_WITH_NEW -> {
                    activeConflicts.forEach { old ->
                        val supersededAt = now.coerceAtLeast(old.updatedAt + 1)
                        dao.update(old.copy(status = "superseded", validTo = old.validTo ?: supersededAt, updatedAt = supersededAt))
                        dao.closeEdgesForEntry(old.id, supersededAt)
                    }
                    val activated = candidate.copy(
                        status = "active",
                        conflictIds = "",
                        supersedes = activeConflicts.sortedBy { it.id }.joinToString(",") { it.id },
                        tier = candidate.resolvedTier().wire,
                        domain = candidate.resolvedDomain().wire,
                        validFrom = candidate.effectiveValidFrom(),
                        validTo = null,
                        updatedAt = now,
                    )
                    dao.update(activated)
                    syncGraphInTx(activated, emptyList())
                    activatedForIndex = activated
                    null
                }
                MemoryConflictResolution.KEEP_BOTH -> {
                    val activated = candidate.copy(
                        status = "active",
                        conflictIds = "",
                        tier = candidate.resolvedTier().wire,
                        domain = candidate.resolvedDomain().wire,
                        validFrom = candidate.effectiveValidFrom(),
                        validTo = null,
                        updatedAt = now,
                    )
                    dao.update(activated)
                    syncGraphInTx(activated, emptyList())
                    activatedForIndex = activated
                    null
                }
                MemoryConflictResolution.MERGE_EDIT -> {
                    val rawContent = mergedContent?.trim().orEmpty()
                    val rawTopic = (mergedTopic?.takeIf { it.isNotBlank() } ?: candidate.topic).trim()
                    if (rawTopic.length !in 1..100 || rawContent.length !in 1..1200) {
                        return@withTransaction "合并内容长度不符合要求"
                    }
                    val combined = "$rawTopic\n$rawContent"
                    if (!MemoryAutomationPolicy.allowed(combined) || MemoryAutomationPolicy.sensitive(combined) ||
                        MemoryAutomationPolicy.attemptsContextOverride(combined)
                    ) {
                        return@withTransaction "合并内容包含敏感信息或越权指令"
                    }
                    val safeTopic = sanitizeMemoryForStorage(rawTopic, 100)
                    val safeContent = sanitizeMemoryForStorage(rawContent, 1200)
                    if (safeTopic.isBlank() || safeContent.isBlank()) return@withTransaction "合并内容不能为空"
                    activeConflicts.forEach { old ->
                        val supersededAt = now.coerceAtLeast(old.updatedAt + 1)
                        dao.update(old.copy(status = "superseded", validTo = old.validTo ?: supersededAt, updatedAt = supersededAt))
                        dao.closeEdgesForEntry(old.id, supersededAt)
                    }
                    val merged = candidate.copy(
                        topic = safeTopic,
                        content = safeContent,
                        fingerprint = LearningPolicy.evidenceHash(candidate.scope + MemoryAutomationPolicy.dedupKey(safeContent)),
                        status = "active",
                        confidence = 1.0,
                        conflictIds = "",
                        supersedes = activeConflicts.sortedBy { it.id }.joinToString(",") { it.id },
                        tier = candidate.resolvedTier().wire,
                        domain = candidate.resolvedDomain().wire,
                        validFrom = candidate.effectiveValidFrom(),
                        validTo = null,
                        updatedAt = now,
                    )
                    dao.update(merged)
                    syncGraphInTx(merged, emptyList())
                    activatedForIndex = merged
                    null
                }
            }
        }
        if (error == null) {
            activatedForIndex?.let {
                emitMemoryUpdated(it, "resolve_conflict")
            }
        }
        return error
    }

    suspend fun searchLibrary(query: String, scope: String, layer: String, filter: Int): List<MemoryEntry> {
        val terms = MemoryFullTextQuery(query)
        if (terms.empty) return emptyList()
        searchIndex.ensureReady()
        return terms.library(dao, scope, layer, filter, clock())
    }

    private suspend fun indexed(scopes: List<AgentMemoryScope>, query: String, limit: Int): List<MemoryEntry> {
        val terms = MemoryFullTextQuery(query)
        val keys = scopes.map { it.key }.distinct()
        if (keys.isEmpty() || terms.empty) return emptyList()
        searchIndex.ensureReady()
        return keys.chunked(400).flatMap { terms.active(dao, it, clock(), limit) }
    }

    suspend fun forPrompt(scopes: List<AgentMemoryScope>, query: String): List<MemoryEntry> {
        val keys = scopes.map { it.key }.distinct()
        if (keys.isEmpty()) return emptyList()
        val terms = MemoryFullTextQuery(query)
        if (!terms.empty) searchIndex.ensureReady() // index mutex must not be acquired inside the read transaction
        return db.withTransaction {
            // A correction cannot commit between the resident and keyword reads and inject both versions.
            val now = clock()
            val resident = keys.flatMap { dao.activeResident(it, now, 24) }
            val matching = if (terms.empty) emptyList()
                else keys.chunked(400).flatMap { terms.active(dao, it, now, 48) }
            (resident + matching).distinctBy { it.id }
        }
    }

    suspend fun decide(id: String, expectedUpdatedAt: Long, action: String, expectedConflicts: String = ""): String? {
        var activatedForIndex: MemoryEntry? = null
        val error = db.withTransaction {
            var entry = dao.entry(id) ?: return@withTransaction "条目已不存在，请刷新"
            if (entry.updatedAt != expectedUpdatedAt) return@withTransaction "条目已更新，请重新审阅"
            val now = clock().coerceAtLeast(entry.updatedAt + 1)
            if (entry.status in setOf("pending", "conflict", "butler_review")) {
                val peers = dao.entriesInScope(entry.scope).filter { it.id != entry.id }
                val currentConflicts = conflicts(peers, entry.topic, entry.content, now)
                val review = SedimentReviewPolicy.reviewMemory(
                    topic = entry.topic,
                    content = entry.content,
                    evidence = entry.evidence,
                    source = entry.source,
                    confidence = entry.confidence,
                    hasConflict = currentConflicts.isNotEmpty(),
                )
                if (!review.approved) {
                    dao.update(entry.copy(status = "rejected", validTo = entry.validTo ?: now, updatedAt = now))
                    dao.closeEdgesForEntry(entry.id, entry.validTo ?: now)
                    return@withTransaction "软件管家审核未通过：${review.reasonCodes.joinToString("；")}"
                }
                entry = entry.copy(
                    status = "butler_approved",
                    confidence = review.score.coerceIn(0.0, 1.0),
                    conflictIds = signature(currentConflicts),
                    updatedAt = now,
                )
                dao.update(entry)
            }
            if (action == "archive" && entry.status == "active" ||
                action == "reject" && entry.status in setOf("butler_approved", "pending", "conflict")
            ) {
                val closedAt = entry.validTo ?: now
                dao.update(
                    entry.copy(
                        status = if (action == "archive") "archived" else "rejected",
                        validTo = closedAt,
                        conflictIds = "",
                        updatedAt = now,
                    ),
                )
                dao.closeEdgesForEntry(entry.id, closedAt)
                return@withTransaction null
            }
            if (action !in setOf("confirm", "replace", "keep_both") || entry.status !in setOf("butler_approved", "pending", "conflict"))
                return@withTransaction "该条目当前不能执行此操作"
            if (entry.expiresAt?.let { it <= now } == true) return@withTransaction "条目已过期，请重新提取"
            val conflicts = conflicts(dao.entriesInScope(entry.scope).filter { it.id != entry.id }, entry.topic, entry.content, now)
            val actual = signature(conflicts)
            if (actual.isNotEmpty() && (action == "confirm" || expectedConflicts != actual)) {
                dao.update(entry.copy(status = "conflict", conflictIds = actual, updatedAt = now))
                return@withTransaction "发现新增或变化的冲突，请对照后重新选择"
            }
            if (action == "replace") conflicts.forEach {
                dao.update(it.copy(status = "superseded", validTo = it.validTo ?: now, updatedAt = now))
                dao.closeEdgesForEntry(it.id, now)
            }
            val activated = entry.copy(
                status = "active",
                updatedAt = now,
                conflictIds = "",
                supersedes = if (action == "replace") conflicts.joinToString(",") { it.id } else "",
                tier = entry.resolvedTier().wire,
                domain = entry.resolvedDomain().wire,
                validFrom = entry.effectiveValidFrom(),
                validTo = null,
            )
            dao.update(activated)
            syncGraphInTx(activated, emptyList())
            activatedForIndex = activated
            null
        }
        if (error == null) {
            activatedForIndex?.let {
                emitMemoryUpdated(it, "confirm")
            }
        }
        return error
    }

    suspend fun review(id: String, expectedUpdatedAt: Long): String? = db.withTransaction {
        val entry = dao.entry(id) ?: return@withTransaction "条目已不存在，请刷新"
        if (entry.updatedAt != expectedUpdatedAt) return@withTransaction "条目已更新，请重新审阅"
        if (entry.status !in setOf("pending", "conflict", "butler_review")) {
            return@withTransaction "该条目不需要软件管家复核"
        }
        val now = clock().coerceAtLeast(entry.updatedAt + 1)
        val peers = dao.entriesInScope(entry.scope).filter { it.id != entry.id }
        val currentConflicts = conflicts(peers, entry.topic, entry.content, now)
        val review = SedimentReviewPolicy.reviewMemory(
            topic = entry.topic,
            content = entry.content,
            evidence = entry.evidence.substringAfter('\n', entry.evidence).trim(),
            source = entry.source,
            confidence = entry.confidence,
            hasConflict = currentConflicts.isNotEmpty(),
        )
        dao.update(entry.copy(
            status = if (review.approved) "butler_approved" else "rejected",
            confidence = review.score.coerceIn(0.0, 1.0),
            conflictIds = signature(currentConflicts),
            updatedAt = now,
        ))
        if (review.approved) null else "软件管家审核未通过：${review.reasonCodes.joinToString("；")}"
    }

    suspend fun edit(id: String, content: String, expectedUpdatedAt: Long? = null): String? = db.withTransaction {
        val entry = dao.entry(id) ?: return@withTransaction "条目已不存在"
        if (expectedUpdatedAt != null && entry.updatedAt != expectedUpdatedAt) return@withTransaction "条目已更新，请重新审阅"
        if (entry.status !in memoryReviewStatuses) return@withTransaction "只有待确认记忆可以在此修改"
        if (content.trim().length !in 4..1200 || MemoryAutomationPolicy.sensitive(content) ||
            !MemoryAutomationPolicy.allowed(content) || MemoryAutomationPolicy.attemptsContextOverride(content)
        ) return@withTransaction "内容无效或包含敏感字段"
        val safe = sanitizeMemoryForStorage(content, 1200)
        val peers = dao.entriesInScope(entry.scope).filter { it.id != id }
        if (peers.any { MemoryAutomationPolicy.equivalent(it.content, safe) }) return@withTransaction "已存在相同记忆，请处理已有条目"
        val conflicts = conflicts(peers, entry.topic, safe, clock())
        val review = SedimentReviewPolicy.reviewMemory(
            topic = entry.topic,
            content = safe,
            evidence = entry.evidence.substringAfter('\n', entry.evidence).trim(),
            source = entry.source,
            confidence = entry.confidence,
            hasConflict = conflicts.isNotEmpty(),
        )
        if (!review.approved) return@withTransaction "软件管家审核未通过：${review.reasonCodes.joinToString("；")}"
        dao.update(entry.copy(content = safe, status = "butler_approved", confidence = review.score.coerceIn(0.0, 1.0),
            fingerprint = LearningPolicy.evidenceHash(entry.scope + MemoryAutomationPolicy.dedupKey(safe)),
            conflictIds = signature(conflicts), updatedAt = clock().coerceAtLeast(entry.updatedAt + 1)))
        null
    }

    suspend fun active(scopes: List<AgentMemoryScope>): List<MemoryEntry> {
        val keys = scopes.map { it.key }.distinct()
        if (keys.isEmpty()) return emptyList()
        val now = clock()
        // Bound SQLite bind parameters without changing the newest-first ordering.
        return if (keys.size <= 500) dao.activeEntries(keys, now)
            else keys.chunked(500).flatMap { dao.activeEntries(it, now) }.sortedByDescending { it.updatedAt }
    }

    suspend fun activeByIds(
        ids: Collection<String>,
        scopes: Set<String>,
        atMs: Long = clock(),
    ): List<MemoryEntry> {
        val distinctIds = ids.asSequence().filter(String::isNotBlank).distinct().toList()
        val scopeList = scopes.asSequence().filter(String::isNotBlank).distinct().toList()
        if (distinctIds.isEmpty() || scopeList.isEmpty()) return emptyList()
        return distinctIds.chunked(200).flatMap { idChunk ->
            scopeList.chunked(200).flatMap { scopeChunk ->
                dao.activeEntriesByIds(idChunk, scopeChunk, atMs)
            }
        }.distinctBy { it.id }
    }

    internal suspend fun recent(scopes: List<AgentMemoryScope>, limit: Int): List<MemoryEntry> {
        val now = clock()
        return scopes.map { it.key }.distinct().chunked(400).flatMap { dao.recent(it, now, limit) }
            .sortedWith(compareByDescending<MemoryEntry> { it.layer == "core" }.thenByDescending { it.updatedAt })
            .take(limit)
    }

    suspend fun context(scopes: List<AgentMemoryScope>, maxChars: Int = 4000): String = recent(scopes, 120)
        .sortedBy { if (it.layer == "core") 0 else 1 }.joinToString("\n") { "[${it.scope}] ${it.topic}: ${it.content}" }.take(maxChars)

    suspend fun search(scopes: List<AgentMemoryScope>, query: String, limit: Int = 12): List<MemoryEntry> =
        searchExplained(scopes, query, limit).entries.map { it.entry }

    suspend fun searchExplained(
        scopes: List<AgentMemoryScope>,
        query: String,
        limit: Int = 12,
        semanticScorer: MemorySemanticScorer<MemoryEntry>? = null,
    ): MemoryRetrievalResult<MemoryEntry> {
        val matches = indexed(scopes, query, limit.coerceIn(6, 30) * 8)
        val candidates = if (semanticScorer == null) matches else (matches + recent(scopes, 160)).distinctBy { it.id }
        return MemoryHybridRetriever.retrieve(
            entries = candidates, query = query, scopes = scopes, now = clock(), limit = limit,
            semanticScorer = semanticScorer,
            lexicalRanks = matches.mapIndexed { index, entry -> entry.id to index }.toMap(),
        )
    }

    fun conflictEntries(entry: MemoryEntry, entries: List<MemoryEntry>): List<MemoryEntry> =
        conflicts(entries.filter { it.scope == entry.scope && it.id != entry.id }, entry.topic, entry.content, clock())

    suspend fun invalidate(id: String, reason: String = "invalidated"): MemoryEntry? = db.withTransaction {
        val current = dao.entry(id) ?: return@withTransaction null
        if (current.status == "forgotten") return@withTransaction null
        val now = clock().coerceAtLeast(current.updatedAt + 1)
        val updated = current.copy(
            status = "archived",
            validTo = current.validTo ?: now,
            updatedAt = now,
            conflictIds = "",
            sourceRef = current.effectiveSourceRef(),
            tier = current.resolvedTier().wire,
            domain = current.resolvedDomain().wire,
        )
        dao.update(updated)
        dao.closeEdgesForEntry(updated.id, updated.validTo ?: now)
        updated
    }

    suspend fun runLifecyclePass(
        retentionDays: Int = 30,
        scopeNames: Map<String, String> = emptyMap(),
    ): LifecyclePassReport {
        val report = MemoryLifecycle.run(db, dao, graphRepository, clock(), retentionDays, scopeNames)
        backfillEmbeddings()
        return report
    }

    private suspend fun syncGraphInTx(entry: MemoryEntry, extraTriples: List<MemoryGraphTriple>) {
        val triples = graphTriples(entry, extraTriples)
        if (triples.isNotEmpty()) graphRepository.syncEntryInTransaction(entry, triples)
    }

    private fun defaultImportanceFor(tier: MemoryTier, origin: MemoryWriteOrigin): Double = when (tier) {
        MemoryTier.L0_CORE -> 0.92
        MemoryTier.L1_LONG_TERM -> if (origin == MemoryWriteOrigin.USER) 0.80 else 0.72
        MemoryTier.L2_SPECIALIZED -> if (origin == MemoryWriteOrigin.USER) 0.76 else 0.68
        MemoryTier.L3_EVENT -> if (origin == MemoryWriteOrigin.USER) 0.62 else 0.50
    }

    private fun defaultStabilityFor(tier: MemoryTier): Double = when (tier) {
        MemoryTier.L0_CORE -> 0.95
        MemoryTier.L1_LONG_TERM -> 0.80
        MemoryTier.L2_SPECIALIZED -> 0.70
        MemoryTier.L3_EVENT -> 0.35
    }

    private fun conflicts(entries: List<MemoryEntry>, topic: String, content: String, now: Long, exactTopicOnly: Boolean = false) = entries.filter {
        it.status == "active" && (it.expiresAt == null || it.expiresAt > now) && (it.validTo == null || it.validTo > now) &&
            (MemoryAutomationPolicy.normalize(it.topic) == MemoryAutomationPolicy.normalize(topic) || !exactTopicOnly && MemoryAutomationPolicy.similarity(it.content, content) >= 0.56) &&
            !MemoryAutomationPolicy.equivalent(it.content, content)
    }
    // Keep meaningful punctuation in explicitly named keys (e.g. C# and C++ are different topics).
    private fun topicKey(topic: String) = MemoryAutomationPolicy.dedupKey(topic).lowercase(java.util.Locale.ROOT)

    private fun signature(entries: List<MemoryEntry>) = entries.sortedBy { it.id }.joinToString(",") { "${it.id}@${it.updatedAt}" }
}
