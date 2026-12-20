package io.github.mangi.nexo.storage

import android.app.Application
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
class NexoRunWalTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun writerUsesWalNormalAndConcurrentAppendsSurviveReopen() = runBlocking(Dispatchers.IO) {
        val db = NexoRunDatabase.get(context).openHelper.writableDatabase
        fun checkWriter() {
            val writer = NexoRunDatabase.get(context).openHelper.writableDatabase
            writer.beginTransactionNonExclusive()
            try {
                fun pragma(name: String) = writer.query("PRAGMA $name").use {
                    check(it.moveToFirst())
                    it.getString(0)
                }
                assertEquals("wal", pragma("journal_mode"))
                assertEquals("1", pragma("synchronous"))
                assertEquals("5000", pragma("busy_timeout"))
                assertEquals("1000", pragma("wal_autocheckpoint"))
                assertEquals("1", pragma("foreign_keys"))
                writer.setTransactionSuccessful()
            } finally {
                writer.endTransaction()
            }
        }
        checkWriter()
        coroutineScope {
            repeat(8) { writer ->
                launch {
                    repeat(32) { index ->
                        db.execSQL(
                            "INSERT INTO execution_runs(run_id,request_json,admitted_request_json,state,created_at,updated_at) " +
                                "VALUES(?, '{}', '{}', 'RUNNING', 1, 1)",
                            arrayOf("$writer-$index"),
                        )
                    }
                }
            }
        }
        NexoRunDatabase.closeForTests()
        checkWriter()
        NexoRunDatabase.get(context).openHelper.readableDatabase.query(
            "SELECT COUNT(DISTINCT run_id) FROM execution_runs",
        ).use {
            check(it.moveToFirst())
            assertEquals(256, it.getInt(0))
        }
    }
}
