package io.github.mangi.nexo.agent.plugin2

import org.json.JSONArray
import org.json.JSONObject

/** Non-broker commands for the host's current, verified invocation. */
suspend fun executePlugin2HostAction(
    store: Plugin2Store,
    record: Plugin2Record,
    method: String,
    params: JSONObject,
    authorizePrivateFile: suspend () -> Unit,
    appendLog: (String, String, String) -> Unit,
    setUiResult: (String, Any?) -> Unit,
    showToast: (String) -> Unit,
): JSONObject {
    val pluginId = record.id
    if (MiniAppMethodPolicy.isPrivateFileMethod(method)) {
        authorizePrivateFile()
        return executePrivateFileAction(store, pluginId, method, params)
    }
    return when (method) {
        "log" -> {
            val level = params.optString("level", "INFO").trim().uppercase().takeIf {
                it in setOf("INFO", "WARN", "WARNING", "ERROR", "DEBUG")
            } ?: "INFO"
            appendLog(pluginId, level, params.optString("message"))
            JSONObject().put("ok", true).put("result", JSONObject.NULL)
        }
        "secrets.get" -> {
            val value = store.secrets().getOrNull(pluginId, params.getString("key"))
            if (value == null) JSONObject().put("ok", false).put("error", "PLUGIN2_SECRET_UNAVAILABLE")
            else JSONObject().put("ok", true).put("result", value)
        }
        "secrets.set" -> {
            val value = params.opt("value") as? String
            if (value == null) JSONObject().put("ok", false).put("error", "PLUGIN2_SECRET_VALUE_REQUIRED")
            else if (!store.secrets().set(pluginId, params.getString("key"), value)) {
                JSONObject().put("ok", false).put("error", "PLUGIN2_SECRET_UNAVAILABLE")
            } else JSONObject().put("ok", true).put("result", true)
        }
        "preferences.get" -> {
            val all = store.preferences().getAll(pluginId, record.manifest)
            val k = params.getString("key")
            JSONObject().put("ok", true).put("result", all.opt(k) ?: JSONObject.NULL)
        }
        "preferences.all" -> {
            val all = store.preferences().getAll(pluginId, record.manifest)
            JSONObject().put("ok", true).put("result", all)
        }
        "ui.setResult" -> {
            val value = if (params.has("value")) params.opt("value") else JSONObject.NULL
            setUiResult(pluginId, value)
            JSONObject().put("ok", true).put("result", JSONObject().put("stored", true))
        }
        "ui.toast" -> {
            val msg = params.optString("message").trim()
            if (msg.isNotEmpty()) showToast(msg)
            JSONObject().put("ok", true).put("result", true)
        }
        "agent.tools" -> {
            val arr = JSONArray()
            store.activeTools().forEach {
                arr.put(JSONObject().put("name", it.qualifiedName).put("description", it.tool.description.resolve()))
            }
            JSONObject().put("ok", true).put("result", arr)
        }
        "agent.chat" -> {
            JSONObject().put("ok", true).put("result", JSONObject().put("dispatched", false).put("reply", ""))
        }
        else -> JSONObject().put("ok", false).put("error", "UNSUPPORTED_HOST_METHOD:$method")
    }
}

private fun executePrivateFileAction(
    store: Plugin2Store,
    pluginId: String,
    method: String,
    params: JSONObject,
): JSONObject =
    when (method) {
        "fs.read" -> {
            val file = store.resolveDataUri(pluginId, params.getString("uri"))
            val content = if (file.isFile) file.readText(Charsets.UTF_8) else ""
            JSONObject().put("ok", true).put("result", JSONObject().put("content", content).put("exists", file.isFile))
        }
        "fs.write" -> {
            val file = store.resolveDataUri(pluginId, params.getString("uri"))
            file.parentFile?.mkdirs()
            val text = params.optString("content", "")
            require(text.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024) { "单文件写入上限 4MB" }
            file.writeText(text, Charsets.UTF_8)
            JSONObject().put("ok", true).put("result", JSONObject().put("written", true))
        }
        "fs.exists" -> {
            val file = store.resolveDataUri(pluginId, params.getString("uri"))
            JSONObject().put("ok", true).put("result", file.exists())
        }
        "fs.list" -> {
            val uri = params.optString("uri", "data://").ifBlank { "data://" }
            val dir = store.resolveDataUri(pluginId, uri)
            val items = JSONArray()
            dir.listFiles()?.sortedBy { it.name }?.forEach {
                items.put(JSONObject().put("name", it.name).put("isDir", it.isDirectory).put("size", it.length()))
            }
            JSONObject().put("ok", true).put("result", items)
        }
        "fs.delete" -> {
            val file = store.resolveDataUri(pluginId, params.getString("uri"))
            val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
            JSONObject().put("ok", true).put("result", deleted)
        }
        else -> JSONObject().put("ok", false).put("error", "UNSUPPORTED_HOST_METHOD:$method")
    }
