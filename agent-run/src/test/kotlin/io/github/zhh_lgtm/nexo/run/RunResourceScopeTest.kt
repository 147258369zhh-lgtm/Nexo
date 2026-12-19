package io.github.zhh_lgtm.nexo.run

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RunResourceScopeTest {
    @Test fun closeDetachesEachRegistrationAndHonorsUnregisterDuringDispatch() {
        val scope = RunResourceScope { IllegalStateException("closed") }
        val calls = mutableListOf<String>()
        lateinit var second: AutoCloseable
        scope.register {
            calls += "first"
            second.close()
            scope.register { calls += "late" }
        }
        second = scope.register { calls += "removed" }
        scope.close()
        scope.close()
        assertEquals(listOf("first", "late"), calls)
        assertThrows(IllegalStateException::class.java) { scope.checkActive() }
    }

    @Test fun concurrentRegistrationAndCloseDeliverExactlyOnce() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(500) {
                val scope = RunResourceScope { IllegalStateException() }
                val count = AtomicInteger()
                val start = CountDownLatch(1)
                val registration = pool.submit { start.await(); scope.register { count.incrementAndGet() } }
                val cancellation = pool.submit { start.await(); scope.close() }
                start.countDown()
                registration.get(2, TimeUnit.SECONDS)
                cancellation.get(2, TimeUnit.SECONDS)
                assertEquals(1, count.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
