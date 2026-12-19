package io.github.mangi.nexo.data.repository

import android.app.Application
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RuntimeLimitsConcurrencyTest {
    @Test fun simultaneousEditsKeepBothChangesOnDiskAndInMemory() {
        val context = RuntimeEnvironment.getApplication()
        val store = AgentRuntimeLimitsStore
        store.resetToDefaults(context)
        val started = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondUpdated = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit {
                store.update(context) {
                    started.countDown()
                    assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
                    // A serialized update waits behind this transform.
                    secondUpdated.await(500, TimeUnit.MILLISECONDS)
                    it.copy(browserMaxTabs = 16)
                }
            }
            val second = pool.submit {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                secondStarted.countDown()
                store.update(context) { it.copy(fileReadMaxKb = 128) }
                secondUpdated.countDown()
            }
            first.get(10, TimeUnit.SECONDS)
            second.get(10, TimeUnit.SECONDS)
            val expected = AgentRuntimeLimits.DEFAULT.copy(browserMaxTabs = 16, fileReadMaxKb = 128)
            assertEquals(expected, store.current())
            assertEquals(expected, RuntimeLimitsProvider.current())
            assertEquals(expected, store.read(context))
            assertEquals(expected, store.initialize(context))
        } finally {
            pool.shutdownNow()
            store.resetToDefaults(context)
        }
    }
}
