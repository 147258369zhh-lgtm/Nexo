package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ApprovalInputSettlementTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test fun approvalOnlySettlesTheMatchingRunningInputOnce() {
        val ledger = NexoExecutionStore.get(context)
        val db = ledger.writableDatabase
        for ((run, state) in listOf("reject" to "running", "accept" to "running", "pending" to "claimed", "other" to "running")) {
            db.execSQL(
                "INSERT INTO input_outbox (request_id, original_run_id, run_id, answer_digest, payload_ref, state, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(run, "original", run, "digest", "nexo-workflow://scope/input/hash", state, 10),
            )
        }
        RecoveredRunInputStore.finish(db, "reject", false)
        RecoveredRunInputStore.finish(db, "reject", true)
        RecoveredRunInputStore.finish(db, "accept", true)
        RecoveredRunInputStore.finish(db, "pending", false)
        fun state(run: String) = ledger.readableDatabase.query(
            "SELECT state FROM input_outbox WHERE run_id=?", arrayOf(run),
        ).use { row ->
            assertTrue(row.moveToFirst())
            row.getString(0)
        }
        assertEquals("interrupted", state("reject"))
        assertEquals("completed", state("accept"))
        assertEquals("claimed", state("pending"))
        assertEquals("running", state("other"))
    }
}
