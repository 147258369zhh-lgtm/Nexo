package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentMetricsWritersTest {
    @Test fun pendingTerminalCannotBeDisplacedAndOtherRunsGetAWriterTurn() {
        val app = RuntimeEnvironment.getApplication()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val saved = mutableListOf<String>()
        fun enqueue(id: String, revision: Long, status: String = AgentMetricStatus.RUNNING) {
            val sample = AgentRunTelemetrySnapshot(
                id, "runtime", "chat", "", "", "", 0, 1, null, 1, status, revision,
                AgentRunMetrics(), emptyList(), emptyList(), 0,
            )
            AgentMetricsWriters.enqueue(app, sample) { value ->
                if (value.revision == 1L) {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                saved += value.runId + "-" + value.revision
            }
        }
        try {
            enqueue("first", 1)
            assertTrue(started.await(10, TimeUnit.SECONDS))
            enqueue("other", 2)
            enqueue("first", 3)
            enqueue("first", 4, AgentMetricStatus.CANCELLED)
            enqueue("first", 5)
            release.countDown()
            AgentMetricsWriters.flushRuns()
            assertEquals(listOf("first-1", "other-2", "first-4"), saved)
        } finally {
            release.countDown()
            AgentMetricsWriters.drainAndClose(null) {}
        }
    }
}
