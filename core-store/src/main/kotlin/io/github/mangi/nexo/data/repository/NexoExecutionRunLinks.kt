package io.github.mangi.nexo.data.repository

import android.content.ContentValues
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.storage.NexoRunLedgerSchema
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest

/** Derived only from the immutable admitted request, never from the current budget-bearing request. */
object NexoExecutionRunLinks {
    internal fun insert(db: SupportSQLiteDatabase, request: RunRequest) {
        NexoRunLedgerSchema.insertOrThrow(
            db,
            "execution_run_links",
            ContentValues(3).apply {
                put("run_id", request.runId.value)
                put("session_id", request.sessionId?.value)
                put("parent_run_id", request.parentRunId?.value)
            },
        )
    }

    const val SUCCESSFUL_TOOL_RECEIPTS = """
        SELECT item_id FROM execution_events
            WHERE run_id=? AND type='TOOL_ITEM_COMPLETED' AND success=1
    """

    // Each child has one parent, so a cycle cannot be reachable from a parentless root.
    const val FAMILY_QUERY = """
        WITH RECURSIVE family(run_id,is_root) AS (
            SELECT run_id,1 FROM execution_run_links
                WHERE session_id=? AND parent_run_id IS NULL
            UNION ALL
            SELECT child.run_id,0 FROM family
                JOIN execution_run_links AS child ON child.parent_run_id=family.run_id
        )
        SELECT family.run_id,runs.state,family.is_root FROM family
            CROSS JOIN execution_runs AS runs ON runs.run_id=family.run_id
    """
}
