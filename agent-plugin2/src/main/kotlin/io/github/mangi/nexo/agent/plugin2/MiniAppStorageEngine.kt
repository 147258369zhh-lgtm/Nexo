package io.github.mangi.nexo.agent.plugin2

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import android.util.Base64InputStream
import io.github.zhh_lgtm.nexo.workspace.files.FileTransferLimits
import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap

data class MiniAppStorageSummary(
    val pluginId: String,
    val dbBytes: Long,
    val privateFileBytes: Long,
    val kvCount: Int,
    val tableNames: List<String>,
)

/**
 * Physically isolated per-app SQLite + KV + binary file storage engine.
 * Each Mini App gets its own `plugin2/data/<safeAppId>/miniapp.db` and `files/` directory,
 * with SQL guardrails preventing `ATTACH DATABASE` or host DB escapes.
 */
class MiniAppStorageEngine(private val dataRoot: File) {
    private val directories = pluginWorkspaceDirectory()

    private val locks = ConcurrentHashMap<String, Any>()
    private val openDbs = ConcurrentHashMap<String, SQLiteDatabase>()

    private fun lockFor(pluginId: String): Any = locks.getOrPut(pluginId) { Any() }

    private fun requireStorageRoot() {
        val root = dataRoot.absoluteFile
        Plugin2Registry.checkedChild(requireNotNull(root.parentFile), root.name)
    }

    fun appDirFor(pluginId: String): File {
        requireStorageRoot()
        // Backup also reads older multi-part IDs. Keep the original directory mapping.
        val name = Plugin2Registry.safeFolderName(pluginId)
        return Plugin2Registry.checkedChild(dataRoot, name).apply { mkdirs() }
    }

    fun dbFileFor(pluginId: String): File {
        val dir = appDirFor(pluginId)
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            Plugin2Registry.checkedChild(dir, DB_FILENAME + suffix)
        }
        return Plugin2Registry.checkedChild(dir, DB_FILENAME)
    }

    private fun filesDirFor(pluginId: String): File =
        Plugin2Registry.checkedChild(appDirFor(pluginId), "files").apply { mkdirs() }

    private fun withDb(pluginId: String, block: (SQLiteDatabase) -> Unit) {
        synchronized(lockFor(pluginId)) {
            val db = ensureOpenLocked(pluginId)
            block(db)
        }
    }

    private fun <T> withDbResult(pluginId: String, block: (SQLiteDatabase) -> T): T =
        synchronized(lockFor(pluginId)) {
            val db = ensureOpenLocked(pluginId)
            block(db)
        }

    private fun ensureOpenLocked(pluginId: String): SQLiteDatabase {
        val dbFile = dbFileFor(pluginId)
        val existing = openDbs[pluginId]
        if (existing != null && existing.isOpen) return existing
        dbFile.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS _nexo_kv (
                    k TEXT PRIMARY KEY NOT NULL,
                    v TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
        } catch (failure: Throwable) {
            try {
                db.close()
            } catch (closeFailure: Exception) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
        openDbs[pluginId] = db
        return db
    }

    fun closeApp(pluginId: String) {
        synchronized(lockFor(pluginId)) {
            openDbs.remove(pluginId)?.let { db ->
                if (db.isOpen) db.close()
            }
        }
    }

    fun closeAll() {
        openDbs.keys.toList().forEach(::closeApp)
    }

    fun deleteAppData(pluginId: String) {
        synchronized(lockFor(pluginId)) {
            closeApp(pluginId)
            requireStorageRoot()
            Plugin2Registry.deleteTree(Plugin2Registry.ownedDirectory(dataRoot, pluginId))
        }
    }

    // ---- KV Storage ----

    fun kvGet(pluginId: String, key: String): String? {
        require(key.isNotEmpty() && key.length <= 256) { "KV 键名长度无效" }
        return withDbResult(pluginId) { db ->
            db.rawQuery("SELECT v FROM _nexo_kv WHERE k = ? LIMIT 1", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }
    }

    fun kvSet(pluginId: String, key: String, value: String) {
        require(key.isNotEmpty() && key.length <= 256) { "KV 键名长度无效" }
        require(value.toByteArray(Charsets.UTF_8).size <= MAX_KV_VALUE_BYTES) { "单条 KV 值不能超过 512KB" }
        withDb(pluginId) { db ->
            val cv = ContentValues().apply {
                put("k", key)
                put("v", value)
                put("updated_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("_nexo_kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun kvRemove(pluginId: String, key: String): Boolean {
        require(key.isNotEmpty()) { "KV 键名不能为空" }
        return withDbResult(pluginId) { db ->
            db.delete("_nexo_kv", "k = ?", arrayOf(key)) > 0
        }
    }

    fun kvKeys(pluginId: String, prefix: String = ""): List<String> = withDbResult(pluginId) { db ->
        val sql = if (prefix.isEmpty()) {
            "SELECT k FROM _nexo_kv ORDER BY k ASC"
        } else {
            "SELECT k FROM _nexo_kv WHERE k LIKE ? ESCAPE '\\' ORDER BY k ASC"
        }
        val bind = if (prefix.isEmpty()) emptyArray() else arrayOf(escapeLike(prefix) + "%")
        db.rawQuery(sql, bind).use { c ->
            buildList {
                while (c.moveToNext()) add(c.getString(0))
            }
        }
    }

    fun kvClear(pluginId: String): Int = withDbResult(pluginId) { db ->
        db.delete("_nexo_kv", null, null)
    }

    // ---- SQLite Query / Execute / Transaction / Migration ----

    fun dbQuery(pluginId: String, sql: String, args: List<String> = emptyList()): JSONArray {
        val clean = validateSafeSql(sql, allowDdl = false)
        return withDbResult(pluginId) { db ->
            db.rawQuery(clean, args.toTypedArray()).use { cursor ->
                cursorToJsonArray(cursor, MAX_QUERY_ROWS)
            }
        }
    }

    fun dbExecute(pluginId: String, sql: String, args: List<Any?> = emptyList()): JSONObject {
        val clean = validateSafeSql(sql, allowDdl = true)
        return withDbResult(pluginId) { db ->
            if (args.isEmpty()) db.execSQL(clean) else db.execSQL(clean, args.toTypedArray())
            readChangeStats(db)
        }
    }

    fun dbTransaction(pluginId: String, statements: List<Pair<String, List<Any?>>>): JSONObject {
        require(statements.size <= MAX_TX_STATEMENTS) { "单次事务最多执行 $MAX_TX_STATEMENTS 条语句" }
        val validated = statements.map { (sql, args) -> validateSafeSql(sql, allowDdl = true) to args }
        return withDbResult(pluginId) { db ->
            db.beginTransaction()
            try {
                validated.forEach { (sql, args) ->
                    if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args.toTypedArray())
                }
                db.setTransactionSuccessful()
                JSONObject().put("ok", true).put("executed", validated.size)
            } finally {
                db.endTransaction()
            }
        }
    }

    fun dbSchemaVersion(pluginId: String): Int = withDbResult(pluginId) { db ->
        db.version
    }

    fun dbMigrate(pluginId: String, targetVersion: Int, statements: List<String>): JSONObject {
        require(targetVersion >= 1) { "schemaVersion 必须 >= 1" }
        val validated = statements.map { validateSafeSql(it, allowDdl = true) }
        return withDbResult(pluginId) { db ->
            val current = db.version
            if (current >= targetVersion) {
                return@withDbResult JSONObject()
                    .put("migrated", false)
                    .put("previousVersion", current)
                    .put("version", current)
            }
            db.beginTransaction()
            try {
                validated.forEach { sql -> db.execSQL(sql) }
                db.version = targetVersion
                db.setTransactionSuccessful()
                JSONObject()
                    .put("migrated", true)
                    .put("previousVersion", current)
                    .put("version", targetVersion)
            } finally {
                db.endTransaction()
            }
        }
    }

    // ---- Private Binary Files ----

    fun readBase64(pluginId: String, relPath: String): JSONObject = synchronized(lockFor(pluginId)) {
        val base = filesDirFor(pluginId).canonicalFile
        val target = resolvePrivateFile(base, relPath)
        if (!target.isFile) {
            return@synchronized JSONObject().put("exists", false).put("base64", "")
        }
        val bytes = directories.use(base, requireNotNull(target.parentFile), create = false) { dir ->
            val path = dir.toPath().resolve(target.name)
            require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "非法私有文件路径：$relPath" }
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_BINARY_FILE_BYTES + 1) }
        }
        require(bytes.size <= MAX_BINARY_FILE_BYTES) { "文件超过 8MB 读取上限" }
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        JSONObject().put("exists", true).put("base64", encoded).put("size", bytes.size)
    }

    fun writeBase64(pluginId: String, relPath: String, base64Data: String): JSONObject = synchronized(lockFor(pluginId)) {
        val base = filesDirFor(pluginId).canonicalFile
        val target = resolvePrivateFile(base, relPath)
        val raw = Base64InputStream(base64Data.byteInputStream(), Base64.DEFAULT).use {
            it.readNBytes(MAX_BINARY_FILE_BYTES + 1)
        }
        require(raw.size <= MAX_BINARY_FILE_BYTES) { "单文件写入上限 8MB" }
        val backend = LocalFileToolBackend(binaryLimits, base, confinedRoot = base)
        directories.use(base, requireNotNull(target.parentFile), create = true) { directory ->
            backend.writeChild(directory.toPath(), target.name, raw, append = false)
        }
        JSONObject().put("written", true).put("size", raw.size)
    }

    private fun resolvePrivateFile(base: File, relPath: String): File {
        val clean = relPath.trim().removePrefix("data://").trimStart('/')
        require(clean.isNotEmpty() && !clean.contains("..") && !clean.contains('\\')) {
            "非法私有文件路径：$relPath"
        }
        val target = clean.split('/').filter { it.isNotEmpty() && it != "." }
            .fold(base, Plugin2Registry::checkedChild).canonicalFile
        require(target.path.startsWith(base.path + File.separator)) {
            "路径越界：$relPath"
        }
        return target
    }

    // ---- Diagnostics & Safe Data Export ----

    fun summary(pluginId: String): MiniAppStorageSummary {
        val dbFile = dbFileFor(pluginId)
        val privateBytes = Files.walk(filesDirFor(pluginId).toPath()).use { paths ->
            paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.mapToLong(Files::size).sum()
        }
        if (!dbFile.isFile) {
            return MiniAppStorageSummary(pluginId, 0L, privateBytes, 0, emptyList())
        }
        return withDbResult(pluginId) { db ->
            val kvCount = db.rawQuery("SELECT COUNT(*) FROM _nexo_kv", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val tables = db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%' AND name != '_nexo_kv' ORDER BY name",
                null,
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(c.getString(0))
                }
            }
            MiniAppStorageSummary(
                pluginId = pluginId,
                dbBytes = dbFile.length(),
                privateFileBytes = privateBytes,
                kvCount = kvCount,
                tableNames = tables,
            )
        }
    }

    fun exportDataJson(pluginId: String): String = withDbResult(pluginId) { db ->
        val kvObj = JSONObject()
        db.rawQuery("SELECT k, v FROM _nexo_kv ORDER BY k ASC", null).use { c ->
            while (c.moveToNext()) {
                val k = c.getString(0)
                if (!NexusAppPackager.isSecretKeyName(k)) {
                    kvObj.put(k, c.getString(1))
                }
            }
        }
        val tablesObj = JSONObject()
        val tableNames = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%' AND name != '_nexo_kv' ORDER BY name",
            null,
        ).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        tableNames.forEach { table ->
            val safeName = table.replace("\"", "\"\"")
            val rows = db.rawQuery("SELECT * FROM \"$safeName\" LIMIT 1000", null).use { c ->
                cursorToJsonArray(c, 1000)
            }
            tablesObj.put(table, rows)
        }
        JSONObject()
            .put("pluginId", pluginId)
            .put("schemaVersion", db.version)
            .put("kv", kvObj)
            .put("tables", tablesObj)
            .toString(2)
    }

    fun importDataJson(pluginId: String, jsonText: String): JSONObject {
        val root = JSONObject(jsonText)
        val kv = root.optJSONObject("kv") ?: return JSONObject().put("importedKv", 0)
        var count = 0
        withDb(pluginId) { db ->
            db.beginTransaction()
            try {
                val keys = kv.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (NexusAppPackager.isSecretKeyName(k)) continue
                    val v = kv.optString(k)
                    val cv = ContentValues().apply {
                        put("k", k)
                        put("v", v)
                        put("updated_at", System.currentTimeMillis())
                    }
                    db.insertWithOnConflict("_nexo_kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    count++
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return JSONObject().put("importedKv", count)
    }

    private fun readChangeStats(db: SQLiteDatabase): JSONObject {
        var changes = 0
        var lastId = 0L
        db.rawQuery("SELECT changes(), last_insert_rowid()", null).use { c ->
            if (c.moveToFirst()) {
                changes = c.getInt(0)
                lastId = c.getLong(1)
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("changes", changes)
            .put("lastInsertRowId", lastId)
    }

    private fun cursorToJsonArray(cursor: Cursor, maxRows: Int): JSONArray {
        val arr = JSONArray()
        val colCount = cursor.columnCount
        var count = 0
        while (cursor.moveToNext() && count < maxRows) {
            val row = JSONObject()
            for (i in 0 until colCount) {
                val name = cursor.getColumnName(i)
                when (cursor.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> row.put(name, JSONObject.NULL)
                    Cursor.FIELD_TYPE_INTEGER -> row.put(name, cursor.getLong(i))
                    Cursor.FIELD_TYPE_FLOAT -> row.put(name, cursor.getDouble(i))
                    Cursor.FIELD_TYPE_BLOB -> row.put(name, Base64.encodeToString(cursor.getBlob(i), Base64.NO_WRAP))
                    else -> row.put(name, cursor.getString(i))
                }
            }
            arr.put(row)
            count++
        }
        return arr
    }

    private fun escapeLike(value: String): String =
        value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    internal fun validateSafeSql(rawSql: String, allowDdl: Boolean): String {
        val trimmed = rawSql.trim().removeSuffix(";").trim()
        require(trimmed.isNotEmpty() && trimmed.length <= MAX_SQL_CHARS) { "SQL 语句长度无效" }
        val withoutLiterals = stripSingleQuotedLiterals(trimmed)
        require(!withoutLiterals.contains(';')) { "禁止单次执行多条 SQL 语句" }
        require(!FORBIDDEN_SQL_PATTERN.containsMatchIn(withoutLiterals)) {
            "出于应用隔离安全，禁止执行 ATTACH / DETACH / LOAD_EXTENSION / VACUUM INTO"
        }
        if (PRAGMA_PATTERN.containsMatchIn(withoutLiterals) && !ALLOWED_PRAGMA_PATTERN.containsMatchIn(withoutLiterals)) {
            require(false) { "禁止执行受限 PRAGMA 指令" }
        }
        if (!allowDdl) {
            val upper = withoutLiterals.trimStart().uppercase()
            require(upper.startsWith("SELECT") || upper.startsWith("WITH") || upper.startsWith("PRAGMA TABLE_INFO")) {
                "query 仅支持 SELECT / WITH 只读查询"
            }
        }
        return trimmed
    }

    private fun stripSingleQuotedLiterals(sql: String): String {
        val sb = StringBuilder(sql.length)
        var inQuotes = false
        var i = 0
        while (i < sql.length) {
            val ch = sql[i]
            if (ch == '\'') {
                if (inQuotes && i + 1 < sql.length && sql[i + 1] == '\'') {
                    i += 2
                    continue
                }
                inQuotes = !inQuotes
                sb.append(' ')
            } else if (!inQuotes) {
                sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    private companion object {
        const val DB_FILENAME = "miniapp.db"
        const val MAX_SQL_CHARS = 32 * 1024
        const val MAX_KV_VALUE_BYTES = 512 * 1024
        const val MAX_BINARY_FILE_BYTES = 8 * 1024 * 1024
        val binaryLimits = object : FileTransferLimits {
            override val readBytes = MAX_BINARY_FILE_BYTES
            override val writeBytes = MAX_BINARY_FILE_BYTES
        }
        const val MAX_QUERY_ROWS = 2000
        const val MAX_TX_STATEMENTS = 100
        val FORBIDDEN_SQL_PATTERN = Regex("""(?i)\b(ATTACH|DETACH|LOAD_EXTENSION|VACUUM\s+INTO)\b""")
        val PRAGMA_PATTERN = Regex("""(?i)\bPRAGMA\b""")
        val ALLOWED_PRAGMA_PATTERN = Regex("""(?i)^\s*PRAGMA\s+(table_info\s*\([^)]+\)|user_version|foreign_keys)\s*$""")
    }
}
