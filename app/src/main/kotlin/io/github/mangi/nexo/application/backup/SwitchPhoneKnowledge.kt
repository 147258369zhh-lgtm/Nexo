package io.github.mangi.nexo.application.backup

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.agent.memory.MemoryLexicalIndex
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.storage.DatabaseRegistry
import org.json.JSONArray
import org.json.JSONObject

/** Only user data travels. Chunks, lexical tokens and search text are derived locally. */
internal object SwitchPhoneKnowledge {
    val tables = listOf("kb_documents", "kb_tables", "kb_table_rows")

    private fun invalid(): Nothing = throw NexoBackupException("知识库文档、微表或行数据校验失败")

    private fun LogicalTableSnapshot.text(row: List<LogicalCell>, name: String): String =
        row.getOrNull(columns.indexOf(name))?.takeIf { it.type == Cursor.FIELD_TYPE_STRING }?.stringValue ?: invalid()

    fun validate(snapshots: List<LogicalTableSnapshot>) {
        if (snapshots.map { it.table } != tables) invalid()
        val tableIds = hashSetOf<String>()
        snapshots.forEach { table ->
            val ids = hashSetOf<String>()
            if (table.database != DatabaseRegistry.CORE_DB_NAME || "id" !in table.columns ||
                table.columns.distinct().size != table.columns.size
            ) invalid()
            table.rows.forEach { row ->
                val id = table.text(row, "id")
                if (row.size != table.columns.size || id.isBlank() || !ids.add(id)) invalid()
                when (table.table) {
                    "kb_documents" -> if (table.text(row, "markdown_content").isBlank()) invalid()
                    "kb_tables" -> {
                        if (JSONArray(table.text(row, "columns_json")).length() == 0) invalid()
                        tableIds += id
                    }
                    "kb_table_rows" -> {
                        if (table.text(row, "table_id") !in tableIds) invalid()
                        JSONObject(table.text(row, "values_json"))
                    }
                }
            }
        }
    }

    /** Runs inside the same core transaction as the restore. No embedding service or network access. */
    fun rebuild(db: SupportSQLiteDatabase, snapshots: List<LogicalTableSnapshot>) {
        val byName = snapshots.associateBy { it.table }
        tables.forEach { name ->
            db.query("SELECT COUNT(*) FROM $name").use { cursor ->
                if (!cursor.moveToFirst() || cursor.getLong(0) != byName.getValue(name).rows.size.toLong()) invalid()
            }
        }
        db.execSQL("DELETE FROM kb_chunks")
        val docs = byName.getValue("kb_documents")
        val insert = "INSERT INTO kb_chunks (id, document_id, chunk_index, heading, content, tokens_text, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?)"
        db.compileStatement(insert).use { stmt ->
            docs.rows.forEach { row ->
                val id = docs.text(row, "id")
                val markdown = docs.text(row, "markdown_content")
                val title = docs.text(row, "title")
                val updatedAt = row.getOrNull(docs.columns.indexOf("updated_at"))?.longValue ?: invalid()
                val sections = KnowledgeBaseRepository.chunkMarkdown(markdown).ifEmpty {
                    listOf(title to markdown.take(560))
                }
                sections.forEachIndexed { index, (heading, body) ->
                    stmt.bindString(1, "${id}_c$index")
                    stmt.bindString(2, id)
                    stmt.bindLong(3, index.toLong())
                    stmt.bindString(4, heading.take(120))
                    stmt.bindString(5, body)
                    stmt.bindString(6, MemoryLexicalIndex.query("$title $heading $body").joinToString(" "))
                    stmt.bindLong(7, updatedAt)
                    stmt.executeInsert()
                }
                db.execSQL("UPDATE kb_documents SET char_count=?, chunk_count=? WHERE id=?",
                    arrayOf<Any>(markdown.length, sections.size, id))
                db.query("SELECT markdown_content FROM kb_documents WHERE id=?", arrayOf(id)).use { cursor ->
                    if (!cursor.moveToFirst() || cursor.getString(0) != markdown) invalid()
                }
            }
        }
        val rows = byName.getValue("kb_table_rows")
        db.compileStatement("UPDATE kb_table_rows SET search_text=? WHERE id=? AND table_id=? AND values_json=?").use { stmt ->
            rows.rows.forEach { row ->
                val raw = rows.text(row, "values_json")
                val values = JSONObject(raw)
                stmt.bindString(1, values.keys().asSequence().joinToString(" ") { "$it ${values.optString(it)}" }.lowercase())
                stmt.bindString(2, rows.text(row, "id"))
                stmt.bindString(3, rows.text(row, "table_id"))
                stmt.bindString(4, raw)
                if (stmt.executeUpdateDelete() != 1) invalid()
            }
        }
    }
}
