package io.github.mangi.nexo.storage

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.AppProcessPolicy
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.zhh_lgtm.nexo.kernel.api.DatabaseDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.NexoProcess
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership
import java.io.File

internal data class DatabaseTableStats(
    val databaseName: String,
    val fileBytes: Long,
    val tableRowCounts: Map<String, Long>,
) {
    val totalRows: Long
        get() = tableRowCounts.values.sum()

    fun rowCount(tableName: String): Long = tableRowCounts[tableName] ?: 0L
}

internal object DatabaseRegistry {
    const val CORE_DB_NAME: String = ProcessOwnership.CORE_DB_NAME
    const val CORE_DB_VERSION: Int = 6

    const val RUN_DB_NAME: String = ProcessOwnership.RUN_DB_NAME
    const val RUN_DB_VERSION: Int = 1

    const val AUTOMATION_DB_NAME: String = ProcessOwnership.AUTOMATION_DB_NAME
    const val AUTOMATION_DB_VERSION: Int = 4

    const val METRICS_DB_NAME: String = ProcessOwnership.METRICS_DB_NAME
    const val METRICS_DB_VERSION: Int = 2

    const val A2A_DB_NAME: String = ProcessOwnership.A2A_DB_NAME
    const val A2A_DB_VERSION: Int = 5

    const val RETIRED_NOTEBOOK_RELATIVE_PATH: String = "files/independent-notepad/notebook.db"

    val descriptors: List<DatabaseDescriptor> = listOf(
        DatabaseDescriptor(
            fileName = CORE_DB_NAME,
            version = CORE_DB_VERSION,
            owner = NexoProcess.MAIN,
            backedUp = true,
            description = "Core user state: conversations, branches, projects, providers, memory, learning, skills, MCP, roleplay, notebook",
        ),
        DatabaseDescriptor(
            fileName = RUN_DB_NAME,
            version = RUN_DB_VERSION,
            owner = NexoProcess.MAIN,
            backedUp = false,
            description = "Runtime execution ledger, checkpoints, input outbox, approval audit, and pending approvals",
        ),
        DatabaseDescriptor(
            fileName = AUTOMATION_DB_NAME,
            version = AUTOMATION_DB_VERSION,
            owner = NexoProcess.MAIN,
            backedUp = true,
            description = "Automation schedules, tasks, meetings, notification history, and proactive proposals",
        ),
        DatabaseDescriptor(
            fileName = METRICS_DB_NAME,
            version = METRICS_DB_VERSION,
            owner = NexoProcess.MAIN,
            backedUp = false,
            description = "Append-only run usage, token cost, and local model telemetry",
        ),
        DatabaseDescriptor(
            fileName = A2A_DB_NAME,
            version = A2A_DB_VERSION,
            owner = NexoProcess.A2A,
            backedUp = true,
            description = "Isolated A2A peer agents, outbound/inbound tasks, continuations, and approval records",
        ),
    )

    val activeDatabaseNames: Set<String> = descriptors.mapTo(linkedSetOf()) { it.fileName }

    val retiredDatabaseNames: Set<String> = linkedSetOf(
        "nexo.db",
        "nexo_fork.db",
        "nexo_projects.db",
        "nexo_learning.db",
        "nexo_task.db",
        "nexo_meeting.db",
        "nexo_run_metrics.db",
        "nexo_local_model_metrics.db",
        "nexo_execution.db",
        "nexo_run_input_outbox.db",
        "nexo_approval_audit.db",
        "nexo_plugin_authorization_audit.db",
        "nexo_memory_prompt_usage.db",
        "nexo_notification_history.db",
        RETIRED_NOTEBOOK_RELATIVE_PATH,
    )

    fun currentVersions(): Map<String, Int> =
        descriptors.associate { it.fileName to it.version }

    fun descriptorFor(fileName: String): DatabaseDescriptor? =
        descriptors.firstOrNull { it.fileName == fileName }

    fun requireAccess(context: Context, fileName: String) {
        AppProcessPolicy.requireDatabaseAccess(context, fileName)
    }

    fun snapshotStats(context: Context): Map<String, DatabaseTableStats> {
        val appContext = context.applicationContext
        val result = linkedMapOf<String, DatabaseTableStats>()
        descriptors.forEach { descriptor ->
            val name = descriptor.fileName
            val dbFile = appContext.getDatabasePath(name)
            val isOpen = isDatabaseOpen(name)
            if (!isOpen && !dbFile.isFile) {
                result[name] = DatabaseTableStats(
                    databaseName = name,
                    fileBytes = 0L,
                    tableRowCounts = emptyMap(),
                )
                return@forEach
            }
            val fileBytes = databaseDiskBytes(dbFile)
            val counts = runCatching {
                val roomDb = openDatabaseForStats(appContext, name)
                readTableRowCounts(roomDb.openHelper.readableDatabase)
            }.getOrDefault(emptyMap())
            result[name] = DatabaseTableStats(
                databaseName = name,
                fileBytes = fileBytes,
                tableRowCounts = counts,
            )
        }
        return result
    }

    suspend fun <T> withCoreReadSnapshot(
        context: Context,
        block: suspend (NexoCoreDatabase) -> T,
    ): T {
        val db = NexoCoreDatabase.get(context)
        return db.withTransaction { block(db) }
    }

    suspend fun <T> withAutomationReadSnapshot(
        context: Context,
        block: suspend (NexoAutomationDatabase) -> T,
    ): T {
        val db = NexoAutomationDatabase.get(context)
        return db.withTransaction { block(db) }
    }

    suspend fun <T> withA2AReadSnapshot(
        context: Context,
        block: suspend (A2ADatabase) -> T,
    ): T {
        val db = A2ADatabase.get(context)
        return db.withTransaction { block(db) }
    }

    fun closeAllForRestore() {
        NexoMetricsDatabase.closeForTests()
        NexoRunDatabase.closeForTests()
        NexoAutomationDatabase.closeForTests()
        NexoCoreDatabase.closeForTests()
        A2ADatabase.closeForTests()
    }

    @VisibleForTesting
    fun closeAllForTests(terminatedApplication: Context? = null) {
        NexoMetricsDatabase.closeForTests(terminatedApplication)
        NexoRunDatabase.closeForTests()
        NexoAutomationDatabase.closeForTests()
        NexoCoreDatabase.closeForTests()
        A2ADatabase.closeForTests()
    }

    @VisibleForTesting
    fun deleteAllForTests(context: Context) {
        val appContext = context.applicationContext
        closeAllForTests(null)
        activeDatabaseNames.forEach { dbName ->
            deleteDatabaseWithSidecars(appContext, dbName)
        }
        cleanupRetiredDatabases(appContext)
    }

    fun cleanupRetiredDatabases(context: Context): Int {
        val appContext = context.applicationContext
        var removed = 0
        retiredDatabaseNames.forEach { retired ->
            if (retired == RETIRED_NOTEBOOK_RELATIVE_PATH) {
                val notebookFile = File(appContext.filesDir, "independent-notepad/notebook.db")
                if (deleteFileAndSidecars(notebookFile)) {
                    removed += 1
                }
            } else if (deleteDatabaseWithSidecars(appContext, retired)) {
                removed += 1
            }
        }
        return removed
    }

    private fun isDatabaseOpen(name: String): Boolean = when (name) {
        CORE_DB_NAME -> NexoCoreDatabase.isOpen()
        RUN_DB_NAME -> NexoRunDatabase.isOpen()
        AUTOMATION_DB_NAME -> NexoAutomationDatabase.isOpen()
        METRICS_DB_NAME -> NexoMetricsDatabase.isOpen()
        A2A_DB_NAME -> A2ADatabase.isOpen()
        else -> false
    }

    private fun openDatabaseForStats(context: Context, name: String): RoomDatabase = when (name) {
        CORE_DB_NAME -> NexoCoreDatabase.get(context)
        RUN_DB_NAME -> NexoRunDatabase.get(context)
        AUTOMATION_DB_NAME -> NexoAutomationDatabase.get(context)
        METRICS_DB_NAME -> NexoMetricsDatabase.get(context)
        A2A_DB_NAME -> A2ADatabase.get(context)
        else -> error("Unknown database: $name")
    }

    private fun readTableRowCounts(db: SupportSQLiteDatabase): Map<String, Long> {
        val tables = mutableListOf<String>()
        db.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' " +
                "AND name NOT LIKE 'sqlite_%' " +
                "AND name NOT LIKE 'android_%' " +
                "AND name NOT LIKE 'room_%' " +
                "ORDER BY name",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)
                if (!name.isNullOrBlank()) tables += name
            }
        }
        val counts = linkedMapOf<String, Long>()
        tables.forEach { table ->
            val escaped = table.replace("\"", "\"\"")
            db.query("SELECT COUNT(*) FROM \"$escaped\"").use { cursor ->
                counts[table] = if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            }
        }
        return counts
    }

    private fun databaseDiskBytes(dbFile: File): Long {
        var bytes = 0L
        listOf(
            dbFile,
            File("${dbFile.path}-wal"),
            File("${dbFile.path}-shm"),
            File("${dbFile.path}-journal"),
        ).forEach { file ->
            if (file.isFile) bytes += file.length().coerceAtLeast(0L)
        }
        return bytes
    }

    private fun deleteDatabaseWithSidecars(context: Context, dbName: String): Boolean {
        val dbFile = context.getDatabasePath(dbName)
        val existedBefore = hasFileOrSidecars(dbFile)
        val deletedByContext = runCatching { context.deleteDatabase(dbName) }.getOrDefault(false)
        val deletedFiles = deleteFileAndSidecars(dbFile)
        return existedBefore || deletedByContext || deletedFiles
    }

    private fun hasFileOrSidecars(base: File): Boolean =
        base.exists() ||
            File("${base.path}-wal").exists() ||
            File("${base.path}-shm").exists() ||
            File("${base.path}-journal").exists()

    private fun deleteFileAndSidecars(base: File): Boolean {
        var deletedAny = false
        listOf(
            base,
            File("${base.path}-wal"),
            File("${base.path}-shm"),
            File("${base.path}-journal"),
        ).forEach { file ->
            if (file.exists() && file.delete()) {
                deletedAny = true
            }
        }
        return deletedAny
    }
}
