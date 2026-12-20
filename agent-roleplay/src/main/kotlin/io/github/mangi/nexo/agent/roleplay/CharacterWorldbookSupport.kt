package io.github.mangi.nexo.agent.roleplay

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

data class UnsupportedWorldbookEntry(val index: Int, val reasons: List<String>)

/**
 * 世界书条目解析与兼容性说明。
 * 支持 CCv2/CCv3 数组和 SillyTavern 对象映射（{"0": {...}}）；
 * 仅对未实现的装饰性/脚本扩展给出提示，不再静默丢弃整条世界书条目。
 */
object CharacterWorldbookSupport {
    fun rawEntries(book: JsonObject?): List<JsonObject> {
        val raw = book?.get("entries") ?: return emptyList()
        return when (raw) {
            is JsonArray -> raw.mapNotNull { it as? JsonObject }
            is JsonObject -> raw.entries
                .sortedWith(
                    compareBy<Map.Entry<String, *>> { it.key.toIntOrNull() == null }
                        .thenBy { it.key.toIntOrNull() ?: Int.MAX_VALUE }
                        .thenBy { it.key },
                )
                .mapNotNull { it.value as? JsonObject }
            else -> emptyList()
        }
    }

    internal fun reasons(entry: JsonObject): List<String> = buildList {
        val extensions = entry["extensions"] as? JsonObject ?: JsonObject(emptyMap())
        val useRegex = (entry["use_regex"] as? JsonPrimitive)?.booleanOrNull != false
        val allKeys = entry.strings("keys") + entry.strings("key") +
            entry.strings("secondary_keys") + entry.strings("keysecondary")
        if (useRegex && allKeys.any { isRegexKey(it) && !isValidSafeRegex(it) }) {
            add("含无效或高复杂度正则关键字")
        }
        if (entry.text("content").lineSequence().any { it.trimStart().startsWith("@@") }) {
            add("世界书装饰器")
        }
        val extPos = (extensions["position"] as? JsonPrimitive)?.intOrNull
        val rawPosInt = (entry["position"] as? JsonPrimitive)?.intOrNull
        val rawPosStr = entry.text("position")
        val resolvedPos = extPos ?: rawPosInt
        if (resolvedPos != null && resolvedPos !in setOf(0, 1, 4)) {
            add("扩展插入位置（已归入角色后）")
        } else if (rawPosInt == null && rawPosStr.isNotEmpty() && rawPosStr !in setOf("before_char", "after_char", "at_depth")) {
            add("扩展插入位置（已归入角色后）")
        }
        if (extensions.nonzero("group") || entry.nonzero("group")) add("条目分组")
        if (listOf("sticky", "cooldown", "delay", "delay_until_recursion").any {
                extensions.nonzero(it) || entry.nonzero(it)
            }
        ) {
            add("时序触发")
        }
        if (listOf(
                "ignore_budget", "vectorized",
                "match_persona_description", "match_character_description", "match_character_personality",
                "match_character_depth_prompt", "match_scenario", "match_creator_notes",
            ).any { (extensions[it] as? JsonPrimitive)?.booleanOrNull == true || (entry[it] as? JsonPrimitive)?.booleanOrNull == true }
        ) {
            add("扩展匹配条件")
        }
        if ((extensions["triggers"] as? JsonArray)?.isNotEmpty() == true) add("指定生成类型")
        if (extensions.text("automation_id").isNotBlank() || entry.text("automation_id").isNotBlank()) {
            add("脚本自动化")
        }
    }.distinct()

    internal fun isRegexKey(key: String): Boolean {
        val slash = key.lastIndexOf('/')
        return key.startsWith('/') && slash > 1 && key.substring(slash + 1).all(Char::isLetter)
    }

    internal fun parseRegexKey(key: String): Pair<String, Set<RegexOption>>? {
        if (!isRegexKey(key)) return null
        val slash = key.lastIndexOf('/')
        val pattern = key.substring(1, slash)
        val flags = key.substring(slash + 1)
        if (pattern.isEmpty() || pattern.length > MAX_REGEX_PATTERN_LENGTH) return null
        if (hasNestedQuantifier(pattern)) return null
        val options = buildSet {
            flags.forEach { flag ->
                when (flag.lowercaseChar()) {
                    'i' -> add(RegexOption.IGNORE_CASE)
                    'm' -> add(RegexOption.MULTILINE)
                    's' -> add(RegexOption.DOT_MATCHES_ALL)
                }
            }
        }
        return pattern to options
    }

    internal fun isValidSafeRegex(key: String): Boolean {
        val parsed = parseRegexKey(key) ?: return false
        return runCatching { Regex(parsed.first, parsed.second) }.isSuccess
    }

    /** 静态拦截明显嵌套量词（如 (a+)+、(.*)*），防止 ReDoS。 */
    private fun hasNestedQuantifier(pattern: String): Boolean {
        val groupHasQuantifier = ArrayDeque<Boolean>()
        var escaped = false
        var inCharClass = false
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (ch == '\\') {
                escaped = true
                i++
                continue
            }
            if (inCharClass) {
                if (ch == ']') inCharClass = false
                i++
                continue
            }
            when (ch) {
                '[' -> inCharClass = true
                '(' -> groupHasQuantifier.addLast(false)
                ')' -> {
                    val innerQuantified = if (groupHasQuantifier.isNotEmpty()) groupHasQuantifier.removeLast() else false
                    val nextQuantifier = i + 1 < pattern.length && isQuantifierStart(pattern[i + 1])
                    if (innerQuantified && nextQuantifier) return true
                    if (groupHasQuantifier.isNotEmpty() && (innerQuantified || nextQuantifier)) {
                        groupHasQuantifier[groupHasQuantifier.lastIndex] = true
                    }
                }
                '+', '*' -> {
                    if (groupHasQuantifier.isNotEmpty()) {
                        groupHasQuantifier[groupHasQuantifier.lastIndex] = true
                    }
                }
                '{' -> {
                    val close = pattern.indexOf('}', i + 1)
                    if (close > i + 1) {
                        val body = pattern.substring(i + 1, close)
                        if (body.all { it.isDigit() || it == ',' } && (body.contains(',') || (body.toIntOrNull() ?: 0) > 1)) {
                            if (groupHasQuantifier.isNotEmpty()) {
                                groupHasQuantifier[groupHasQuantifier.lastIndex] = true
                            }
                        }
                    }
                }
            }
            i++
        }
        return false
    }

    private fun isQuantifierStart(ch: Char): Boolean = ch == '+' || ch == '*' || ch == '{'

    private fun JsonObject.nonzero(key: String): Boolean {
        val value = get(key)
        if (value == null || value == JsonNull) return false
        return (value as? JsonPrimitive)?.let {
            it.booleanOrNull ?: it.doubleOrNull?.let { number -> number != 0.0 } ?: it.content.isNotBlank()
        } ?: (value as? JsonArray)?.isNotEmpty() ?: true
    }

    private const val MAX_REGEX_PATTERN_LENGTH = 256
}
