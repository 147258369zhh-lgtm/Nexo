package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

/** Removes unrecognized and null object fields before strict provider-tool validation. */
object AgentToolArgumentSanitizer {
    fun stripUnknownKeys(obj: JSONObject, allowed: Set<String>): Boolean {
        val toRemove = mutableListOf<String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in allowed) toRemove += key
        }
        if (toRemove.isEmpty()) return false
        toRemove.forEach(obj::remove)
        return true
    }

    fun stripNullFields(obj: JSONObject): Boolean {
        var changed = false
        val toRemove = mutableListOf<String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.opt(key)
            when {
                value == null || value === JSONObject.NULL -> toRemove += key
                value is JSONObject -> if (stripNullFields(value)) changed = true
                value is JSONArray -> {
                    for (i in 0 until value.length()) {
                        val elem = value.opt(i)
                        if (elem is JSONObject && stripNullFields(elem)) changed = true
                    }
                }
            }
        }
        if (toRemove.isNotEmpty()) {
            toRemove.forEach(obj::remove)
            changed = true
        }
        return changed
    }
}
