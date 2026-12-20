package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Handler
import android.os.Looper
import io.github.mangi.nexo.agent.model.AgentModelResponse
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeServiceControlsTest {
    private class Run(request: AgentRuntimeWire.RunRequest) : RuntimeRunHandle<AgentRuntimeSession>(
        request, AgentRuntimeSession(request.runId, testRunController()), null, {},
    )

    private val runs = RuntimeRunRegistry<Run>()
    private val executor = Executors.newSingleThreadExecutor()
    private val ingress = RuntimeIngressQueue(executor)
    private var state = GuiControlCoordinator.State()
    private var shown: Run? = null
    private var completed: CompletedRunContext? = null
    private val starts = mutableListOf<AgentRuntimeWire.RunRequest>()
    private val events = mutableListOf<String>()
    private val controls = RuntimeServiceControls(
        runs, ingress, Handler(Looper.getMainLooper()), { state }, { shown }, { completed }, { starts += it },
    )

    @After fun close() = ingress.shutdown()

    private fun admit(id: String, quiet: Boolean = false): Run {
        val request = AgentRuntimeWire.RunRequest(
            runId = id, prompt = "text", images = emptyList(), quietProgress = quiet,
            config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "test", systemPrompt = ""),
            handoff = AgentRuntimeWire.EntryHandoff(id, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, AgentUiHandoffPayload(id).toJson()),
        )
        val run = (runs.admit(request) { Run(request) } as RuntimeRunRegistry.Admission.Accepted).run
        run.prepared(request)
        return run
    }

    private fun send(id: String, text: String) = controls.supplement(
        id, text, { events += "blur" }, { run, event -> events += "${run.runId}:${event.index}:${event.text}" },
        { events += "finishing" }, { events += "unavailable" },
    )

    @Test fun liveSupplementOnlyClearsFocusAfterOwnershipChecks() {
        shown = admit("live")
        send("other", "ignore")
        send("live", "  ")
        state = GuiControlCoordinator.State(userPaused = true)
        send("live", "ignore")
        assertTrue(events.isEmpty())
        state = state.copy(ownerRunId = "live")
        send("live", " next ")
        send("live", "x".repeat(12_001))
        assertEquals(listOf("blur", "live:1:next", "blur", "finishing"), events)
        assertTrue(starts.isEmpty())
    }

    @Test fun onlyCompletedUiChatCanStartANewRun() {
        val run = admit("chat")
        shown = run
        assertTrue(run.session.complete(AgentRuntimeWire.RunResult("chat", true, "done")))
        val response = AgentModelResponse.Text("done")
        completed = CompletedRunContext(run.request.copy(handoff = null), response)
        send("chat", "blocked")
        completed = CompletedRunContext(run.request.copy(operation = AgentRuntimeWire.OP_DIRECT_MEDIA), response)
        send("chat", "blocked")
        assertEquals(listOf("blur", "unavailable", "blur", "unavailable"), events)
        assertTrue(starts.isEmpty())
        completed = CompletedRunContext(run.request, response)
        send("chat", " next ")
        val next = starts.single()
        assertEquals("next", next.prompt)
        assertEquals("chat", next.modelSessionId)
        assertTrue(next.runId != run.runId)
    }

    @Test fun quietControlTracksOwnerAndRetainsOnlyPausedFallback() {
        val quiet = admit("quiet", quiet = true)
        val visible = admit("visible")
        shown = quiet
        state = GuiControlCoordinator.State(quiet.runId)
        assertTrue(controls.keepScreenOn())
        assertTrue(controls.acceptsQuietAction("quiet", false))
        assertFalse(controls.acceptsQuietAction("quiet", true))
        assertFalse(controls.acceptsQuietAction("visible", false))
        assertEquals(2, controls.progress().activeCount)
        assertSame(visible, controls.progress().visibleRun)
        assertTrue(quiet.session.complete(AgentRuntimeWire.RunResult("quiet", true, "done")))
        assertFalse(controls.keepScreenOn())
        assertNull(controls.progress().quietRunId)
        state = GuiControlCoordinator.State(userPaused = true)
        val progress = controls.progress()
        assertEquals(1, progress.activeCount)
        assertFalse(progress.visiblePaused)
        assertEquals("quiet", progress.quietRunId)
        assertTrue(controls.acceptsQuietAction("quiet", true))
        state = state.copy(ownerRunId = visible.runId)
        assertFalse(controls.acceptsQuietAction("quiet", true))
        assertTrue(controls.progress().visiblePaused)
    }

    @Test fun resultRequiresTheLastOwnerAndShutdownReleasesEveryDisplayOnce() {
        val first = admit("first")
        val next = admit("next")
        shown = first
        val acquired = AgentEvent.GuiControlChanged(GuiControlStatus.Acquired)
        controls.recordControl(first, acquired)
        assertTrue(controls.canDisplay(first, state))
        assertTrue(controls.canDismissResult(first))
        assertFalse(controls.canDisplay(first, state.copy(userPaused = true)))
        assertFalse(controls.canDisplay(first, state.copy(ownerRunId = next.runId)))
        controls.recordControl(next, acquired)
        assertFalse(controls.canDisplay(first, state))
        assertFalse(controls.canDismissResult(first))
        assertEquals(listOf("next", "preview", "first"), controls.ownersToRelease(listOf(next), "next", "preview").toList())
        assertEquals(setOf("first"), controls.ownersToRelease(emptyList(), " ", ""))
    }

    @Test fun stopChecksLiveRunOnIngressAndDismissesOnlyIfStillIdleOnMain() {
        fun stop(id: String?) = controls.requestStop(id, { events += "cancel:$it" }, { events += "dismiss" })
        stop(null)
        val run = admit("live")
        shown = run
        stop(null)
        stop("live")
        executor.submit {}.get(5, TimeUnit.SECONDS)
        assertEquals(listOf("dismiss"), events)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("dismiss", "cancel:live"), events)
        assertSame(run, runs.finish("live", run.session))
        stop("live")
        executor.submit {}.get(5, TimeUnit.SECONDS)
        state = state.copy(userPaused = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, events.size)
        state = GuiControlCoordinator.State()
        stop("stale")
        stop("live")
        executor.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("dismiss", "cancel:live", "dismiss"), events)
    }
}
