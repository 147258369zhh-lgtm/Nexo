package io.github.mangi.nexo.agent.approval

import io.github.mangi.nexo.agent.runtime.LegacyRunIds
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.storage.PendingApprovalDao
import io.github.mangi.nexo.storage.PendingApprovalEntity
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Durable repository backing the 0-thread `WAITING_FOR_APPROVAL` Pending Approval Inbox
 * over `NexoRunDatabase.pendingApprovalDao()` (zero schema changes).
 */
class PendingApprovalInboxRepository(
    private val dao: () -> PendingApprovalDao,
    private val audit: (JSONObject) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private fun auditDecision(value: JSONObject) {
        try {
            audit(value)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // A committed decision cannot be retried as a fresh user action.
            AndroidAgentLogger.warn("Approval audit unavailable: " + error.javaClass.simpleName)
        }
    }

    sealed interface ResolutionOutcome {
        data class Resolved(val item: PendingApprovalItem) : ResolutionOutcome
        data object NotFound : ResolutionOutcome
        data class Expired(val item: PendingApprovalItem) : ResolutionOutcome
        data class AlreadyResolved(val item: PendingApprovalItem) : ResolutionOutcome
    }

    /** Compare and replace in SQLite. Audit only after the transaction releases its writer. */
    suspend fun enqueueIfCurrent(item: PendingApprovalItem, expected: PendingApprovalItem?): Boolean =
        withContext(Dispatchers.IO) {
            require(expected == null || item.runId == expected.runId)
            val inserted = dao().replacePendingIfCurrent(
                pendingEntity(item), expected?.approvalId, expected?.status?.wireValue,
            )
            if (inserted) auditEnqueued(item)
            inserted
        }

    private fun pendingEntity(item: PendingApprovalItem): PendingApprovalEntity {
        require(item.status == PendingApprovalStatus.PENDING && item.toolName.isNotBlank())
        val summaryJson = encodeSummary(item)
        return PendingApprovalEntity(
            approvalId = item.approvalId,
            runId = item.runId,
            toolName = item.toolName,
            origin = item.origin.wireValue,
            riskClass = item.risk.wireValue,
            summaryJson = summaryJson,
            status = PendingApprovalStatus.PENDING.wireValue,
            createdAt = item.createdAtMs,
            expiresAt = item.expiresAtMs,
            resolvedAt = null,
        )
    }

    private fun auditEnqueued(item: PendingApprovalItem) {
        auditDecision(
            JSONObject()
                .put("type", "pending_approval_enqueued")
                .put("approval_id", item.approvalId)
                .put("run_id", item.runId)
                .put("tool", item.toolName)
                .put("origin", item.origin.wireValue)
                .put("risk", item.risk.wireValue)
                .put("red_line", item.redLine?.wireValue ?: JSONObject.NULL)
                .put("expires_at", item.expiresAtMs)
                .put("at", item.createdAtMs),
        )
    }

    suspend fun enqueue(item: PendingApprovalItem): PendingApprovalRequest = withContext(Dispatchers.IO) {
        val entity = pendingEntity(item)
        val inbox = dao()
        if (inbox.insertPending(entity) == -1L) {
            check(inbox.find(item.approvalId) == entity) { "APPROVAL_ID_CONFLICT" }
        } else {
            auditEnqueued(item)
        }
        PendingApprovalRequest(
            approvalId = item.approvalId,
            runId = LegacyRunIds.runId(item.runId),
            toolName = item.toolName,
            origin = item.origin.wireValue,
            riskClass = item.risk.wireValue,
            summaryJson = entity.summaryJson,
            toolCallId = item.toolCallId,
            argumentsDigest = item.argumentsDigest.orEmpty(),
            createdAtMs = item.createdAtMs,
            expiresAtMs = item.expiresAtMs,
        )
    }

    /** If checkpoint persistence fails, revoke only the exact row transferred by this invocation. */
    suspend fun linkAndSuspendChild(
        request: PendingApprovalRequest,
        childId: String,
        parent: io.github.zhh_lgtm.nexo.kernel.api.RunId,
        subagentId: String,
        type: String,
        toolCallId: String,
        suspendChild: () -> Unit,
    ): PendingApprovalRequest {
        val summary = JSONObject(request.summaryJson)
            .put("child_run_id", childId)
            .put("subagent_id", subagentId)
            .put("subagent_type", type)
            .put("subagent_tool_call_id", toolCallId)
            .toString()
        val linked = request.copy(runId = parent, summaryJson = summary)
        val caller = kotlinx.coroutines.currentCoroutineContext()
        caller.ensureActive()
        return withContext(kotlinx.coroutines.NonCancellable) {
            check(linkChild(request, childId, parent, summary)) { "CHILD_APPROVAL_LINK_FAILED" }
            try {
                caller.ensureActive()
                suspendChild()
                linked
            } catch (failure: Exception) {
                try {
                    cancelLinked(linked)
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
    }

    /** A deferred child may have already enqueued under the parent identity. */
    suspend fun linkChild(
        request: PendingApprovalRequest,
        childId: String,
        parent: io.github.zhh_lgtm.nexo.kernel.api.RunId,
        enrichedSummary: String,
    ): Boolean = withContext(Dispatchers.IO) {
        if (request.runId != parent && request.runId != LegacyRunIds.runId(childId)) return@withContext false
        val inbox = dao()
        val row = inbox.find(request.approvalId) ?: return@withContext false
        val item = decodeEntity(row) ?: return@withContext false
        if (item.status != PendingApprovalStatus.PENDING || item.isExpiredAt(clock()) ||
            item.toolName != request.toolName || item.toolCallId != request.toolCallId ||
            item.argumentsDigest.orEmpty() != request.argumentsDigest ||
            LegacyRunIds.runId(row.runId) != request.runId || row.summaryJson != request.summaryJson
        ) return@withContext false
        inbox.linkParent(row.approvalId, row.runId, row.summaryJson, parent.value, enrichedSummary) == 1
    }

    suspend fun cancelLinked(request: PendingApprovalRequest): Boolean = withContext(Dispatchers.IO) {
        dao().cancelLinked(request.approvalId, request.runId.value, request.summaryJson, clock()) == 1
    }

    fun observePending(): Flow<List<PendingApprovalItem>> =
        dao().observePending(clock()).map { rows ->
            val now = clock()
            rows.mapNotNull(::decodeEntity).filter { !it.isExpiredAt(now) }
        }

    suspend fun listPending(): List<PendingApprovalItem> = withContext(Dispatchers.IO) {
        val now = clock()
        dao().expireStale(now)
        dao().byStatus(PendingApprovalStatus.PENDING.wireValue)
            .mapNotNull(::decodeEntity)
            .filter { !it.isExpiredAt(now) }
    }

    suspend fun find(approvalId: String): PendingApprovalItem? = withContext(Dispatchers.IO) {
        dao().find(approvalId)?.let(::decodeEntity)
    }

    suspend fun latestForRun(runId: String): PendingApprovalItem? = withContext(Dispatchers.IO) {
        dao().latestForRun(runId)?.let(::decodeEntity)
    }

    suspend fun expireStale(): Int = withContext(Dispatchers.IO) {
        dao().expireStale(clock())
    }

    suspend fun resolve(
        approvalId: String,
        approved: Boolean,
        grantScope: ApprovalGrantScope = ApprovalGrantScope.ONCE,
        resolutionNote: String? = null,
    ): ResolutionOutcome = withContext(Dispatchers.IO) {
        val now = clock()
        val inbox = dao()
        val existingEntity = inbox.find(approvalId) ?: return@withContext ResolutionOutcome.NotFound
        val existing = decodeEntity(existingEntity) ?: return@withContext ResolutionOutcome.NotFound
        val effectiveScope = if (existing.allowForThisRunOption && existing.redLine == null) grantScope
            else ApprovalGrantScope.ONCE
        val targetStatus = when {
            !approved -> PendingApprovalStatus.REJECTED
            effectiveScope == ApprovalGrantScope.FOR_THIS_RUN -> PendingApprovalStatus.APPROVED_RUN
            else -> PendingApprovalStatus.APPROVED_ONCE
        }
        val updatedRows = inbox.resolveIfPending(
            approvalId, targetStatus.wireValue, now, existingEntity.runId, existingEntity.summaryJson,
        )
        if (updatedRows <= 0) {
            inbox.expireStale(now)
            val refreshed = inbox.find(approvalId)?.let(::decodeEntity) ?: return@withContext ResolutionOutcome.NotFound
            if (refreshed.status == PendingApprovalStatus.PENDING) return@withContext ResolutionOutcome.NotFound
            return@withContext if (refreshed.status == PendingApprovalStatus.EXPIRED) {
                ResolutionOutcome.Expired(refreshed.copy(status = PendingApprovalStatus.EXPIRED))
            } else {
                ResolutionOutcome.AlreadyResolved(refreshed)
            }
        }
        val resolvedItem = existing.copy(
            status = targetStatus,
            decidedAtMs = now,
            grantScope = if (approved) effectiveScope else null,
            resolutionNote = resolutionNote?.take(240),
        )
        auditDecision(
            JSONObject()
                .put("type", "pending_approval_resolved")
                .put("approval_id", approvalId)
                .put("run_id", resolvedItem.runId)
                .put("tool", resolvedItem.toolName)
                .put("status", targetStatus.wireValue)
                .put("approved", approved)
                .put("grant_scope", effectiveScope.wireValue)
                .put("red_line", resolvedItem.redLine?.wireValue ?: JSONObject.NULL)
                .put("at", now),
        )
        ResolutionOutcome.Resolved(resolvedItem)
    }

    suspend fun cancelForRun(runId: String): Unit = withContext(Dispatchers.IO) {
        dao().cancelPending(runId, clock())
        Unit
    }

    suspend fun deleteForRun(runId: String) = withContext(Dispatchers.IO) {
        dao().deleteForRun(runId)
    }

    private fun encodeSummary(item: PendingApprovalItem): String {
        fun safe(text: String, limit: Int): String =
            redactSecrets(OtpPlaceholderVault.Default.redactForPersistence(text, item.runId)).take(limit)
        return JSONObject()
            .put("title", safe(item.title, 160))
            .put("who", safe(item.who, 120))
            .put("what", safe(item.what, 300))
            .put("target", safe(item.target, 240))
            .put("reason", safe(item.reason, 480))
            .put("red_line", item.redLine?.wireValue ?: JSONObject.NULL)
            .put("allow_for_this_run", item.allowForThisRunOption && item.redLine == null)
            .put("learnable", item.learnable && item.redLine == null)
            .put("reason_code", item.reasonCode.take(80))
            .put("tool_call_id", item.toolCallId ?: JSONObject.NULL)
            .put("arguments_digest", item.argumentsDigest ?: JSONObject.NULL)
            .put("scope_key", item.scopeKey ?: JSONObject.NULL)
            .put("learning_scope_json", item.learningScopeJson ?: JSONObject.NULL)
            .toString()
    }

    private fun decodeEntity(entity: PendingApprovalEntity): PendingApprovalItem? {
        val summary = try {
            JSONObject(entity.summaryJson)
        } catch (_: org.json.JSONException) {
            return null
        }
        val status = PendingApprovalStatus.entries.firstOrNull { it.wireValue == entity.status } ?: return null
        val origin = PolicyOrigin.entries.firstOrNull { it.wireValue == entity.origin || it.name == entity.origin } ?: return null
        val risk = PolicyRisk.entries.firstOrNull { it.wireValue == entity.riskClass || it.name == entity.riskClass } ?: return null
        if (!summary.has("red_line") || entity.runId.isBlank() || entity.approvalId.isBlank() ||
            entity.toolName.isBlank() || entity.createdAt < 0L || entity.expiresAt < entity.createdAt
        ) return null
        val redLine = if (summary.isNull("red_line")) null
            else HardRedLine.fromWireValue(summary.optString("red_line")) ?: return null
        val allowRun = summary.opt("allow_for_this_run") == true && redLine == null
        if (status == PendingApprovalStatus.APPROVED_RUN && !allowRun) return null
        val grantScope = when (status) {
            PendingApprovalStatus.APPROVED_RUN -> ApprovalGrantScope.FOR_THIS_RUN
            PendingApprovalStatus.APPROVED_ONCE -> ApprovalGrantScope.ONCE
            else -> null
        }
        return PendingApprovalItem(
            approvalId = entity.approvalId,
            runId = entity.runId,
            toolName = entity.toolName,
            origin = origin,
            risk = risk,
            status = status,
            title = summary.optString("title").ifBlank { "待你确认的操作" },
            who = summary.optString("who").ifBlank { "本地任务" },
            what = summary.optString("what").ifBlank { entity.toolName },
            target = summary.optString("target").ifBlank { entity.toolName },
            reason = summary.optString("reason").ifBlank { "需要你确认后继续执行" },
            redLine = redLine,
            allowForThisRunOption = allowRun,
            learnable = summary.opt("learnable") == true && redLine == null,
            reasonCode = summary.optString("reason_code"),
            toolCallId = summary.optString("tool_call_id").takeIf { it.isNotBlank() && it != "null" },
            argumentsDigest = summary.optString("arguments_digest").takeIf { it.isNotBlank() && it != "null" },
            scopeKey = summary.optString("scope_key").takeIf { it.isNotBlank() && it != "null" },
            createdAtMs = entity.createdAt,
            expiresAtMs = entity.expiresAt,
            decidedAtMs = entity.resolvedAt,
            grantScope = grantScope,
            learningScopeJson = summary.optString("learning_scope_json").takeIf { it.isNotBlank() && it != "null" },
        )
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 24L * 60L * 60L * 1000L

        private val SECRET_KEY_VALUE = Regex(
            """(?i)\b(password|passwd|token|secret|api[_-]?key|authorization|credential)\b\s*[:=]\s*\S+""",
        )

        private fun redactSecrets(input: String): String =
            SECRET_KEY_VALUE.replace(input) { match -> "${match.groupValues[1]}=[已保护]" }
    }
}
