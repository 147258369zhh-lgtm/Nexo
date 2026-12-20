package io.github.mangi.nexo.agent.memory.kb

import androidx.room.RoomRawQuery
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/** The integer mapping survives VACUUM and a replacement of the original text primary key. */
object KnowledgeFullText {
    private const val TABLE = "kb_knowledge_fts"

    fun install(connection: SQLiteConnection) = with(connection) {
        execSQL("CREATE TABLE kb_fts_keys(id INTEGER PRIMARY KEY, chunkId TEXT NOT NULL UNIQUE)")
        execSQL("CREATE VIRTUAL TABLE $TABLE USING fts5(title, tags, heading, content, tokenize='trigram')")
        execSQL("INSERT INTO kb_fts_keys(chunkId) SELECT id FROM kb_chunks")
        val populate = """
            INSERT INTO $TABLE(rowid,title,tags,heading,content)
            SELECT k.id,d.title,d.tags,c.heading,c.content FROM kb_chunks c
            JOIN kb_documents d ON d.id=c.document_id JOIN kb_fts_keys k ON k.chunkId=c.id
        """.trimIndent()
        execSQL(populate)
        val remove = """
            DELETE FROM $TABLE WHERE rowid=(SELECT id FROM kb_fts_keys WHERE chunkId=OLD.id);
            DELETE FROM kb_fts_keys WHERE chunkId=OLD.id;
        """.trimIndent()
        val insert = """
            DELETE FROM $TABLE WHERE rowid=(SELECT id FROM kb_fts_keys WHERE chunkId=NEW.id);
            DELETE FROM kb_fts_keys WHERE chunkId=NEW.id;
            INSERT INTO kb_fts_keys(chunkId) VALUES(NEW.id);
            $populate WHERE c.id=NEW.id;
        """.trimIndent()
        execSQL("CREATE TRIGGER kb_fts_chunk_insert AFTER INSERT ON kb_chunks BEGIN $insert END")
        execSQL("CREATE TRIGGER kb_fts_chunk_delete AFTER DELETE ON kb_chunks BEGIN $remove END")
        execSQL("""
            CREATE TRIGGER kb_fts_chunk_update AFTER UPDATE OF id,document_id,heading,content ON kb_chunks
            BEGIN $remove $insert END
        """.trimIndent())
        execSQL("""
            CREATE TRIGGER kb_fts_document_update AFTER UPDATE OF title,tags ON kb_documents BEGIN
                DELETE FROM $TABLE WHERE rowid IN (
                    SELECT k.id FROM kb_fts_keys k JOIN kb_chunks c ON c.id=k.chunkId WHERE c.document_id=NEW.id
                );
                $populate WHERE c.document_id=NEW.id;
            END
        """.trimIndent())
    }

    internal suspend fun search(dao: KnowledgeBaseDao, query: String): List<KbChunkEntity> {
        val words = Regex("""[\p{L}\p{N}]+""").findAll(query.take(500)).map { it.value.take(80) }
            .distinct().take(32).toList()
        val match = words.filter { it.length >= 3 }.flatMap { word ->
            if (word.length > 3 && word.first().code > 127) listOf(word) + word.windowed(3) else listOf(word)
        }.distinct().take(48).joinToString(" OR ") { "\"$it\"" }
        if (match.isEmpty()) {
            // SQLite's trigram tokenizer has no postings for shorter terms.
            val short = query.trim().take(80)
            return dao.rankedChunks(RoomRawQuery("""
                SELECT c.* FROM kb_chunks c JOIN kb_documents d ON d.id=c.document_id
                WHERE instr(lower(c.content),lower(?1)) OR instr(lower(c.heading),lower(?1))
                    OR instr(lower(d.title),lower(?1)) OR instr(lower(d.tags),lower(?1))
                ORDER BY c.updated_at DESC,c.id LIMIT 120
            """.trimIndent()) { it.bindText(1, short) })
        }
        return dao.rankedChunks(RoomRawQuery("""
            SELECT c.* FROM $TABLE JOIN kb_fts_keys k ON k.id=$TABLE.rowid
            JOIN kb_chunks c ON c.id=k.chunkId WHERE $TABLE MATCH ?
            ORDER BY bm25($TABLE,3.0,3.0,2.0,1.0), c.updated_at DESC,c.id LIMIT 120
        """.trimIndent()) { it.bindText(1, match) })
    }
}
