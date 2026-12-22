package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import android.app.Application
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import io.github.zhh_lgtm.nexo.metrics.AgentMetricModel
import io.github.zhh_lgtm.nexo.metrics.AgentMetricRequest
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRequestUsage
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@Database(
    entities = [
        AgentRunMetricsRecord::class,
        AgentMetricTraceEntity::class,
        AgentMetricModelEntity::class,
        AgentMetricMetaEntity::class,
        AgentTokenPriceEntity::class,
        AgentMetricChildEntity::class,
        AgentMetricRequestEntity::class,
        RuntimePhaseSample::class,
        LocalModelMetricEntity::class,
        AgentMetricDailyRollupEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class MetricsTestDatabase : RoomDatabase() {
    abstract fun dao(): AgentMetricsDao
    abstract fun local(): LocalModelMetricsDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RunMetricsFlowTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), MetricsTestDatabase::class.java).build()
    private val dao = db.dao()
    private val queries = RoomRunMetricsQueries({ dao }, { dao }, {})
    private val now = 1_790_000_000_000L
    private val price = AgentTokenPrice.create("USD", "2", "5", revision = "frozen")
    private val usage = AgentRequestUsage(inputTokens = 10, outputTokens = 0, uncachedInputTokens = 10,
        billableOutputTokens = 0, cacheReadTokens = 0, cacheWriteTokens = 0)
    private val metrics = AgentRunMetrics(rounds = 1, requestAttempts = 1, inputTokens = 10, outputTokens = 0,
        uncachedInputTokens = 10, billableOutputTokens = 0, cacheReadTokens = 0, cacheWriteTokens = 0, billingReportedRounds = 1)
    private val run = AgentRunTelemetrySnapshot(
        "run", "agent_ui", "chat", "chat-id", "", "", now, now + 10, now + 10, 10, AgentMetricStatus.SUCCEEDED, 3,
        metrics, listOf(AgentMetricModel(0, "p", "m", "Model", metrics, price, true)), emptyList(), 0,
        requests = listOf(AgentMetricRequest("root:0", "", 0, "p", "m", "Model", 1, 1, now, 0,
            now + 10, 10, AgentMetricStatus.SUCCEEDED, 200, "", 3, 5, 10, usage, price, true)),
    )

    @After fun close() = db.close()

    @Test fun checkpointToFrozenCostDetailAndDocument() = runBlocking(Dispatchers.IO) {
        val pending = run.copy(revision = 2, status = AgentMetricStatus.RUNNING, completedAt = null)
        dao.saveCheckpoint(pending, "owner", "project")
        dao.saveCheckpoint(pending.copy(revision = 1, metrics = AgentRunMetrics()), "owner", "")
        assertEquals(10L, queries.records().first().single().metrics.inputTokens)
        assertTrue(queries.dailyRollups().first().isEmpty())
        dao.saveCheckpoint(run, "owner", "")
        dao.saveCheckpoint(run.copy(revision = 4), "owner", "")
        dao.putPrice(AgentTokenPriceEntity("p", "m", price.copy(input = "99")))
        val detail = requireNotNull(queries.detail("run").first())
        assertEquals(3L, detail.run.revision)
        assertEquals("project", detail.run.projectId)
        assertEquals(price, detail.models.single().price)
        assertEquals(usage, detail.requests.single().usage)
        assertEquals(price, detail.requests.single().price)
        val day = queries.dailyRollups().first().single()
        assertEquals(1L, day.runCount)
        assertEquals(20L, day.estimatedCostMicros)
        val output = ByteArrayOutputStream()
        val result = dao.writeDiagnostics(listOf("run", "missing"), output) {
            assertEquals(listOf("run"), it)
            emptyList()
        }
        assertEquals(1, result.missingRuns)
        val doc = JSONObject(output.toString("UTF-8"))
        assertEquals(3, doc.getInt("version"))
        val row = doc.getJSONArray("runs").getJSONObject(0)
        assertEquals("0.00002", row.getJSONObject("token_cost").getJSONArray("currencies").getJSONObject(0).getString("known_amount"))
        assertEquals("frozen", row.getJSONArray("requests").getJSONObject(0).getJSONObject("price").getString("revision"))
    }

    @Test fun subjectSpeedPairsOnlyMeasuredOutputsWithTheirOwnStreamingTime() = runBlocking(Dispatchers.IO) {
        val sample = run.requests.single().copy(usage = usage.copy(outputTokens = 60, billableOutputTokens = 75),
            firstTextMs = 2_000, totalMs = 5_000)
        val requests = listOf(sample, sample.copy(firstTextMs = null), sample.copy(totalMs = 2_000),
            sample.copy(status = AgentMetricStatus.FAILED), sample.copy(usage = sample.usage.copy(reasoningTokens = 40)),
            sample.copy(firstTextMs = 1_000, totalMs = 2_000, usage = usage.copy(outputTokens = 20)))
            .mapIndexed { index, item -> item.copy(requestId = "root:$index", order = index.toLong()) }
        dao.saveCheckpoint(run.copy(requests = requests), "owner", "")
        val summary = queries.subjectRequestTimingSummaries("conversation", "chat-id").first().single()
        assertEquals(80L, summary.timedOutputTokens)
        assertEquals(4_000L, summary.outputWindowMs)
    }

    @Test fun separateMeetingAndConversationThenClearOnlyFinished() = runBlocking(Dispatchers.IO) {
        dao.saveCheckpoint(run, "owner", "")
        dao.saveCheckpoint(run.copy(recordId = "second", roomId = "meeting-id", status = AgentMetricStatus.RUNNING), "owner", "")
        assertEquals(2, queries.overview().first().size)
        assertEquals("run", queries.subjectOverview("conversation", "chat-id").first().single().run.recordId)
        assertEquals("second", queries.subjectOverview("meeting", "meeting-id").first().single().run.recordId)
        assertEquals("second", queries.subjectRequestTimingSummaries("meeting", "meeting-id").first().single().recordId)
        assertEquals(2, queries.requestTimingSummaries().first().size)
        dao.clearHistory()
        assertNull(queries.detail("run").first())
        assertTrue(queries.dailyRollups().first().isEmpty())
        assertEquals("second", queries.records().first().single().recordId)
        dao.recoverInterrupted("new-owner")
        assertEquals(AgentMetricStatus.INTERRUPTED, queries.records().first().single().status)
    }

    @Test fun rejectedCheckpointsCannotOverwriteHardwareSamplesOrAddLateRequests() = runBlocking(Dispatchers.IO) {
        val hardware = LocalRuntimeMetrics(LocalRuntimeBackend.GPU, "gguf", "engine-id", generatedTokens = 12)
        val request = run.requests.single().copy(localRuntime = hardware)
        val current = run.copy(status = AgentMetricStatus.RUNNING, revision = 2, completedAt = null, requests = listOf(request))
        val oldRequest = request.copy(localRuntime = hardware.copy(generatedTokens = 1))
        val rejected = listOf(oldRequest, oldRequest.copy(requestId = "late"))
        val storage = LocalModelMetricsPersistence(db.local())
        assertTrue(dao.saveCheckpoint(current, "owner", "project"))
        assertFalse(dao.saveCheckpoint(current.copy(revision = 1, requests = rejected), "owner", ""))
        assertEquals(hardware, storage.samples().first().single().metrics)
        assertTrue(dao.saveCheckpoint(run.copy(requests = listOf(request)), "owner", ""))
        assertFalse(dao.saveCheckpoint(current.copy(revision = 4, requests = rejected), "owner", ""))
        assertEquals(hardware, storage.samples().first().single().metrics)
        assertEquals(3L, dao.record(run.recordId)?.revision)
    }

    @Test fun hardwareUsesRequestModelWhenEngineIdDiffersAndRecordIdIsScoped() = runBlocking(Dispatchers.IO) {
        val request = run.requests.single().copy(localRuntime = LocalRuntimeMetrics(LocalRuntimeBackend.GPU, "gguf", "engine-id"))
        val scoped = run.copy(recordId = "scoped-run", requests = listOf(request))
        dao.saveCheckpoint(scoped, "owner", "")
        val storage = LocalModelMetricsPersistence(db.local())
        val ids = listOf(scoped.recordId)
        val history = storage.hardwareHistory(ids, "p", "p:m").first()
        assertEquals("engine-id", history.recent.single().metrics.modelId)
        assertEquals(0L, storage.hardwareHistory(ids, "p", "p:engine-id").first().count)
        assertEquals(0L, storage.hardwareHistory(listOf(run.runId), null, null).first().count)
    }
}
