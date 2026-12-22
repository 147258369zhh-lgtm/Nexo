package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import io.github.zhh_lgtm.nexo.run.HistoryToolOutput
import org.json.JSONArray
import org.json.JSONObject

/** Project only completed user turns, preserving the transcript and tool pairing metadata. */
internal fun historicalToolProjection(source: JSONArray): JSONArray {
    val boundary = (source.length() - 1 downTo 0).firstOrNull { i ->
        val item = source.optJSONObject(i) ?: return@firstOrNull false
        item.optString("role") == "user" && !item.has("_nexo_observation") &&
            !item.optBoolean(PROMPT_INJECTION_MARKER) && !item.optBoolean("_nexo_context_summary")
    } ?: return source
    var projected: JSONArray? = null
    for (index in 0 until boundary) {
        val item = source.optJSONObject(index) ?: continue
        if (item.optString("role") != "tool") continue
        val content = item.opt("content") as? String ?: continue
        val preview = HistoryToolOutput.preview(content, item.optString("tool_call_id"))
        if (preview === content) continue
        val output = projected ?: JSONArray().also { copy ->
            for (i in 0 until source.length()) copy.put(source.get(i))
            projected = copy
        }
        val receipt = JSONObject()
        item.keys().forEach { receipt.put(it, item.get(it)) }
        output.put(index, receipt.put("content", preview))
    }
    return projected ?: source
}
