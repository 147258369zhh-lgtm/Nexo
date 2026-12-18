package io.github.mangi.nexo.agent.roleplay

import kotlin.random.Random
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

data class WorldbookDepthEntry(
    val content: String,
    val depth: Int = 4,
    val role: String = "system",
    val order: Int = 0,
)

data class WorldbookProjection(
    val beforeCharacter: String = "",
    val afterCharacter: String = "",
    val usedTokens: Int = 0,
    val atDepth: List<WorldbookDepthEntry> = emptyList(),
)

object CharacterWorldbook {
    private const val MAX_REGEX_SCAN_CHARS = 64_000
    private const val MAX_REGEX_STEPS = 100_000

    private enum class Position { BEFORE_CHAR, AFTER_CHAR, AT_DEPTH }
    private enum class SelectiveLogic { AND_ANY, NOT_ALL, NOT_ANY, AND_ALL }

    /** 仅用于角色卡 token_budget 与编辑页体积估算，不参与模型输入用量与压缩判断。 */
    fun estimateEntryTokens(text: String): Int {
        var ascii = 0
        var other = 0
        text.codePoints().forEach { if (it < 128) ascii++ else other++ }
        return (ascii + 2) / 3 + other
    }

    /** 估算角色卡常驻上下文总 Token（主设定 + 提示词 + 常驻世界书条目）。 */
    fun estimateCardTokens(card: CharacterCard): Int {
        val staticParts = listOf(
            card.description,
            card.personality,
            card.scenario,
            card.exampleMessages,
            card.systemPrompt,
            card.postHistoryInstructions,
            card.depthPrompt?.prompt.orEmpty(),
        )
        val constantBookContent = CharacterWorldbookSupport.rawEntries(card.characterBook)
            .filter { entry ->
                val enabled = entry.bool("enabled") ?: entry.bool("disable")?.not() ?: true
                enabled && (entry.bool("constant") ?: false)
            }
            .map { it.text("content") }
        return (staticParts + constantBookContent)
            .filter(String::isNotBlank)
            .sumOf(::estimateEntryTokens)
    }

    fun unsupportedEntries(card: CharacterCard): List<UnsupportedWorldbookEntry> =
        CharacterWorldbookSupport.rawEntries(card.characterBook).mapIndexedNotNull { index, entry ->
            CharacterWorldbookSupport.reasons(entry)
                .takeIf { it.isNotEmpty() }
                ?.let { UnsupportedWorldbookEntry(index, it) }
        }

    private data class Entry(val index: Int, val data: JsonObject, val book: JsonObject) {
        val extensions = data["extensions"] as? JsonObject ?: JsonObject(emptyMap())
        val content = stripDecorators(data.text("content"))
        val constant = data.bool("constant") ?: false
        val order = data.number("insertion_order") ?: data.number("order") ?: 0
        val priority = data.number("priority") ?: 0
        val keys = (data.strings("keys") + data.strings("key")).distinct()
        val secondaryKeys = (data.strings("secondary_keys") + data.strings("keysecondary")).distinct()
        val selective = data.bool("selective") ?: false
        val useRegex = data.bool("use_regex") ?: extensions.bool("use_regex") ?: true
        val caseSensitive = data.bool("case_sensitive")
            ?: data.bool("caseSensitive")
            ?: extensions.bool("case_sensitive")
            ?: extensions.bool("caseSensitive")
            ?: book.bool("case_sensitive")
            ?: false
        val matchWholeWords = data.bool("match_whole_words")
            ?: data.bool("matchWholeWords")
            ?: extensions.bool("match_whole_words")
            ?: extensions.bool("matchWholeWords")
            ?: book.bool("match_whole_words")
            ?: false
        val excludeRecursion = data.bool("exclude_recursion")
            ?: data.bool("excludeRecursion")
            ?: extensions.bool("exclude_recursion")
            ?: extensions.bool("excludeRecursion")
            ?: false
        val preventRecursion = data.bool("prevent_recursion")
            ?: data.bool("preventRecursion")
            ?: extensions.bool("prevent_recursion")
            ?: extensions.bool("preventRecursion")
            ?: false
        val useProbability = extensions.bool("useProbability")
            ?: data.bool("useProbability")
            ?: true
        val probability = extensions.double("probability")
            ?: data.double("probability")
            ?: 100.0
        val selectiveLogic: SelectiveLogic = parseSelectiveLogic(
            extensions["selectiveLogic"] ?: data["selectiveLogic"] ?: data["selective_logic"],
        )
        val position: Position = run {
            val extPos = extensions.number("position")
            val rawPosInt = data.number("position")
            when (extPos ?: rawPosInt) {
                0 -> Position.BEFORE_CHAR
                4 -> Position.AT_DEPTH
                1 -> Position.AFTER_CHAR
                null -> when (data.text("position")) {
                    "before_char" -> Position.BEFORE_CHAR
                    "at_depth" -> Position.AT_DEPTH
                    else -> Position.AFTER_CHAR
                }
                else -> Position.AFTER_CHAR
            }
        }
        val depth = (extensions.number("depth") ?: data.number("depth") ?: 4).coerceAtLeast(0)
        val role: String = parseRole(extensions["role"] ?: data["role"])
    }

    fun resolve(
        card: CharacterCard,
        messages: List<String>,
        inputTokenBudget: Int,
        estimateTokens: (String) -> Int,
    ): WorldbookProjection = resolve(card, messages, inputTokenBudget, random = { Random.nextDouble() * 100.0 }, estimateTokens = estimateTokens)

    fun resolve(
        card: CharacterCard,
        messages: List<String>,
        inputTokenBudget: Int,
        random: () -> Double,
        estimateTokens: (String) -> Int,
    ): WorldbookProjection {
        val book = card.characterBook ?: return WorldbookProjection()
        val available = inputTokenBudget.coerceAtLeast(0)
        val budget = (book.number("token_budget") ?: (available / 4)).coerceIn(0, available)
        if (budget == 0) return WorldbookProjection()
        val depth = (book.number("scan_depth") ?: 2).coerceAtLeast(0)
        val recursive = book.bool("recursive_scanning") ?: false
        val entries = CharacterWorldbookSupport.rawEntries(book).mapIndexedNotNull { index, entry ->
            val enabled = entry.bool("enabled") ?: entry.bool("disable")?.not() ?: true
            if (!enabled) return@mapIndexedNotNull null
            Entry(index, entry, book).takeIf { it.content.isNotBlank() }
        }
        val matched = linkedMapOf<Int, Entry>()
        val failedProbability = hashSetOf<Int>()
        do {
            val priorSize = matched.size
            val recursiveText = if (recursive) {
                matched.values.filterNot { it.preventRecursion }.joinToString("\n") { it.content }
            } else {
                ""
            }
            entries.forEach { entry ->
                if (entry.index in matched || entry.index in failedProbability) return@forEach
                val localDepth = (entry.extensions.number("scan_depth") ?: entry.data.number("scanDepth") ?: depth)
                    .coerceAtLeast(0)
                val baseScan = messages.takeLast(localDepth).joinToString("\n")
                val scanned = if (recursiveText.isNotEmpty() && !entry.excludeRecursion) {
                    "$baseScan\n$recursiveText"
                } else {
                    baseScan
                }
                val triggered = if (entry.constant) {
                    true
                } else {
                    val primary = entry.keys.any { key ->
                        matches(key, scanned, entry.caseSensitive, entry.matchWholeWords, entry.useRegex)
                    }
                    primary && matchesSecondary(entry, scanned)
                }
                if (triggered) {
                    if (passesProbability(entry, random)) {
                        matched[entry.index] = entry
                    } else {
                        failedProbability += entry.index
                    }
                }
            }
        } while (recursive && matched.size > priorSize)

        val selected = mutableListOf<Entry>()
        var tokens = 0
        matched.values.sortedWith(
            compareByDescending<Entry> { it.constant }
                .thenByDescending { it.priority }
                .thenBy { it.order }
                .thenBy { it.index },
        ).forEach { entry ->
            val candidate = (selected + entry).sortedWith(compareBy<Entry> { it.order }.thenBy { it.index })
            val before = candidate.filter { it.position == Position.BEFORE_CHAR }.joinToString("\n\n") { it.content }
            val after = candidate.filter { it.position == Position.AFTER_CHAR }.joinToString("\n\n") { it.content }
            val depthTokens = candidate
                .filter { it.position == Position.AT_DEPTH }
                .sumOf { estimateTokens(it.content).coerceAtLeast(0).toLong() }
            val cost = estimateTokens(before).coerceAtLeast(0).toLong() +
                estimateTokens(after).coerceAtLeast(0).toLong() +
                depthTokens
            if (cost <= budget) {
                selected += entry
                tokens = cost.toInt()
            }
        }
        val ordered = selected.sortedWith(compareBy<Entry> { it.order }.thenBy { it.index })
        return WorldbookProjection(
            beforeCharacter = ordered.filter { it.position == Position.BEFORE_CHAR }.joinToString("\n\n") { it.content },
            afterCharacter = ordered.filter { it.position == Position.AFTER_CHAR }.joinToString("\n\n") { it.content },
            usedTokens = tokens,
            atDepth = ordered
                .filter { it.position == Position.AT_DEPTH }
                .map { WorldbookDepthEntry(content = it.content, depth = it.depth, role = it.role, order = it.order) },
        )
    }

    private fun passesProbability(entry: Entry, random: () -> Double): Boolean {
        if (!entry.useProbability || entry.probability >= 100.0) return true
        if (entry.probability <= 0.0) return false
        return random() < entry.probability
    }

    private fun matchesSecondary(entry: Entry, scanned: String): Boolean {
        if (!entry.selective) return true
        val keys = entry.secondaryKeys
        return when (entry.selectiveLogic) {
            SelectiveLogic.AND_ANY -> keys.any {
                matches(it, scanned, entry.caseSensitive, entry.matchWholeWords, entry.useRegex)
            }
            SelectiveLogic.NOT_ALL -> keys.isEmpty() || !keys.all {
                matches(it, scanned, entry.caseSensitive, entry.matchWholeWords, entry.useRegex)
            }
            SelectiveLogic.NOT_ANY -> keys.none {
                matches(it, scanned, entry.caseSensitive, entry.matchWholeWords, entry.useRegex)
            }
            SelectiveLogic.AND_ALL -> keys.isNotEmpty() && keys.all {
                matches(it, scanned, entry.caseSensitive, entry.matchWholeWords, entry.useRegex)
            }
        }
    }

    private fun matches(
        key: String,
        text: String,
        caseSensitive: Boolean,
        matchWholeWords: Boolean,
        useRegex: Boolean,
    ): Boolean {
        if (key.isEmpty()) return false
        if (useRegex && CharacterWorldbookSupport.isRegexKey(key)) {
            return matchesSafeRegex(key, text)
        }
        if (!matchWholeWords) {
            return text.contains(key, ignoreCase = !caseSensitive)
        }
        return containsWholeWord(text, key, caseSensitive)
    }

    private fun containsWholeWord(text: String, key: String, caseSensitive: Boolean): Boolean {
        val checkStartBoundary = isAsciiWordChar(key.first())
        val checkEndBoundary = isAsciiWordChar(key.last())
        var searchFrom = 0
        while (searchFrom <= text.length - key.length) {
            val found = text.indexOf(key, startIndex = searchFrom, ignoreCase = !caseSensitive)
            if (found < 0) return false
            val startOk = !checkStartBoundary || found == 0 || !isAsciiWordChar(text[found - 1])
            val endIndex = found + key.length
            val endOk = !checkEndBoundary || endIndex >= text.length || !isAsciiWordChar(text[endIndex])
            if (startOk && endOk) return true
            searchFrom = found + 1
        }
        return false
    }

    private fun isAsciiWordChar(ch: Char): Boolean =
        ch.code < 128 && (ch.isLetterOrDigit() || ch == '_')

    private fun matchesSafeRegex(key: String, text: String): Boolean {
        val parsed = CharacterWorldbookSupport.parseRegexKey(key) ?: return false
        val boundedText = if (text.length > MAX_REGEX_SCAN_CHARS) text.takeLast(MAX_REGEX_SCAN_CHARS) else text
        val regex = runCatching { Regex(parsed.first, parsed.second) }.getOrNull() ?: return false
        return try {
            regex.containsMatchIn(StepBoundedCharSequence(boundedText, MAX_REGEX_STEPS))
        } catch (_: RegexBudgetExceededException) {
            false
        }
    }

    private class RegexBudgetExceededException : RuntimeException()

    private class StepBoundedCharSequence(
        private val delegate: CharSequence,
        private val maxSteps: Int,
    ) : CharSequence {
        private var steps = 0
        override val length: Int get() = delegate.length

        override fun get(index: Int): Char {
            if (++steps > maxSteps) throw RegexBudgetExceededException()
            return delegate[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            StepBoundedCharSequence(delegate.subSequence(startIndex, endIndex), (maxSteps - steps).coerceAtLeast(0))

        override fun toString(): String = delegate.toString()
    }

    private fun stripDecorators(content: String): String {
        if (!content.contains("@@")) return content
        return content.lineSequence()
            .filterNot { it.trimStart().startsWith("@@") }
            .joinToString("\n")
            .trim()
    }

    private fun parseSelectiveLogic(element: kotlinx.serialization.json.JsonElement?): SelectiveLogic {
        val prim = element as? JsonPrimitive ?: return SelectiveLogic.AND_ANY
        prim.intOrNull?.let { code ->
            return when (code) {
                1 -> SelectiveLogic.NOT_ALL
                2 -> SelectiveLogic.NOT_ANY
                3 -> SelectiveLogic.AND_ALL
                else -> SelectiveLogic.AND_ANY
            }
        }
        return when (prim.content.trim().uppercase()) {
            "NOT_ALL" -> SelectiveLogic.NOT_ALL
            "NOT_ANY" -> SelectiveLogic.NOT_ANY
            "AND_ALL" -> SelectiveLogic.AND_ALL
            else -> SelectiveLogic.AND_ANY
        }
    }

    private fun parseRole(element: kotlinx.serialization.json.JsonElement?): String {
        val prim = element as? JsonPrimitive ?: return "system"
        prim.intOrNull?.let { code ->
            return when (code) {
                1 -> "user"
                2 -> "assistant"
                else -> "system"
            }
        }
        return prim.content.trim().lowercase().takeIf { it in setOf("system", "user", "assistant") } ?: "system"
    }

    private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.double(key: String) = (get(key) as? JsonPrimitive)?.doubleOrNull
}
