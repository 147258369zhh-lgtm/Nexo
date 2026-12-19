package io.github.mangi.nexo.agent.runtime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRunRecoveryTest {
    @Test fun secondResultReadCatchesCompletionDuringActiveQueryAndUsesNewestReceipt() {
        val calls = mutableListOf<String>()
        val reads = listOf(ChatRunRecovery.Results(listOf("a:stale"), false),
            ChatRunRecovery.Results(listOf("b:new", "a:latest"), true)).iterator()
        val snapshot = ChatRunRecovery.snapshot(
            readResults = { calls += "results"; reads.next() }, readActive = { calls += "active"; emptySet<String>() },
            stableRunId = { it.substringBefore(':') }, onInitialUnavailable = { calls += "warn" },
        )
        assertEquals(listOf("results", "warn", "active", "results"), calls)
        assertEquals(listOf("a:latest", "b:new"), snapshot.completed)
        assertTrue(snapshot.terminalKnown)
    }

    @Test fun unknownActiveDoesNotRereadOrClassifyAStoredCheckpointAsInterrupted() {
        var reads = 0
        val snapshot = ChatRunRecovery.snapshot(readResults = { reads++; ChatRunRecovery.Results(listOf("finished"), false) },
            readActive = { null as Set<String>? }, stableRunId = { it }, onInitialUnavailable = {})
        assertEquals(1, reads)
        assertFalse(snapshot.terminalKnown)
        val plan = ChatRunRecovery.plan(listOf("unknown", "finished", "observed"), snapshot.completed, snapshot.active,
            snapshot.terminalKnown, setOf("observed"), { it }, { 0L }, { it }, { 0L })
        assertEquals("finished", plan.completed.single().checkpoint)
        assertTrue(plan.interrupted.isEmpty())
        assertTrue(plan.reattach.isEmpty())
    }

    @Test fun aFailedSaveLeavesAllReceiptsAndCheckpointsAvailableForNextRecovery() = runBlocking {
        val calls = mutableListOf<String>()
        suspend fun settle(saved: Boolean) = ChatRunRecovery.settle(false, listOf("a", "b"), listOf("c"),
            save = { calls += "save"; saved }, acknowledge = { calls += "ack:$it"; it == "a" },
            remove = { calls += "remove:$it" }, afterSave = { calls += "settled:${it.joinToString()}" })
        settle(false)
        assertEquals(listOf("save"), calls)
        calls.clear()
        settle(true)
        assertEquals(listOf("save", "ack:a", "ack:b", "remove:c", "settled:a"), calls)
    }
}
