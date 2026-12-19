package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import io.github.mangi.nexo.agent.model.ModelConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeIpcOwnershipTest {
    @Test fun attachmentAndActiveQueriesUseTheCurrentOwnersSource() = runBlocking {
        val runs = RuntimeRunRegistry<RuntimeServiceRun>()
        val main = Looper.getMainLooper()
        val runId = "shared-id"
        fun admit(source: String): RuntimeServiceRun {
            val request = AgentRuntimeWire.RunRequest(
                runId = runId, prompt = "test", images = emptyList(),
                config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "fixture", systemPrompt = ""),
                handoff = AgentRuntimeWire.EntryHandoff(runId, source, "scope"),
            )
            return (runs.admit(request) {
                RuntimeServiceRun(request, AgentRuntimeSession(runId, AgentRunController()))
            } as RuntimeRunRegistry.Admission.Accepted).run
        }
        val prior = admit("xiaoai")
        assertSame(prior, runs.finish(runId, prior.session))
        val current = admit("breeno")
        val ipc = RuntimeServiceIpcSupport(
            RuntimeEnvironment.getApplication(), this, Handler(main), runs, GuiControlCoordinator(),
            { false }, { throw AssertionError("Unexpected cancel") },
        )
        val attachments = mutableListOf<Boolean>()
        val visible = mutableListOf<List<String>>()
        val receiver = Messenger(Handler(main) { msg ->
            when (msg.what) {
                AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE ->
                    attachments.add(AgentRuntimeWire.attachRunSucceeded(msg.data))
                AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS_RESPONSE ->
                    visible.add(AgentRuntimeWire.activeRunsFromBundle(msg.data).map { it.runId })
                else -> throw AssertionError("Unexpected response")
            }
            true
        })
        try {
            for (source in listOf("xiaoai", "breeno", null)) {
                ipc.attachRun(runId, receiver, source)
                ipc.sendActiveRuns(receiver, source)
            }
            shadowOf(main).idle()
            assertEquals(listOf(false, true, true), attachments)
            assertEquals(listOf(emptyList(), listOf(runId), listOf(runId)), visible)
        } finally {
            ipc.shutdown()
            runs.finish(runId, current.session)
        }
    }
}
