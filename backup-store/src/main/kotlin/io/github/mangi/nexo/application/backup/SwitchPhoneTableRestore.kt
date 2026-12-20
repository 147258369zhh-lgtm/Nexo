package io.github.mangi.nexo.application.backup

import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership

/** The application opens each Room owner lazily. SQL order and legacy table semantics live here. */
object SwitchPhoneTableRestore {
    fun apply(
        layout: SwitchPhoneLayout,
        selected: Set<BackupModuleId>,
        snapshots: Map<BackupModuleId, List<LogicalTableSnapshot>>,
        includeNotepad: Boolean,
        core: () -> SupportSQLiteDatabase,
        automation: () -> SupportSQLiteDatabase,
        a2a: () -> SupportSQLiteDatabase,
        chunkMarkdown: (String) -> List<Pair<String, String>>,
        query: (String) -> List<String>,
    ) {
        val modules = BackupModuleId.entries.filter { it in selected }
        val coreOrder = modules.flatMap { layout.coreTablesInInsertOrder(it, includeNotepad) }
        fun rows(database: String) = modules.flatMap { snapshots[it].orEmpty() }.filter { it.database == database }
        if (coreOrder.isNotEmpty()) {
            val ordered = orderedSnapshots(
                coreOrder,
                rows(ProcessOwnership.CORE_DB_NAME).filterNot { it.table in layout.legacyNotebookTables },
            )
            inSqliteTransaction(core()) { sqlite ->
                LogicalSqlSnapshot.restoreTables(sqlite, ordered.map { it.table }.reversed(), ordered)
                if (ordered.any { it.table == "kb_documents" }) {
                    SwitchPhoneKnowledge.rebuild(sqlite, ordered, chunkMarkdown, query)
                }
            }
        }
        if (BackupModuleId.TASKS_AND_AUTOMATION in selected) {
            val order = layout.automationTablesInInsertOrder(BackupModuleId.TASKS_AND_AUTOMATION)
            val ordered = orderedSnapshots(order, rows(ProcessOwnership.AUTOMATION_DB_NAME))
                .filterNot { it.table in layout.EPHEMERAL_LEASE_TABLES }
            inSqliteTransaction(automation()) { sqlite ->
                LogicalSqlSnapshot.restoreTables(sqlite, ordered.map { it.table }.reversed(), ordered)
                sanitizeRestoredAutomationExecutionState(sqlite)
            }
        }
        if (BackupModuleId.SKILLS_AND_MCP in selected) {
            val order = layout.a2aTablesInInsertOrder(BackupModuleId.SKILLS_AND_MCP)
            val ordered = orderedSnapshots(order, rows(ProcessOwnership.A2A_DB_NAME))
            inSqliteTransaction(a2a()) { sqlite ->
                LogicalSqlSnapshot.restoreTables(sqlite, ordered.map { it.table }.reversed(), ordered)
            }
        }
    }

    /** Missing in older archives means preserve. An explicitly empty snapshot means clear. */
    internal fun orderedSnapshots(
        tableOrder: List<String>,
        snapshots: List<LogicalTableSnapshot>,
    ): List<LogicalTableSnapshot> {
        val byName = snapshots.associateBy { it.table }
        if (byName.size != snapshots.size || !tableOrder.containsAll(byName.keys)) {
            throw NexoBackupException("恢复数据表重复或不属于所选模块")
        }
        return tableOrder.mapNotNull(byName::get)
    }

    private fun sanitizeRestoredAutomationExecutionState(sqlite: SupportSQLiteDatabase) {
        val nowMs = System.currentTimeMillis()
        val reason = "换机恢复已中断旧设备上运行中的任务"
        val existing = buildSet {
            sqlite.query(
                "SELECT name FROM sqlite_master WHERE type = 'table' " +
                    "AND name IN ('job_leases', 'agent_task_leases', 'job_records', 'agent_task_runs')",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.let(::add)
                }
            }
        }
        if ("job_leases" in existing) {
            sqlite.execSQL("DELETE FROM \"job_leases\"")
        }
        if ("agent_task_leases" in existing) {
            sqlite.execSQL("DELETE FROM \"agent_task_leases\"")
        }
        if ("job_records" in existing) {
            sqlite.execSQL(
                "UPDATE \"job_records\" " +
                    "SET state = 'interrupted', owner_id = NULL, error_code = 'RESTORE_INTERRUPTED', " +
                    "    error_message = ?, finished_at = COALESCE(finished_at, ?), updated_at = ? " +
                    "WHERE LOWER(state) IN ('leased', 'running')",
                arrayOf<Any>(reason, nowMs, nowMs),
            )
        }
        if ("agent_task_runs" in existing) {
            sqlite.execSQL(
                "UPDATE \"agent_task_runs\" " +
                    "SET state = 'FAILED', local_run_id = NULL, error_code = 'RESTORE_INTERRUPTED', " +
                    "    error_message = ?, finished_at = COALESCE(finished_at, ?), updated_at = ? " +
                    "WHERE LOWER(state) IN ('leased', 'running')",
                arrayOf<Any>(reason, nowMs, nowMs),
            )
        }
    }

    private inline fun inSqliteTransaction(
        db: SupportSQLiteDatabase,
        block: (SupportSQLiteDatabase) -> Unit,
    ) {
        db.beginTransaction()
        try {
            block(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
