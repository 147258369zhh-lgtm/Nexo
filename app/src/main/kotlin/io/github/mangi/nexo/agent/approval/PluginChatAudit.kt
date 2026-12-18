package io.github.mangi.nexo.agent.approval

import android.content.Context
import android.database.sqlite.SQLiteException
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Local links between the page request, its draft receipt and the run's tool audit. */
internal object PluginChatAudit {
    fun begin(context: Context, pluginId: String, version: String): String {
        val requestId = UUID.randomUUID().toString()
        append(context, JSONObject().put("type", "plugin_chat_requested")
            .put("request_id", requestId).put("source_plugin_id", pluginId).put("plugin_version", version))
        return requestId
    }

    fun draftResult(context: Context, requestId: String, outcome: String) {
        append(context, JSONObject().put("type", "plugin_chat_draft_result")
            .put("request_id", requestId).put("outcome", outcome))
    }

    fun linkRun(context: Context, runId: String, requestIds: Set<String>, entry: String, supplementIndex: Int? = null) {
        if (requestIds.isEmpty()) return
        append(context, JSONObject().put("type", "plugin_chat_run")
            .put("request_ids", JSONArray(requestIds.sorted())).put("run_id", runId)
            .put("entry", entry).put("supplement_index", supplementIndex))
    }

    fun readRequestIds(json: JSONObject, key: String = "sourcePluginRequestIds"): Set<String> =
        io.github.mangi.nexo.agent.model.AgentConversationCodec.readPluginRequestIds(json, key)

    private fun append(context: Context, row: JSONObject) {
        try {
            ApprovalAuditJournal.forPluginBridge(context).append(row.put("at", System.currentTimeMillis()), legacyAudit = null)
        } catch (_: SQLiteException) {
            AndroidAgentLogger.warn("Plugin chat audit unavailable")
        }
    }
}
