package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.AgentRunProgressPolicy
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QuietAutomationProgressTest {
    @Test fun legacyTasksAreNotQuietAndSavedFlagIsLocalToEachTask() {
        assertFalse(AutomationSpec.parse("{}").quietProgress)
        val legacy = JSONObject(AutomationSpec().json()).apply { remove("quietProgress") }.toString()
        assertFalse(AutomationSpec.parse(legacy).quietProgress)
        val saved = AutomationSpec(quietProgress = true)
        assertTrue(AutomationSpec.parse(saved.json()).quietProgress)
        assertTrue(AutomationSpec.parse(saved.copy(allowedTools = listOf("get_current_context")).json()).quietProgress)
        assertFalse(AutomationSpec.parse(JSONObject(saved.json()).put("quietProgress", "true").toString()).quietProgress)
    }

    @Test fun quietAndVertexSurviveTheWireButExternalClientsCannotSuppressProgress() {
        val original = AgentRuntimeWire.RunRequest("quiet-fixture", "run", ModelConfig(
            baseUrl = "https://aiplatform.googleapis.com/v1", apiKey = "fixture", model = "gemini-3-flash-preview",
            systemPrompt = "", geminiEndpointMode = GeminiEndpointMode.VERTEX_EXPRESS,
        ), images = emptyList(), quietProgress = true)
        val request = AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(original))
        assertEquals(GeminiEndpointMode.VERTEX_EXPRESS, request.config.geminiEndpointMode)
        assertTrue(AgentRuntimeRequestConfigResolver.constrainPresentation(request, true).quietProgress)
        assertFalse(AgentRuntimeRequestConfigResolver.constrainPresentation(request, false).quietProgress)
        val old = AgentRuntimeWire.toLegacyBundle(original).apply { remove("quiet_progress"); remove("gemini_endpoint_mode") }
        assertFalse(AgentRuntimeWire.runRequestFromBundle(old).quietProgress)
        assertEquals(GeminiEndpointMode.AI_STUDIO, AgentRuntimeWire.runRequestFromBundle(old).config.geminiEndpointMode)
    }

    @Test fun quietOwnerNeverShadowsAnOrdinaryRunOrHidesNecessaryControls() {
        data class Run(val id: String, val quiet: Boolean)
        val quiet = Run("quiet", true)
        val ordinary = Run("regular", false)
        val other = Run("presented-owner", false)
        fun displayed(runs: List<Run>, owner: String?) = AgentRunProgressPolicy.visibleRun(runs, owner, Run::id, Run::quiet)
        assertEquals(ordinary, displayed(listOf(quiet, ordinary), quiet.id))
        assertEquals(other, displayed(listOf(quiet, ordinary, other), other.id))
        assertNull(displayed(listOf(quiet), quiet.id))
        assertTrue(AgentRunProgressPolicy.hideAmbientOverlay(quiet = true, needsUserControl = false))
        assertFalse(AgentRunProgressPolicy.hideAmbientOverlay(quiet = true, needsUserControl = true))
        assertFalse(AgentRunProgressPolicy.hideAmbientOverlay(quiet = false, needsUserControl = false))
        val generic = RunProgressPresentation.NotificationKey("same text", "", false, null)
        assertNotEquals(generic, generic.copy(promoted = true))
        assertNotEquals(generic, generic.copy(guiAction = RunProgressPresentation.GuiAction(quiet.id, false)))
    }
}
