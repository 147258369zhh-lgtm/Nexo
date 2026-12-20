package io.github.mangi.nexo.storage

import androidx.room.support.getSupportWrapper
import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class NotebookMigrationTest {
    private lateinit var context: Context
    private lateinit var exportRoot: File
    private lateinit var legacyRoot: File

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        exportRoot = File(context.filesDir, "workspace/notebook-export")
        legacyRoot = File(context.filesDir, "independent-notepad")
        exportRoot.deleteRecursively()
        legacyRoot.deleteRecursively()
        File(context.filesDir, "workflow-state/session.json").delete()
    }

    @After fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
        exportRoot.deleteRecursively()
        legacyRoot.deleteRecursively()
        File(context.filesDir, "workflow-state/session.json").delete()
    }

    private val tables = setOf("notes", "folders", "versions", "notebook_metadata")
    private val snapshot = JSONObject().put("title", "旧标题").put("text", "历史版本").toString()

    private fun createV6() {
        val schemaFile = File("schemas/io.github.mangi.nexo.storage.NexoCoreDatabase/6.json")
        val schema = JSONObject(schemaFile.readText()).getJSONObject("database")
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
            db.execSQL("INSERT INTO folders VALUES ('folder-1', '工作', 1)")
            for (i in 1..6) {
                db.execSQL(
                    "INSERT INTO notes VALUES (?, ?, ?, 'preview', 1, 2, 'folder-1', 0, NULL, 3, ?, 1, " +
                        "NULL, '草稿', 'source', '{}', '[]', ?)",
                    arrayOf<Any?>("note-$i", "标题$i", "正文$i [文件](notepad:one.txt)", "[\"one.txt\"]", i % 2),
                )
            }
            db.execSQL("INSERT INTO versions VALUES ('version-1','note-1',1,'edit',?)", arrayOf(snapshot))
            db.execSQL("INSERT INTO notebook_metadata VALUES ('key','value'), ('second','第二项')")
            db.version = 6
        }
        legacyRoot.mkdirs()
        File(legacyRoot, "one.txt").writeText("附件")
    }

    @Test fun migratesRealSchemaAndPreservesEveryRecordAndAttachment() {
        createV6()
        val db = NexoCoreDatabase.get(context).getSupportWrapper()
        assertEquals(8, db.version)
        tables.forEach { table ->
            db.query("SELECT 1 FROM sqlite_master WHERE tbl_name='$table'").use { assertFalse(it.moveToFirst()) }
        }
        val directory = exportRoot.listFiles()!!.single()
        val records = JSONObject(File(directory, "records.json").readText())
        assertEquals(6, records.getJSONArray("notes").length())
        assertEquals("草稿", records.getJSONArray("notes").getJSONObject(0).getString("draft"))
        assertEquals(snapshot, records.getJSONArray("versions").getJSONObject(0).getString("snapshot"))
        assertEquals(2, records.getJSONArray("notebook_metadata").length())
        assertEquals("第二项", records.getJSONArray("notebook_metadata").getJSONObject(1).getString("value"))
        assertEquals("附件", File(directory, "legacy-files/one.txt").readText())
        val index = JSONObject(File(directory, "index.json").readText()).getJSONArray("notes")
        assertEquals(7, index.length())
        for (i in 1..6) {
            val item = index.getJSONObject(i - 1)
            assertEquals(i % 2 == 1, item.getBoolean("onDeviceOnly"))
            assertEquals("note-$i", item.getString("id"))
            val file = File(directory, item.getString("path"))
            assertTrue(file.parentFile!!.name.startsWith("工作-"))
            assertEquals("# 标题$i\n\n正文$i [文件](../../legacy-files/one.txt)\n", file.readText())
        }
        assertEquals("# 旧标题\n\n历史版本\n", File(directory, index.getJSONObject(6).getString("path")).readText())
        NexoCoreDatabase.closeForTests()
        assertEquals(8, NexoCoreDatabase.get(context).getSupportWrapper().version)
        assertEquals(directory, exportRoot.listFiles()!!.single())
    }

    @Test fun exportFailureKeepsV6AndRetryDoesNotDuplicateSnapshot() {
        createV6()
        exportRoot.parentFile!!.mkdirs()
        exportRoot.writeText("blocked")
        val failure = try {
            NexoCoreDatabase.get(context).getSupportWrapper().version
            null
        } catch (e: Exception) { e }
        assertTrue(generateSequence(failure as Throwable?) { it.cause }.any { it.message?.contains("notebook export") == true })
        NexoCoreDatabase.closeForTests()
        context.openOrCreateDatabase(DatabaseRegistry.CORE_DB_NAME, 0, null).use { db ->
            assertEquals(6, db.version)
            db.rawQuery("SELECT count(*) FROM notes", null).use { assertTrue(it.moveToFirst()); assertEquals(6, it.getInt(0)) }
        }
        check(exportRoot.delete())
        createInterruptedMigration()
        val before = exportRoot.listFiles()!!.single()
        assertEquals(8, NexoCoreDatabase.get(context).getSupportWrapper().version)
        assertEquals(before, exportRoot.listFiles()!!.single())
    }

    private fun createInterruptedMigration() {
        val configuration = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(DatabaseRegistry.CORE_DB_NAME)
            .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(6) {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = error("Expected v6 database")
                override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    error("Expected v6 database")
            }).build()
        androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(configuration).use { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                NexoCoreDatabase.MIGRATION_6_7(context).migrate(db)
            } finally {
                db.endTransaction() // Simulate a process dying after publishing but before Room commits.
            }
        }
    }

    @Test fun newCoreAlsoExportsOldStandaloneDatabaseAndSessionNotes() {
        check(legacyRoot.mkdirs())
        val old = File(legacyRoot, "notebook.db")
        SQLiteDatabase.openOrCreateDatabase(old, null).use {
            it.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY, text TEXT)")
            it.execSQL("INSERT INTO notes VALUES ('old', '旧库原文')")
        }
        val original = old.readBytes()
        File(legacyRoot, "entries.json").writeText("""{"version":1,"entries":[{"id":"legacy","text":"旧文件原文"}]}""")
        val session = File(context.filesDir, "workflow-state/session.json")
        session.parentFile!!.mkdirs()
        session.writeText("""{"scope_id":"s1","notepad":{"content":"会话原文"}}""")
        assertEquals(8, NexoCoreDatabase.get(context).getSupportWrapper().version)
        val directory = exportRoot.listFiles()!!.single()
        val bodies = directory.walkTopDown().filter { it.extension == "md" }.map { it.readText() }.toList()
        assertEquals(3, bodies.size)
        listOf("旧库原文", "旧文件原文", "会话原文").forEach { part -> assertTrue(bodies.any { it.contains(part) }) }
        assertTrue(original.contentEquals(old.readBytes()))
        NotebookExport.exportLegacyIfPresent(context)
        assertEquals(directory, exportRoot.listFiles()!!.single())
    }
}
