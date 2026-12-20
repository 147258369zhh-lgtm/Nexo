package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.hasUnsupportedControlCharacter
import io.github.mangi.nexo.agent.model.AgentToolArgumentSanitizer.stripNullFields
import io.github.mangi.nexo.agent.model.AgentToolArgumentSanitizer.stripUnknownKeys
import org.json.JSONObject
import org.json.JSONArray

object RunToolArguments {
    fun bindExplicitFile(call: AgentToolProtocol.ToolCall, paths: List<String>): AgentToolProtocol.ToolCall {
        if (call.invalidArgumentShape || call.name !in setOf("read_file", "stat_file")) return call
        val path = paths.distinct().singleOrNull()
            ?.takeIf { it.startsWith('/') && !it.hasUnsupportedControlCharacter() } ?: return call
        val arguments = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull() ?: return call
        if (arguments.has("path")) return call
        val environment = arguments.opt("environment")
        if (environment != null && environment != "android") return call
        return call.copy(argumentsJson = arguments.put("path", path).toString())
    }

    private val WORKFLOW_AND_INPUT_TOOLS = setOf(
        "plan_manage", "goal_manage", "request_user_input", "memory_search",
    )

    private val PLAN_STEP_KEYS = setOf(
        "id", "title", "status", "description", "detail", "depends_on", "required_capabilities",
        "effect", "estimated_cost", "verification", "reversible",
    )

    /**
     * Many structured-output models emit explicit JSON `null` for optional fields or common field aliases
     * on workflow/input tools. Normalize them cleanly before strict `additionalProperties=false` validation
     * without relaxing security or range invariants.
     */
    fun normalizeWorkflowToolCall(call: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolCall {
        if (call.invalidArgumentShape || call.name !in WORKFLOW_AND_INPUT_TOOLS) return call
        val raw = call.argumentsJson.trim()
        if (raw.isEmpty()) return call
        val needsStructuredNormalization = call.name in setOf(
            "request_user_input", "plan_manage", "goal_manage",
        )
        if (!needsStructuredNormalization && !raw.contains("null")) return call
        var changed = false
        val parsed = runCatching { JSONObject(raw) }.getOrNull() ?: if (call.name == "plan_manage") {
            val steps = runCatching { JSONArray(raw) }.getOrNull() ?: JSONArray().put(raw)
            changed = true
            JSONObject().put("action", "set").put("steps", steps)
        } else return call
        if (stripNullFields(parsed)) changed = true
        if (call.name == "request_user_input" && RunInputArguments.normalizeUserInputArguments(parsed)) {
            changed = true
        }
        if (call.name == "plan_manage" && normalizePlanManageArguments(parsed)) {
            changed = true
        }
        if (call.name == "goal_manage" && normalizeLowercaseEnumFields(parsed, call.name)) {
            changed = true
        }
        if (!changed) return call
        return call.copy(argumentsJson = parsed.toString())
    }

    private fun normalizeLowercaseEnumFields(root: JSONObject, toolName: String): Boolean {
        var changed = false
        val fields = if (toolName == "goal_manage") listOf("action", "transition") else listOf("action")
        for (field in fields) {
            val rawValue = root.opt(field) as? String ?: continue
            val normalized = rawValue.trim().lowercase(java.util.Locale.ROOT)
            if (normalized != rawValue) {
                root.put(field, normalized)
                changed = true
            }
        }
        return changed
    }

    private fun normalizePlanManageArguments(root: JSONObject): Boolean {
        var changed = false
        for (field in listOf("action", "status")) {
            val rawValue = root.opt(field) as? String ?: continue
            val normalized = rawValue.trim().lowercase(java.util.Locale.ROOT)
            if (normalized != rawValue) {
                root.put(field, normalized)
                changed = true
            }
        }
        val rawSteps = root.opt("steps")
        val steps = when (rawSteps) {
            is JSONArray -> rawSteps
            is String -> {
                if (rawSteps.isBlank()) return changed
                changed = true
                (runCatching { JSONArray(rawSteps) }.getOrNull() ?: JSONArray().put(rawSteps))
                    .also { root.put("steps", it) }
            }
            else -> return changed
        }
        if (!root.has("action")) {
            root.put("action", "set")
            changed = true
        }
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: (steps.opt(i) as? String)?.trim()
                ?.takeIf(String::isNotBlank)?.let { title ->
                    changed = true
                    JSONObject().put("title", title).put("effect", "HIGH_RISK").also { steps.put(i, it) }
                } ?: continue
            if (step.optString("title").isBlank()) {
                val altTitle = step.optString("name").trim()
                if (altTitle.isNotEmpty()) {
                    step.put("title", altTitle)
                    changed = true
                }
            }
            val rawEffect = step.opt("effect") as? String
            if (rawEffect != null) {
                val normalizedEffect = rawEffect.trim().uppercase(java.util.Locale.ROOT)
                if (normalizedEffect != rawEffect) {
                    step.put("effect", normalizedEffect)
                    changed = true
                }
            }
            if (stripUnknownKeys(step, PLAN_STEP_KEYS)) changed = true
        }
        return changed
    }
}
