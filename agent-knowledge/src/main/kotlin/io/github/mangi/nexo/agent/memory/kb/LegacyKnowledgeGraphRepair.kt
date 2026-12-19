package io.github.mangi.nexo.agent.memory.kb

import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.fork.learning.LearningPolicy

/** Earlier imports wrote document titles into the unique memory-entity namespace. */
object LegacyKnowledgeGraphRepair {
    fun run(db: SupportSQLiteDatabase) {
        val hasLegacyNodes = db.query("SELECT 1 FROM memory_entities WHERE id GLOB 'kb:*' LIMIT 1")
            .use { it.moveToFirst() }
        if (!hasLegacyNodes) return

        db.beginTransaction()
        try {
            val sql = """
                SELECT id, canonicalName, displayName FROM memory_entities WHERE id GLOB 'kb:*'
                UNION ALL
                SELECT 'kb:' || d.id, lower(d.title), d.title FROM kb_documents d
                WHERE NOT EXISTS (SELECT 1 FROM memory_entities n WHERE n.id = 'kb:' || d.id)
                  AND (EXISTS (SELECT 1 FROM memory_edges e WHERE e.sourceEntityId = 'kb:' || d.id)
                    OR EXISTS (SELECT 1 FROM memory_edges e WHERE e.targetEntityId = 'kb:' || d.id))
            """.trimIndent()
            val nodes = db.query(sql).use { rows ->
                buildList { while (rows.moveToNext()) add(Triple(rows.getString(0), rows.getString(1), rows.getString(2))) }
            }
            for ((id, canonicalName, label) in nodes) {
                val stableId = "ent:" + LearningPolicy.evidenceHash(canonicalName).take(24)
                val edgeSql = """
                    SELECT scope, createdAt FROM memory_edges
                    WHERE sourceEntityId IN (?, ?) OR targetEntityId IN (?, ?) LIMIT 1
                """.trimIndent()
                val owner = db.query(edgeSql, arrayOf(id, stableId, id, stableId)).use { rows ->
                    if (rows.moveToFirst()) rows.getString(0) to rows.getLong(1) else null
                }
                db.execSQL("DELETE FROM memory_entities WHERE id = ?", arrayOf(id))
                if (owner != null) {
                    db.execSQL(
                        """INSERT OR IGNORE INTO memory_entities
                            (id, canonicalName, displayName, kind, scope, mentionCount, updatedAt)
                            VALUES (?, ?, ?, 'concept', ?, 1, ?)""",
                        arrayOf(stableId, canonicalName, label, owner.first, owner.second),
                    )
                    db.execSQL("UPDATE memory_edges SET sourceEntityId = ? WHERE sourceEntityId = ?", arrayOf(stableId, id))
                    db.execSQL("UPDATE memory_edges SET targetEntityId = ? WHERE targetEntityId = ?", arrayOf(stableId, id))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
