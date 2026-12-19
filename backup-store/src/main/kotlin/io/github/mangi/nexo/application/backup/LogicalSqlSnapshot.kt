package io.github.mangi.nexo.application.backup

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import java.io.File
import java.util.Base64

/**
 * Schema-aware logical SQLite dumper & transactional restorer.
 * Preserves exact SQLite types (NULL, INTEGER, FLOAT, TEXT, BLOB) without copying raw `.db`/`-wal`/`-shm` files.
 */
object LogicalSqlSnapshot {
    private val SAFE_IDENT_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private val SAFE_PLUGIN_DIR_REGEX = Regex("""^[A-Za-z0-9._-]+$""")
    private val ALLOWED_MINIAPP_DDL_PREFIX = Regex(
        """^\s*CREATE\s+(?:TABLE|UNIQUE\s+INDEX|INDEX|VIEW)\s+""",
        RegexOption.IGNORE_CASE,
    )
    private val FORBIDDEN_MINIAPP_DDL = Regex(
        """(?:^\s*(?:ATTACH|DETACH|PRAGMA)\b|\bLOAD_EXTENSION\s*\(|\bCREATE\s+(?:TEMP(?:ORARY)?\s+)?(?:TRIGGER|VIRTUAL\s+TABLE)\b)""",
        RegexOption.IGNORE_CASE,
    )

    internal fun validate(snapshots: List<LogicalTableSnapshot>, apps: List<MiniAppLogicalDatabase>) {
        fun checkTables(tables: List<LogicalTableSnapshot>) {
            val seen = hashSetOf<Pair<String, String>>()
            for (table in tables) {
                if (!seen.add(table.database to table.table) ||
                    table.columns.distinct().size != table.columns.size ||
                    table.columns.isEmpty() && table.rows.isNotEmpty()
                ) throw NexoBackupException("备份数据表重复或列名无效")
                for (row in table.rows) {
                    if (row.size != table.columns.size) throw NexoBackupException("备份逻辑表列数不匹配")
                    for (cell in row) {
                        val valid = when (cell.type) {
                            Cursor.FIELD_TYPE_NULL -> true
                            Cursor.FIELD_TYPE_INTEGER -> cell.longValue != null
                            Cursor.FIELD_TYPE_FLOAT -> cell.doubleValue != null
                            Cursor.FIELD_TYPE_STRING -> cell.stringValue != null
                            Cursor.FIELD_TYPE_BLOB -> cell.blobBase64 != null
                            else -> false
                        }
                        if (!valid) throw NexoBackupException("备份逻辑表字段无效")
                    }
                }
            }
        }
        checkTables(snapshots)
        val ids = hashSetOf<String>()
        for (app in apps) {
            if (!ids.add(app.safePluginDir)) throw NexoBackupException("备份包含重复的插件数据库")
            checkTables(app.tables)
        }
    }

    fun dumpTables(
        db: SupportSQLiteDatabase,
        databaseName: String,
        tables: List<String>,
        columnRedactions: Map<String, Set<String>> = emptyMap(),
    ): List<LogicalTableSnapshot> {
        val existing = existingTables(db)
        return tables.mapNotNull { table ->
            if (table !in existing) return@mapNotNull null
            dumpSingleTable(db, databaseName, table, columnRedactions[table].orEmpty())
        }
    }

    fun restoreTables(
        db: SupportSQLiteDatabase,
        tablesToClearInDeleteOrder: List<String>,
        snapshotsInInsertOrder: List<LogicalTableSnapshot>,
    ) {
        val existing = existingTables(db)
        db.execSQL("PRAGMA defer_foreign_keys = ON")
        tablesToClearInDeleteOrder.forEach { table ->
            if (table in existing) {
                validateIdentifier(table)
                db.execSQL("DELETE FROM \"${escapeIdent(table)}\"")
            }
        }
        snapshotsInInsertOrder.forEach { snapshot ->
            if (snapshot.table !in existing) return@forEach
            restoreSingleTable(db, snapshot)
        }
    }

    fun dumpMiniAppDatabases(plugin2DataRoot: File): List<MiniAppLogicalDatabase> {
        if (!plugin2DataRoot.isDirectory) return emptyList()
        val children = plugin2DataRoot.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
        return children.mapNotNull { pluginDir ->
            val dbFile = File(pluginDir, "miniapp.db")
            if (!dbFile.isFile) return@mapNotNull null
            val safeDir = pluginDir.name
            if (!SAFE_PLUGIN_DIR_REGEX.matches(safeDir) || safeDir == "." || safeDir == "..") return@mapNotNull null
            SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            ).use { db ->
                runCatching { db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() } }
                inReadOnlyTransaction(db) {
                    val ddl = readMiniAppDdl(db)
                    val tableNames = readSqliteTables(db)
                    val snapshots = tableNames.map { table -> dumpSqliteTable(db, "miniapp:$safeDir", table) }
                    val sqliteSequence = readSqliteSequence(db)
                    MiniAppLogicalDatabase(
                        safePluginDir = safeDir,
                        ddlStatements = ddl,
                        tables = snapshots,
                        sqliteSequence = sqliteSequence,
                        userVersion = db.version,
                    )
                }
            }
        }
    }

    fun restoreMiniAppDatabases(plugin2DataRoot: File, databases: List<MiniAppLogicalDatabase>) {
        if (databases.isEmpty()) return
        plugin2DataRoot.mkdirs()
        databases.forEach { logical ->
            if (!SAFE_PLUGIN_DIR_REGEX.matches(logical.safePluginDir) ||
                logical.safePluginDir == "." || logical.safePluginDir == ".."
            ) {
                throw NexoBackupException("插件数据库目录无效：${logical.safePluginDir}")
            }
            val appDir = File(plugin2DataRoot, logical.safePluginDir).apply { mkdirs() }
            val tempDb = File(appDir, ".r.tmp")
            val targetDb = File(appDir, "miniapp.db")
            try {
                SQLiteDatabase.openOrCreateDatabase(tempDb, null).use { db ->
                    db.beginTransaction()
                    try {
                        logical.ddlStatements.forEach { stmt ->
                            val clean = stmt.trim()
                            validateMiniAppDdl(clean)
                            db.execSQL(clean)
                        }
                        logical.tables.forEach { snapshot ->
                            restoreSqliteTable(db, snapshot)
                        }
                        restoreSqliteSequence(db, logical.sqliteSequence)
                        if (logical.userVersion > 0) {
                            db.version = logical.userVersion
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                deleteSidecars(tempDb)
                deleteSidecars(targetDb)
                NexoBackupFileTree.moveReplacing(tempDb, targetDb)
            } finally {
                tempDb.delete()
                deleteSidecars(tempDb)
            }
        }
    }

    private fun dumpSingleTable(
        db: SupportSQLiteDatabase,
        databaseName: String,
        table: String,
        redactedColumns: Set<String>,
    ): LogicalTableSnapshot {
        validateIdentifier(table)
        val columns = tableColumns(db, table)
        val rows = mutableListOf<List<LogicalCell>>()
        if (columns.isNotEmpty()) {
            val selectCols = columns.joinToString(",") { "\"${escapeIdent(it)}\"" }
            db.query("SELECT $selectCols FROM \"${escapeIdent(table)}\"").use { cursor ->
                while (cursor.moveToNext()) {
                    rows += readCursorRow(cursor, columns, redactedColumns)
                }
            }
        }
        return LogicalTableSnapshot(database = databaseName, table = table, columns = columns, rows = rows)
    }

    private fun dumpSqliteTable(db: SQLiteDatabase, databaseName: String, table: String): LogicalTableSnapshot {
        validateIdentifier(table)
        val columns = sqliteTableColumns(db, table)
        val rows = mutableListOf<List<LogicalCell>>()
        if (columns.isNotEmpty()) {
            val selectCols = columns.joinToString(",") { "\"${escapeIdent(it)}\"" }
            db.rawQuery("SELECT $selectCols FROM \"${escapeIdent(table)}\"", null).use { cursor ->
                while (cursor.moveToNext()) {
                    rows += readCursorRow(cursor, columns, emptySet())
                }
            }
        }
        return LogicalTableSnapshot(database = databaseName, table = table, columns = columns, rows = rows)
    }

    private fun restoreSingleTable(db: SupportSQLiteDatabase, snapshot: LogicalTableSnapshot) {
        if (snapshot.rows.isEmpty() || snapshot.columns.isEmpty()) return
        validateIdentifier(snapshot.table)
        val targetCols = tableColumns(db, snapshot.table).toSet()
        val mappedIndices = snapshot.columns.mapIndexedNotNull { idx, col ->
            if (col in targetCols) idx to col else null
        }
        if (mappedIndices.isEmpty()) throw NexoBackupException("备份数据表缺少可恢复的列")
        val colsSql = mappedIndices.joinToString(",") { "\"${escapeIdent(it.second)}\"" }
        val placeholders = mappedIndices.joinToString(",") { "?" }
        val sql = "INSERT OR REPLACE INTO \"${escapeIdent(snapshot.table)}\" ($colsSql) VALUES ($placeholders)"
        db.compileStatement(sql).use { stmt ->
            snapshot.rows.forEach { row ->
                if (row.size != snapshot.columns.size) {
                    throw NexoBackupException("逻辑表 ${snapshot.table} 列数不匹配")
                }
                stmt.clearBindings()
                mappedIndices.forEachIndexed { bindIdx, (colIdx, _) ->
                    bindCell(stmt, bindIdx + 1, row[colIdx])
                }
                stmt.executeInsert()
            }
        }
    }

    private fun restoreSqliteTable(db: SQLiteDatabase, snapshot: LogicalTableSnapshot) {
        if (snapshot.rows.isEmpty() || snapshot.columns.isEmpty()) return
        validateIdentifier(snapshot.table)
        val targetCols = sqliteTableColumns(db, snapshot.table).toSet()
        val mappedIndices = snapshot.columns.mapIndexedNotNull { idx, col ->
            if (col in targetCols) idx to col else null
        }
        if (mappedIndices.isEmpty()) throw NexoBackupException("备份数据表缺少可恢复的列")
        val colsSql = mappedIndices.joinToString(",") { "\"${escapeIdent(it.second)}\"" }
        val placeholders = mappedIndices.joinToString(",") { "?" }
        val sql = "INSERT OR REPLACE INTO \"${escapeIdent(snapshot.table)}\" ($colsSql) VALUES ($placeholders)"
        val stmt = db.compileStatement(sql)
        try {
            snapshot.rows.forEach { row ->
                if (row.size != snapshot.columns.size) {
                    throw NexoBackupException("插件表 ${snapshot.table} 列数不匹配")
                }
                stmt.clearBindings()
                mappedIndices.forEachIndexed { bindIdx, (colIdx, _) ->
                    val cell = row[colIdx]
                    when (cell.type) {
                        Cursor.FIELD_TYPE_NULL -> stmt.bindNull(bindIdx + 1)
                        Cursor.FIELD_TYPE_INTEGER -> stmt.bindLong(bindIdx + 1, requireNotNull(cell.longValue))
                        Cursor.FIELD_TYPE_FLOAT -> stmt.bindDouble(bindIdx + 1, requireNotNull(cell.doubleValue))
                        Cursor.FIELD_TYPE_STRING -> stmt.bindString(bindIdx + 1, requireNotNull(cell.stringValue))
                        Cursor.FIELD_TYPE_BLOB -> stmt.bindBlob(
                            bindIdx + 1,
                            Base64.getDecoder().decode(requireNotNull(cell.blobBase64)),
                        )
                        else -> throw NexoBackupException("不支持的逻辑列类型：${cell.type}")
                    }
                }
                stmt.executeInsert()
            }
        } finally {
            stmt.close()
        }
    }

    private fun readCursorRow(
        cursor: Cursor,
        columns: List<String>,
        redactedColumns: Set<String>,
    ): List<LogicalCell> = List(columns.size) { index ->
        if (columns[index] in redactedColumns) {
            LogicalCell(type = Cursor.FIELD_TYPE_STRING, stringValue = "")
        } else {
            when (val type = cursor.getType(index)) {
                Cursor.FIELD_TYPE_NULL -> LogicalCell(type = Cursor.FIELD_TYPE_NULL)
                Cursor.FIELD_TYPE_INTEGER -> LogicalCell(type = Cursor.FIELD_TYPE_INTEGER, longValue = cursor.getLong(index))
                Cursor.FIELD_TYPE_FLOAT -> LogicalCell(type = Cursor.FIELD_TYPE_FLOAT, doubleValue = cursor.getDouble(index))
                Cursor.FIELD_TYPE_STRING -> LogicalCell(type = Cursor.FIELD_TYPE_STRING, stringValue = cursor.getString(index))
                Cursor.FIELD_TYPE_BLOB -> LogicalCell(
                    type = Cursor.FIELD_TYPE_BLOB,
                    blobBase64 = Base64.getEncoder().encodeToString(cursor.getBlob(index)),
                )
                else -> LogicalCell(type = type, stringValue = cursor.getString(index))
            }
        }
    }

    private fun bindCell(stmt: androidx.sqlite.db.SupportSQLiteStatement, index: Int, cell: LogicalCell) {
        when (cell.type) {
            Cursor.FIELD_TYPE_NULL -> stmt.bindNull(index)
            Cursor.FIELD_TYPE_INTEGER -> stmt.bindLong(index, requireNotNull(cell.longValue))
            Cursor.FIELD_TYPE_FLOAT -> stmt.bindDouble(index, requireNotNull(cell.doubleValue))
            Cursor.FIELD_TYPE_STRING -> stmt.bindString(index, requireNotNull(cell.stringValue))
            Cursor.FIELD_TYPE_BLOB -> stmt.bindBlob(index, Base64.getDecoder().decode(requireNotNull(cell.blobBase64)))
            else -> throw NexoBackupException("不支持的逻辑列类型：${cell.type}")
        }
    }

    private fun existingTables(db: SupportSQLiteDatabase): Set<String> = buildSet {
        db.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' " +
                "AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%' AND name NOT LIKE 'room_%'",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }

    private fun tableColumns(db: SupportSQLiteDatabase, table: String): List<String> = buildList {
        db.query("PRAGMA table_info(\"${escapeIdent(table)}\")").use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1)
                if (!name.isNullOrBlank()) add(name)
            }
        }
    }

    private fun readSqliteTables(db: SQLiteDatabase): List<String> = buildList {
        db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type = 'table' " +
                "AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%' ORDER BY name",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }

    private inline fun <T> inReadOnlyTransaction(db: SQLiteDatabase, block: () -> T): T {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            db.beginTransactionReadOnly()
            try {
                val result = block()
                db.setTransactionSuccessful()
                return result
            } finally {
                db.endTransaction()
            }
        }
        val began = runCatching {
            db.rawQuery("BEGIN DEFERRED", null).use { it.moveToFirst() }
            true
        }.getOrDefault(false)
        if (!began) return block()
        var succeeded = false
        try {
            val result = block()
            succeeded = true
            return result
        } finally {
            runCatching {
                db.rawQuery(if (succeeded) "COMMIT" else "ROLLBACK", null).use { it.moveToFirst() }
            }
        }
    }

    private fun readMiniAppDdl(db: SQLiteDatabase): List<String> = buildList {
        db.rawQuery(
            "SELECT sql FROM sqlite_master WHERE type IN ('table', 'index', 'view') " +
                "AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%' AND sql IS NOT NULL " +
                "ORDER BY CASE type WHEN 'table' THEN 0 WHEN 'index' THEN 1 ELSE 2 END, name",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
            }
        }
    }

    private fun readSqliteSequence(db: SQLiteDatabase): Map<String, Long> {
        val hasSeq = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'sqlite_sequence' LIMIT 1",
            null,
        ).use { it.moveToFirst() }
        if (!hasSeq) return emptyMap()
        return buildMap {
            db.rawQuery("SELECT name, seq FROM sqlite_sequence ORDER BY name", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)
                    if (!name.isNullOrBlank() && SAFE_IDENT_REGEX.matches(name)) {
                        put(name, cursor.getLong(1))
                    }
                }
            }
        }
    }

    private fun restoreSqliteSequence(db: SQLiteDatabase, sequences: Map<String, Long>) {
        if (sequences.isEmpty()) return
        val hasSeq = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'sqlite_sequence' LIMIT 1",
            null,
        ).use { it.moveToFirst() }
        if (!hasSeq) return
        val existingTables = readSqliteTables(db).toSet()
        sequences.forEach { (tableName, seq) ->
            validateIdentifier(tableName)
            if (tableName !in existingTables) return@forEach
            db.execSQL("DELETE FROM sqlite_sequence WHERE name = ?", arrayOf<Any>(tableName))
            db.execSQL("INSERT INTO sqlite_sequence (name, seq) VALUES (?, ?)", arrayOf<Any>(tableName, seq))
        }
    }

    private fun sqliteTableColumns(db: SQLiteDatabase, table: String): List<String> = buildList {
        db.rawQuery("PRAGMA table_info(\"${escapeIdent(table)}\")", null).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1)
                if (!name.isNullOrBlank()) add(name)
            }
        }
    }

    internal fun validateMiniAppDdl(statement: String) {
        val stripped = stripSqlCommentsAndLiterals(statement)
            ?: throw NexoBackupException("插件数据库 DDL 语句不安全")
        val validPrefix = ALLOWED_MINIAPP_DDL_PREFIX.containsMatchIn(stripped)
        if (!validPrefix || ';' in stripped || FORBIDDEN_MINIAPP_DDL.containsMatchIn(stripped)) {
            throw NexoBackupException("插件数据库 DDL 语句不安全")
        }
    }

    private fun stripSqlCommentsAndLiterals(sql: String): String? {
        val out = StringBuilder(sql.length)
        var i = 0
        val n = sql.length
        while (i < n) {
            val ch = sql[i]
            val next = if (i + 1 < n) sql[i + 1] else '\u0000'
            when {
                ch == '-' && next == '-' -> {
                    i += 2
                    while (i < n && sql[i] != '\n') i++
                    out.append(' ')
                }
                ch == '/' && next == '*' -> {
                    i += 2
                    var closed = false
                    while (i + 1 < n) {
                        if (sql[i] == '*' && sql[i + 1] == '/') {
                            i += 2
                            closed = true
                            break
                        }
                        i++
                    }
                    if (!closed) return null
                    out.append(' ')
                }
                ch == '\'' || ch == '"' || ch == '`' -> {
                    i++
                    var closed = false
                    while (i < n) {
                        if (sql[i] == ch) {
                            if (i + 1 < n && sql[i + 1] == ch) {
                                i += 2
                                continue
                            }
                            i++
                            closed = true
                            break
                        }
                        i++
                    }
                    if (!closed) return null
                    out.append(' ')
                }
                ch == '[' -> {
                    i++
                    var closed = false
                    while (i < n) {
                        if (sql[i] == ']') {
                            i++
                            closed = true
                            break
                        }
                        i++
                    }
                    if (!closed) return null
                    out.append(' ')
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun validateIdentifier(name: String) {
        if (!SAFE_IDENT_REGEX.matches(name)) {
            throw NexoBackupException("逻辑数据库表名无效：$name")
        }
    }

    private fun escapeIdent(name: String): String = name.replace("\"", "\"\"")

    private fun deleteSidecars(base: File) {
        listOf("-wal", "-shm", "-journal").forEach { suffix ->
            File("${base.path}$suffix").delete()
        }
    }
}
