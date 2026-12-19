package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

class EpisodicTimeline(private val zoneId: ZoneId) {
    fun rank(
        timeMatched: List<EpisodicCapsule>,
        query: String,
        limit: Int,
        graphBoosts: Map<String, Double>,
        semanticScores: Map<String, Double>,
    ): List<EpisodicCapsule> {
        if (query.isBlank()) return timeMatched.sortedByDescending { it.rangeStartMs }.take(limit.coerceIn(1, 50))
        val queryTokens = tokenizeQuery(query)
        return timeMatched.mapNotNull { capsule ->
            val haystack = "${capsule.topic} ${capsule.summary} ${capsule.entities.joinToString(" ")} ${capsule.tags.joinToString(" ")}".lowercase(Locale.ROOT)
            val lexicalHits = queryTokens.count { token -> haystack.contains(token) }
            val lexicalScore = if (queryTokens.isEmpty()) 0.0 else lexicalHits.toDouble() / queryTokens.size
            val graphScore = capsule.entryId?.let(graphBoosts::get) ?: 0.0
            val semScore = capsule.entryId?.let(semanticScores::get) ?: 0.0
            val total = lexicalScore * 0.55 + graphScore * 0.25 + semScore * 0.20
            if (lexicalHits == 0 && graphScore <= 0.0 && semScore < 0.62) null else capsule to total
        }.sortedWith(compareByDescending<Pair<EpisodicCapsule, Double>> { it.second }.thenByDescending { it.first.rangeStartMs })
            .take(limit.coerceIn(1, 50))
            .map { it.first }
    }

    fun restore(entry: MemoryRetrievalEntry, ref: String, createdAt: Long): EpisodicCapsule {
        val refParts = ref.removePrefix(EpisodicCapsuleSynthesis.CAPSULE_KEY_PREFIX).split(':')
        val dateIso = refParts.getOrNull(0)?.takeIf { DATE_PATTERN.matches(it) }
            ?: DATE_BRACKET_PATTERN.find(entry.topic)?.groupValues?.get(1)
            ?: Instant.ofEpochMilli(createdAt).atZone(zoneId).toLocalDate().toString()
        val category = EpisodicSignalCategory.fromWire(refParts.getOrNull(1))
            ?: CAT_PATTERN.find(entry.evidence)?.groupValues?.get(1)?.let(EpisodicSignalCategory::fromWire)
            ?: EpisodicSignalCategory.PROACTIVE_PROPOSAL
        val rangeMatch = RANGE_PATTERN.find(entry.evidence)
        val fallbackDayStart = runCatching { LocalDate.parse(dateIso).atStartOfDay(zoneId).toInstant().toEpochMilli() }.getOrDefault(createdAt)
        val rangeStart = rangeMatch?.groupValues?.get(1)?.toLongOrNull(36) ?: fallbackDayStart
        val rangeEnd = rangeMatch?.groupValues?.get(2)?.toLongOrNull(36) ?: maxOf(rangeStart, entry.updatedAt)
        val count = COUNT_PATTERN.find(entry.evidence)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val tags = TAGS_PATTERN.find(entry.content)?.groupValues?.get(1)?.split('、')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
        val entities = ENTITIES_PATTERN.find(entry.content)?.groupValues?.get(1)?.split('、')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
        return EpisodicCapsule(ref, dateIso, category, entry.topic, entry.content, entities, tags, rangeStart, rangeEnd, count, entry.id)
    }

    private fun tokenizeQuery(query: String): List<String> = buildSet {
        Regex("""[A-Za-z0-9_+.-]{2,}|[\u4e00-\u9fff]{2,}""").findAll(query.lowercase(Locale.ROOT)).forEach { m ->
            val v = m.value
            add(v)
            if (v.length >= 3 && v.all { it in '\u4e00'..'\u9fff' }) {
                v.windowed(2).forEach(::add)
            }
        }
    }.toList()

    private companion object {
        private val DATE_PATTERN = Regex("""^\d{4}-\d{2}-\d{2}$""")
        private val DATE_BRACKET_PATTERN = Regex("""\[(\d{4}-\d{2}-\d{2})]""")
        private val RANGE_PATTERN = Regex("""\[range36:([0-9a-z]+)\.\.([0-9a-z]+)]""")
        private val COUNT_PATTERN = Regex("""\[count:(\d+)]""")
        private val CAT_PATTERN = Regex("""\[cat:([a-z_]+)]""")
        private val TAGS_PATTERN = Regex("""\|\s*标签：([^|]+)""")
        private val ENTITIES_PATTERN = Regex("""\|\s*实体：([^|]+)""")
    }
}
