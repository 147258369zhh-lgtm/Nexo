package io.github.mangi.nexo.agent.memory.kb

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import io.github.mangi.nexo.fork.learning.LearningPolicy

/** Earlier imports wrote document titles into the unique memory-entity namespace. */
object LegacyKnowledgeGraphRepair {
    fun run(db: SQLiteConnection) {
        val hasLegacyNodes = db.prepare("SELECT 1 FROM memory_entities WHERE id GLOB 'kb:*' LIMIT 1")
            .use { it.step() }
        if (!hasLegacyNodes) return

        db.execSQL("SAVEPOINT knowledge_graph_repair")
        try {
            val sql = """
                SELECT id, canonicalName, displayName FROM memory_entities WHERE id GLOB 'kb:*'
                UNION ALL
                SELECT 'kb:' || d.id, lower(d.title), d.title FROM kb_documents d
                WHERE NOT EXISTS (SELECT 1 FROM memory_entities n WHERE n.id = 'kb:' || d.id)
                  AND (EXISTS (SELECT 1 FROM memory_edges e WHERE e.sourceEntityId = 'kb:' || d.id)
                    OR EXISTS (SELECT 1 FROM memory_edges e WHERE e.targetEntityId = 'kb:' || d.id))
            """.trimIndent()
            val nodes = db.prepare(sql).use { rows ->
                buildList { while (rows.step()) add(Triple(rows.getText(0), rows.getText(1), rows.getText(2))) }
            }
            for ((id, canonicalName, label) in nodes) {
                val stableId = "ent:" + LearningPolicy.evidenceHash(canonicalName).take(24)
                val edgeSql = """
                    SELECT scope, createdAt FROM memory_edges
                    WHERE sourceEntityId IN (?, ?) OR targetEntityId IN (?, ?) LIMIT 1
                """.trimIndent()
                val owner = db.prepare(edgeSql).use { rows ->
                    listOf(id, stableId, id, stableId).forEachIndexed { index, value -> rows.bindText(index + 1, value) }
                    if (rows.step()) rows.getText(0) to rows.getLong(1) else null
                }
                db.execSQL("DELETE FROM memory_entities WHERE id = ?", arrayOf(id))
                if (owner != null) {
                    db.execSQL(
                        """INSERT OR IGNORE INTO memory_entities
                            (id, canonicalName, displayName, kind, scope, mentionCount, updatedAt)
                            VALUES (?, ?, ?, 'concept', ?, 1, ?)""",
                        arrayOf<Any>(stableId, canonicalName, label, owner.first, owner.second),
                    )
                    db.execSQL("UPDATE memory_edges SET sourceEntityId = ? WHERE sourceEntityId = ?", arrayOf(stableId, id))
                    db.execSQL("UPDATE memory_edges SET targetEntityId = ? WHERE targetEntityId = ?", arrayOf(stableId, id))
                }
            }
            db.execSQL("RELEASE knowledge_graph_repair")
        } catch (failure: Throwable) {
            db.execSQL("ROLLBACK TO knowledge_graph_repair")
            db.execSQL("RELEASE knowledge_graph_repair")
            throw failure
        }
    }

    private fun SQLiteConnection.execSQL(sql: String, args: Array<out Any>) {
        prepare(sql).use { statement ->
            args.forEachIndexed { index, value ->
                when (value) {
                    is Long -> statement.bindLong(index + 1, value)
                    is String -> statement.bindText(index + 1, value)
                    else -> error("Invalid graph binding")
                }
            }
            statement.step()
        }
    }
}
