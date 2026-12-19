package io.github.mangi.nexo.agent.plugin2

import org.json.JSONArray
import org.json.JSONObject

/** Only the broker may dispatch these commands after checking the current plugin and grant. */
object MiniAppStorageCommands {
    internal val databaseMethods = setOf(
        "storage.get", "storage.set", "storage.remove", "storage.keys", "storage.clear",
        "db.query", "db.execute", "db.transaction", "db.schemaVersion", "db.migrate",
    )
    internal val binaryMethods = setOf("files.readBase64", "files.writeBase64")
    val methods: Set<String> = java.util.Collections.unmodifiableSet(databaseMethods + binaryMethods)

    fun execute(
        storage: MiniAppStorageEngine,
        pluginId: String,
        method: String,
        params: JSONObject,
    ): JSONObject =
        when (method) {
            "storage.get" -> {
                val v = storage.kvGet(pluginId, params.getString("key"))
                JSONObject().put("value", v ?: JSONObject.NULL)
            }
            "storage.set" -> {
                storage.kvSet(pluginId, params.getString("key"), params.optString("value", ""))
                JSONObject().put("ok", true)
            }
            "storage.remove" -> {
                JSONObject().put("removed", storage.kvRemove(pluginId, params.getString("key")))
            }
            "storage.keys" -> {
                val keys = storage.kvKeys(pluginId, params.optString("prefix", ""))
                JSONObject().put("keys", JSONArray(keys))
            }
            "storage.clear" -> {
                JSONObject().put("cleared", storage.kvClear(pluginId))
            }
            "db.query" -> {
                val sql = params.getString("sql")
                val argsArr = params.optJSONArray("args") ?: JSONArray()
                val args = (0 until argsArr.length()).map { i ->
                    if (argsArr.isNull(i)) "" else argsArr.opt(i).toString()
                }
                JSONObject().put("rows", storage.dbQuery(pluginId, sql, args))
            }
            "db.execute" -> {
                val sql = params.getString("sql")
                val args = parseSqlBindArgs(params.optJSONArray("args"))
                storage.dbExecute(pluginId, sql, args)
            }
            "db.transaction" -> {
                val arr = params.getJSONArray("statements")
                val stmts = (0 until arr.length()).map { i ->
                    val item = arr.getJSONObject(i)
                    item.getString("sql") to parseSqlBindArgs(item.optJSONArray("args"))
                }
                storage.dbTransaction(pluginId, stmts)
            }
            "db.schemaVersion" -> {
                JSONObject().put("version", storage.dbSchemaVersion(pluginId))
            }
            "db.migrate" -> {
                val targetVersion = params.getInt("targetVersion")
                val arr = params.getJSONArray("statements")
                val stmts = (0 until arr.length()).map { arr.getString(it) }
                storage.dbMigrate(pluginId, targetVersion, stmts)
            }
            "files.readBase64" -> storage.readBase64(pluginId, params.getString("path"))
            "files.writeBase64" -> storage.writeBase64(pluginId, params.getString("path"), params.getString("base64"))
            else -> error("不支持的 Broker 方法：$method")
        }

    private fun parseSqlBindArgs(arr: JSONArray?): List<Any?> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { i ->
            if (arr.isNull(i)) null else arr.get(i)
        }
    }
}
