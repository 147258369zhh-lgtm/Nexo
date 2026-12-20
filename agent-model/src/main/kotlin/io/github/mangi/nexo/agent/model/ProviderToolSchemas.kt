package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

object ProviderToolSchemas {
    private val functionNamePattern = Regex("[A-Za-z0-9_-]{1,64}")

    fun isPublishable(tool: JSONObject): Boolean {
        val function = tool.optJSONObject("function") ?: return false
        val name = function.opt("name") as? String ?: return false
        val parameters = function.optJSONObject("parameters") ?: return false
        return tool.opt("type") == "function" && functionNamePattern.matches(name) &&
            validSchema(parameters, requireObjectRoot = true)
    }

    /**
     * Chat Completions gateways validate function schemas more strictly than the local runtime.
     * Drop a malformed declaration instead of allowing one catalog entry to fail the whole run.
     */
    fun sanitize(source: JSONArray): JSONArray {
        val names = linkedSetOf<String>()
        return JSONArray().also { sanitized ->
            for (index in 0 until source.length()) {
                val tool = source.optJSONObject(index) ?: continue
                if (!isPublishable(tool)) continue
                if (!names.add(tool.getJSONObject("function").getString("name"))) continue
                sanitized.put(JSONObject(tool.toString()))
            }
        }
    }

    fun projectUnionTypes(tools: JSONArray): JSONArray {
        for (index in 0 until tools.length()) {
            val schema = tools.optJSONObject(index)?.optJSONObject("function")?.optJSONObject("parameters") ?: continue
            projectSchema(schema)
        }
        return tools
    }

    private fun projectSchema(schema: JSONObject) {
        val types = schema.optJSONArray("type")
        if (types != null && types.length() > 0 && !schema.has("anyOf")) {
            val variants = JSONArray()
            for (index in 0 until types.length()) {
                val type = types.opt(index)
                if (type !is String || type.isBlank()) return
                variants.put(JSONObject().put("type", type))
            }
            schema.remove("type")
            schema.put("anyOf", variants)
        }
        schema.optJSONObject("properties")?.let { properties ->
            properties.keys().forEach { key -> properties.optJSONObject(key)?.let(::projectSchema) }
        }
        schema.optJSONObject("items")?.let(::projectSchema)
        for (keyword in listOf("oneOf", "anyOf", "allOf")) {
            val variants = schema.optJSONArray(keyword) ?: continue
            for (index in 0 until variants.length()) variants.optJSONObject(index)?.let(::projectSchema)
        }
    }

    private fun validSchema(schema: JSONObject, requireObjectRoot: Boolean = false): Boolean {
        if (requireObjectRoot && schema.optString("type") != "object") return false

        val properties = if (schema.has("properties")) {
            schema.optJSONObject("properties") ?: return false
        } else {
            null
        }
        val required = if (schema.has("required")) {
            schema.optJSONArray("required") ?: return false
        } else {
            null
        }
        if (required != null) {
            val seen = mutableSetOf<String>()
            for (index in 0 until required.length()) {
                val name = required.optString(index).takeIf(String::isNotBlank) ?: return false
                if (!seen.add(name)) return false
                if (properties != null && !properties.has(name)) return false
            }
        }
        if (properties != null) {
            val keys = properties.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val child = properties.optJSONObject(key) ?: return false
                if (!validSchema(child)) return false
            }
        }
        if (schema.has("items")) {
            val items = schema.optJSONObject("items") ?: return false
            if (!validSchema(items)) return false
        }
        for (keyword in listOf("oneOf", "anyOf", "allOf")) {
            if (!schema.has(keyword)) continue
            val variants = schema.optJSONArray(keyword) ?: return false
            if (variants.length() == 0) return false
            for (index in 0 until variants.length()) {
                val variant = variants.optJSONObject(index) ?: return false
                if (!validSchema(variant)) return false
            }
        }
        return true
    }
}
