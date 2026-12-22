package io.github.mangi.nexo.data.repository

import android.content.ContentValues
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.storage.NexoRunLedgerSchema
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** A suspended run keeps its own data but does not starve unrelated completed runs. */
internal fun SupportSQLiteDatabase.hasActiveLedgerWork(): Boolean = query(
    """
    SELECT 1 FROM execution_runs WHERE state NOT IN (
        'SUCCEEDED','FAILED','CANCELLED','INTERRUPTED',
        'WAITING_USER','WAITING_AUTH','WAITING_FOR_APPROVAL','WAITING_EVENT','PAUSED'
    ) LIMIT 1
    """.trimIndent(),
).use { it.moveToFirst() }

internal fun SupportSQLiteDatabase.ledgerPageBytes(): Pair<Long, Long> {
    fun readPageValue(pragma: String) = query(pragma).use {
        check(it.moveToFirst()) { "MISSING_LEDGER_PAGE_STAT" }
        it.getLong(0)
    }
    val pageSize = readPageValue("PRAGMA page_size")
    val allocated = readPageValue("PRAGMA page_count") * pageSize
    val free = readPageValue("PRAGMA freelist_count") * pageSize
    return allocated to free
}

/** Called from a background idle scheduler. One transaction protects eligibility and replacement. */
internal class CheckpointRetention(private val checks: ExecutionFactChecks) {
    fun prune(db: SupportSQLiteDatabase, now: Long, maxDatabaseBytes: Long): Int = synchronized(lock) {
        require(now >= 0)
        require(maxDatabaseBytes > 0)
        val count = NexoRunLedgerSchema.inTransaction(db) {
            if (db.hasActiveLedgerWork()) return@inTransaction 0
            val (allocated, free) = db.ledgerPageBytes()
            val retention = if (allocated - free > maxDatabaseBytes) {
                PRESSURE_RETENTION_MS
            } else {
                RETENTION_MS
            }
            val candidates = NexoRunLedgerSchema.rawQuery(db, """
                SELECT c.run_id FROM execution_checkpoints c JOIN execution_runs r ON r.run_id=c.run_id
                WHERE r.state IN ('SUCCEEDED','FAILED','CANCELLED') AND r.updated_at < ?
                  AND c.run_id NOT IN (SELECT run_id FROM execution_runs ORDER BY created_at DESC, run_id DESC LIMIT 100)
                ORDER BY r.updated_at, r.run_id
            """.trimIndent(), arrayOf(now - retention)).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            var pruned = 0
            for (candidate in candidates) {
                if (pruneOne(db, candidate)) pruned++
                if (pruned == 1) break
            }
            pruned
        }
        if (count > 0) {
            db.query("PRAGMA wal_checkpoint(PASSIVE)").use { cursor ->
                check(cursor.moveToFirst()) { "WAL_CHECKPOINT_NO_RESULT" }
            }
            val incremental = db.query("PRAGMA auto_vacuum").use { it.moveToFirst() && it.getInt(0) == 2 }
            if (incremental) db.query("PRAGMA incremental_vacuum(256)").use { rows ->
                // SQLite returns one row per released page. Consume the bounded result.
                while (rows.moveToNext()) Unit
            }
        }
        count
    }

    private fun pruneOne(db: SupportSQLiteDatabase, id: String): Boolean {
        val runId = RunId(id)
        if (checks.pendingEffectReviewCount(db, runId) != 0 || checks.unsettledToolCount(db, runId) != 0L ||
            checks.unsettledWorkflowCount(db, runId) != 0L || checks.hasUnsettledModelRequest(db, runId) ||
            checks.pendingApprovalCount(db, runId) != 0L || checks.pendingInputCount(db, runId) != 0L ||
            checks.pendingEventWaitCount(db, runId) != 0L) return false
        val pending = NexoRunLedgerSchema.rawQuery(db, """
            SELECT 1 WHERE EXISTS (SELECT 1 FROM pending_approvals WHERE run_id=? AND status IN ('PENDING','APPROVED_ONCE'))
               OR EXISTS (SELECT 1 FROM input_outbox WHERE (run_id=? OR original_run_id=?) AND state NOT IN ('completed'))
               OR EXISTS (SELECT 1 FROM execution_run_links l JOIN execution_runs r ON r.run_id=l.run_id
                   WHERE l.parent_run_id=? AND r.state NOT IN ('SUCCEEDED','FAILED','CANCELLED'))
        """.trimIndent(), arrayOf(id, id, id, id)).use { it.moveToFirst() }
        if (pending) return false
        val metadata = NexoRunLedgerSchema.rawQuery(db,
            "SELECT through_sequence,sha256,created_at,payload_chars FROM execution_checkpoints WHERE run_id=?", arrayOf(id),
        ).use { row ->
            if (!row.moveToFirst()) return false
            arrayOf(row.getLong(0), row.getString(1), row.getLong(2), row.getLong(3))
        }
        val chars = metadata[3] as Long
        if (chars !in 0..(64L * 1024 * 1024)) return false
        val payload = StringBuilder(chars.toInt())
        var index = 0
        NexoRunLedgerSchema.rawQuery(db, "SELECT chunk_index,body FROM execution_checkpoint_chunks WHERE run_id=? ORDER BY chunk_index", arrayOf(id)).use { rows ->
            while (rows.moveToNext()) {
                if (rows.getInt(0) != index++) return false
                payload.append(rows.getString(1))
                if (payload.length > chars) return false
            }
        }
        val original = payload.toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(original.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (original.length.toLong() != chars || digest != metadata[1]) return false
        val summary = CheckpointSummary.create(original, id) ?: return false
        val refs = JSONArray()
        NexoRunLedgerSchema.rawQuery(db, """
            SELECT payload_ref FROM execution_events WHERE run_id=? AND payload_ref IS NOT NULL
            UNION SELECT payload_ref FROM execution_items WHERE run_id=? AND payload_ref IS NOT NULL
        """.trimIndent(), arrayOf(id, id)).use { rows -> while (rows.moveToNext()) refs.put(rows.getString(0)) }
        summary.put("ledger_payload_refs", refs)
        val archive = ContentValues().apply {
            put("run_id", id); put("through_sequence", metadata[0] as Long); put("sha256", metadata[1] as String)
            put("created_at", metadata[2] as Long); put("payload_chars", chars); put("summary_json", summary.toString())
        }
        NexoRunLedgerSchema.insertOrThrow(db, "execution_checkpoint_summaries", archive)
        db.delete("execution_checkpoint_chunks", "run_id=?", arrayOf(id))
        db.delete("execution_checkpoints", "run_id=?", arrayOf(id))
        return true
    }

    companion object {
        private val lock = Any()
        private const val RETENTION_MS = 14L * 24 * 60 * 60 * 1000
        private const val PRESSURE_RETENTION_MS = 24L * 60 * 60 * 1000
    }
}
