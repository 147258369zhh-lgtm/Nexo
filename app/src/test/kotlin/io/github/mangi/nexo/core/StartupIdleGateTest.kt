package io.github.mangi.nexo.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class StartupIdleGateTest {
    private var t = 0L
    private val gate = StartupIdleGate({ t }, quietMs = 100, headlessGraceMs = 800)
    private val window = Any()
    @Test fun typingAndFlingOutliveGraceAndDoNotDelayHeadlessRecoveryForever() {
        assertEquals(800L, gate.waitMs(false)); assertNull(gate.waitMs(true))
        gate.foreground(window, true); gate.drawn(); t = 900; assertNull(gate.waitMs(false))
        gate.restored(); t += 80; gate.interaction(); t += 99; assertEquals(1L, gate.waitMs(false))
        val touch = Any(); val fling = Any(); gate.hold(touch,true); gate.hold(fling,true)
        t += 1000; gate.hold(touch,false); assertNull(gate.waitMs(false))
        gate.hold(fling,false); assertEquals(100L, gate.waitMs(false)); t += 100; assertEquals(0L, gate.waitMs(true))
        gate.foreground(window,false); assertNull(gate.waitMs(true)); assertEquals(0L, gate.waitMs(false))
    }
    @Test fun noUiFallbackDoesNotAuthorizeModelWarmup() {
        t = 800; assertEquals(0L, gate.waitMs(false)); assertNull(gate.waitMs(true))
        gate.foreground(window,true); assertNull(gate.waitMs(false))
    }
    @Test fun queuedJobRechecksAfterAnotherJobAndDoesNotOccupyLaneWhileWaiting() = runBlocking {
        val g = StartupIdleGate({ 0L }, quietMs = 0L, headlessGraceMs = 0L)
        g.foreground(window,true); g.drawn(); g.restored()
        val finish = CompletableDeferred<Unit>(); val first = async(start = CoroutineStart.UNDISPATCHED) {
            g.runWhenIdle(false) { finish.await() }
        }
        val warmup = async(start = CoroutineStart.UNDISPATCHED) { g.runWhenIdle(true) { "warm" } }
        val maintenance = async(start = CoroutineStart.UNDISPATCHED) { g.runWhenIdle(false) { "disk" } }
        g.foreground(window,false); finish.complete(Unit); first.await()
        assertEquals("disk", withTimeout(2_000) { maintenance.await() }); assertFalse(warmup.isCompleted)
        g.foreground(window,true); assertEquals("warm", withTimeout(2_000) { warmup.await() })
    }
    @Test fun cancelledWaiterDoesNotBlockLaterWork() = runBlocking {
        val g = StartupIdleGate({ 0L }, 0, 0)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { g.runWhenIdle(true) { fail("cancelled") } }
        yield(); waiting.cancelAndJoin(); assertEquals("ok", g.runWhenIdle(false) { "ok" })
    }
    @Test fun asynchronousWorkWaitsForFrameAndRestoration() = runBlocking {
        val g = StartupIdleGate({ System.nanoTime() / 1_000_000 }, quietMs = 0, headlessGraceMs = 5_000)
        g.foreground(window, true)
        val work = async(start = CoroutineStart.UNDISPATCHED) { g.runWhenIdle(false) { "scheduled" } }
        yield()
        assertFalse(work.isCompleted)
        g.drawn()
        yield()
        assertFalse(work.isCompleted)
        g.restored()
        assertEquals("scheduled", withTimeout(2_000) { work.await() })
    }

    @Test fun asynchronousHeadlessWorkRunsAfterGraceAndSerializes() = runBlocking {
        // Hold elapsed time at zero until the first admission check, even on a loaded test host.
        val g = StartupIdleGate({ t }, quietMs = 0, headlessGraceMs = 50)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            g.runWhenIdle(false) { entered.complete(Unit); release.await() }
        }
        assertFalse(entered.isCompleted)
        t = 49
        assertEquals(1L, g.waitMs(false))
        t = 50
        withTimeout(2_000) { entered.await() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { g.runWhenIdle(false) { "second" } }
        assertFalse(second.isCompleted)
        release.complete(Unit)
        first.await()
        assertEquals("second", withTimeout(2_000) { second.await() })
    }

}
