package io.github.mangi.nexo.fork.learning

import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.json.JSONArray

/** Transactional learning operations. The host supplies one Room database and its own DAO. */
abstract class LearningStore protected constructor(
    private val database: RoomDatabase,
    private val dao: LearningDao,
    private val clock: () -> Long,
    private val ids: () -> String,
    private val notice: (String) -> Unit,
) {
    suspend fun propose(input: LearningProposalInput): LearningProposalResult = database.withTransaction {
        val now = clock()
        require(LearningScope.valid(input.scope)) { "经验作用域无效" }
        val activeRules = dao.activeRules().filter { it.scope == input.scope }
        val policy = when (
            val result = LearningPolicy.evaluate(
                kind = input.kind,
                title = input.title,
                content = input.content,
                evidence = input.evidence,
                activeRules = activeRules,
            )
        ) {
            LearningPolicyResult.Blocked -> return@withTransaction LearningProposalResult.BlockedByPolicy
            LearningPolicyResult.Empty -> return@withTransaction LearningProposalResult.Empty
            is LearningPolicyResult.Accepted -> result
        }
        val hash = LearningPolicy.fingerprint(input.kind, policy.title, policy.content)
        val sourceRef = LearningPolicy.sanitizeForStorage(input.sourceRef, 240)
        val evidenceHash = LearningPolicy.evidenceHash("$sourceRef\n${policy.evidence}")
        val evidence = LearningEvidenceEntity(
            id = "",
            candidateId = "",
            sourceRef = sourceRef,
            excerptHash = evidenceHash,
            excerpt = policy.evidence,
            observedAt = now,
        )
        (dao.candidateByHash(hash, input.scope) ?: dao.candidates(1000).firstOrNull {
            it.scope == input.scope && it.kind == input.kind.wireValue && io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy.equivalent(it.content, policy.content)
        })?.let { existing ->
            dao.insertEvidence(evidence.copy(id = "${existing.id}:$evidenceHash", candidateId = existing.id))
            dao.touchCandidate(existing.id, now)
            val reviewed = reviewCandidateInTransaction(checkNotNull(dao.candidate(existing.id)), now)
            return@withTransaction LearningProposalResult.Existing(candidateView(reviewed))
        }
        val candidateId = ids()
        val candidate = LearningCandidateEntity(
            id = candidateId,
            scope = input.scope,
            kind = input.kind.wireValue,
            title = policy.title,
            content = policy.content,
            contentHash = hash,
            status = LearningStatus.BUTLER_REVIEW.wireValue,
            confidence = policy.confidence,
            sourceRef = sourceRef,
            createdAt = now,
            updatedAt = now,
        )
        dao.insertCandidate(candidate)
        dao.insertEvidence(
            evidence.copy(
                id = "$candidateId:$evidenceHash",
                candidateId = candidateId,
            ),
        )
        val reviewed = reviewCandidateInTransaction(candidate, now)
        LearningProposalResult.Created(candidateView(reviewed))
    }

    suspend fun confirm(candidateId: String, overrideConflict: Boolean = false, expectedConflict: String? = null): LearningMutationResult {
        val now = clock()
        val outcome = database.withTransaction {
            var candidate = dao.candidate(candidateId)
                ?: return@withTransaction Rejected("学习候选不存在")
            var status = LearningStatus.entries.firstOrNull { it.wireValue == candidate.status }
                ?: return@withTransaction Rejected("学习候选状态无效")
            if (status in setOf(
                    LearningStatus.CONFIRMED,
                    LearningStatus.REJECTED,
                    LearningStatus.PROMOTED,
                )
            ) {
                return@withTransaction Rejected("该候选已结束，不能再次确认")
            }
            if (status != LearningStatus.BUTLER_APPROVED) {
                candidate = reviewCandidateInTransaction(candidate, now)
                status = LearningStatus.entries.firstOrNull { it.wireValue == candidate.status }
                    ?: return@withTransaction Rejected("软件管家审核状态无效")
            }
            if (status != LearningStatus.BUTLER_APPROVED) {
                return@withTransaction Rejected("候选未通过软件管家审核，不能提交人工批准")
            }
            val currentConflicts = conflictsFor(candidate)
            val signature = conflictSignature(currentConflicts)
            if (expectedConflict != null && expectedConflict != signature)
                return@withTransaction Rejected("冲突规则已更新，请重新对照")
            if (currentConflicts.isNotEmpty() && !overrideConflict) {
                return@withTransaction Rejected("该候选与现有规则冲突，必须由用户显式覆盖后才能确认")
            }
            val transitioned = dao.transitionCandidateState(
                id = candidateId,
                expectedStatus = candidate.status,
                newStatus = LearningStatus.CONFIRMED.wireValue,
                updatedAt = now,
                confirmedAt = now,
            )
            if (transitioned == 0) return@withTransaction Rejected("候选状态已被其他操作更新，请刷新后重试")
            dao.insertFeedback(
                LearningFeedbackEntity(
                    id = ids(),
                    candidateId = candidateId,
                    action = "confirm",
                    note = if (overrideConflict && currentConflicts.isNotEmpty()) "override:$signature" else "user-confirmed",
                    createdAt = now,
                ),
            )
            Accepted
        }
        if (outcome is Rejected) return rejected(outcome.reason)
        return success()
    }

    suspend fun reviewCandidate(candidateId: String): LearningMutationResult = database.withTransaction {
        val candidate = dao.candidate(candidateId)
            ?: return@withTransaction LearningMutationResult.Rejected("学习候选不存在")
        val reviewed = reviewCandidateInTransaction(candidate, clock().coerceAtLeast(candidate.updatedAt + 1))
        if (reviewed.status == LearningStatus.REJECTED.wireValue) {
            val reason = dao.feedback(candidateId).lastOrNull { it.action == "butler_reject" }?.note
                ?: "软件管家审核未通过"
            return@withTransaction LearningMutationResult.Rejected(reason)
        }
        success()
    }

    suspend fun reject(candidateId: String): LearningMutationResult {
        val now = clock()
        val outcome = database.withTransaction {
            val candidate = dao.candidate(candidateId)
                ?: return@withTransaction Rejected("学习候选不存在")
            if (candidate.status in setOf(
                    LearningStatus.REJECTED.wireValue,
                    LearningStatus.PROMOTED.wireValue,
                )
            ) {
                return@withTransaction Rejected("该候选已结束，不能再次拒绝")
            }
            val transitioned = dao.transitionCandidateState(
                id = candidateId,
                expectedStatus = candidate.status,
                newStatus = LearningStatus.REJECTED.wireValue,
                updatedAt = now,
            )
            if (transitioned == 0) return@withTransaction Rejected("候选状态已被其他操作更新，请刷新后重试")
            dao.insertFeedback(
                LearningFeedbackEntity(
                    id = ids(),
                    candidateId = candidateId,
                    action = "reject",
                    note = "user-rejected",
                    createdAt = now,
                ),
            )
            Accepted
        }
        if (outcome is Rejected) return rejected(outcome.reason)
        return success()
    }

    suspend fun promote(candidateId: String): LearningMutationResult {
        val now = clock()
        var promotedTitle = ""
        var promotedVersionValue = 0
        var promotedSource = ""
        val outcome = database.withTransaction {
            val candidate = dao.candidate(candidateId)
                ?: return@withTransaction Rejected("学习候选不存在")
            if (candidate.status != LearningStatus.CONFIRMED.wireValue) {
                return@withTransaction Rejected("只有用户已确认的候选才能晋升")
            }
            val kind = LearningKind.fromWire(candidate.kind)
                ?: return@withTransaction Rejected("学习类型无效")
            val currentConflicts = conflictsFor(candidate)
            if (currentConflicts.isNotEmpty()) {
                val approved = dao.feedback(candidateId).lastOrNull { it.action == "confirm" }?.note
                if (approved != "override:${conflictSignature(currentConflicts)}") {
                    dao.updateCandidateState(candidateId, "conflict", now)
                    return@withTransaction Rejected("现有规则已变化，请重新审阅冲突后确认")
                }
            }
            val existing = dao.ruleByKey(kind.wireValue, candidate.title, candidate.scope) ?: currentConflicts.firstOrNull()
            val ruleId: String
            val previousContent: String
            if (existing == null) {
                ruleId = ids()
                previousContent = ""
                promotedVersionValue = 1
                promotedTitle = candidate.title
                promotedSource = candidate.sourceRef
                dao.insertRule(LearningRuleEntity(
                    id = ruleId,
                    scope = candidate.scope,
                    kind = kind.wireValue,
                    title = candidate.title,
                    content = candidate.content,
                    currentVersion = 1,
                    status = LearningRuleStatus.ACTIVE.wireValue,
                    createdAt = now,
                    updatedAt = now,
                ))
                dao.insertRuleVersion(LearningRuleVersionEntity(
                    id = ids(), ruleId = ruleId, version = 1, content = candidate.content,
                    candidateId = candidateId, reason = "confirmed-promotion", createdAt = now,
                    sourceRef = candidate.sourceRef,
                ))
            } else {
                ruleId = existing.id
                previousContent = existing.content
                val version = existing.currentVersion + 1
                promotedVersionValue = version
                promotedTitle = candidate.title
                promotedSource = candidate.sourceRef
                val updated = dao.transitionRuleVersion(
                    id = existing.id,
                    expectedVersion = existing.currentVersion,
                    newVersion = version,
                    content = candidate.content,
                    status = LearningRuleStatus.ACTIVE.wireValue,
                    updatedAt = now,
                )
                if (updated == 0) {
                    return@withTransaction Rejected("学习规则已被其他操作更新，请刷新后重试")
                }
                dao.insertRuleVersion(LearningRuleVersionEntity(
                    id = ids(), ruleId = ruleId, version = version, content = candidate.content,
                    candidateId = candidateId, reason = "confirmed-promotion", createdAt = now,
                    sourceRef = candidate.sourceRef,
                ))
            }
            val archivedByThisChange = currentConflicts.filter { it.id != ruleId }
            val transitioned = dao.transitionCandidateState(
                id = candidateId,
                expectedStatus = LearningStatus.CONFIRMED.wireValue,
                newStatus = LearningStatus.PROMOTED.wireValue,
                updatedAt = now,
                promotedRuleId = ruleId,
                confirmedAt = candidate.confirmedAt ?: now,
            )
            if (transitioned == 0) {
                return@withTransaction Rejected("候选已被其他操作晋升，请刷新后重试")
            }
            archivedByThisChange.forEach {
                dao.updateRule(it.copy(status = LearningRuleStatus.ARCHIVED.wireValue, updatedAt = now))
            }
            dao.insertRuleChange(LearningRuleChangeEntity(
                id = ids(),
                ruleId = ruleId,
                ruleVersion = promotedVersionValue,
                changeType = "promote",
                sourceRef = candidate.sourceRef.take(240),
                previousContent = previousContent.take(4_000),
                archivedRules = JSONArray(archivedByThisChange.map { "${it.id}@${it.currentVersion}" }).toString(),
                createdAt = now,
            ))
            dao.insertFeedback(LearningFeedbackEntity(
                id = ids(), candidateId = candidateId, action = "promote", note = ruleId, createdAt = now,
            ))
            Accepted
        }
        if (outcome is Rejected) return rejected(outcome.reason)
        notice("已启用《$promotedTitle》v$promotedVersionValue · 来源 ${promotedSource.ifBlank { "未知" }} · 可在经验库回滚")
        return success()
    }

    suspend fun rollback(ruleId: String, versionId: String): LearningMutationResult {
        var restoredVersion = 0
        val now = clock()
        var rolledBackTitle = ""
        var restoredCount = 0
        val outcome = database.withTransaction {
            val rule = dao.rule(ruleId) ?: return@withTransaction Rejected("学习规则不存在")
            val targetVersion = dao.ruleVersion(versionId)?.takeIf { it.ruleId == ruleId }
                ?: return@withTransaction Rejected("目标版本不属于该学习规则")
            restoredVersion = targetVersion.version
            if (targetVersion.version >= rule.currentVersion) {
                return@withTransaction Rejected("请选择更早的历史版本进行回滚")
            }
            rolledBackTitle = rule.title
            // Only changes newer than the target are undone; every version row stays readable.
            val undone = dao.ruleChanges(ruleId).filter { it.ruleVersion > targetVersion.version }
            val archives = pendingRuleArchives(undone)
            val nextVersion = rule.currentVersion + 1
            val updated = dao.transitionRuleVersion(
                id = rule.id,
                expectedVersion = rule.currentVersion,
                newVersion = nextVersion,
                content = targetVersion.content,
                status = LearningRuleStatus.ACTIVE.wireValue,
                updatedAt = now,
            )
            if (updated == 0) return@withTransaction Rejected("学习规则已被其他操作更新，请刷新后重试")
            dao.insertRuleVersion(LearningRuleVersionEntity(
                id = ids(), ruleId = rule.id, version = nextVersion, content = targetVersion.content,
                candidateId = targetVersion.candidateId, reason = "rollback-to-v${targetVersion.version}",
                createdAt = now, sourceRef = targetVersion.sourceRef.ifBlank { "rollback:v${targetVersion.version}" },
            ))
            val restored = mutableListOf<String>()
            archives.forEach { (archivedId, archive) ->
                val archivedRule = dao.rule(archivedId) ?: return@forEach
                if (archive.matches(archivedRule, rule.scope)) {
                    // Restore the user's older rule instead of deleting the learned one outright.
                    dao.updateRule(archivedRule.copy(status = LearningRuleStatus.ACTIVE.wireValue, updatedAt = now))
                    restored += archivedId
                }
            }
            restoredCount = restored.size
            dao.insertRuleChange(LearningRuleChangeEntity(
                id = ids(), ruleId = rule.id, ruleVersion = nextVersion, changeType = "rollback",
                sourceRef = "rollback:v${targetVersion.version}", previousContent = rule.content.take(4_000),
                archivedRules = JSONArray(restored).toString(), createdAt = now,
            ))
            Accepted
        }
        if (outcome is Rejected) return rejected(outcome.reason)
        notice("已回滚《$rolledBackTitle》到 v$restoredVersion" +
            if (restoredCount > 0) "，恢复 $restoredCount 条被归档经验；原版本全部保留" else "；原版本全部保留")
        return success()
    }

    suspend fun archiveRule(ruleId: String): LearningMutationResult = database.withTransaction {
        val rule = dao.rule(ruleId) ?: return@withTransaction rejected("学习规则不存在")
        dao.updateRule(rule.copy(status = LearningRuleStatus.ARCHIVED.wireValue, updatedAt = clock()))
        success()
    }

    suspend fun pinRule(ruleId: String, pinned: Boolean): LearningMutationResult = database.withTransaction {
        val rule = dao.rule(ruleId) ?: return@withTransaction rejected("学习规则不存在")
        dao.updateRule(rule.copy(pinned = pinned, updatedAt = clock()))
        success()
    }

    suspend fun editCandidate(id: String, content: String): LearningMutationResult = database.withTransaction {
        val candidate = dao.candidate(id) ?: return@withTransaction rejected("候选不存在")
        if (candidate.status !in setOf("butler_approved", "pending", "conflict")) {
            return@withTransaction rejected("只有待人工批准的候选可以修改")
        }
        val kind = LearningKind.fromWire(candidate.kind) ?: return@withTransaction rejected("类型无效")
        val policy = LearningPolicy.evaluate(kind, candidate.title, content, candidateView(candidate).evidence.firstOrNull()?.excerpt.orEmpty(), dao.activeRules().filter { it.scope == candidate.scope })
        if (policy !is LearningPolicyResult.Accepted) return@withTransaction rejected("内容无效或用户禁止保存")
        val hash = LearningPolicy.fingerprint(kind, policy.title, policy.content)
        if (dao.candidateByHash(hash, candidate.scope)?.id?.let { it != id } == true) return@withTransaction rejected("已存在相同候选")
        val edited = candidate.copy(
            content = policy.content,
            contentHash = hash,
            status = LearningStatus.BUTLER_REVIEW.wireValue,
            updatedAt = clock().coerceAtLeast(candidate.updatedAt + 1),
        )
        dao.updateCandidate(edited)
        reviewCandidateInTransaction(edited, edited.updatedAt)
        success()
    }

    private suspend fun reviewCandidateInTransaction(
        candidate: LearningCandidateEntity,
        now: Long,
    ): LearningCandidateEntity {
        if (candidate.status == LearningStatus.BUTLER_APPROVED.wireValue ||
            candidate.status in setOf(
                LearningStatus.CONFIRMED.wireValue,
                LearningStatus.PROMOTED.wireValue,
                LearningStatus.REJECTED.wireValue,
            )
        ) return candidate
        val kind = LearningKind.fromWire(candidate.kind) ?: return candidate.copy(status = LearningStatus.REJECTED.wireValue)
        val evidence = dao.evidence(candidate.id)
        val conflicts = conflictsFor(candidate)
        val decision = SedimentReviewPolicy.reviewLearning(
            kind = kind,
            title = candidate.title,
            content = candidate.content,
            evidence = evidence.joinToString("\n") { it.excerpt },
            sourceRef = candidate.sourceRef,
            confidence = candidate.confidence,
            hasConflict = conflicts.isNotEmpty(),
        )
        val nextStatus = if (decision.approved) LearningStatus.BUTLER_APPROVED else LearningStatus.REJECTED
        val transitioned = dao.transitionCandidateState(
            id = candidate.id,
            expectedStatus = candidate.status,
            newStatus = nextStatus.wireValue,
            updatedAt = now.coerceAtLeast(candidate.updatedAt + 1),
        )
        val updated = if (transitioned == 1) {
            dao.insertFeedback(
                LearningFeedbackEntity(
                    id = "butler-${candidate.id}-${nextStatus.wireValue}",
                    candidateId = candidate.id,
                    action = if (decision.approved) "butler_approve" else "butler_reject",
                    note = decision.summary.take(240),
                    createdAt = now,
                ),
            )
            dao.candidate(candidate.id) ?: candidate.copy(status = nextStatus.wireValue)
        } else {
            dao.candidate(candidate.id) ?: candidate
        }
        return updated
    }

    private suspend fun conflictsFor(candidate: LearningCandidateEntity): List<LearningRuleEntity> {
        val kind = LearningKind.fromWire(candidate.kind) ?: LearningKind.FACT
        return dao.activeRules().filter { it.scope == candidate.scope }.filter { rule ->
            (LearningPolicy.evaluate(kind, candidate.title, candidate.content, "", listOf(rule)) as? LearningPolicyResult.Accepted)?.conflict != null
        }
    }

    private fun conflictSignature(rules: List<LearningRuleEntity>): String = rules.sortedBy { it.id }
        .joinToString(",") { "${it.id}:${it.currentVersion}" }

    suspend fun activeRules(scopes: Set<String> = setOf("global")): List<LearningRuleEntity> =
        dao.activeRules().filter { it.scope in scopes && LearningScope.valid(it.scope) }

    suspend fun context(maxChars: Int = 2400, scopes: Set<String> = setOf("global"), query: String = ""): String {
        val selected = search(query, 50, scopes)
        var remaining = maxChars.coerceAtLeast(0)
        return selected.mapNotNull { rule ->
            val entry = "[${rule.scope}] ${rule.title} v${rule.currentVersion}: ${rule.content}"
            if (entry.length + 1 > remaining) null else entry.also { remaining -= it.length + 1 }
        }.joinToString("\n")
    }

    fun observe() = database.invalidationTracker.createFlow(
        "learning_candidates", "learning_rules", "learning_evidence", "learning_rule_versions",
        "learning_rule_changes",
    ).map { snapshot() }.flowOn(Dispatchers.IO)

    suspend fun snapshot(): LearningSnapshot = database.withTransaction {
        val candidates = dao.candidates().map { rawCandidate ->
            val candidate = if (rawCandidate.status in setOf(
                    LearningStatus.BUTLER_REVIEW.wireValue,
                    LearningStatus.PENDING.wireValue,
                    LearningStatus.CONFLICT.wireValue,
                )
            ) reviewCandidateInTransaction(rawCandidate, clock()) else rawCandidate
            candidateView(candidate, dao.evidence(candidate.id).map { evidence ->
                LearningEvidenceView(evidence.id, evidence.sourceRef, evidence.excerpt, evidence.observedAt)
            })
        }
        val rules = dao.allRules().map { rule ->
            LearningRuleView(
                id = rule.id,
                scope = rule.scope,
                kind = LearningKind.fromWire(rule.kind) ?: LearningKind.FACT,
                title = rule.title,
                content = rule.content,
                currentVersion = rule.currentVersion,
                active = rule.status == LearningRuleStatus.ACTIVE.wireValue,
                pinned = rule.pinned,
                versions = dao.ruleVersions(rule.id).map { version ->
                    LearningRuleVersionView(version.id, version.version, version.content, version.reason,
                        version.createdAt, version.sourceRef)
                },
            )
        }
        LearningSnapshot(candidates, rules)
    }

    suspend fun search(query: String, limit: Int = 12, scopes: Set<String> = setOf("global")): List<LearningRuleView> =
        activeRules(scopes).map { rule -> rule to io.github.zhh_lgtm.nexo.memory.TaskMemorySelector.relevance(query, rule.title + "\n" + rule.content) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<LearningRuleEntity, Int>> { it.second }.thenByDescending { it.first.pinned })
            .take(limit.coerceIn(1, 50))
            .map { (rule, _) -> LearningRuleView(rule.id, LearningKind.fromWire(rule.kind) ?: LearningKind.FACT,
                rule.title, rule.content, rule.currentVersion, true, rule.pinned, emptyList(), rule.scope) }

    suspend fun recordFailure(
        errorCode: String,
        message: String,
        sourceRef: String,
        scope: String = "global",
    ): LearningProposalResult {
        // Only runtime-owned categories and built-in tool identifiers may be persisted.
        require(errorCode == "TOOL_RESOURCE_BUSY")
        require(message.matches(Regex("[a-z][a-z0-9_]{0,79}")))
        require(sourceRef == "automation:tool_failure")
        return propose(LearningProposalInput(
            kind = LearningKind.FAILURE_FIX,
            title = "工具 $message 资源繁忙",
            content = "工具 $message 失败，资源繁忙时检查占用并等待任务结束后再重试。",
            evidence = "工具 $message 返回 TOOL_RESOURCE_BUSY。",
            sourceRef = sourceRef,
            scope = scope,
        ))
    }

    suspend fun recentFailureReminders(query: String, scopes: Set<String> = setOf("global")): List<String> {
        if (query.isBlank()) return emptyList()
        val now = clock()
        return dao.recentFailureCandidates(now - 7L * 24 * 60 * 60 * 1000, now + 1)
            .filter { it.scope in scopes && LearningScope.valid(it.scope) }
            .filter { query.contains(it.title.removePrefix("工具 ").removeSuffix(" 资源繁忙"), ignoreCase = true) }
            .take(5)
            .map { it.content }
    }

    private suspend fun candidateView(
        candidate: LearningCandidateEntity,
        evidence: List<LearningEvidenceView>? = null,
    ): LearningCandidateView {
        val actualEvidence = evidence ?: dao.evidence(candidate.id).map { row ->
            LearningEvidenceView(row.id, row.sourceRef, row.excerpt, row.observedAt)
        }
        return LearningCandidateView(
        id = candidate.id,
        scope = candidate.scope,
        kind = LearningKind.fromWire(candidate.kind) ?: LearningKind.FACT,
        title = candidate.title,
        content = candidate.content,
        status = LearningStatus.entries.firstOrNull { it.wireValue == candidate.status } ?: LearningStatus.BUTLER_REVIEW,
        confidence = candidate.confidence,
        sourceRef = candidate.sourceRef,
        createdAt = candidate.createdAt,
        updatedAt = candidate.updatedAt,
        promotedRuleId = candidate.promotedRuleId,
            evidence = actualEvidence,
            conflicts = conflictsFor(candidate).map { LearningConflictView(it.id, it.title, it.content, it.currentVersion) },
            reviewSummary = dao.feedback(candidate.id)
                .lastOrNull { it.action == "butler_approve" || it.action == "butler_reject" }
                ?.note
                .orEmpty(),
        )
    }

    private suspend fun success() = LearningMutationResult.Success(snapshot())

    private fun rejected(reason: String) = LearningMutationResult.Rejected(reason)

    private data object Accepted
    private data class Rejected(val reason: String)
}
