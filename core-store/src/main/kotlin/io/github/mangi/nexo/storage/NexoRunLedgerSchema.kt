package io.github.mangi.nexo.storage

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQueryBuilder

object NexoRunLedgerSchema {
    fun install(db: SupportSQLiteDatabase) {
        if (!db.inTransaction()) {
            db.setForeignKeyConstraintsEnabled(true)
            if (db.isExecPerConnectionSQLSupported) {
                db.execPerConnectionSQL("PRAGMA synchronous=NORMAL", emptyArray())
            } else {
                db.execSQL("PRAGMA synchronous=NORMAL")
            }
            // These two PRAGMAs return rows. Pin them to the writer under WAL.
            db.beginTransactionNonExclusive()
            try {
                db.query("PRAGMA busy_timeout=5000").use { check(it.moveToFirst() && it.getInt(0) == 5000) }
                db.query("PRAGMA wal_autocheckpoint=1000").use { check(it.moveToFirst() && it.getInt(0) == 1000) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        createExecutionTables(db)
        createInputOutboxTables(db)
        installRuntimeTextChunkTriggers(db)
    }

    private fun createExecutionTables(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS execution_runs (
                run_id TEXT PRIMARY KEY NOT NULL,
                request_json TEXT NOT NULL,
                admitted_request_json TEXT NOT NULL,
                state TEXT NOT NULL,
                last_sequence INTEGER NOT NULL DEFAULT -1,
                checkpoint_sequence INTEGER,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS execution_events (
                run_id TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                event_id TEXT NOT NULL UNIQUE,
                fact_key TEXT NOT NULL,
                type TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                turn_id TEXT,
                item_id TEXT,
                state TEXT,
                tool_name TEXT,
                success INTEGER,
                error_code TEXT,
                payload_ref TEXT,
                budget_json TEXT,
                goal_id TEXT,
                PRIMARY KEY(run_id, sequence),
                UNIQUE(run_id, fact_key),
                FOREIGN KEY(run_id) REFERENCES execution_runs(run_id) ON DELETE CASCADE
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS execution_runs_state ON execution_runs(state, updated_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS execution_items (
                run_id TEXT NOT NULL,
                item_id TEXT NOT NULL,
                turn_id TEXT,
                kind TEXT NOT NULL,
                state TEXT,
                started_at INTEGER NOT NULL,
                completed_at INTEGER,
                payload_ref TEXT,
                PRIMARY KEY(run_id, item_id),
                FOREIGN KEY(run_id) REFERENCES execution_runs(run_id) ON DELETE CASCADE
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS execution_checkpoints (
                run_id TEXT PRIMARY KEY NOT NULL,
                through_sequence INTEGER NOT NULL,
                sha256 TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                payload_chars INTEGER NOT NULL,
                FOREIGN KEY(run_id) REFERENCES execution_runs(run_id) ON DELETE CASCADE
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS execution_checkpoint_summaries (
                run_id TEXT PRIMARY KEY NOT NULL,
                through_sequence INTEGER NOT NULL,
                sha256 TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                payload_chars INTEGER NOT NULL,
                summary_json TEXT NOT NULL,
                FOREIGN KEY(run_id) REFERENCES execution_runs(run_id) ON DELETE CASCADE
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS execution_checkpoint_chunks (
                run_id TEXT NOT NULL,
                chunk_index INTEGER NOT NULL,
                body TEXT NOT NULL,
                PRIMARY KEY(run_id, chunk_index),
                FOREIGN KEY(run_id) REFERENCES execution_checkpoints(run_id) ON DELETE CASCADE
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS execution_model_requests (
                request_id TEXT PRIMARY KEY NOT NULL,
                run_id TEXT NOT NULL,
                family_run_id TEXT NOT NULL,
                reserved_sequence INTEGER NOT NULL,
                settled_sequence INTEGER,
                request_json TEXT NOT NULL,
                settlement_json TEXT,
                currency TEXT,
                cost_micros INTEGER,
                usage_complete INTEGER,
                FOREIGN KEY(run_id) REFERENCES execution_runs(run_id),
                FOREIGN KEY(family_run_id) REFERENCES execution_runs(run_id)
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS execution_model_requests_family ON execution_model_requests(family_run_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS execution_model_requests_run ON execution_model_requests(run_id, reserved_sequence)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS execution_run_links (
                run_id TEXT PRIMARY KEY NOT NULL,
                session_id TEXT,
                parent_run_id TEXT,
                FOREIGN KEY(run_id) REFERENCES execution_runs(run_id) ON DELETE CASCADE
            ) WITHOUT ROWID""".trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS execution_run_links_root_session " +
                "ON execution_run_links(session_id, run_id) WHERE parent_run_id IS NULL",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS execution_run_links_parent " +
                "ON execution_run_links(parent_run_id, run_id) WHERE parent_run_id IS NOT NULL",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS execution_events_successful_tool_receipt " +
                "ON execution_events(run_id, item_id) WHERE type='TOOL_ITEM_COMPLETED' AND success=1",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS execution_pending_input_order " +
                "ON execution_events(created_at DESC) WHERE type='USER_INPUT_REQUIRED'",
        )
    }

    private fun createInputOutboxTables(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS input_outbox (
                request_id TEXT PRIMARY KEY NOT NULL,
                original_run_id TEXT NOT NULL,
                run_id TEXT NOT NULL UNIQUE,
                answer_digest TEXT NOT NULL,
                payload_ref TEXT NOT NULL,
                state TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS index_input_outbox_state_created_at ON input_outbox(state, created_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS local_processing_runs (
                run_id TEXT PRIMARY KEY NOT NULL
            )""".trimIndent(),
        )
    }

    private fun installRuntimeTextChunkTriggers(db: SupportSQLiteDatabase) {
        mapOf(
            "runtime_results" to "run_id",
            "runtime_archive_runs" to "archive_run_id",
            "runtime_inflight_runs" to "run_id",
        ).forEach { (table, key) ->
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS ${table}_text_cleanup AFTER DELETE ON $table " +
                    "BEGIN DELETE FROM agent_text_chunks WHERE owner_table = '$table' AND owner_id = OLD.$key; END",
            )
        }
    }

    fun queryTable(
        db: SupportSQLiteDatabase,
        table: String,
        columns: Array<String>? = null,
        selection: String? = null,
        selectionArgs: Array<out Any?>? = null,
        orderBy: String? = null,
        limit: String? = null,
    ): Cursor {
        val builder = SupportSQLiteQueryBuilder.builder(table)
        if (columns != null) builder.columns(columns)
        if (selection != null) builder.selection(selection, selectionArgs)
        if (orderBy != null) builder.orderBy(orderBy)
        if (limit != null) builder.limit(limit)
        return db.query(builder.create())
    }

    fun rawQuery(
        db: SupportSQLiteDatabase,
        sql: String,
        args: Array<out Any?>? = null,
    ): Cursor = if (args == null) db.query(sql) else db.query(sql, args)

    fun insertOrThrow(
        db: SupportSQLiteDatabase,
        table: String,
        values: ContentValues,
    ): Long {
        val rowId = db.insert(table, SQLiteDatabase.CONFLICT_ABORT, values)
        if (rowId == -1L) {
            throw android.database.SQLException("Insert into $table failed")
        }
        return rowId
    }

    fun update(
        db: SupportSQLiteDatabase,
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<out Any?>?,
    ): Int = db.update(table, SQLiteDatabase.CONFLICT_ABORT, values, whereClause, whereArgs)

    fun <T> inTransaction(db: SupportSQLiteDatabase, block: () -> T): T {
        db.beginTransaction()
        return try {
            block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }
}
