package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import android.app.Application
import android.content.Context
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AgentMetricsMigrationTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Before
    fun setup() {
        AgentRunMetricsStore.flush()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun teardown() {
        AgentRunMetricsStore.flush()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun metricsV1PersistsRunsModelsTracePricesAndClearCompletedPreservesPrices() = runBlocking(Dispatchers.IO) {
        val db = NexoMetricsDatabase.get(context)
        assertEquals(DatabaseRegistry.METRICS_DB_VERSION, db.openHelper.readableDatabase.version)
        val usage = AgentRunMetrics(
            rounds = 1,
            inputTokens = 10L,
            outputTokens = 2L,
            inputReportedRounds = 1,
            outputReportedRounds = 1,
        )
        db.dao().putRun(
            AgentRunMetricsRecord(
                recordId = "old",
                runId = "old",
                ownerSession = "",
                source = "",
                operation = "",
                conversationId = "",
                roomId = "",
                taskId = "",
                projectId = "",
                startedAt = 100L,
                updatedAt = 100L,
                completedAt = null,
                durationMs = 100L,
                status = AgentMetricStatus.SUCCEEDED,
                revision = 0L,
                omittedTraceSteps = 0L,
                metrics = usage,
                providerId = "p",
                modelId = "m",
                modelName = "Fixture",
            ),
        )
        db.dao().putModels(listOf(AgentMetricModelEntity("old", 0, "p", "m", "Fixture", usage)))
        db.dao().putTrace(listOf(AgentMetricTraceEntity("old", 1L, 10L, "tool_finish", 1, "read_file", true)))
        db.dao().putMeta(AgentMetricMetaEntity("fixture", "done"))

        val detail = requireNotNull(db.dao().detail("old"))
        assertEquals(10L, detail.run.metrics.inputTokens)
        assertEquals(2L, detail.models.single().metrics.outputTokens)
        assertEquals("read_file", detail.trace.single().label)
        assertEquals("done", db.dao().meta("fixture"))
        assertNull(detail.run.metrics.uncachedInputTokens)
        assertNull(detail.models.single().price)
        assertFalse(detail.models.single().priceCaptured)
        assertTrue(detail.requests.isEmpty())
        assertEquals(10L, db.dao().modelsFlow().first().single().metrics.inputTokens)

        val price = AgentTokenPrice.create("USD", "2", "8", "0", now = 200)
        AgentTokenPriceStore(context).save("p", "m", price)
        assertEquals(price, db.dao().price("p", "m")?.price)

        db.dao().clearCompleted()
        assertNull(db.dao().detail("old"))
        assertEquals(price, db.dao().price("p", "m")?.price)

        DatabaseRegistry.closeAllForTests(context)
        assertEquals(price, AgentTokenPriceStore(context).resolve("p", "m"))
    }
}
