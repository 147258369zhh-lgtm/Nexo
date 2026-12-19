package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Plugin2WatcherRuntimeTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "snapshots.json")
    private val manifest = Plugin2ManifestParser.parse(
        """{"manifestVersion":1,"id":"dev.live","name":"Live","version":"1.0.0","contributes":{},
            "watchers":[{"id":"refresh","handler":"refresh","emitProposal":true}]}""",
    )
    private val record = Plugin2Record(
        manifest.id, manifest.version, true, true, "dev", "", "", 1L, 1L, manifest = manifest,
    )
    private val logs = mutableListOf<String>()

    private inner class Engine(invoke: suspend (String) -> JSONObject) : Plugin2WatcherRuntime(
        this@Plugin2WatcherRuntimeTest.file,
        { _, handler, _ -> invoke(handler) },
        { _, _, message -> this@Plugin2WatcherRuntimeTest.logs.add(message) },
        20_000L, { 10_000L }, { null },
    ) {
        suspend fun execute(id: String = "refresh"): Plugin2WatcherRunOutcome =
            executeWatcher(record, manifest.watchers.single().copy(id = id, handler = id), "schedule", JSONObject(), false)
    }

    @Test fun simultaneousRefreshesDeduplicateOnlyTheSameWatcher() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val engine = Engine { handler ->
            calls++
            if (handler == "refresh") gate.await()
            JSONObject().put("summary", handler)
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { engine.execute() }
        try {
            assertEquals("ALREADY_RUNNING", withTimeout(2_000L) { engine.execute().skippedReason })
            assertEquals("other", engine.execute("other").summary)
        } finally {
            gate.complete(Unit)
        }
        assertTrue(first.await().ok)
        assertEquals("COOLDOWN", engine.execute().skippedReason)
        assertEquals(2, calls)
    }

    @Test fun clearingWhileSuspendedInvalidatesOldResultAndKeepsReplacement() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var first = true
        var proposals = 0
        val engine = Engine {
            if (first) {
                first = false
                gate.await()
                JSONObject().put("summary", "old")
            } else JSONObject().put("summary", "new")
        }
        engine.proposalEmitter = Plugin2ProactiveProposalEmitter { _, _, _, _, _, _, _ -> proposals++ }
        val old = async(start = CoroutineStart.UNDISPATCHED) { engine.execute() }
        try {
            engine.clearSnapshots(record.id)
            assertEquals("new", engine.execute().summary)
        } finally {
            gate.complete(Unit)
        }
        assertEquals("CLEARED", old.await().skippedReason)
        assertEquals(1, proposals)
        assertEquals("new", Engine { error("unexpected call") }.latestSnapshotForPlugin(record.id)?.lastSummary)
    }

    @Test fun staleCandidateStartingAfterCleanupCannotPutReplacementOnCooldown() = runBlocking {
        var stale = true
        val engine = Engine {
            if (stale) throw Plugin2InvocationDenied("stale", "PLUGIN2_INSTALLATION_CHANGED")
            JSONObject().put("summary", "replacement")
        }
        engine.clearSnapshots(record.id)
        assertEquals("PLUGIN2_INSTALLATION_CHANGED", engine.execute().error)
        assertFalse(file.exists())
        assertNull(engine.latestSnapshotForPlugin(record.id))
        stale = false
        assertEquals("replacement", engine.execute().summary)
    }

    @Test fun upstreamTimeoutDoesNotPersistFailureOrStartCooldown() {
        var stalled = true
        val engine = Engine {
            if (stalled) awaitCancellation()
            JSONObject()
        }
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking { withTimeout(200L) { engine.execute() } }
        }
        assertNull(engine.latestSnapshotForPlugin(record.id))
        assertTrue(logs.isEmpty())
        stalled = false
        assertNull(runBlocking { engine.execute() }.skippedReason)
    }

    @Test fun approvalSuspensionDoesNotBecomeAnOrdinaryFailure() {
        val pending = PendingApprovalRequest(
            approvalId = "approve-watch", runId = RunId("watch"), toolName = "plugin", origin = "schedule",
            riskClass = "high", summaryJson = "{}", createdAtMs = 1L, expiresAtMs = 100L,
        )
        val engine = Engine { throw RunSuspendedForApprovalException(pending) }
        val approval = assertThrows(RunSuspendedForApprovalException::class.java) {
            runBlocking { engine.execute() }
        }
        assertEquals(pending, approval.request)
        assertTrue(logs.isEmpty())
        assertFalse(file.exists())
    }

    private class Stop : RuntimeException(), RunStopSignal

    @Test fun stopDuringProposalPropagatesAndReleasesTheWatcher() {
        val engine = Engine { JSONObject().put("summary", "changed") }
        engine.proposalEmitter = Plugin2ProactiveProposalEmitter { _, _, _, _, _, _, _ -> throw Stop() }
        assertThrows(Stop::class.java) { runBlocking { engine.execute() } }
        assertFalse(file.exists())
        engine.proposalEmitter = null
        assertNull(runBlocking { engine.execute() }.skippedReason)
    }

    @Test fun backendDiagnosticsDoNotLeakIntoLogsOrPersistedErrors() = runBlocking {
        val engine = Engine { throw IllegalStateException("secret payload") }
        assertFalse(engine.execute().ok)
        assertEquals("IllegalStateException", engine.latestSnapshotForPlugin(record.id)?.lastError)
        assertTrue(logs.isNotEmpty())
        assertFalse(logs.joinToString().contains("secret payload"))
        assertFalse(file.readText().contains("secret payload"))
    }
}
