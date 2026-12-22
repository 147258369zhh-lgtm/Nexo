package io.github.mangi.nexo.data.repository

import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.storage.NexoRunLedgerSchema
import io.github.zhh_lgtm.nexo.application.api.*
import io.github.zhh_lgtm.nexo.kernel.api.*

/** A recovery pass uses one transaction and the same database as the admission fence. */
internal class ExecutionRecovery(
    private val db: SupportSQLiteDatabase,
    private val checks: ExecutionFactChecks,
    private val find: (RunId) -> ExecutionRunSnapshot?,
    private val append: (RunId, ExecutionFact) -> ExecutionCommit,
) {
    /** Reconcile process-death evidence while the runtime holds the live-root admission fence. */
    fun reconcileAbandonedRuns(now: Long, liveRoots: Set<RunId>) {
        val protectedIds = liveRoots.mapTo(hashSetOf()) { it.value }
        if (protectedIds.isNotEmpty()) {
            val placeholders = liveRoots.joinToString(",") { "?" }
            NexoRunLedgerSchema.rawQuery(
                db,
                """WITH RECURSIVE live(run_id) AS (
                    SELECT run_id FROM execution_run_links WHERE run_id IN ($placeholders)
                    UNION SELECT child.run_id FROM live JOIN execution_run_links child
                        ON child.parent_run_id=live.run_id
                ) SELECT run_id FROM live""".trimIndent(),
                liveRoots.map { it.value }.toTypedArray(),
            ).use { rows ->
                while (rows.moveToNext()) protectedIds.add(rows.getString(0))
            }
        }
        reconcileAbandonedToolEffects(now, protectedIds)
        reconcileAbandonedEventWaits(now, protectedIds)
        reconcileAbandonedApprovals(now, protectedIds)
        val abandoned = NexoRunLedgerSchema.rawQuery(
            db,
            "SELECT run_id FROM execution_runs WHERE state IN ('RUNNING','VERIFYING')",
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val id = rows.getString(0)
                    if (id !in protectedIds) add(RunId(id))
                }
            }
        }
        abandoned.forEach { runId ->
            // A later event can obscure a durable question or approval in the run projection.
            if (checks.pendingInputCount(db, runId) > 0 || checks.pendingApprovalCount(db, runId) > 0) {
                return@forEach
            }
            append(runId, ExecutionFact(
                key = "run:process-restarted",
                type = RunEventType.RUN_INTERRUPTED,
                createdAt = now,
                state = RunState.INTERRUPTED,
                errorCode = "RUN_PROCESS_RESTARTED",
            ))
        }
    }

    /** Make interrupted writes visible to the existing explicit local review path. */
    fun markUnconfirmedWrites(runId: RunId, now: Long): Int {
        val starts = NexoRunLedgerSchema.rawQuery(
            db,
            """SELECT starts.* FROM execution_events starts
               JOIN execution_runs runs ON runs.run_id=starts.run_id
               WHERE starts.run_id=? AND starts.type='TOOL_ITEM_STARTED'
                 AND starts.item_id IS NOT NULL AND starts.turn_id IS NOT NULL
                 AND starts.sequence <= runs.last_sequence
                 AND starts.item_id IN (SELECT item_id FROM execution_events
                   WHERE run_id=? AND item_id IS NOT NULL GROUP BY item_id HAVING COUNT(*)=1)
                 AND (runs.state NOT IN ('FAILED','CANCELLED','INTERRUPTED') OR EXISTS (
                   SELECT 1 FROM execution_events terminal
                   WHERE terminal.run_id=starts.run_id AND terminal.state=runs.state
                     AND terminal.type='RUN_' || runs.state
                     AND terminal.sequence>starts.sequence AND terminal.sequence<=runs.last_sequence))
               ORDER BY starts.sequence""",
            arrayOf(runId.value, runId.value),
        ).use { rows -> buildList { while (rows.moveToNext()) add(readFact(rows)) } }
        val writes = starts.filter { checks.toolNeedsEffectReview(it.toolName) }
        if (writes.isEmpty()) return 0
        val run = find(runId) ?: error("RUN_NOT_FOUND")
        for (start in writes) {
            val item = checkNotNull(start.itemId)
            append(runId, ExecutionFact(
                key = "tool:effect:${item.value}:unconfirmed",
                type = RunEventType.TOOL_ITEM_COMPLETED,
                createdAt = now,
                turnId = start.turnId,
                itemId = item,
                state = run.state,
                toolName = start.toolName,
                errorCode = "EFFECT_REVIEW_REQUIRED",
            ))
        }
        return writes.size
    }

    /** Recover older interrupted writes without reopening the Run or charging elapsed time since its end. */
    private fun recoverTerminalWrites(protectedIds: Set<String>): Int {
        val candidates = NexoRunLedgerSchema.rawQuery(
            db,
            """SELECT DISTINCT runs.run_id, runs.updated_at FROM execution_items items
               JOIN execution_runs runs ON runs.run_id=items.run_id
               WHERE items.kind='TOOL_CALL' AND items.completed_at IS NULL
                 AND runs.state IN ('FAILED','CANCELLED','INTERRUPTED')""",
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val id = rows.getString(0)
                    if (id !in protectedIds) add(RunId(id) to rows.getLong(1))
                }
            }
        }
        return candidates.sumOf { (id, endedAt) -> markUnconfirmedWrites(id, endedAt) }
    }

    /** Unsettled reads fail explicitly. Writes keep an effect review and are never replayed here. */
    fun reconcileAbandonedToolEffects(now: Long, protectedIds: Set<String>): Int {
        require(now >= 0)
        val abandoned = NexoRunLedgerSchema.rawQuery(
            db,
            """SELECT starts.run_id, starts.item_id, starts.turn_id, starts.tool_name
            FROM execution_events starts
            JOIN execution_runs runs ON runs.run_id=starts.run_id
            WHERE starts.type='TOOL_ITEM_STARTED'
              AND runs.state NOT IN ('SUCCEEDED','FAILED','CANCELLED','INTERRUPTED','WAITING_FOR_APPROVAL')
              AND NOT EXISTS (SELECT 1 FROM execution_events ends
                WHERE ends.run_id=starts.run_id AND ends.item_id=starts.item_id
                  AND ends.type='TOOL_ITEM_COMPLETED')
            ORDER BY starts.run_id, starts.sequence ASC""".trimIndent(),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val runId = rows.getString(0); val itemId = rows.getString(1); val toolName = rows.getString(3)
                    if (!runId.isNullOrBlank() && !itemId.isNullOrBlank() && !toolName.isNullOrBlank()) {
                        add(AbandonedTool(runId, itemId, rows.getString(2), toolName))
                    }
                }
            }
        }
        val recovered = recoverTerminalWrites(protectedIds)
        return recovered + abandoned.filterNot { it.runId in protectedIds }.groupBy { it.runId }.values.sumOf { tools ->
            val runId = RunId(tools.first().runId)
            val run = find(runId) ?: error("RUN_NOT_FOUND")
            val reviewPending = tools.any { checks.toolNeedsEffectReview(it.toolName) } || checks.pendingEffectReviewRows(db, runId.value).isNotEmpty()
            val preferred = when {
                checks.pendingApprovalCount(db, runId) > 0L -> RunState.WAITING_AUTH
                checks.pendingInputCount(db, runId) > 0L -> RunState.WAITING_USER
                checks.pendingEventWaitCount(db, runId) > 0L -> RunState.WAITING_EVENT
                run.state == RunState.PAUSED -> RunState.PAUSED
                reviewPending -> RunState.VERIFYING
                else -> RunState.INTERRUPTED
            }
            val finalState = if (ExecutionLedger.validTransition(run.state, preferred)) preferred else RunState.INTERRUPTED
            tools.forEachIndexed { index, tool ->
                val review = checks.toolNeedsEffectReview(tool.toolName)
                append(runId, ExecutionFact(
                    key = "tool:effect:${tool.itemId}:process-restarted",
                    type = RunEventType.TOOL_ITEM_COMPLETED,
                    createdAt = now,
                    turnId = tool.turnId?.let(::TurnId),
                    itemId = ItemId(tool.itemId),
                    state = if (index == tools.lastIndex) finalState else run.state,
                    toolName = tool.toolName,
                    success = if (review) null else false,
                    errorCode = if (review) "EFFECT_REVIEW_REQUIRED" else "TOOL_PROCESS_RESTARTED",
                ))
            }
            tools.size
        }
    }

    private data class AbandonedTool(val runId: String, val itemId: String, val turnId: String?, val toolName: String)

    fun reconcileAbandonedApprovals(now: Long, protectedIds: Set<String>): Int {
        require(now >= 0)
        val abandoned = NexoRunLedgerSchema.rawQuery(
            db,
            """SELECT starts.run_id, starts.item_id, starts.tool_name
            FROM execution_events starts
            JOIN execution_runs runs ON runs.run_id=starts.run_id
            WHERE starts.type='APPROVAL_REQUIRED'
              AND runs.state='WAITING_AUTH'
              AND NOT EXISTS (
                SELECT 1 FROM execution_events resolved
                WHERE resolved.run_id=starts.run_id AND resolved.item_id=starts.item_id
                  AND resolved.type='APPROVAL_RESOLVED')
            ORDER BY starts.run_id, starts.sequence ASC""".trimIndent(),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val runId = rows.getString(0); val itemId = rows.getString(1); val toolName = rows.getString(2)
                    if (!runId.isNullOrBlank() && !itemId.isNullOrBlank() && !toolName.isNullOrBlank()) {
                        add(Triple(runId, itemId, toolName))
                    }
                }
            }
        }
        return abandoned.filterNot { it.first in protectedIds }.groupBy { it.first }.values.sumOf { approvals ->
            approvals.forEachIndexed { index, (runIdValue, itemId, toolName) ->
                val lastForRun = index == approvals.lastIndex
                val state = if (!lastForRun) RunState.RUNNING else when {
                    checks.pendingEventWaitCount(db, RunId(runIdValue)) > 0L -> RunState.WAITING_EVENT
                    checks.pendingInputCount(db, RunId(runIdValue)) > 0L -> RunState.WAITING_USER
                    checks.pendingEffectReviewCount(db, RunId(runIdValue)) > 0 -> RunState.VERIFYING
                    else -> RunState.INTERRUPTED
                }
                append(RunId(runIdValue), ExecutionFact(
                    key = "approval:$itemId:process-restarted",
                    type = RunEventType.APPROVAL_RESOLVED,
                    createdAt = now, itemId = ItemId(itemId), state = state,
                    toolName = toolName, success = false, errorCode = "APPROVAL_PROCESS_RESTARTED",
                ))
            }
            approvals.size
        }
    }

    fun reconcileAbandonedEventWaits(now: Long, protectedIds: Set<String>): Int {
        require(now >= 0)
        val abandoned = NexoRunLedgerSchema.rawQuery(
            db,
            """SELECT starts.run_id, starts.item_id, starts.payload_ref
            FROM execution_events starts
            JOIN execution_runs runs ON runs.run_id=starts.run_id
            WHERE starts.type='EVENT_WAIT_REQUIRED'
              AND runs.state NOT IN ('SUCCEEDED','FAILED','CANCELLED','INTERRUPTED','WAITING_FOR_APPROVAL')
              AND NOT EXISTS (
                SELECT 1 FROM execution_events resolved
                WHERE resolved.run_id=starts.run_id AND resolved.item_id=starts.item_id
                  AND resolved.type='EVENT_WAIT_RESOLVED')
            ORDER BY starts.run_id, starts.sequence ASC""".trimIndent(),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val runId = rows.getString(0); val itemId = rows.getString(1); val payloadRef = rows.getString(2)
                    if (!runId.isNullOrBlank() && !itemId.isNullOrBlank() && !payloadRef.isNullOrBlank()) {
                        add(Triple(runId, itemId, payloadRef))
                    }
                }
            }
        }
        return abandoned.filterNot { it.first in protectedIds }.groupBy { it.first }.values.sumOf { waits ->
            waits.forEachIndexed { index, (runIdValue, itemId, payloadRef) ->
                val runId = RunId(runIdValue)
                val state = when {
                    index != waits.lastIndex -> RunState.WAITING_EVENT
                    checks.pendingApprovalCount(db, runId) > 0L -> RunState.WAITING_AUTH
                    checks.pendingInputCount(db, runId) > 0L -> RunState.WAITING_USER
                    checks.pendingEffectReviewCount(db, runId) > 0 -> RunState.VERIFYING
                    else -> RunState.INTERRUPTED
                }
                append(runId, ExecutionFact(
                    key = "event:$itemId:process-restarted",
                    type = RunEventType.EVENT_WAIT_RESOLVED,
                    createdAt = now, itemId = ItemId(itemId), state = state,
                    success = false, errorCode = "EVENT_PROCESS_RESTARTED", payloadRef = payloadRef,
                ))
            }
            waits.size
        }
    }
}
