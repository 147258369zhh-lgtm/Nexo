package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolArgumentSanitizer.stripUnknownKeys
import org.json.JSONArray
import org.json.JSONObject

internal object RunInputArguments {
    private val REQUEST_USER_INPUT_ROOT_KEYS = setOf("question", "options", "allow_free_text", "questions")
    private val REQUEST_USER_INPUT_QUESTION_KEYS = setOf(
        "id", "question", "kind", "required", "allow_other",
        "min_selections", "max_selections", "max_length", "options",
    )
    private val REQUEST_USER_INPUT_OPTION_KEYS = setOf("id", "label", "description")

    fun normalizeUserInputArguments(root: JSONObject): Boolean {
        var changed = false
        if (root.optString("question").isBlank()) {
            val alt = listOf("title", "prompt").firstNotNullOfOrNull { key ->
                (root.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
            }
            if (alt != null) {
                root.put("question", alt)
                changed = true
            }
        }
        if (!root.has("allow_free_text") && root.opt("allow_other") is Boolean) {
            root.put("allow_free_text", root.getBoolean("allow_other"))
            changed = true
        }
        val topOptions = root.optJSONArray("options")
        if (topOptions != null) {
            val deduped = linkedSetOf<String>()
            var rebuilt = false
            for (i in 0 until topOptions.length()) {
                val rawOpt = topOptions.opt(i)
                val label = when (rawOpt) {
                    is String -> {
                        val trimmed = rawOpt.trim()
                        if (trimmed != rawOpt) rebuilt = true
                        trimmed
                    }
                    is JSONObject -> {
                        rebuilt = true
                        listOf("label", "title", "text", "value").firstNotNullOfOrNull { key ->
                            (rawOpt.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                        }.orEmpty()
                    }
                    else -> ""
                }
                if (label.isNotEmpty()) {
                    if (!deduped.add(label)) rebuilt = true
                } else {
                    rebuilt = true
                }
            }
            if (rebuilt) {
                root.put("options", JSONArray(deduped.toList()))
                changed = true
            }
        }
        if (normalizeUserInputQuestions(root)) changed = true
        if (stripUnknownKeys(root, REQUEST_USER_INPUT_ROOT_KEYS)) changed = true
        return changed
    }

    private fun normalizeUserInputQuestions(root: JSONObject): Boolean {
        val questions = root.optJSONArray("questions") ?: return false
        var changed = false
        val reserved = (0 until questions.length()).mapNotNullTo(hashSetOf()) { index ->
            (questions.optJSONObject(index)?.opt("id") as? String)?.trim()?.takeIf(String::isNotEmpty)
        }
        val usedQuestionIds = hashSetOf<String>()
        var nextQuestionOrdinal = 1
        fun allocateQuestionId(rawId: String): String {
            val trimmed = rawId.trim()
            if (trimmed.isNotEmpty() && usedQuestionIds.add(trimmed)) return trimmed
            while (true) {
                val candidate = "q${nextQuestionOrdinal++}"
                if (candidate !in reserved && usedQuestionIds.add(candidate)) return candidate
            }
        }
        for (i in 0 until questions.length()) {
            val q = questions.optJSONObject(i) ?: continue
            val rawQuestionId = q.opt("id") as? String
            val allocatedQuestionId = allocateQuestionId(rawQuestionId.orEmpty())
            if (allocatedQuestionId != rawQuestionId) {
                q.put("id", allocatedQuestionId)
                changed = true
            }
            if (q.optString("question").isBlank()) {
                val alt = listOf("title", "label", "prompt", "text").firstNotNullOfOrNull { key ->
                    (q.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                }
                if (alt != null) {
                    q.put("question", alt)
                    changed = true
                }
            }
            val options = q.optJSONArray("options")
            var cleanedOptionCount = 0
            if (options != null) {
                val usedOptionIds = hashSetOf<String>()
                // Reserve explicit non-blank IDs first so synthesized IDs never collide with later explicit IDs.
                for (j in 0 until options.length()) {
                    val opt = options.optJSONObject(j) ?: continue
                    val explicit = opt.optString("id").trim()
                    if (explicit.isNotEmpty()) usedOptionIds.add(explicit)
                }
                val assignedOptionIds = hashSetOf<String>()
                var nextOptOrdinal = 1
                fun allocateOptionId(rawOptId: String): String {
                    val trimmed = rawOptId.trim()
                    if (trimmed.isNotEmpty() && assignedOptionIds.add(trimmed)) return trimmed
                    while (true) {
                        val candidate = "opt_${nextOptOrdinal++}"
                        if (candidate !in usedOptionIds && assignedOptionIds.add(candidate)) return candidate
                    }
                }
                val rebuiltOptions = JSONArray()
                var optionsChanged = false
                for (j in 0 until options.length()) {
                    when (val opt = options.opt(j)) {
                        is String -> {
                            optionsChanged = true
                            val label = opt.trim()
                            if (label.isNotEmpty()) {
                                val optId = allocateOptionId("")
                                rebuiltOptions.put(JSONObject().put("id", optId).put("label", label))
                            }
                        }
                        is JSONObject -> {
                            val rawOptId = opt.opt("id") as? String
                            val optId = allocateOptionId(rawOptId.orEmpty())
                            if (optId != rawOptId) {
                                opt.put("id", optId)
                                optionsChanged = true
                            }
                            val rawLabel = opt.opt("label") as? String
                            val label = rawLabel?.trim()?.takeIf(String::isNotEmpty)
                                ?: listOf("title", "text", "name", "value").firstNotNullOfOrNull { key ->
                                    (opt.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                                }.orEmpty()
                            if (label.isEmpty()) {
                                optionsChanged = true
                                continue
                            }
                            if (label != rawLabel) {
                                opt.put("label", label)
                                optionsChanged = true
                            }
                            val rawDesc = opt.opt("description") as? String
                            if (rawDesc.isNullOrBlank()) {
                                val altDesc = listOf("hint", "detail", "subtitle").firstNotNullOfOrNull { key ->
                                    (opt.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                                }
                                if (altDesc != null) {
                                    opt.put("description", altDesc)
                                    optionsChanged = true
                                }
                            } else if (rawDesc.trim() != rawDesc) {
                                opt.put("description", rawDesc.trim())
                                optionsChanged = true
                            }
                            if (stripUnknownKeys(opt, REQUEST_USER_INPUT_OPTION_KEYS)) optionsChanged = true
                            rebuiltOptions.put(opt)
                        }
                        else -> optionsChanged = true
                    }
                }
                cleanedOptionCount = rebuiltOptions.length()
                if (optionsChanged || rebuiltOptions.length() != options.length()) {
                    q.put("options", rebuiltOptions)
                    changed = true
                }
            }
            val hasOptions = cleanedOptionCount > 0
            val rawKind = (q.opt("kind") as? String)?.trim().orEmpty()
            val rawType = (q.opt("type") as? String)?.trim().orEmpty()
            val multiFlag = (q.opt("multi_select") as? Boolean)
                ?: (q.opt("multiSelect") as? Boolean)
                ?: (q.opt("multiple") as? Boolean)
            val effectiveKind = when (val candidate = rawKind.ifBlank { rawType }.lowercase(java.util.Locale.ROOT)) {
                "" -> when {
                    multiFlag == true -> "multiple"
                    hasOptions -> "single"
                    else -> "text"
                }
                "single", "single_select", "single_choice", "radio", "choice", "select" -> "single"
                "multiple", "multi", "multi_select", "multi_choice", "checkbox", "checkboxes" -> "multiple"
                "text", "free_text", "input", "string", "open" -> "text"
                else -> rawKind.ifBlank { rawType }
            }
            if (effectiveKind != rawKind) {
                q.put("kind", effectiveKind)
                changed = true
            }
            if (effectiveKind in setOf("single", "multiple") && !hasOptions && !q.has("allow_other")) {
                q.put("allow_other", true)
                changed = true
            }
            if (q.has("min_selections")) {
                val minSel = (q.opt("min_selections") as? Number)?.toInt()
                if (minSel != null) {
                    when {
                        effectiveKind == "text" || minSel < 0 || !hasOptions -> {
                            q.remove("min_selections")
                            changed = true
                        }
                        minSel > cleanedOptionCount -> {
                            q.put("min_selections", cleanedOptionCount)
                            changed = true
                        }
                    }
                }
            }
            if (q.has("max_selections")) {
                val maxSel = (q.opt("max_selections") as? Number)?.toInt()
                if (maxSel != null && (maxSel <= 0 || effectiveKind == "text")) {
                    q.remove("max_selections")
                    changed = true
                }
            }
            if (q.has("max_length")) {
                val maxLen = (q.opt("max_length") as? Number)?.toInt()
                if (maxLen != null && maxLen <= 0) {
                    q.remove("max_length")
                    changed = true
                }
            }
            if (stripUnknownKeys(q, REQUEST_USER_INPUT_QUESTION_KEYS)) changed = true
        }
        return changed
    }
}
