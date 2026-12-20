package io.github.mangi.nexo.agent.model

import org.json.JSONException
import org.json.JSONObject

internal object ProviderThinkingRejection {
    fun matches(status: Int, body: String, fields: List<String>): Boolean {
        if (status != 400 && status != 422) return false
        val error = try {
            JSONObject(body).optJSONObject("error")
        } catch (_: JSONException) {
            null
        } ?: return false
        val message = error.optString("message").lowercase()
        if (listOf("signature", "invalid value", "must be", "requires").any(message::contains)) return false
        return fields.any { field ->
            val name = Regex.escape(field)
            val quotedName = "(?<![a-z0-9_])[`'\"]?" + name + "[`'\"]?"
            val patterns = listOf(
                "(?:unknown|unrecognized|unrecognised|unsupported) (?:field|parameter|name)\\s*[:=]?\\s*" + quotedName,
                quotedName + "\\s*(?:is )?(?:not supported|unsupported|is not permitted)",
                "(?:field|parameter)\\s+" + quotedName + "\\s+(?:is )?(?:not supported|unsupported)",
            )
            patterns.any { Regex(it + "(?![a-z0-9_])").containsMatchIn(message) }
        }
    }
}
