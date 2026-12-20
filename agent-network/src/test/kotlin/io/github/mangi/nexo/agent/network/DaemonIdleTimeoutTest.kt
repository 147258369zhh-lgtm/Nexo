package io.github.mangi.nexo.agent.network

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonIdleTimeoutTest {
    @Test fun onlyLastLeaseOfCurrentGenerationStartsExpiry() {
        val expired = CountDownLatch(1)
        val monitor = Any()
        val idle = DaemonIdleTimeout(monitor, 40) { expired.countDown() }
        assertFalse(expired.await(80, TimeUnit.MILLISECONDS))
        val old = synchronized(monitor) { idle.start(); idle.acquire() }
        val first = synchronized(monitor) { idle.start(); idle.acquire() }
        val second = idle.acquire()
        old.close()
        first.close()
        first.close()
        assertFalse(expired.await(120, TimeUnit.MILLISECONDS))
        second.close()
        assertTrue(expired.await(2, TimeUnit.SECONDS))
    }

    @Test fun explicitStopDisarmsExpiry() {
        val expired = CountDownLatch(1)
        val monitor = Any()
        val idle = DaemonIdleTimeout(monitor, 30) { expired.countDown() }
        synchronized(monitor) { idle.start(); idle.stop() }
        assertFalse(expired.await(100, TimeUnit.MILLISECONDS))
    }
}
