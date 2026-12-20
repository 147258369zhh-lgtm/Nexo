package io.github.mangi.nexo.agent.permission

import android.app.Application
import io.github.mangi.nexo.agent.accessibility.AccessibilityConnectionHistory
import io.github.mangi.nexo.agent.accessibility.AccessibilityConnectionStatus
import io.github.mangi.nexo.agent.accessibility.AccessibilityHealthSnapshot
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SettingsRuntimeSnapshotStoreTest {
    private var now = 20L
    private val context get() = RuntimeEnvironment.getApplication()
    private fun store(sample: () -> Boolean) = SettingsRuntimeSnapshotStore(
        initial = AgentToolCapabilities(rootAvailable = false),
        capabilities = { AgentToolCapabilities(rootAvailable = sample()) },
        assistantActive = { false },
        accessibilityHealth = {
            AccessibilityHealthSnapshot(AccessibilityConnectionStatus.UNKNOWN, AccessibilityConnectionHistory())
        },
        protectionEnabled = { false },
        elapsedRealtime = { now },
    )

    @Test fun cacheIncludesBoundaryButExplicitRefreshAlwaysSamples() = runBlocking {
        val reads = AtomicInteger()
        val store = store { reads.incrementAndGet() > 1 }
        store.refresh(context, 2_000L)
        now += 2_000L
        store.refresh(context, 2_000L)
        assertEquals(1, reads.get())
        now++
        store.refresh(context, 2_000L)
        assertEquals(2, reads.get())
        store.refresh(context)
        assertEquals(3, reads.get())
    }

    @Test fun changesDuringCaptureGetOneTrailingSample() = runBlocking {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val reads = AtomicInteger()
        val store = store {
            if (reads.incrementAndGet() == 1) {
                entered.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                false
            } else true
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { store.refresh(context) }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            repeat(3) { launch(start = CoroutineStart.UNDISPATCHED) { store.refresh(context) } }
        } finally {
            resume.countDown()
        }
        first.join()
        assertEquals(2, reads.get())
        assertTrue(store.state.value.capabilities.rootAvailable)
    }
}
