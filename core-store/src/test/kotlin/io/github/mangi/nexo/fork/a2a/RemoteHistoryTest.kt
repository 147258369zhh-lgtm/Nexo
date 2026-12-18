package io.github.mangi.nexo.fork.a2a

import android.app.Application
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@Database(
    entities = [
        A2AAgentEntity::class,
        A2ATaskEntity::class,
        A2AEventEntity::class,
        A2AArtifactEntity::class,
        A2AInboundTaskEntity::class,
        A2AInboundContinuationEntity::class,
        A2AInboundArtifactEntity::class,
        A2AInboundApprovalEntity::class,
    ],
    version = 5,
    exportSchema = false,
)
abstract class RemoteHistoryTestDatabase : RoomDatabase() {
    abstract fun dao(): A2ADao

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RemoteHistoryTest {
    private fun open() = Room.databaseBuilder(
        RuntimeEnvironment.getApplication(), RemoteHistoryTestDatabase::class.java, "history-test.db",
    ).allowMainThreadQueries().build()

    private suspend fun withDatabase(block: suspend (RemoteHistoryTestDatabase) -> Unit) {
        val database = open()
        try {
            block(database)
        } finally {
            database.close()
        }
    }

    private suspend fun A2ADao.seed(peer: String) {
        upsertAgent(A2AAgentEntity(
            peer, peer, "https://$peer.invalid/card", "https://$peer.invalid", null,
            "1.0", null, "test", "{}", true, 1, 1,
        ))
        upsertTask(A2ATaskEntity(
            "local-$peer", peer, "shared", null, "WORKING", null, false, null, null, null, 1, 1,
        ))
    }

    @Test fun sameRemoteIdAndEventKeysRemainIndependentAcrossReopen() = runBlocking {
        withDatabase { db ->
            val dao = db.dao()
            for (peer in listOf("a", "b")) {
                dao.seed(peer)
                val event = A2AEventEntity(0, "local-$peer", "event", "status", peer, 1)
                assertTrue(dao.insertEvent(event) > 0)
                assertEquals(-1L, dao.insertEvent(event))
                val current = requireNotNull(dao.agent(peer))
                assertTrue(dao.saveAgentIfCurrent(current, current.copy(displayName = "edited")))
                assertFalse(dao.saveAgentIfCurrent(current, current))
            }
        }
        withDatabase { db ->
            for (peer in listOf("a", "b")) {
                val task = requireNotNull(db.dao().taskByRemoteId(peer, "shared"))
                assertEquals("local-$peer", task.localId)
                assertEquals(peer, db.dao().observeEvents(task.localId).first().single().payloadJson)
            }
        }
    }

    @Test fun lateCancelFailureDoesNotReplaceTerminalReceipt() = runBlocking {
        withDatabase { db ->
            val dao = db.dao()
            dao.seed("a")
            assertEquals(1, dao.markCancelRequested("local-a", 2))
            dao.updateTaskState("local-a", "COMPLETED", "done", null, null, 3)
            val completed = dao.task("local-a")
            dao.markCancelUnconfirmed("local-a", "CANCEL_UNCONFIRMED", "late", 4)
            assertEquals(completed, dao.task("local-a"))
        }
    }

    @Test fun pendingCancellationStillRecordsFailure() = runBlocking {
        withDatabase { db ->
            val dao = db.dao()
            dao.seed("a")
            assertEquals(1, dao.markCancelRequested("local-a", 2))
            dao.markCancelUnconfirmed("local-a", "CANCEL_UNCONFIRMED", "timeout", 3)
            val task = requireNotNull(dao.task("local-a"))
            assertTrue(task.cancelUnconfirmed)
            assertEquals("timeout", task.errorMessage)
        }
    }
}
