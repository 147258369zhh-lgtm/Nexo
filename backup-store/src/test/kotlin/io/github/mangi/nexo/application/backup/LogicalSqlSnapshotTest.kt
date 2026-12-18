package io.github.mangi.nexo.application.backup

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import io.github.mangi.nexo.data.repository.NexoBackupException
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LogicalSqlSnapshotTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun rollbackJournalMiniAppDbWithViewsTriggerColumnAndSqliteSequenceDumpsAndRestoresCleanly() {
        val sourceRoot = tempFolder.newFolder("src-plugin2-data")
        val appDir = File(sourceRoot, "com.nexo.triggers").apply { mkdirs() }
        val dbFile = File(appDir, "miniapp.db")

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.rawQuery("PRAGMA journal_mode = DELETE", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("delete", cursor.getString(0).lowercase())
            }
            db.version = 3
            db.execSQL(
                """
                CREATE TABLE reminders (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    trigger_at INTEGER NOT NULL,
                    trigger TEXT,
                    virtual INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX idx_reminders_trigger_at ON reminders (trigger_at)")
            db.execSQL(
                "CREATE VIEW active_reminders AS " +
                    "SELECT id, title, trigger_at, trigger FROM reminders WHERE virtual = 0",
            )
            db.execSQL(
                "INSERT INTO reminders (title, trigger_at, trigger, virtual) " +
                    "VALUES ('first', 1000, 'daily', 0)",
            )
            db.execSQL(
                "INSERT INTO reminders (title, trigger_at, trigger, virtual) " +
                    "VALUES ('second', 2000, 'weekly', 0)",
            )
            db.execSQL(
                "INSERT INTO reminders (title, trigger_at, trigger, virtual) " +
                    "VALUES ('deleted-third', 3000, 'once', 1)",
            )
            // Delete the highest row so sqlite_sequence(3) > MAX(id)(2)
            db.execSQL("DELETE FROM reminders WHERE id = 3")
        }

        val dumped = LogicalSqlSnapshot.dumpMiniAppDatabases(sourceRoot)
        assertEquals(1, dumped.size)
        val logical = dumped.single()
        assertEquals("com.nexo.triggers", logical.safePluginDir)
        assertEquals(3, logical.userVersion)
        assertEquals(3L, logical.sqliteSequence["reminders"])
        assertTrue(
            "DDL must include CREATE VIEW: ${logical.ddlStatements}",
            logical.ddlStatements.any { it.uppercase().startsWith("CREATE VIEW") },
        )

        val restoreRoot = tempFolder.newFolder("dst-plugin2-data")
        LogicalSqlSnapshot.restoreMiniAppDatabases(restoreRoot, dumped)

        val restoredFile = File(restoreRoot, "com.nexo.triggers/miniapp.db")
        assertTrue(restoredFile.isFile)
        SQLiteDatabase.openOrCreateDatabase(restoredFile, null).use { restored ->
            assertEquals(3, restored.version)
            val viewRows = mutableListOf<Triple<Long, String, Long>>()
            restored.rawQuery(
                "SELECT id, title, trigger_at FROM active_reminders ORDER BY id ASC",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    viewRows += Triple(cursor.getLong(0), cursor.getString(1), cursor.getLong(2))
                }
            }
            assertEquals(
                listOf(Triple(1L, "first", 1000L), Triple(2L, "second", 2000L)),
                viewRows,
            )

            // Verify AUTOINCREMENT continues from restored sqlite_sequence (4, not 3)
            restored.execSQL(
                "INSERT INTO reminders (title, trigger_at, trigger, virtual) " +
                    "VALUES ('fourth', 4000, 'manual', 0)",
            )
            val insertedId = restored.rawQuery(
                "SELECT id FROM reminders WHERE title = 'fourth'",
                null,
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getLong(0)
            }
            assertEquals(4L, insertedId)
        }
    }

    @Test
    fun walModeMiniAppDbDumpsAndRestoresCleanly() {
        val sourceRoot = tempFolder.newFolder("src-wal-data")
        val appDir = File(sourceRoot, "com.nexo.walapp").apply { mkdirs() }
        val dbFile = File(appDir, "miniapp.db")

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.rawQuery("PRAGMA journal_mode = WAL", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("wal", cursor.getString(0).lowercase())
            }
            db.execSQL("CREATE TABLE items (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, trigger_at INTEGER)")
            db.execSQL("CREATE VIEW item_names AS SELECT name FROM items")
            db.execSQL("INSERT INTO items (name, trigger_at) VALUES ('wal-item', 9999)")

            // Dump while DB is open in WAL mode (cross-connection read snapshot)
            val dumped = LogicalSqlSnapshot.dumpMiniAppDatabases(sourceRoot)
            assertEquals(1, dumped.size)
            val restoreRoot = tempFolder.newFolder("dst-wal-data")
            LogicalSqlSnapshot.restoreMiniAppDatabases(restoreRoot, dumped)

            SQLiteDatabase.openOrCreateDatabase(File(restoreRoot, "com.nexo.walapp/miniapp.db"), null).use { restored ->
                val name = restored.rawQuery("SELECT name FROM item_names", null).use { c ->
                    assertTrue(c.moveToFirst())
                    c.getString(0)
                }
                assertEquals("wal-item", name)
            }
        }
    }

    @Test
    fun validateMiniAppDdlAllowsLegitimateColumnsAndBlocksUnsafeDdl() {
        val safeStatements = listOf(
            "CREATE TABLE tasks (id INTEGER PRIMARY KEY AUTOINCREMENT, trigger_at INTEGER, trigger TEXT, virtual INTEGER, pragma TEXT, attach_ref TEXT)",
            "CREATE VIEW active_tasks AS SELECT id, trigger_at, \"virtual\" FROM tasks WHERE tag = 'trigger;virtual'",
            "CREATE INDEX idx_tasks_trigger_at ON tasks (trigger_at)",
            "CREATE UNIQUE INDEX idx_tasks_unique ON tasks (id)",
        )
        safeStatements.forEach { sql ->
            LogicalSqlSnapshot.validateMiniAppDdl(sql)
        }

        val unsafeStatements = listOf(
            "CREATE TRIGGER evil AFTER INSERT ON tasks BEGIN DELETE FROM tasks; END",
            "CREATE VIRTUAL TABLE evil USING fts5(content)",
            "ATTACH DATABASE '/tmp/host.db' AS host",
            "DETACH DATABASE host",
            "PRAGMA writable_schema = ON",
            "CREATE TABLE t (x INT); DROP TABLE tasks",
            "CREATE VIEW evil AS SELECT load_extension('/tmp/evil.so')",
            "CREATE TABLE t (x INT CHECK (load_extension('/tmp/evil.so') IS NULL))",
            "CREATE /* hidden */ VIRTUAL TABLE evil USING fts5(x)",
            "CREATE TEMP VIEW tmp_v AS SELECT 1",
        )
        unsafeStatements.forEach { sql ->
            val failure = runCatching { LogicalSqlSnapshot.validateMiniAppDdl(sql) }.exceptionOrNull()
            assertTrue("Expected unsafe DDL to be rejected: $sql", failure is NexoBackupException)
        }
    }
}
