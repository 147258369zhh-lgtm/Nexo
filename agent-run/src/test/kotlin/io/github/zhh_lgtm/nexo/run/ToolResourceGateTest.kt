package io.github.zhh_lgtm.nexo.run

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ToolResourceGateTest {
    @Test fun fourReadsAcrossRunsAndOneQueuedWritePerResource() = runBlocking {
        val gate = ToolResourceGate()
        val active = AtomicInteger()
        val released = CompletableDeferred<Unit>()
        val tasks = (1..6).map { id ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                gate.withResource("read$id", true) {
                    assertTrue(active.incrementAndGet() <= 4)
                    released.await()
                    active.decrementAndGet()
                }
            }
        }
        assertEquals(4, active.get())
        assertEquals(0..3, ToolBatchScheduler.parallelReadRun((1..6).map { it.toString() }, 0, { true }) { ToolBatchSlot(true, it) })
        released.complete(Unit)
        tasks.joinAll()
        val order = mutableListOf<Int>()
        val end = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.withResource("files", false) {
                gate.withResource("files", false) { order += 1 }
                end.await()
            }
        }
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { gate.withResource("files", false) { fail() } }
        cancelled.cancelAndJoin()
        val second = launch(start = CoroutineStart.UNDISPATCHED) { gate.withResource("files", false) { order += 2 } }
        gate.withResource("settings", false) { order += 3 }
        assertEquals(listOf(1, 3), order)
        end.complete(Unit)
        joinAll(first, second)
        assertEquals(listOf(1, 3, 2), order)
    }
    @Test fun filesystemReadsOverlapAndWritesWaitForAllReaders() = runBlocking {
        val gate = ToolResourceGate()
        val release = CompletableDeferred<Unit>()
        val started = AtomicInteger()
        val readers = (1..5).map {
            launch(start = CoroutineStart.UNDISPATCHED) {
                gate.withResource("filesystem", true) {
                    started.incrementAndGet()
                    release.await()
                }
            }
        }
        assertEquals(4, started.get())
        var wrote = false
        val writer = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.withResource("filesystem", false) { wrote = true }
        }
        assertFalse(wrote)
        release.complete(Unit)
        readers.joinAll()
        writer.join()
        assertEquals(5, started.get())
        assertTrue(wrote)
    }

    @Test fun childCannotInheritParentLease() = runBlocking {
        val gate = ToolResourceGate()
        gate.withResource("files", false) {
            gate.withResource("files", false) { }
            // Capture the lease context, not the outer runBlocking scope (which would queue behind itself).
            val child = CoroutineScope(currentCoroutineContext()).async {
                try {
                    gate.withResource("files", false) { false }
                } catch (_: ToolResourceBusy) {
                    true
                }
            }
            assertTrue(withTimeout(3_000) { child.await() })
        }
    }

}
