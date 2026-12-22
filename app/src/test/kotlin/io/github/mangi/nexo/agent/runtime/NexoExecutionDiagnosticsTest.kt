package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoExecutionDiagnosticsTest {
    @Test
    fun waitingAndPausedRunsStillMatchRunningMetrics() {
        NexoExecutionStore(RuntimeEnvironment.getApplication()).use { store ->
            val request = RunRequest(RunId("waiting-diagnostics"), RunSource.GOAL, RunMode.GOAL, HostId("native-android"))
            val recorder = NexoExecutionRecorder(store, request)
            val controller = AgentRunController()
            recorder.bindController(controller)
            recorder.start()
            val metrics = MetricRun(
                "waiting-diagnostics",
                "waiting-diagnostics",
                "owner",
                "chat",
                "chat",
                "session",
                "",
                "",
                "",
                1,
                2,
                null,
                1,
                "running",
                1,
                0,
                AgentRunMetrics(),
            )
            controller.pause()
            assertEquals("match", NexoExecutionDiagnostics.inspect(store, store.find(request.runId)!!, metrics).getString("metricsComparison"))
            controller.resume()
            val approval = controller.beginApproval("terminal")
            assertEquals("match", NexoExecutionDiagnostics.inspect(store, store.find(request.runId)!!, metrics).getString("metricsComparison"))
            approval.resolve(RunApprovalPhase.REJECTED)
            recorder.finish(AgentRuntimeWire.RunResult("waiting-diagnostics", false, "", "fixture"), false)
        }
    }

    @Test
    fun incompleteWorkflowWritesAreVisibleInTheActualRuntimeEvidence() {
        NexoExecutionStore(RuntimeEnvironment.getApplication()).use { store ->
            val request = RunRequest(RunId("workflow-diagnostics"), RunSource.GOAL, RunMode.GOAL, HostId("native-android"))
            val recorder = NexoExecutionRecorder(store, request)
            val controller = AgentRunController()
            recorder.bindController(controller)
            recorder.start()
            controller.recordWorkflowChange(RunWorkflowChange("pending", RunEventType.WORKFLOW_UPDATE_STARTED, "plan_manage"))
            val result = NexoExecutionDiagnostics.inspect(store, store.find(request.runId)!!, null)
            assertEquals(1, result.getInt("unresolvedWorkflowEffects"))
            assertEquals(0, result.getInt("workflowRevisions"))
            assertTrue(result.getJSONArray("issues").toString().contains("UNRESOLVED_WORKFLOW_EFFECT"))
            recorder.finish(AgentRuntimeWire.RunResult("workflow-diagnostics", false, "", "interrupted"), false)
        }
    }

    @Test
    fun archivedCheckpointIsNeitherCorruptNorVerifiedAndMalformedSummaryIsRejected() {
        NexoExecutionStore(RuntimeEnvironment.getApplication()).use { store ->
            val request = RunRequest(RunId("archived"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"))
            val recorder = NexoExecutionRecorder(store, request)
            recorder.start()
            recorder.prepareInput(emptyList(), "PRIVATE_INPUT", 0)
            recorder.saveCheckpoint(listOf(ConversationMessage("assistant", "PRIVATE_ANSWER")), null)
            recorder.finish(AgentRuntimeWire.RunResult("archived", true, "done"), false)
            val now = System.currentTimeMillis()
            repeat(100) { index ->
                store.writableDatabase.execSQL(
                    "INSERT INTO execution_runs(run_id,request_json,admitted_request_json,state,created_at,updated_at) " +
                        "VALUES(?, '{}', '{}', 'SUCCEEDED', ?, ?)",
                    arrayOf<Any?>("new-$index", now + index + 1, now + index + 1),
                )
            }
            assertEquals(1, store.pruneExpiredCheckpoints(now + 15L * 24 * 60 * 60 * 1000))
            fun inspect() = NexoExecutionDiagnostics.inspect(store, store.find(request.runId)!!, null)
            val result = inspect()
            assertEquals("archived", result.getString("checkpointVerification"))
            assertFalse(result.getJSONArray("issues").toString().contains("CHECKPOINT_INVALID"))
            assertFalse(result.getJSONObject("checkpoint").getBoolean("digestVerified"))
            assertFalse(result.getBoolean("complete"))
            assertFalse(result.toString().contains("PRIVATE_"))
            store.writableDatabase.execSQL("UPDATE execution_checkpoint_summaries SET summary_json='broken'")
            val broken = inspect()
            assertEquals("invalid_content", broken.getString("checkpointVerification"))
            assertTrue(broken.getJSONArray("issues").toString().contains("CHECKPOINT_INVALID"))
        }
    }

    @Test
    fun comparisonUsesActualStoredEventsAndPrivateCheckpointWithoutLeakingContent() {
        NexoExecutionStore(RuntimeEnvironment.getApplication()).use { store ->
            val request = RunRequest(RunId("diagnostic-run"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"))
            val recorder = NexoExecutionRecorder(store, request)
            recorder.start()
            recorder.prepareInput(emptyList(), "PRIVATE_USER_TEXT", 1)
            recorder.record(AgentEvent.RoundStarted(1, 1))
            recorder.record(AgentEvent.ProviderRequestStarted(1))
            recorder.record(AgentEvent.ToolStarted(1, "tool", "read_file", "PRIVATE_ARGS"))
            recorder.record(AgentEvent.ToolFinished(1, "tool", "read_file", "PRIVATE_RESULT", 0, 0, true))
            recorder.saveCheckpoint(listOf(ConversationMessage("assistant", "PRIVATE_ANSWER")), null)
            recorder.finish(AgentRuntimeWire.RunResult("diagnostic-run", true, "done"), false)
            val metrics = MetricRun(
                "diagnostic-run",
                "diagnostic-run",
                "owner",
                "chat",
                "chat",
                "session",
                "",
                "",
                "",
                1,
                2,
                2,
                1,
                "succeeded",
                1,
                0,
                AgentRunMetrics(toolCalls = 1, requestAttempts = 1),
            )
            val report = NexoExecutionDiagnostics.report(store, listOf(metrics))
            val row = report.getJSONArray("runs").getJSONObject(0)
            assertEquals("valid", row.getString("checkpointVerification"))
            assertEquals("match", row.getString("metricsComparison"))
            assertEquals(0, row.getInt("unresolvedToolEffects"))
            assertTrue(row.getBoolean("inputImagesRequireReattach"))
            assertFalse(report.toString().contains("PRIVATE_"))
            assertEquals(NexoExecutionDiagnostics.RECOVERY_AUTHORITY, report.getString("recoveryAuthority"))
            assertTrue(report.getBoolean("recoveryEnabled"))
            assertFalse(report.getBoolean("fullComparisonComplete"))
            val missing = NexoExecutionDiagnostics.report(store, emptyList()).getJSONArray("runs").getJSONObject(0)
            assertEquals("missing", missing.getString("metricsComparison"))
            val wrong = NexoExecutionDiagnostics.report(store, listOf(metrics.copy(metrics = AgentRunMetrics(toolCalls = 2))))
            assertEquals(0, wrong.getInt("matchingMetricsRuns"))
        }
    }

    @Test
    fun corruptSnapshotAndUnknownEffectRemainExplicitlyUnverified() {
        NexoExecutionStore(RuntimeEnvironment.getApplication()).use { store ->
            val request = RunRequest(RunId("uncertain"), RunSource.AUTOMATION, RunMode.TASK, HostId("native-android"))
            val recorder = NexoExecutionRecorder(store, request)
            recorder.start()
            recorder.prepareInput(emptyList(), "fixture", 1)
            recorder.record(AgentEvent.ToolStarted(1, "tool", "write_file", "{}"))
            store.writableDatabase.execSQL("UPDATE execution_checkpoint_chunks SET body='corrupt'")
            val report = NexoExecutionDiagnostics.report(store, emptyList()).getJSONArray("runs").getJSONObject(0)
            assertEquals("corrupt", report.getString("checkpointVerification"))
            assertEquals(1, report.getInt("unresolvedToolEffects"))
            assertEquals(NexoExecutionDiagnostics.RECOVERY_AUTHORITY, report.getString("recoveryAuthority"))
        }
    }
}
