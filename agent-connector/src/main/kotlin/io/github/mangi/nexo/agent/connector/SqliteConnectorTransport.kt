package io.github.mangi.nexo.agent.connector

import android.database.sqlite.SQLiteDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class SqliteConnectorTransport(
    private val databaseFile: File,
    private val security: ConnectorSecurityManager,
) : ConnectorTransport {
    override val descriptor = ConnectorDescriptor(
        id = "sqlite:nexo",
        name = "Nexo SQLite",
        kind = ConnectorKind.SQLITE,
        transport = "sqlite-readonly",
        capabilities = listOf(ConnectorCapability("query", "只读查询", "对 Nexo 本地数据库执行受限 SELECT 查询。")),
    )

    override suspend fun probe(): ConnectorHealth = ConnectorHealth(databaseFile.isFile, if (databaseFile.isFile) "数据库可读" else "数据库尚未创建")

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult = withContext(Dispatchers.IO) {
        security.authorize(descriptor, request, false)
        val sql = request.arguments.optString("sql").trim()
        require(sql.startsWith("SELECT ", ignoreCase = true) || sql.startsWith("WITH ", ignoreCase = true)) { "只允许只读查询" }
        require(';' !in sql && !Regex("(?i)\\b(ATTACH|PRAGMA|DROP|DELETE|UPDATE|INSERT|REPLACE|ALTER)\\b").containsMatchIn(sql)) {
            "查询包含不允许的语句"
        }
        val rows = mutableListOf<JSONObject>()
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery(sql, null).use { cursor ->
                val max = request.arguments.optInt("limit", 200).coerceIn(1, 1_000)
                while (cursor.moveToNext() && rows.size < max) {
                    rows += JSONObject().apply {
                        cursor.columnNames.forEachIndexed { index, name -> put(name, cursor.getString(index)) }
                    }
                }
            }
        }
        ConnectorResult(JSONObject().put("rows", JSONArray(rows)))
    }
}
