package io.github.mangi.nexo.agent.model

import java.util.UUID
import org.json.JSONObject

fun readPluginRequestIds(json: JSONObject, key: String): Set<String> {
    val ids = json.optJSONArray(key) ?: return emptySet()
    return (0 until ids.length()).mapNotNullTo(linkedSetOf()) { index ->
        val id = ids.opt(index) as? String ?: return@mapNotNullTo null
        id.takeIf { it.length == 36 && runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }
    }
}
