package io.github.mangi.nexo.storage

import android.app.Application
import android.content.Context
import androidx.room.support.getSupportWrapper
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CoreSearchMigrationTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    private fun createV7() {
        val schema = JSONObject(File("schemas/io.github.mangi.nexo.storage.NexoCoreDatabase/7.json").readText())
            .getJSONObject("database")
        context.openOrCreateDatabase(DatabaseRegistry.CORE_DB_NAME, 0, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val name = entity.getString("tableName")
                fun execute(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", name))
                execute(entity.getString("createSql"))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) execute(indices.getJSONObject(j).getString("createSql"))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO migrated_preferences VALUES ('085', '保留', 'string', '旧设置')")
            db.execSQL("INSERT INTO kb_tables VALUES ('t1', '旧微表', '描述', '[\"列\"]', 1, 2)")
            db.execSQL("INSERT INTO kb_table_rows VALUES ('r1', 't1', '[\"原值\"]', '原值', 1, 2)")
            db.execSQL("""INSERT INTO memory_entries VALUES
                ('m1','global','semantic','苹果计划','苹果计划 苹果计划 苹果计划','e','s','f1','active',1,1,1,NULL,'[]','[]','t','d',1,1,0,1,1,NULL,'ref'),
                ('m2','global','semantic','其他','苹果计划','e','s','f2','active',1,1,1,NULL,'[]','[]','t','d',1,1,0,1,1,NULL,'ref')""")
            db.execSQL("""INSERT INTO kb_documents VALUES
                ('d1','旧文档','text','uri','text/plain','plain','旧标签','旧正文',3,2,1,1)""")
            db.execSQL("""INSERT INTO kb_chunks VALUES
                ('c1','d1',0,'旧章节','苹果计划 苹果计划 苹果计划','',NULL,1),
                ('c2','d1',1,'其他','苹果计划','',NULL,1)""")
            db.version = 7
        }
    }

    private fun query(db: SupportSQLiteDatabase, sql: String): List<String> =
        db.query(sql).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    private fun memoryHits(db: SupportSQLiteDatabase, term: String): List<String> = query(db,
        "SELECT k.entryId FROM memory_fts JOIN memory_fts_keys k ON k.id=memory_fts.rowid " +
            "WHERE memory_fts MATCH '$term' ORDER BY bm25(memory_fts), memory_fts.rowid")

    private fun knowledgeHits(db: SupportSQLiteDatabase, term: String): List<String> = query(db,
        "SELECT k.chunkId FROM kb_knowledge_fts JOIN kb_fts_keys k ON k.id=kb_knowledge_fts.rowid " +
            "WHERE kb_knowledge_fts MATCH '$term' ORDER BY bm25(kb_knowledge_fts), kb_knowledge_fts.rowid")

    @Test fun migratesV7AndKeepsSearchIndexesSynchronizedAcrossReopen() {
        createV7()
        var db = NexoCoreDatabase.get(context).getSupportWrapper()
        assertEquals(8, db.version)
        val version = query(db, "SELECT sqlite_version()").single().split('.').map { it.toInt() }
        assertTrue("SQLite must be at least 3.46.1: $version",
            version[0] > 3 || version[0] == 3 && (version[1] > 46 || version[1] == 46 && version[2] >= 1))
        assertEquals(listOf("旧设置"), query(db, "SELECT value FROM migrated_preferences WHERE namespace='085' AND `key`='保留'"))
        assertEquals(listOf("苹果计划 苹果计划 苹果计划"), query(db, "SELECT content FROM memory_entries WHERE id='m1'"))
        assertEquals(listOf("旧文档"), query(db, "SELECT title FROM kb_documents WHERE id='d1'"))
        assertEquals(listOf("旧微表"), query(db, "SELECT name FROM kb_tables WHERE id='t1'"))
        assertEquals(listOf("[\"原值\"]"), query(db, "SELECT values_json FROM kb_table_rows WHERE id='r1' AND table_id='t1'"))
        assertEquals(listOf("m1", "m2"), memoryHits(db, "苹果计划"))
        assertEquals(listOf("c1", "c2"), knowledgeHits(db, "苹果计划"))

        db.execSQL("""INSERT INTO memory_entries VALUES
            ('m3','global','semantic','新主题','新鲜香蕉','e','s','f3','active',1,1,1,NULL,'[]','[]','t','d',1,1,0,1,1,NULL,'ref')""")
        db.execSQL("INSERT INTO kb_chunks VALUES ('c3','d1',2,'新章节','新鲜香蕉','',NULL,1)")
        assertEquals(listOf("m3"), memoryHits(db, "新鲜香蕉"))
        assertEquals(listOf("c3"), knowledgeHits(db, "新鲜香蕉"))
        db.execSQL("UPDATE memory_entries SET content='成熟芒果' WHERE id='m3'")
        db.execSQL("UPDATE kb_chunks SET content='成熟芒果' WHERE id='c3'")
        assertTrue(memoryHits(db, "新鲜香蕉").isEmpty())
        assertTrue(knowledgeHits(db, "新鲜香蕉").isEmpty())
        assertEquals(listOf("m3"), memoryHits(db, "成熟芒果"))
        assertEquals(listOf("c3"), knowledgeHits(db, "成熟芒果"))
        db.execSQL("UPDATE kb_documents SET title='独特标题' WHERE id='d1'")
        assertEquals(setOf("c1", "c2", "c3"), knowledgeHits(db, "独特标题").toSet())
        db.execSQL("DELETE FROM memory_entries WHERE id='m3'")
        db.execSQL("DELETE FROM kb_chunks WHERE id='c3'")
        assertTrue(memoryHits(db, "成熟芒果").isEmpty())
        assertTrue(knowledgeHits(db, "成熟芒果").isEmpty())
        NexoCoreDatabase.closeForTests()
        db = NexoCoreDatabase.get(context).getSupportWrapper()
        assertEquals(listOf("m1", "m2"), memoryHits(db, "苹果计划"))
        assertEquals(listOf("c1", "c2"), knowledgeHits(db, "苹果计划"))
        assertTrue(memoryHits(db, "成熟芒果").isEmpty())
        assertTrue(knowledgeHits(db, "成熟芒果").isEmpty())
        assertEquals(listOf("旧设置"), query(db, "SELECT value FROM migrated_preferences WHERE namespace='085' AND `key`='保留'"))
        assertEquals(listOf("[\"原值\"]"), query(db, "SELECT values_json FROM kb_table_rows WHERE id='r1' AND table_id='t1'"))
    }
}
