package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoRunDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RecoveredRunInputSchemeMigrationTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun runV1OutboxPersistsNexoWorkflowReferenceAcrossReopen() {
        NexoRunDatabase.get(context).openHelper.let { store ->
            store.writableDatabase.execSQL(
                "INSERT INTO input_outbox (request_id, original_run_id, run_id, answer_digest, payload_ref, state, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>("request", "original", "run", "digest", "nexo-workflow://scope/input/hash", "claimed", 10),
            )
        }
        DatabaseRegistry.closeAllForTests(context)

        NexoRunDatabase.get(context).openHelper.let { store ->
            store.readableDatabase.query("SELECT payload_ref, state FROM input_outbox WHERE request_id='request'").use { row ->
                assertTrue(row.moveToFirst())
                assertEquals("nexo-workflow://scope/input/hash", row.getString(0))
                assertEquals("claimed", row.getString(1))
            }
            assertEquals(DatabaseRegistry.RUN_DB_VERSION, store.readableDatabase.version)
        }
    }

    @Test
    fun oldSchemeGetsAnExplicitUnsupportedFormatDiagnostic() {
        val store = WorkflowRevisionStore(context)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            store.readCommitted("plan", "nexus-workflow://" + "a".repeat(64) + "/plan/" + "b".repeat(64))
        }
        assertEquals("WORKFLOW_REVISION_UNSUPPORTED_LEGACY_FORMAT", failure.message)
    }
}
