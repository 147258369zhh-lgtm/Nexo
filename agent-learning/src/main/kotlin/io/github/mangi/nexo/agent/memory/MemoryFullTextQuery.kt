package io.github.mangi.nexo.agent.memory

import androidx.room.RoomRawQuery
import java.text.Normalizer

/** Only bound, quoted phrases reach MATCH. CJK windows also match a fact embedded in a question. */
internal class MemoryFullTextQuery(text: String) {
    private val normalized = Normalizer.normalize(text.take(500), Normalizer.Form.NFKC)
    private val match = Regex("""[\p{IsHan}\p{IsHiragana}\p{IsKatakana}\p{IsHangul}]+|[\p{L}\p{N}]+""")
        .findAll(normalized).map { it.value.take(80) }.filter { it.length >= 3 }
        .flatMap { word ->
            if (word.length > 3 && word.first().code > 127) sequenceOf(word) + word.windowed(3).asSequence()
            else sequenceOf(word)
        }.distinct().take(48).joinToString(" OR ") { "\"$it\"" }
    // Trigram cannot index one or two characters. Retain the compact v7 postings for these.
    private val short = MemoryLexicalIndex.query(normalized).filter { it.length <= 4 }
    val empty get() = match.isEmpty() && short.isEmpty()

    suspend fun active(dao: MemoryAutomationDao, keys: List<String>, now: Long, limit: Int): List<MemoryEntry> {
        val scopes = keys.joinToString { "?" }
        val found = ranked(dao, "m.scope IN ($scopes) AND m.status='active' AND $live", keys + listOf(now, now), limit)
        if (short.isEmpty() || found.size >= limit) return found
        return (found + dao.searchActive(short, keys, now, limit)).distinctBy { it.id }.take(limit)
    }

    suspend fun library(dao: MemoryAutomationDao, scope: String, layer: String, filter: Int, now: Long): List<MemoryEntry> {
        val args = mutableListOf<Any>()
        val where = buildString {
            if (scope != "all") { append("m.scope=? AND "); args.add(scope) }
            if (layer != "all") { append("m.layer=? AND "); args.add(layer) }
            append("m.status <> 'forgotten' AND ")
            when (filter) {
                0, 2 -> {
                    if (filter == 2) append("(m.status='conflict' OR m.conflictIds <> '') AND ")
                    append("m.status IN ('butler_approved','pending','butler_review','conflict') AND (m.expiresAt IS NULL OR m.expiresAt>?)")
                    args.add(now)
                }
                1 -> { append("m.status='active' AND $live"); args.add(now); args.add(now) }
                3 -> append("m.status IN ('archived','rejected','superseded')")
                else -> { append("m.expiresAt<=?"); args.add(now) }
            }
        }
        val found = ranked(dao, where, args, 100)
        if (short.isEmpty() || found.size >= 100) return found
        return (found + dao.searchLibrary(short, scope, layer, filter, now)).distinctBy { it.id }.take(100)
    }

    private suspend fun ranked(dao: MemoryAutomationDao, where: String, args: List<Any>, limit: Int): List<MemoryEntry> {
        if (match.isEmpty()) return emptyList()
        val sql = """
            SELECT m.* FROM memory_fts
            JOIN memory_fts_keys k ON k.id=memory_fts.rowid
            JOIN memory_entries m ON m.id=k.entryId
            WHERE memory_fts MATCH ? AND $where
            ORDER BY bm25(memory_fts, 4.0, 1.0), m.updatedAt DESC, m.id LIMIT ?
        """.trimIndent()
        return dao.ranked(RoomRawQuery(sql) { statement ->
            statement.bindText(1, match)
            args.forEachIndexed { i, arg ->
                when (arg) {
                    is String -> statement.bindText(i + 2, arg)
                    is Long -> statement.bindLong(i + 2, arg)
                    else -> error("Unsupported memory search argument")
                }
            }
            statement.bindLong(args.size + 2, limit.toLong())
        })
    }

    private companion object {
        const val live = "(m.expiresAt IS NULL OR m.expiresAt>?) AND (m.validTo IS NULL OR m.validTo>?)"
    }
}
