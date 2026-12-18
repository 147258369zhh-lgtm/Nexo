package io.github.mangi.nexo.fork.tasks

import android.app.Application
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@Database(
    entities = [
        AgentTaskDefinitionEntity::class, AgentTaskScheduleEntity::class,
        AgentTaskRunEntity::class, AgentTaskLeaseEntity::class,
        AgentTaskAttentionEntity::class, AgentTaskEventEntity::class,
        AutomationTriggerEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class AutomationTestDatabase : RoomDatabase() {
    abstract fun tasks(): AgentTaskDao
    abstract fun triggers(): AutomationTriggerDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AutomationPersistenceTest {
    private fun open() = Room.databaseBuilder(
        RuntimeEnvironment.getApplication(), AutomationTestDatabase::class.java, "automation-test.db",
    ).build()

    private suspend fun withDatabase(block: suspend (AutomationTestDatabase) -> Unit) {
        val db = open()
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private fun AutomationTestDatabase.repository() =
        AutomationRepository(this, tasks(), triggers(), {}, { _, _, _ -> error("Unexpected output read") })

    private suspend fun AgentTaskDao.tick(time: Long) =
        materializeDueSchedules(time, runIdFactory = { "run" }, attentionIdFactory = { "attention" })

    @Test
    fun duplicateWakeupReopenLeaseExpiryAndStaleCompletion() = runBlocking {
        val due = System.currentTimeMillis() + 60_000
        withDatabase { db ->
            val repo = db.repository()
            val dao = db.tasks()
            repeat(2) { assertTrue(repo.createNotebookReminder("reminder", "review", due, "UTC")) }
            assertEquals(1, dao.schedulesNow().size)
            assertEquals(0, dao.tick(due - 1).queuedRuns)
            assertEquals(1, List(2) { async { dao.tick(due).queuedRuns } }.awaitAll().sum())
            assertEquals("run", dao.claimNextQueued("old", due, due + 10)?.runId)
            assertNull(dao.claimNextQueued("other", due, due + 10))
        }
        withDatabase { db ->
            val dao = db.tasks()
            assertEquals(1, dao.recoverExpiredLeases(due + 11).requeuedLeasedRuns)
            assertEquals("run", dao.claimNextQueued("new", due + 12, due + 100)?.runId)
            assertFalse(dao.markRunning("run", "old", "stale", due + 13, due + 100))
            assertTrue(dao.markRunning("run", "new", "current", due + 14, due + 100))
            assertFalse(dao.complete("run", "old", "wrong", due + 15))
            assertTrue(dao.complete("run", "new", "result", due + 16))
            assertEquals(AgentTaskState.SUCCEEDED, dao.run("run")?.state)
            assertEquals("result", dao.run("run")?.resultRef)
            assertNull(dao.lease("run"))
            assertEquals(0, dao.tick(due + 60_000).queuedRuns)
        }
    }

    @Test
    fun cancelledRunRemainsTerminalAfterReopen() = runBlocking {
        val due = System.currentTimeMillis() + 60_000
        withDatabase { db ->
            val repo = db.repository()
            assertTrue(repo.createNotebookReminder("reminder", "review", due, "UTC"))
            repo.setEnabled("reminder", false)
            assertTrue(db.tasks().schedulesNow().single().paused)
            repo.setEnabled("reminder", true)
            assertEquals(1, db.tasks().tick(due).queuedRuns)
            assertTrue(db.tasks().cancel("run", due + 1))
        }
        withDatabase { db ->
            assertNull(db.tasks().claimNextQueued("worker", due + 2, due + 100))
            assertEquals(AgentTaskState.CANCELED, db.tasks().run("run")?.state)
            assertEquals(0, db.tasks().tick(due + 60_000).queuedRuns)
        }
    }
}
