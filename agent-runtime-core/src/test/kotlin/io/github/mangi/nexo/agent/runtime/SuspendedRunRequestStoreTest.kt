package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.agent.model.ModelConfig
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SuspendedRunRequestStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val dir get() = File(context.noBackupFilesDir, "suspended-runs")
    private fun request(id: String) = AgentRuntimeWire.RunRequest(
        runId = id, prompt = "request-$id", config = ModelConfig(
            baseUrl = "https://example.invalid", apiKey = "", model = "local", systemPrompt = "",
        ), images = emptyList(), onDeviceOnly = true,
    )

    @Test fun ownerAndPrivacySurviveCollidingHistoricalKeys() {
        val left = request("run:a")
        val right = request("run_a")
        assertTrue(SuspendedRunRequestStore.save(context, left))
        assertTrue(SuspendedRunRequestStore.save(context, right))
        assertEquals(left.prompt, SuspendedRunRequestStore.load(context, left.runId)?.prompt)
        assertEquals(right.prompt, SuspendedRunRequestStore.load(context, right.runId)?.prompt)
        SuspendedRunRequestStore.delete(context, left.runId)
        assertNull(SuspendedRunRequestStore.load(context, left.runId))
        assertTrue(requireNotNull(SuspendedRunRequestStore.load(context, right.runId)).onDeviceOnly)
    }

    @Test fun legacySnapshotCanOnlyBeReadAndRemovedByItsOwner() {
        val old = request("run:a")
        dir.mkdirs()
        val legacy = File(dir, "run_a.json")
        legacy.writeText(JSONObject(SuspendedRunRequestStore.encodeRunRequestJson(old))
            .put("canonicalRunId", "run_a").toString())
        assertFalse(SuspendedRunRequestStore.exists(context, "run_a"))
        assertTrue(SuspendedRunRequestStore.save(context, request("run_a")))
        assertEquals(old.prompt, SuspendedRunRequestStore.load(context, old.runId)?.prompt)
        SuspendedRunRequestStore.delete(context, "run_a")
        assertTrue(legacy.isFile)
        assertEquals(old.prompt, SuspendedRunRequestStore.load(context, old.runId)?.prompt)
        SuspendedRunRequestStore.delete(context, old.runId)
        assertFalse(legacy.exists())
    }

    @Test fun snapshotCannotFallBackToAnUnrestrictedSubmission() {
        val source = SuspendedRunRequestStore.encodeRunRequestJson(request("run-a"))
        val owner = LegacyRunIds.runId("run-a")
        assertNull(SuspendedRunRequestStore.decodeSubmission("metadata only", owner))
        assertTrue(runCatching { SuspendedRunRequestStore.decodeSubmission("{\"rawRunId\":", owner) }.isFailure)
        assertTrue(requireNotNull(SuspendedRunRequestStore.decodeSubmission(source, owner)).onDeviceOnly)
        for (invalid in listOf(JSONObject(source).put("resumeFromApproval", true), JSONObject(source).put("resumedFromRunId", "other"))) {
            assertThrows(IllegalArgumentException::class.java) {
                SuspendedRunRequestStore.decodeSubmission(invalid.toString(), owner)
            }
        }
        assertTrue(runCatching { SuspendedRunRequestStore.decodeSubmission(source, LegacyRunIds.runId("run-b")) }.isFailure)
        val invalid = JSONObject(source).put("onDeviceOnly", "bad").toString()
        assertTrue(runCatching { SuspendedRunRequestStore.decodeSubmission(invalid, owner) }.isFailure)
        assertNull(SuspendedRunRequestStore.decodeSubmission("""{"prompt":"normal"}""", owner))
    }

    @Test fun validIdContainingTemporaryMarkerIsNotPrunedAfterOneMinute() {
        val item = request("run.tmp.a")
        assertTrue(SuspendedRunRequestStore.save(context, item, 100_000L))
        val saved = File(dir, "run.tmp.a.json")
        assertTrue(saved.setLastModified(1_000L))
        SuspendedRunRequestStore.pruneExpired(context, nowMs = 110_000L)
        assertTrue(SuspendedRunRequestStore.exists(context, item.runId))
    }
}
