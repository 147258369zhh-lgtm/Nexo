package io.github.mangi.nexo.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/** FTS5 is not a Room entity. The migration and fresh-create path share the same DDL.
 * A stable integer key survives VACUUM on the text-primary-key source table. */
internal object CoreMemoryFullText {
    fun install(connection: SQLiteConnection) = with(connection) {
        execSQL("CREATE TABLE memory_fts_keys (id INTEGER PRIMARY KEY, entryId TEXT NOT NULL UNIQUE)")
        execSQL("CREATE VIRTUAL TABLE memory_fts USING fts5(topic, content, tokenize='trigram')")
        execSQL("INSERT INTO memory_fts_keys(entryId) SELECT id FROM memory_entries WHERE status <> 'forgotten'")
        execSQL("""
            INSERT INTO memory_fts(rowid,topic,content)
            SELECT k.id,m.topic,m.content FROM memory_entries m JOIN memory_fts_keys k ON k.entryId=m.id
        """.trimIndent())
        val remove = """
            DELETE FROM memory_fts WHERE rowid=(SELECT id FROM memory_fts_keys WHERE entryId=OLD.id);
            DELETE FROM memory_fts_keys WHERE entryId=OLD.id;
        """.trimIndent()
        val add = """
            INSERT OR IGNORE INTO memory_fts_keys(entryId) SELECT NEW.id WHERE NEW.status <> 'forgotten';
            DELETE FROM memory_fts WHERE rowid=(SELECT id FROM memory_fts_keys WHERE entryId=NEW.id);
            INSERT INTO memory_fts(rowid, topic, content)
                SELECT id,NEW.topic,NEW.content FROM memory_fts_keys WHERE entryId=NEW.id AND NEW.status <> 'forgotten';
        """.trimIndent()
        execSQL("CREATE TRIGGER memory_fts_insert AFTER INSERT ON memory_entries BEGIN $add END")
        execSQL("CREATE TRIGGER memory_fts_delete AFTER DELETE ON memory_entries BEGIN $remove END")
        execSQL("""
            CREATE TRIGGER memory_fts_update AFTER UPDATE OF id,topic,content,status ON memory_entries
            WHEN OLD.id <> NEW.id OR OLD.topic <> NEW.topic OR OLD.content <> NEW.content OR OLD.status <> NEW.status
            BEGIN $remove $add END
        """.trimIndent())
    }
}
