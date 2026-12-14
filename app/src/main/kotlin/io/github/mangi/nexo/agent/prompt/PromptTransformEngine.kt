package io.github.mangi.nexo.agent.prompt

/**
 * Deterministic, bounded execution engine for prompt regex rules, conditional triggers,
 * and tool-result / user-input transformations.
 */
internal object PromptTransformEngine {
    private const val MAX_INPUT_CHARS = 200_000
    private const val MAX_OUTPUT_CHARS = 256_000

    /** Parses either SillyTavern `/pattern/gimsu` syntax or a raw regex pattern. */
    fun compileRegex(raw: String): Regex? = runCatching {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val options = linkedSetOf<RegexOption>()
        val body = if (trimmed.startsWith("/") && trimmed.lastIndexOf('/') > 0) {
            val slash = trimmed.lastIndexOf('/')
            val flags = trimmed.substring(slash + 1)
            flags.forEach { flag ->
                when (flag.lowercaseChar()) {
                    'i' -> options += RegexOption.IGNORE_CASE
                    'm' -> options += RegexOption.MULTILINE
                    's' -> options += RegexOption.DOT_MATCHES_ALL
                }
            }
            trimmed.substring(1, slash)
        } else {
            trimmed
        }
        if (body.isEmpty()) return null
        Regex(body, options)
    }.getOrNull()

    fun isValidRegex(raw: String): Boolean = compileRegex(raw) != null

    /** Applies enabled regex rules for [placement] in order, safely skipping invalid patterns. */
    fun applyRegexRules(
        text: String,
        rules: List<PromptRegexRule>,
        placement: PromptRegexPlacement,
    ): String {
        if (text.isEmpty() || rules.isEmpty()) return text
        if (text.length > MAX_INPUT_CHARS) return text
        var current = text
        for (rule in rules) {
            if (!rule.enabled || placement !in rule.placements) continue
            val regex = compileRegex(rule.findRegex) ?: continue
            val global = !rule.findRegex.trim().startsWith("/") ||
                rule.findRegex.substringAfterLast('/', "").contains('g', ignoreCase = true)
            val replaced = runCatching {
                val safeReplacement = rule.replaceString
                if (global) {
                    regex.replace(current, safeReplacement)
                } else {
                    regex.replaceFirst(current, safeReplacement)
                }
            }.getOrElse { current }
            current = if (replaced.length > MAX_OUTPUT_CHARS) replaced.take(MAX_OUTPUT_CHARS) else replaced
        }
        return current
    }

    /** Evaluates whether a block trigger is satisfied by the current turn and recent user text. */
    fun matchesTrigger(
        trigger: PromptBlockTrigger,
        recentText: String,
        turnCount: Int,
        loopRound: Int = 1,
    ): Boolean {
        if (trigger.isDefault) return true
        if (trigger.onlyFirstRound && loopRound > 1) return false
        if (trigger.minTurn > 0 && turnCount < trigger.minTurn) return false
        if (trigger.maxTurn > 0 && turnCount > trigger.maxTurn) return false
        if (trigger.everyNRounds > 1 && loopRound > 1 && ((loopRound - 1) % trigger.everyNRounds != 0)) {
            return false
        }
        if (trigger.keywords.isNotEmpty()) {
            val matched = trigger.keywords.any { keyword ->
                if (keyword.startsWith("/") && keyword.lastIndexOf('/') > 0) {
                    compileRegex(keyword)?.containsMatchIn(recentText) == true
                } else {
                    recentText.contains(keyword, ignoreCase = true)
                }
            }
            if (!matched) return false
        }
        return true
    }

    /** Formats a tool result using an optional user-configured wrapper template and regex rules. */
    fun transformToolResult(
        toolName: String,
        rawContent: String,
        wrapperTemplate: String,
        regexRules: List<PromptRegexRule>,
    ): String {
        val transformed = applyRegexRules(rawContent, regexRules, PromptRegexPlacement.TOOL_RESULT)
        if (wrapperTemplate.isBlank()) return transformed
        return wrapperTemplate
            .replace("{{tool_name}}", toolName)
            .replace("{{tool_result}}", transformed)
            .let { result ->
                if (result.contains(transformed)) result else "$result\n$transformed"
            }
            .take(MAX_OUTPUT_CHARS)
    }
}
