package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import java.text.Normalizer
import java.util.Locale
import kotlin.math.ln

object CapabilitySearch {
    private const val K1 = 1.2
    private const val B = 0.75
    private const val MAX_QUERY_CHARS = 512
    private const val MAX_QUERY_TERMS = 32
    private const val MAX_CACHED_ROWS = 2048

    private val noise = setOf("请问", "帮我", "如何", "怎么", "一下", "the", "and", "for")
    @Volatile private var cached: Index? = null

    /** A function name in a query refers to that tool even when unavailable; unknown snake_case in multi-word queries falls back to ranking. */
    fun requestedId(query: String, ids: Collection<String>): String? {
        val phrase = normalize(query.take(MAX_QUERY_CHARS)).trim().trim('`')
        ids.firstOrNull { it.equals(phrase, ignoreCase = true) }?.let { return it }
        val matches = Regex("[a-z][a-z0-9-]*_[a-z0-9_-]+").findAll(phrase).map { it.value }.toList()
        if (matches.isEmpty()) return null
        for (candidate in matches) {
            ids.firstOrNull { it.equals(candidate, ignoreCase = true) }?.let { return it }
        }
        return if (phrase.none(Char::isWhitespace)) matches.first() else null
    }

    /** Keep BM25 relevance between distinct tasks. Prefer the cheapest viable execution
     * layer for equivalent operations. Separate accounts, plugins and effects stay addressable. */
    fun select(
        query: String,
        rows: List<CapabilitySummary>,
        permitted: (String) -> Boolean = { true },
    ): List<CapabilitySummary> {
        val ranked = rank(query, rows)
        val groups = ranked.groupBy {
            val description = normalize(it.description).trim().replace(Regex("\\s+"), " ")
            val scope = when {
                description.isBlank() || it.id.startsWith("mcp_") || it.id.contains("__") ||
                    it.id.startsWith("a2a_") || it.id.startsWith("api_") -> it.id
                else -> ""
            }
            Triple(it.effectClass, description, scope)
        }
        return groups.values.map { alternatives ->
            if (alternatives.size == 1) alternatives.single()
            else alternatives.minWith(compareByDescending<CapabilitySummary> { it.available && permitted(it.id) }
                .thenBy { layer(it) })
        }
    }

    private fun layer(row: CapabilitySummary): Int = when {
        row.id == "terminal" || row.id.startsWith("terminal_") || row.namespace in setOf("linux", "cli") -> 0
        row.id == "browser_use" || row.namespace == "browser" -> 2
        row.id in setOf("observe_screen", "tap_element", "tap", "type_text", "scroll", "press_key") ||
            row.namespace in setOf("gui", "screen", "mcp", "plugin", "a2a", "external") -> 3
        else -> 1
    }

    fun rank(query: String, rows: List<CapabilitySummary>): List<CapabilitySummary> {
        if (rows.isEmpty()) return emptyList()
        val phrase = normalize(query.take(MAX_QUERY_CHARS)).trim()
        val words = tokens(phrase).filterNot(noise::contains).distinct().take(MAX_QUERY_TERMS).toList()
        if (phrase.isEmpty()) return emptyList()
        val exact = phrase.takeIf { query.length <= MAX_QUERY_CHARS }
        val index = cached?.takeIf { it.rows == rows } ?: Index(rows.toList()).also {
            if (rows.size <= MAX_CACHED_ROWS) cached = it
        }
        return index.search(words, exact)
    }

    private data class Posting(val row: Int, val frequency: Int)

    /** One immutable snapshot of the caller's filtered summaries, including current availability. */
    private class Index(val rows: List<CapabilitySummary>) {
        private val postings = HashMap<String, MutableList<Posting>>()
        private val exactIds = HashMap<String, MutableList<Int>>()
        private val lengths = IntArray(rows.size)
        private val averageLength: Double

        init {
            rows.forEachIndexed { i, row ->
                val id = normalize(row.id)
                exactIds.getOrPut(id) { mutableListOf() }.add(i)
                val namespace = normalize(row.namespace.take(128))
                val description = row.description.take(512)
                val text = listOf(id, namespace, normalize(description), CapabilitySearchAliases.purpose(id),
                    CapabilitySearchAliases.source(id, namespace), CapabilitySearchAliases.taskTerms(row.id, description)).joinToString(" ")
                val counts = tokens(text).groupingBy { it }.eachCount()
                lengths[i] = counts.values.sum()
                counts.forEach { (term, tf) -> postings.getOrPut(term) { mutableListOf() }.add(Posting(i, tf)) }
            }
            averageLength = lengths.average().coerceAtLeast(1.0)
        }

        fun search(words: List<String>, exact: String?): List<CapabilitySummary> {
            val scores = HashMap<Int, Double>()
            for (term in words) {
                val hits = postings[term] ?: continue
                val idf = ln(1.0 + (rows.size - hits.size + 0.5) / (hits.size + 0.5))
                for ((row, tf) in hits) {
                    val norm = K1 * (1.0 - B + B * lengths[row] / averageLength)
                    scores[row] = (scores[row] ?: 0.0) + idf * tf * (K1 + 1.0) / (tf + norm)
                }
            }
            val exactRows = exactIds[exact].orEmpty().toSet()
            exactRows.forEach { scores.putIfAbsent(it, 0.0) }
            return scores.keys.sortedWith(compareByDescending<Int> { it in exactRows }
                .thenByDescending { rows[it].available }
                .thenByDescending { scores.getValue(it) }
                .thenBy { rows[it].id }).map(rows::get)
        }
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    /** Emit overlapping Han pairs, keeping mixed-script boundaries and supplementary characters intact. */
    private fun tokens(text: String): Sequence<String> = sequence {
        var start = 0
        while (start < text.length) {
            val first = text.codePointAt(start)
            var end = start + Character.charCount(first)
            if (Character.isLetterOrDigit(first)) {
                val han = isHan(first)
                var previous = start
                while (end < text.length) {
                    val next = text.codePointAt(end)
                    if (!Character.isLetterOrDigit(next) || isHan(next) != han) break
                    val nextEnd = end + Character.charCount(next)
                    if (han) yield(text.substring(previous, nextEnd))
                    previous = end
                    end = nextEnd
                }
                if (!han || previous == start) yield(text.substring(start, end))
            }
            start = end
        }
    }

    private fun isHan(codePoint: Int): Boolean =
        codePoint >= 0x2E80 && Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN
}
