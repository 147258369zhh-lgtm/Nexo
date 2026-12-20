package io.github.mangi.nexo.agent.terminal

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalChangeSignalTest {
    @Test fun signalBeforeWaitIsNotLost() {
        val signal = TerminalChangeSignal()
        val previous = signal.snapshot()
        signal.signal()
        val returned = CountDownLatch(1)
        val waiter = thread { signal.awaitChange(previous, 5_000); returned.countDown() }
        try {
            assertTrue(returned.await(1, TimeUnit.SECONDS))
        } finally {
            waiter.interrupt()
            waiter.join()
        }
    }

    @Test fun signalWakesWaitingThread() {
        val signal = TerminalChangeSignal()
        val previous = signal.snapshot()
        val returned = CountDownLatch(1)
        val waiter = thread { signal.awaitChange(previous, 5_000); returned.countDown() }
        try {
            signal.signal()
            assertTrue(returned.await(1, TimeUnit.SECONDS))
        } finally {
            waiter.interrupt()
            waiter.join()
        }
    }
}
