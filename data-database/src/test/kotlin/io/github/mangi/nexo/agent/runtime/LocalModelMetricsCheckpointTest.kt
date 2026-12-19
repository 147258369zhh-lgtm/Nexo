package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import androidx.room.Room
import io.github.mangi.nexo.agent.model.ModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36])
class LocalModelMetricsCheckpointTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var agentDatabase: NexoMetricsDatabase

    @Before fun setUp() {
        NexoMetricsDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        runBlocking { LocalModelMetricsStore.clear(context) }
        agentDatabase = Room.inMemoryDatabaseBuilder(context, NexoMetricsDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun tearDown() {
        agentDatabase.close()
        NexoMetricsDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
    }

    @Test fun localMetricSampleIdentityUsesTheEntireRunAndRequestKeys() {
        val common = "r".repeat(221)
        val first = LocalModelMetricsPersistence.sampleId(common + "A", "request")
        val second = LocalModelMetricsPersistence.sampleId(common + "B", "request")
        val third = LocalModelMetricsPersistence.sampleId(common + "A", "request-other")

        assertEquals(71, first.length)
        assertEquals(first, LocalModelMetricsPersistence.sampleId(common + "A", "request"))
        assertNotEquals(first, second)
        assertNotEquals(first, third)
    }

    @Test fun repeatedFailureCheckpointsUpsertOneRequestSample() = runBlocking {
        var clock = 0L
        val metrics = LocalRuntimeMetrics(
            backend = LocalRuntimeBackend.CPU,
            modelFormat = "LITERTLM",
            modelId = "local-model",
            firstTokenMs = 120,
            observedFirstTokenMs = 137,
            engineFirstTokenMs = 120,
            decodeRateSource = "estimated",
            promptTokens = 300,
            generatedTokens = 12,
            contextWindow = 4_096,
            finishReason = "failure",
            failureCode = "GENERATION_FAILED",
            startedAt = 100,
            completedAt = 500,
        )
        val telemetry = AgentRunTelemetry(
            AgentRuntimeWire.RunRequest(
                runId = "failed-run",
                prompt = "private",
                images = emptyList(),
                config = ModelConfig(
                    baseUrl = "local://embedded",
                    apiKey = "",
                    model = "local-model",
                    providerId = "litert_lm_builtin",
                    systemPrompt = "",
                ),
            ),
            wallClock = { 1_000 + clock },
            monotonicClock = { clock },
        )
        telemetry.accept(AgentEvent.ProviderRequestStarted(1))
        telemetry.accept(AgentEvent.UsageReceived(1, AgentTokenUsage(
            inputTokens = 300,
            outputTokens = 12,
            localRuntime = metrics,
        )))
        telemetry.accept(AgentEvent.RunFailed("failed"))
        val first = telemetry.finish(false)
        val lateRequest = first.requests.single().copy(localRuntime = metrics.copy(generatedTokens = 999))
        val laterCheckpoint = first.copy(
            revision = first.revision + 1, updatedAt = first.updatedAt + 1, requests = listOf(lateRequest),
        )

        val samples = withContext(Dispatchers.IO) {
            // AgentRunMetricsStore.save is invoked by its dedicated writer thread in production.
            AgentRunMetricsStore.save(context, first, agentDatabase)
            AgentRunMetricsStore.save(context, laterCheckpoint, agentDatabase)
            // The test database and the host singleton are independent. A checkpoint must stay in its own database.
            assertEquals(emptyList<LocalModelMetricSample>(), LocalModelMetricsStore.samples(context).first())
            LocalModelMetricsPersistence(agentDatabase.localModelMetricsDao()).samples().first()
        }

        assertEquals(
            "request=${first.requests.singleOrNull()}; samples=${samples.map { "${it.runId}:${it.requestId}" }}",
            1,
            samples.size,
        )
        assertEquals(
            "samples=${samples.map { it.metrics }}",
            "GENERATION_FAILED",
            samples.single().metrics.failureCode,
        )
        assertEquals(metrics, samples.single().metrics)
        assertEquals(
            "samples=${samples.map { it.metrics }}",
            12,
            samples.single().metrics.generatedTokens ?: -1,
        )
    }
}
