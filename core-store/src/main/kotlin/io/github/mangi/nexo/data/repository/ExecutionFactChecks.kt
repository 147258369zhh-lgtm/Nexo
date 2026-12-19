package io.github.mangi.nexo.data.repository

import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.storage.NexoRunLedgerSchema
import io.github.zhh_lgtm.nexo.application.api.*
import io.github.zhh_lgtm.nexo.kernel.api.*

internal class ExecutionFactChecks(private val classify: (String) -> EffectClass) {
    fun validateToolFact(db: SupportSQLiteDatabase, runId: RunId, fact: ExecutionFact) {
        if (fact.type !in setOf(RunEventType.TOOL_ITEM_STARTED, RunEventType.TOOL_ITEM_COMPLETED)) return
        require(fact.itemId != null && fact.turnId != null && !fact.toolName.isNullOrBlank()) { "TOOL_IDENTITY_REQUIRED" }
        NexoRunLedgerSchema.queryTable(
            db, "execution_events", arrayOf("type", "turn_id", "tool_name"),
            "run_id=? AND item_id=?", arrayOf(runId.value, fact.itemId?.value.orEmpty()), orderBy = "sequence ASC",
        ).use { rows ->
            val prior = buildList { while (rows.moveToNext()) add(Triple(rows.getString(0), rows.getString(1), rows.getString(2))) }
            if (fact.type == RunEventType.TOOL_ITEM_STARTED) {
                check(prior.isEmpty()) { "DUPLICATE_TOOL_ITEM" }
            } else {
                check(prior.size == 1 && prior.single().first == RunEventType.TOOL_ITEM_STARTED.name) { "ORPHAN_OR_DUPLICATE_TOOL_RESULT" }
                require(prior.single().second == fact.turnId?.value && prior.single().third == fact.toolName) { "TOOL_RESULT_IDENTITY_MISMATCH" }
            }
        }
    }

    fun validateInputFact(db: SupportSQLiteDatabase, runId: RunId, fact: ExecutionFact) {
        if (fact.type !in setOf(RunEventType.USER_INPUT_REQUIRED, RunEventType.USER_INPUT_RESOLVED)) return
        require(fact.itemId != null && fact.payloadRef != null) { "INPUT_IDENTITY_REQUIRED" }
        val itemId = checkNotNull(fact.itemId)
        val requested = fact.type == RunEventType.USER_INPUT_REQUIRED
        require(if (requested) fact.success == null else fact.success != null) { "INPUT_RESULT_REQUIRED" }
        NexoRunLedgerSchema.queryTable(
            db, "execution_events", arrayOf("type"),
            "run_id=? AND item_id=?", arrayOf(runId.value, itemId.value), orderBy = "sequence ASC",
        ).use { rows ->
            val prior = buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            check(if (requested) prior.isEmpty() else prior == listOf(RunEventType.USER_INPUT_REQUIRED.name)) {
                "ORPHAN_OR_DUPLICATE_INPUT"
            }
        }
    }

    fun pendingInputCount(db: SupportSQLiteDatabase, id: RunId): Long = NexoRunLedgerSchema.rawQuery(
        db,
        """SELECT COUNT(*) FROM execution_events starts WHERE starts.run_id=? AND starts.type='USER_INPUT_REQUIRED'
        AND NOT EXISTS (SELECT 1 FROM execution_events ends WHERE ends.run_id=starts.run_id
            AND ends.item_id=starts.item_id AND ends.type='USER_INPUT_RESOLVED')""",
        arrayOf(id.value),
    ).use { it.moveToFirst(); it.getLong(0) }

    fun validateEventWaitFact(db: SupportSQLiteDatabase, runId: RunId, fact: ExecutionFact) {
        if (fact.type !in setOf(RunEventType.EVENT_WAIT_REQUIRED, RunEventType.EVENT_WAIT_RESOLVED)) return
        require(fact.itemId != null && fact.payloadRef != null) { "EVENT_WAIT_IDENTITY_REQUIRED" }
        val requested = fact.type == RunEventType.EVENT_WAIT_REQUIRED
        require(
            if (requested) fact.success == null && fact.errorCode == null && fact.state == RunState.WAITING_EVENT
            else fact.success != null && (fact.success == true || fact.errorCode != null),
        ) { "INVALID_EVENT_WAIT" }
        NexoRunLedgerSchema.queryTable(
            db, "execution_events", arrayOf("type", "payload_ref"),
            "run_id=? AND item_id=?", arrayOf(runId.value, fact.itemId?.value.orEmpty()), orderBy = "sequence ASC",
        ).use { rows ->
            val prior = buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) }
            if (requested) {
                check(prior.isEmpty()) { "DUPLICATE_EVENT_WAIT" }
            } else {
                check(prior.size == 1 && prior.single().first == RunEventType.EVENT_WAIT_REQUIRED.name) {
                    "ORPHAN_OR_DUPLICATE_EVENT_WAIT"
                }
                require(prior.single().second == fact.payloadRef) { "EVENT_WAIT_IDENTITY_MISMATCH" }
            }
        }
    }

    fun pendingEventWaitCount(db: SupportSQLiteDatabase, id: RunId): Long = NexoRunLedgerSchema.rawQuery(
        db,
        """SELECT COUNT(*) FROM execution_events starts WHERE starts.run_id=? AND starts.type='EVENT_WAIT_REQUIRED'
        AND NOT EXISTS (SELECT 1 FROM execution_events ends WHERE ends.run_id=starts.run_id
            AND ends.item_id=starts.item_id AND ends.type='EVENT_WAIT_RESOLVED')""",
        arrayOf(id.value),
    ).use { it.moveToFirst(); it.getLong(0) }

    fun unsettledToolCount(db: SupportSQLiteDatabase, id: RunId): Long = NexoRunLedgerSchema.rawQuery(
        db,
        """SELECT COUNT(*) FROM execution_events starts WHERE starts.run_id=? AND starts.type='TOOL_ITEM_STARTED'
        AND NOT EXISTS (SELECT 1 FROM execution_events ends WHERE ends.run_id=starts.run_id
            AND ends.item_id=starts.item_id AND ends.type='TOOL_ITEM_COMPLETED' AND ends.success IS NOT NULL)""",
        arrayOf(id.value),
    ).use { it.moveToFirst(); it.getLong(0) }

    fun toolNeedsEffectReview(toolName: String?): Boolean =
        toolName != null && classify(toolName) != EffectClass.READ

    fun pendingEffectReviewCount(db: SupportSQLiteDatabase, runId: RunId, exceptItemId: String? = null): Int =
        pendingEffectReviewRows(db, runId.value, exceptItemId).size

    fun pendingEffectReviewRows(db: SupportSQLiteDatabase, runId: String, exceptItemId: String? = null): List<Pair<String, String?>> =
        NexoRunLedgerSchema.rawQuery(
            db,
            // Only an ordered, unambiguous receipt or explicit review settles a write.
            """WITH receipts AS (
                SELECT item_id, COUNT(*) AS total, MIN(sequence) AS first_seq, MAX(sequence) AS last_seq,
                    MAX(CASE WHEN type='TOOL_ITEM_COMPLETED' THEN sequence END) AS finished,
                    MAX(CASE WHEN type='TOOL_ITEM_COMPLETED' THEN success END) AS outcome,
                    MAX(CASE WHEN type='TOOL_EFFECT_REVIEW_RESOLVED' AND success=1
                        AND payload_ref IN (?,?,?) THEN sequence END) AS reviewed
                FROM execution_events WHERE run_id=? AND item_id IS NOT NULL
                GROUP BY item_id
                HAVING COUNT(turn_id)=COUNT(*) AND MIN(turn_id)=MAX(turn_id)
                   AND COUNT(tool_name)=COUNT(*) AND MIN(tool_name)=MAX(tool_name)
            )
            SELECT starts.item_id, starts.tool_name FROM execution_events starts
            JOIN execution_runs runs ON runs.run_id=starts.run_id
            LEFT JOIN receipts r ON r.item_id=starts.item_id AND r.first_seq=starts.sequence
              AND r.last_seq<=runs.last_sequence AND r.finished>starts.sequence
              AND ((r.total=2 AND r.outcome IN (0,1))
                OR (r.total=3 AND r.outcome IS NULL AND r.reviewed>r.finished))
            WHERE starts.run_id=? AND starts.type='TOOL_ITEM_STARTED' AND r.item_id IS NULL
            ORDER BY starts.sequence ASC""".trimIndent(),
            arrayOf(EffectReviewDecision.ACKNOWLEDGED.reference, EffectReviewDecision.CANCELLED.reference,
                EffectReviewDecision.RERUN_REQUESTED.reference, runId, runId),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val itemId = rows.getString(0)
                    if (itemId.isNullOrBlank() || itemId == exceptItemId) continue
                    if (toolNeedsEffectReview(rows.getString(1))) add(itemId to rows.getString(1))
                }
            }
        }

    fun validateEffectReviewFact(db: SupportSQLiteDatabase, runId: RunId, fact: ExecutionFact) {
        if (fact.type != RunEventType.TOOL_EFFECT_REVIEW_RESOLVED) return
        require(fact.itemId != null && !fact.toolName.isNullOrBlank() && fact.success == true) { "EFFECT_REVIEW_IDENTITY_REQUIRED" }
        require(EffectReviewDecision.fromReference(fact.payloadRef) != null) { "EFFECT_REVIEW_DECISION_REQUIRED" }
        require(toolNeedsEffectReview(fact.toolName)) { "EFFECT_REVIEW_NOT_REQUIRED" }
        NexoRunLedgerSchema.queryTable(
            db, "execution_events", arrayOf("type", "tool_name", "success"),
            "run_id=? AND item_id=?", arrayOf(runId.value, fact.itemId?.value.orEmpty()), orderBy = "sequence ASC",
        ).use { rows ->
            var started = 0; var unknown = 0; var resolved = 0; var identityMatches = true
            while (rows.moveToNext()) {
                when (rows.getString(0)) {
                    RunEventType.TOOL_ITEM_STARTED.name -> { started++; identityMatches = identityMatches && rows.getString(1) == fact.toolName }
                    RunEventType.TOOL_ITEM_COMPLETED.name -> if (rows.isNull(2)) unknown++
                    RunEventType.TOOL_EFFECT_REVIEW_RESOLVED.name -> resolved++
                }
            }
            check(started == 1 && identityMatches && unknown == 1 && resolved == 0) { "EFFECT_REVIEW_NOT_PENDING" }
        }
    }

    fun validateApprovalFact(db: SupportSQLiteDatabase, runId: RunId, fact: ExecutionFact) {
        if (fact.type !in setOf(RunEventType.APPROVAL_REQUIRED, RunEventType.APPROVAL_RESOLVED)) return
        require(fact.itemId != null && !fact.toolName.isNullOrBlank()) { "APPROVAL_IDENTITY_REQUIRED" }
        NexoRunLedgerSchema.queryTable(
            db, "execution_events", arrayOf("type", "tool_name"),
            "run_id=? AND item_id=? AND type IN ('APPROVAL_REQUIRED','APPROVAL_RESOLVED')",
            arrayOf(runId.value, fact.itemId?.value.orEmpty()), orderBy = "sequence ASC",
        ).use { rows ->
            val prior = buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) }
            if (fact.type == RunEventType.APPROVAL_REQUIRED) {
                check(prior.isEmpty()) { "DUPLICATE_APPROVAL_ITEM" }
                require(fact.success == null) { "APPROVAL_NOT_RESOLVED" }
            } else {
                check(prior.size == 1 && prior.single().first == RunEventType.APPROVAL_REQUIRED.name) { "ORPHAN_OR_DUPLICATE_APPROVAL" }
                require(prior.single().second == fact.toolName && fact.success != null) { "APPROVAL_RESULT_IDENTITY_MISMATCH" }
            }
        }
    }

    fun pendingApprovalCount(db: SupportSQLiteDatabase, id: RunId): Long = NexoRunLedgerSchema.rawQuery(
        db,
        """SELECT COUNT(*) FROM execution_events starts WHERE starts.run_id=? AND starts.type='APPROVAL_REQUIRED'
        AND NOT EXISTS (SELECT 1 FROM execution_events ends WHERE ends.run_id=starts.run_id
            AND ends.item_id=starts.item_id AND ends.type='APPROVAL_RESOLVED')""",
        arrayOf(id.value),
    ).use { it.moveToFirst(); it.getLong(0) }

    fun validateWorkflowFact(db: SupportSQLiteDatabase, runId: RunId, fact: ExecutionFact) {
        val expected = when (fact.toolName) {
            "goal_manage" -> RunEventType.GOAL_UPDATED
            "plan_manage" -> RunEventType.PLAN_UPDATED
            "notepad_manage" -> RunEventType.NOTEPAD_UPDATED
            else -> null
        }
        val type = fact.type
        if (type !in setOf(
                RunEventType.WORKFLOW_UPDATE_STARTED, RunEventType.WORKFLOW_UPDATE_FAILED,
                RunEventType.GOAL_UPDATED, RunEventType.PLAN_UPDATED, RunEventType.NOTEPAD_UPDATED,
            )
        ) return
        require(fact.itemId != null && expected != null) { "WORKFLOW_IDENTITY_REQUIRED" }
        NexoRunLedgerSchema.queryTable(
            db, "execution_events", arrayOf("type", "tool_name"),
            "run_id=? AND item_id=?",
            arrayOf(runId.value, fact.itemId?.value.orEmpty()), orderBy = "sequence ASC",
        ).use { rows ->
            val prior = buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) }
            if (type == RunEventType.WORKFLOW_UPDATE_STARTED) {
                check(prior.isEmpty()) { "DUPLICATE_WORKFLOW_ITEM" }
                require(fact.success == null && fact.payloadRef == null) { "INVALID_WORKFLOW_START" }
            } else {
                check(prior.size == 1 && prior.single().first == RunEventType.WORKFLOW_UPDATE_STARTED.name) { "ORPHAN_OR_DUPLICATE_WORKFLOW_RESULT" }
                require(prior.single().second == fact.toolName) { "WORKFLOW_RESULT_IDENTITY_MISMATCH" }
                require(
                    if (type == RunEventType.WORKFLOW_UPDATE_FAILED) fact.success == false
                    else type == expected && fact.success == true && fact.payloadRef != null,
                ) { "INVALID_WORKFLOW_RESULT" }
            }
        }
    }

    fun unsettledWorkflowCount(db: SupportSQLiteDatabase, id: RunId): Long = NexoRunLedgerSchema.rawQuery(
        db,
        """SELECT COUNT(*) FROM execution_events starts WHERE starts.run_id=? AND starts.type='WORKFLOW_UPDATE_STARTED'
        AND NOT EXISTS (SELECT 1 FROM execution_events ends WHERE ends.run_id=starts.run_id
            AND ends.item_id=starts.item_id AND ends.type IN ('GOAL_UPDATED','PLAN_UPDATED','NOTEPAD_UPDATED','WORKFLOW_UPDATE_FAILED'))""",
        arrayOf(id.value),
    ).use { it.moveToFirst(); it.getLong(0) }

    fun hasUnsettledModelRequest(db: SupportSQLiteDatabase, id: RunId): Boolean = NexoRunLedgerSchema.rawQuery(
        db, "SELECT 1 FROM execution_model_requests WHERE run_id=? AND settlement_json IS NULL LIMIT 1", arrayOf(id.value),
    ).use { it.moveToFirst() }
}
