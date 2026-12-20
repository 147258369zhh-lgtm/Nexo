package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class CheckpointRetentionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: NexoExecutionStore
    private val now = 2_000_000_000L
    private val old = now - 15L * 24 * 60 * 60 * 1000

    @Before fun setup() {
        DatabaseRegistry.deleteAllForTests(context)
        store = NexoExecutionStore(context)
        store.writableDatabase
    }

    @After fun cleanup() = DatabaseRegistry.deleteAllForTests(context)

    private fun addRun(id: String, created: Long, state: String = "SUCCEEDED", body: String? = null) {
        val db = store.writableDatabase
        db.execSQL("INSERT INTO execution_runs(run_id,request_json,admitted_request_json,state,created_at,updated_at) VALUES(?,?,?,?,?,?)",
            arrayOf<Any?>(id, "{}", "{}", state, created, created))
        if (body != null) {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(body.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            db.execSQL("INSERT INTO execution_checkpoints VALUES(?,?,?,?,?)", arrayOf<Any?>(id, 0, hash, created, body.length))
            db.execSQL("INSERT INTO execution_checkpoint_chunks VALUES(?,?,?)", arrayOf<Any?>(id, 0, body))
        }
    }

    private fun snapshot(id: String) = JSONObject().put("format", "nexo-runtime-checkpoint").put("schema_version", 1)
        .put("run_id", id).put("input", org.json.JSONArray())
        .put("transcript", org.json.JSONArray().put(JSONObject().put("role", "assistant")
            .put("content", "Saved output/report.pdf and https://example.org/result")
            .put("_nexo_image_refs", org.json.JSONArray().put("data:image/png;base64," + "A".repeat(100_000)).put("asset://kept"))
            .put("_nexo_context_summary", true)))
        .put("context", JSONObject.NULL).toString()

    private fun newerRuns() = (1..100).forEach { addRun("new-$it", now - it) }

    @Test fun archiveKeepsReferencesAndSummaryButIsNotResumable() {
        addRun("old", old, body = snapshot("old"))
        store.writableDatabase.execSQL("INSERT INTO execution_items(run_id,item_id,kind,started_at,payload_ref) VALUES(?,?,?,?,?)",
            arrayOf<Any?>("old", "item", "result", old, "artifact://original"))
        newerRuns()
        assertEquals(1, store.pruneExpiredCheckpoints(now))
        assertNull(store.checkpoint(RunId("old")))
        val summary = requireNotNull(store.checkpointSummary(RunId("old")))
        val archive = JSONObject(summary)
        val refs = archive.getJSONArray("references")
        assertEquals(setOf("output/report.pdf", "https://example.org/result", "asset://kept"),
            (0 until refs.length()).map { refs.getString(it) }.toSet())
        assertEquals("artifact://original", archive.getJSONArray("ledger_payload_refs").getString(0))
        val retained = archive.getJSONObject("retained_fields").getJSONObject("/transcript/0")
        assertTrue(retained.getBoolean("contextSummary"))
        assertEquals("Saved output/report.pdf and https://example.org/result", retained.getString("content"))
        assertTrue(summary.length < 4096)
        assertEquals(0, store.pruneExpiredCheckpoints(now))
    }

    @Test fun protectsRecentInterruptedUnknownAndPendingRuns() {
        addRun("recent", now - 100, body = snapshot("recent"))
        addRun("interrupted", old, "INTERRUPTED", snapshot("interrupted"))
        addRun("unknown", old, body = "not-json")
        addRun("pending", old, body = snapshot("pending"))
        store.writableDatabase.execSQL("INSERT INTO pending_approvals VALUES(?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>("approval", "pending", "tool", "chat", "HIGH", "{}", "PENDING", old, now, null))
        newerRuns()
        assertEquals(0, store.pruneExpiredCheckpoints(now))
        listOf("recent", "interrupted", "unknown", "pending").forEach {
            assertNotNull(store.checkpoint(RunId(it)))
        }
    }

    @Test fun protectsMostRecentHundredEvenWhenOld() {
        addRun("within", old, body = snapshot("within"))
        repeat(99) { addRun("later-$it", old + it + 1) }
        assertEquals(0, store.pruneExpiredCheckpoints(now))
        assertNotNull(store.checkpoint(RunId("within")))
    }

    @Test fun newDatabaseUsesIncrementalAutoVacuum() {
        store.writableDatabase.query("PRAGMA auto_vacuum").use { row ->
            assertTrue(row.moveToFirst())
            assertEquals(2, row.getInt(0))
        }
    }

    @Test fun competingMaintenanceCallsDoNotDoubleArchive() {
        addRun("old", old, body = snapshot("old"))
        newerRuns()
        val results = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val workers = List(2) { kotlin.concurrent.thread { results.add(store.pruneExpiredCheckpoints(now)) } }
        workers.forEach { it.join() }
        assertEquals(listOf(0, 1), results.sorted())
        assertNotNull(store.checkpointSummary(RunId("old")))
    }

    @Test fun invalidDigestLeavesOriginalChunksUntouched() {
        addRun("old", old, body = snapshot("old"))
        newerRuns()
        store.writableDatabase.execSQL("UPDATE execution_checkpoint_chunks SET body='corrupt' WHERE run_id='old'")
        assertEquals(0, store.pruneExpiredCheckpoints(now))
        assertNull(store.checkpointSummary(RunId("old")))
        store.writableDatabase.query("SELECT COUNT(*) FROM execution_checkpoint_chunks WHERE run_id='old'").use {
            assertTrue(it.moveToFirst())
            assertEquals(1, it.getInt(0))
        }
    }

    @Test fun activeRunDefersMaintenance() {
        addRun("old", old, body = snapshot("old"))
        newerRuns()
        addRun("active", now, "RUNNING")
        assertEquals(0, store.pruneExpiredCheckpoints(now))
        assertNotNull(store.checkpoint(RunId("old")))
    }
}
