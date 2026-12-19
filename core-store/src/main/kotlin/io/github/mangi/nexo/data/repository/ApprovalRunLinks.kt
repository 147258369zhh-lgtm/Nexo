package io.github.mangi.nexo.data.repository

import android.content.ContentValues
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.storage.NexoRunLedgerSchema
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.RunId

sealed interface ApprovalCancellation {
    data object NotWaiting : ApprovalCancellation
    data object Transferred : ApprovalCancellation
    data class Cancelled(val owners: Set<RunId>) : ApprovalCancellation
}

/** A later suspension can be mirrored on the original user-visible run. The active owner and
 * that mirror have the same unique approval id. Never update by tool or session alone.
 */
internal class ApprovalRunLinks(private val db: SupportSQLiteDatabase) {
    data class Wait(val id: String, val tool: String)

    fun suspension(run: RunId): Wait? = NexoRunLedgerSchema.rawQuery(
        db, """SELECT e.fact_key, e.tool_name FROM execution_events e JOIN execution_runs r ON r.run_id=e.run_id
            WHERE r.run_id=? AND r.state='WAITING_FOR_APPROVAL' AND e.type='APPROVAL_SUSPENDED'
            ORDER BY e.sequence DESC LIMIT 1""", arrayOf(run.value),
    ).use { row ->
        if (!row.moveToFirst()) return@use null
        val key = row.getString(0)
        check(key.startsWith(SUSPENDED) && !row.isNull(1)) { "INVALID_APPROVAL_SUSPENSION" }
        Wait(key.removePrefix(SUSPENDED), row.getString(1))
    }

    fun cancellationState(run: RunId): ApprovalCancellation = NexoRunLedgerSchema.rawQuery(
        db, """SELECT r.state, e.fact_key FROM execution_runs r LEFT JOIN execution_events e
            ON e.run_id=r.run_id AND e.sequence=(SELECT MAX(sequence) FROM execution_events
            WHERE run_id=r.run_id AND type IN ('APPROVAL_SUSPENDED','RUN_RESUMED') AND fact_key LIKE 'approval:%')
            WHERE r.run_id=?""", arrayOf(run.value),
    ).use { row ->
        when {
            !row.moveToFirst() -> ApprovalCancellation.NotWaiting
            row.getString(0) == "CANCELLED" -> ApprovalCancellation.Cancelled(setOf(run))
            row.getString(1)?.startsWith("approval:resume:") == true -> ApprovalCancellation.Transferred
            else -> ApprovalCancellation.NotWaiting
        }
    }

    fun waitingOwners(wait: Wait): Set<RunId> = NexoRunLedgerSchema.rawQuery(
        db, """SELECT e.run_id FROM execution_events e JOIN execution_runs r ON r.run_id=e.run_id
            WHERE r.state='WAITING_FOR_APPROVAL' AND e.fact_key=? AND e.tool_name=?
            AND e.type='APPROVAL_SUSPENDED' AND NOT EXISTS (SELECT 1 FROM execution_events later
            WHERE later.run_id=e.run_id AND later.type='APPROVAL_SUSPENDED' AND later.sequence>e.sequence)""",
        arrayOf(SUSPENDED + wait.id, wait.tool),
    ).use { rows -> buildSet { while (rows.moveToNext()) add(RunId(rows.getString(0))) } }.let { waiting ->
        // Older versions mirrored a wait on only the root and the active continuation.
        // Recover any intermediate owners still pointing at a member of this exact wait.
        waiting + runningOwners(waiting.map { it.value })
    }

    fun cancelTicket(id: String, now: Long) {
        NexoRunLedgerSchema.update(db, "pending_approvals", ContentValues().apply {
            put("status", "CANCELLED")
            put("resolved_at", now)
        }, "approval_id=? AND status='PENDING'", arrayOf(id))
    }

    fun runningOwners(continuation: String): Set<RunId> = runningOwners(listOf(continuation))

    private fun runningOwners(continuations: List<String>): Set<RunId> {
        val owners = linkedSetOf<RunId>()
        val queue = ArrayDeque(continuations)
        while (queue.isNotEmpty()) {
            val child = queue.removeFirst()
            NexoRunLedgerSchema.rawQuery(
                db, """SELECT e.run_id FROM execution_events e JOIN execution_runs r ON r.run_id=e.run_id
                    WHERE r.state='RUNNING' AND e.type='RUN_RESUMED' AND e.fact_key GLOB 'approval:resume:?*'
                    AND e.state='RUNNING' AND e.success=1
                    AND e.payload_ref IN (
                        'nexo-approval://' || substr(e.fact_key,length('approval:resume:')+1) || ?,
                        'nexo-approval://' || substr(e.fact_key,length('approval:resume:')+1) || ?
                    ) AND NOT EXISTS (SELECT 1 FROM execution_events later
                    WHERE later.run_id=e.run_id AND later.sequence>e.sequence
                    AND (later.type='APPROVAL_SUSPENDED' OR
                         (later.type='RUN_RESUMED' AND later.fact_key LIKE 'approval:resume:%')))""",
                arrayOf(":${ApprovalGrantScope.ONCE.wireValue}/$child", ":${ApprovalGrantScope.FOR_THIS_RUN.wireValue}/$child"),
            ).use { rows ->
                while (rows.moveToNext()) {
                    val owner = RunId(rows.getString(0))
                    if (owners.add(owner)) queue.addLast(owner.value)
                }
            }
        }
        return owners
    }

    private companion object {
        const val SUSPENDED = "approval:suspended:"
    }
}
