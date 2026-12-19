package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseSummary
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.mangi.nexo.storage.NexoMetricsDatabase
import android.app.Application
import android.content.Context
import io.github.mangi.nexo.storage.DatabaseRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimePhaseMetricsTest {
    @Test fun applicationTeardownDrainsAcceptedWritesAndRejectsLateCallbacks() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(app)
        try {
            AgentRunMetricsStore.init(app)
            RuntimePhaseMetrics.record(app, RuntimePhase.TASK_QUEUE, 17, RuntimePhaseOutcome.SUCCESS, "before")
            app.onTerminate()
            RuntimePhaseMetrics.record(app, RuntimePhase.TASK_QUEUE, 18, RuntimePhaseOutcome.SUCCESS, "after")
            DatabaseRegistry.closeAllForTests(app)
            val stored = NexoMetricsDatabase.get(app).dao().phasesFlow(0, Long.MAX_VALUE).first()
            assertEquals(listOf("before"), stored.map { it.runId })
            assertEquals(17L, stored.single().elapsedMs)
        } finally {
            DatabaseRegistry.deleteAllForTests(app)
        }
        Unit
    }

    private fun row(elapsed: Long, outcome: RuntimePhaseOutcome = RuntimePhaseOutcome.SUCCESS, at: Long = 100) =
        RuntimePhaseSample(phase = RuntimePhase.AUTH_RESOURCE.name, completedAt = at, elapsedMs = elapsed, outcome = outcome.name)

    @Test fun medianUsesSuccessfulSamplesAndMissingIsNotZero() {
        val rows = listOf(
            row(10), row(30), row(900, RuntimePhaseOutcome.TIMED_OUT), row(10, RuntimePhaseOutcome.CANCELLED),
            row(7, RuntimePhaseOutcome.FAILURE).copy(phase = RuntimePhase.APPROVAL_WAIT.name),
        )
        val summaries = summarizeRuntimePhases(rows).associateBy { it.phase }
        assertEquals(RuntimePhaseSummary(RuntimePhase.AUTH_RESOURCE, 4, 1, 20), summaries[RuntimePhase.AUTH_RESOURCE])
        assertEquals(RuntimePhaseSummary(RuntimePhase.APPROVAL_WAIT, 1, 1, null), summaries[RuntimePhase.APPROVAL_WAIT])
    }

    @Test fun phaseTableRespectsDateWindowAndRetentionInV1Schema() = runBlocking(Dispatchers.IO) {
        val context: Context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        try {
            val db = NexoMetricsDatabase.get(context)
            assertEquals(DatabaseRegistry.METRICS_DB_VERSION, db.openHelper.readableDatabase.version)
            with(db.dao()) {
                insertPhase(row(8, at = 3))
                insertPhase(row(10, at = 10))
                insertPhase(row(12, at = 15))
                assertEquals(listOf(12L, 10L), phasesFlow(10, 20).first().map { it.elapsedMs })
                prunePhases(1)
                assertEquals(listOf(12L), phasesFlow(0, 20).first().map { it.elapsedMs })
                clearPhases()
                assertTrue(phasesFlow(0, 20).first().isEmpty())
            }
        } finally { DatabaseRegistry.deleteAllForTests(context) }
        Unit
    }

    @Test fun unassignedRowsStayNullAndNewSamplesBelongOnlyToTheirRuntimeRecord() = runBlocking(Dispatchers.IO) {
        val context: Context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        try {
            val dao = NexoMetricsDatabase.get(context).dao()
            dao.insertPhase(RuntimePhaseSample(phase = "TASK_QUEUE", completedAt = 10, elapsedMs = 4, outcome = "SUCCESS", runId = null))
            assertNull(dao.phasesFlow(0, 20).first().single().runId)
            val run = AgentRunMetricsRecord(
                "r1", "r1", "", "scheduled_task", "chat", "", "", "", "",
                1, 20, 20, 19, "succeeded", 1, 0, io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics(),
            )
            dao.putRun(run)
            dao.putRun(run.copy(recordId = "r1:local-reply"))
            dao.insertPhase(row(7).copy(runId = "r1"))
            dao.insertPhase(row(11).copy(runId = "r2"))
            val main = requireNotNull(dao.detail("r1")).toMetricsView()
            assertEquals(listOf(7L), main.phases.map { it.elapsedMs })
            assertTrue(requireNotNull(dao.detail("r1:local-reply")).phases.isEmpty())
            val output = java.io.ByteArrayOutputStream()
            io.github.zhh_lgtm.nexo.metrics.RunMetricsDocument.writeDocument(output, listOf(main))
            val exported = org.json.JSONObject(output.toString("UTF-8")).getJSONArray("runs")
                .getJSONObject(0).getJSONArray("phases")
            assertEquals(1, exported.length())
            assertEquals(7L, exported.getJSONObject(0).getLong("elapsed_ms"))
        } finally { DatabaseRegistry.deleteAllForTests(context) }
    }
}
