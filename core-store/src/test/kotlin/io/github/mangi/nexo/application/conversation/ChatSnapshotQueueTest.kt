package io.github.mangi.nexo.application.conversation

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSnapshotQueueTest {
    @Test fun writesRemainOrderedAndRestorePauseRejectsSnapshots() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val order = mutableListOf<String>()
        val queue = ChatSnapshotQueue(scope, Dispatchers.Default, "initial") { error("unexpected") }
        try {
            val first = queue.enqueue({ order += it }, {})
            val gate = queue.pauseForRestore()
            assertFalse(queue.enqueue({ order += "stale" }, {}).await())
            gate?.join(); assertTrue(first.await())
            queue.replaceRestoreBaseline { "restored" }; queue.resumeAfterRestore()
            assertTrue(queue.enqueue({ order += it }, {}).await())
            assertEquals(listOf("initial", "restored"), order)
        } finally { scope.cancel() }
    }

    @Test fun failedWritesReportFalseWithoutDroppingTheQueue() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val failures = AtomicInteger(0)
        val queue = ChatSnapshotQueue(scope, Dispatchers.Default, "writer", { failures.incrementAndGet() })
        try {
            assertFalse(queue.enqueue({ error("disk") }, {}).await())
            assertEquals(1, failures.get())
            assertTrue(queue.enqueue({}, {}).await())
        } finally { scope.cancel() }
    }
}
