package io.github.mangi.nexo.data.repository

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Extract references and existing summaries without treating the archive as a resumable checkpoint. */
internal object CheckpointSummary {
    private val references = Regex("""(?<![\p{L}\p{N}_.-])(?:[A-Za-z][A-Za-z0-9+.-]{0,31}://[^\s<>"'，。；、]+|(?:[A-Za-z]:[\\/]|/|\.{1,2}[\\/])[^\s<>"'，。；、]+|[\p{L}\p{N}_~.-]{1,255}[\\/][^\s<>"'，。；、]+|[\p{L}\p{N}_-]{1,255}\.[\p{L}\p{N}_.-]{1,80})""")
    private val inlineBytes = Regex("""(?i)data:[^\s,]{0,128};base64,[a-z0-9+/=_-]+""")
    private val explicit = Regex("(?i)(artifact|attachment|file|path|uri|url|reference|payload.?ref|image.?refs)")
    private val summary = Regex("(?i)(summary|摘要)")
    private const val MAX_DEPTH = 40

    fun create(payload: String, runId: String): JSONObject? {
        return try {
            val root = JSONObject(payload)
            if (root.optString("format") != "nexo-runtime-checkpoint" || root.optInt("schema_version") != 1 ||
                root.optString("run_id") != runId || root.optJSONArray("input") == null ||
                root.optJSONArray("transcript") == null || !root.has("context") || root.has("pending_approval")) return null
            val found = linkedSetOf<String>()
            val retained = JSONObject()
            var strings = 0
            fun walk(value: Any?, path: String, key: String, depth: Int) {
                require(depth <= MAX_DEPTH)
                when (value) {
                    is JSONObject -> {
                        if (value.optBoolean("contextSummary") || value.optBoolean("_nexo_context_summary")) {
                            retained.put(path, JSONObject().put("contextSummary", true)
                                .put("content", inlineBytes.replace(value.optString("content"), "[inline data]").take(8192)))
                        }
                        val keys = value.keys()
                        while (keys.hasNext()) {
                            val child = keys.next()
                            val childPath = "$path/$child"
                            val data = value.get(child)
                            if (summary.containsMatchIn(child) && data is String) retained.put(childPath, inlineBytes.replace(data, "[inline data]").take(8192))
                            walk(data, childPath, child, depth + 1)
                        }
                    }
                    is JSONArray -> for (i in 0 until value.length()) walk(value.get(i), "$path/$i", key, depth + 1)
                    is String -> {
                        strings++
                        val trimmed = inlineBytes.replace(value, "[inline data]").trim()
                        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                            try {
                                val nested = org.json.JSONTokener(trimmed).nextValue()
                                if (nested is JSONObject || nested is JSONArray) {
                                    walk(nested, "$path#json", key, depth + 1)
                                    return
                                }
                            } catch (_: JSONException) {
                                // Ordinary free text can begin with a brace.
                            }
                        }
                        if (explicit.containsMatchIn(key) && trimmed.isNotBlank() && trimmed != "[inline data]") {
                            found.add(trimmed)
                        } else {
                            references.findAll(trimmed).forEach { found.add(it.value) }
                        }
                    }
                }
            }
            walk(root, "", "", 0)
            JSONObject().put("format", "nexo-checkpoint-summary").put("schema_version", 1)
                .put("run_id", runId).put("references", JSONArray(found.toList()))
                .put("retained_fields", retained).put("input_messages", root.getJSONArray("input").length())
                .put("transcript_messages", root.getJSONArray("transcript").length()).put("strings_scanned", strings)
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
