package io.github.mangi.nexo.fork.tasks

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentTaskResultStoreTest {
    @Test fun oldWireReceiptRoundTripsAndOnlySettledChatResultsCanBeAcknowledged() {
        val oldWire = """{"runId":"wire-id","ok":true,"content":"done"}"""
        val result = Json.decodeFromString<AgentRuntimeWire.RunResult>(oldWire)
        assertEquals(oldWire, Json.encodeToString(result))
        assertTrue(result.isTerminalTaskReceipt("wire-id"))
        assertTrue(result.copy(ok = false, failureCode = "FAILED").isTerminalTaskReceipt("wire-id"))
        assertFalse(result.isTerminalTaskReceipt("other"))
        assertFalse(result.copy(operation = AgentRuntimeWire.OP_MODEL_TASK).isTerminalTaskReceipt("wire-id"))
        assertFalse(result.copy(contextSnapshotRef = "unresolved").isTerminalTaskReceipt("wire-id"))
        val paused = result.copy(pause = AgentRuntimeWire.RunPause("INPUT_REQUIRED", question = "continue?"))
        assertFalse(paused.isTerminalTaskReceipt("wire-id"))
        assertEquals(paused, Json.decodeFromString<AgentRuntimeWire.RunResult>(Json.encodeToString(paused)))
    }

    @Test fun completeFailureReceiptRetainsLongContentAndPauseAndRejectsUnresolvedOrWrongOwner() {
        val store = AgentTaskResultStore(RuntimeEnvironment.getApplication())
        val result = AgentRuntimeWire.RunResult("runtime-receipt", false, "long content".repeat(3_000), "failure",
            reasoningContent = "reason", pause = AgentRuntimeWire.RunPause("INPUT_REQUIRED", question = "继续？"))
        store.save("task", result)
        assertEquals(result, store.read(result.runId, "task"))
        assertThrows(IllegalArgumentException::class.java) { store.read(result.runId, "other-task") }
        assertThrows(IllegalArgumentException::class.java) { store.save("task", result.copy(contextSnapshotRef = "unresolved")) }
        assertEquals(result, store.read(result.runId, "task"))
    }

    @Test fun acknowledgedReceiptRetentionIsBoundedByAge() = kotlinx.coroutines.runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = AgentTaskResultStore(context)
        val old = AgentRuntimeWire.RunResult("runtime-old-receipt", true, "old")
        val fresh = AgentRuntimeWire.RunResult("runtime-fresh-receipt", true, "fresh")
        val root = java.io.File(context.filesDir, "workflow-state/automation-results")
        root.deleteRecursively()
        root.mkdirs()
        val before = root.listFiles().orEmpty().mapTo(hashSetOf()) { it.absolutePath }
        store.save("old-task", old)
        root.listFiles().orEmpty().single { it.absolutePath !in before }.setLastModified(1L)
        val beforeFresh = root.listFiles().orEmpty().mapTo(hashSetOf()) { it.absolutePath }
        store.save("fresh-task", fresh)
        val now = System.currentTimeMillis()
        root.listFiles().orEmpty().single { it.absolutePath !in beforeFresh }.setLastModified(now)

        assertEquals(0, store.prune(now = now, maxAgeMillis = 60_000, maxFiles = 1) { listOf("old-task") })
        assertEquals(old, store.read(old.runId, "old-task"))
        val invalidOwners = listOf("null", "42", "{}").mapIndexed { index, value ->
            root.resolve("unknown-$index.json").apply {
                writeText("""{"taskRunId":$value}""")
                setLastModified(2L)
            }
        }
        assertEquals(1, store.prune(now = now, maxAgeMillis = 60_000, maxFiles = 256) { emptyList() })
        assertTrue(invalidOwners.all { it.exists() })
        assertNull(store.read(old.runId))
        assertEquals(fresh, store.read(fresh.runId))
    }
}
