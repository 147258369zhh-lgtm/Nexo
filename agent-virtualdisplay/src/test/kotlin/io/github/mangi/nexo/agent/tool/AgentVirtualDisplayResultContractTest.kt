package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayBackend
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLifecycle
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentVirtualDisplayResultContractTest {
    @Test
    fun observationPreservesActionAndMarksMissingComponentsExplicitly() {
        val action = JSONObject().put("ok", true).put("tool", "tap")
        val ocr = JSONObject().put("text", "测试").put("source", "mlkit_offline")
        val tree = JSONObject().put("observation_id", "obs-1")
        val result = AgentVirtualDisplayResultContract.addObservation(action, ocr, tree, true)
        assertTrue(result.getBoolean("ok"))
        val observation = result.getJSONObject("observation")
        assertEquals("测试", observation.getJSONObject("ocr").getString("text"))
        assertEquals("obs-1", observation.getJSONObject("ui_tree").getString("observation_id"))
        assertTrue(observation.getBoolean("screenshot_available"))

        AgentVirtualDisplayResultContract.addObservation(action, null, null, false)
        val missing = action.getJSONObject("observation")
        assertTrue(missing.isNull("ocr"))
        assertTrue(missing.isNull("ui_tree"))
        assertFalse(missing.getBoolean("screenshot_available"))
    }

    @Test
    fun interventionNeverAdvertisesInputReady() {
        val snapshot = VirtualDisplaySnapshot(
            active = true,
            lifecycle = VirtualDisplayLifecycle.ACTIVE,
            lastFrameAtElapsedMs = 1,
            interventionReason = VirtualDisplayInterventionReason.CAPTCHA,
        )
        assertTrue(snapshot.canTryInput)
        val result = AgentVirtualDisplayResultContract.addReadiness(JSONObject(), snapshot)
        assertFalse(result.getBoolean("input_ready"))
    }
    @Test
    fun knownLaunchFailureKeepsDiagnosticCodeAndUserMessage() {
        val result = JSONObject(AgentVirtualDisplayResultContract.failure("LAUNCH_UNCONFIRMED"))
        assertFalse(result.getBoolean("ok"))
        assertEquals("LAUNCH_UNCONFIRMED", result.getString("code"))
        assertEquals("启动结果未确认，请先检查画面，不要重复启动；本次未切换到主屏。", result.getString("message"))
    }

    @Test
    fun unknownFailureKeepsGenericGuidanceAndSnapshotReadiness() {
        val snapshot = VirtualDisplaySnapshot(
            active = true,
            lifecycle = VirtualDisplayLifecycle.ACTIVE,
            sessionId = "session-1",
            ownerRunId = "run-1",
            backend = VirtualDisplayBackend.ROOT_BRIDGE,
            failureReason = "DISPLAY_OR_BRIDGE_LOST",
            userControlling = true,
        )
        val result = JSONObject(AgentVirtualDisplayResultContract.failure("VIRTUAL_DISPLAY_LAUNCH_FAILED", snapshot))
        assertEquals("VIRTUAL_DISPLAY_LAUNCH_FAILED", result.getString("code"))
        assertEquals("虚拟屏启动未完成，请检查应用、连接或当前会话；本次未切换到主屏。", result.getString("message"))
        assertEquals("waiting_for_frame", result.getString("readiness"))
        assertEquals("DISPLAY_OR_BRIDGE_LOST", result.getString("display_failure"))
        assertFalse(result.getBoolean("input_ready"))
        assertEquals("root_bridge", result.getString("backend"))
        assertEquals("session-1", result.getString("session_id"))
    }

    @Test
    fun readinessMarksUnconfirmedInteractiveInputUnavailable() {
        val snapshot = VirtualDisplaySnapshot(
            active = true,
            lifecycle = VirtualDisplayLifecycle.ACTIVE,
            backend = VirtualDisplayBackend.IN_PROCESS,
            sessionId = "s2",
            lastFrameAtElapsedMs = 10,
            failureReason = "LAUNCH_UNCONFIRMED",
        )
        val result = AgentVirtualDisplayResultContract.addReadiness(JSONObject().put("ok", true), snapshot)
        assertEquals("unavailable", result.getString("readiness"))
        assertFalse(result.getBoolean("input_ready"))
    }

    @Test
    fun healthySnapshotReportsReadyButManualTakeoverBlocksInput() {
        val snapshot = VirtualDisplaySnapshot(
            active = true,
            lifecycle = VirtualDisplayLifecycle.ACTIVE,
            backend = VirtualDisplayBackend.IN_PROCESS,
            sessionId = "s3",
            lastFrameAtElapsedMs = 10,
        )
        val ready = AgentVirtualDisplayResultContract.addReadiness(JSONObject(), snapshot)
        assertEquals("ready", ready.getString("readiness"))
        assertTrue(ready.getBoolean("input_ready"))
        assertTrue(ready.has("session_id"))
    }
}
