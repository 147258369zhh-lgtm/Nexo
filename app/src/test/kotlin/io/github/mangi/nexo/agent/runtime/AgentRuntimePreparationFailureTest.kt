package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.app.Application
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.db.NexoDatabase
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRuntimePreparationFailureTest {
    @Test
    fun failureWithoutCheckpointIsPersistedBeforeTerminalDelivery() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        val serviceController = Robolectric.buildService(AgentRuntimeService::class.java).create()
        try {
            val delivered = CountDownLatch(1)
            var storedBeforeDelivery = false
            val request = AgentRuntimeWire.RunRequest(
                runId = "preparation-failed",
                prompt = "测试请求",
                config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "test-key", model = "test-model", systemPrompt = ""),
                images = emptyList(),
                handoff = AgentRuntimeWire.EntryHandoff("preparation-failed", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"),
            )
            val run = RuntimeServiceRun(request, AgentRuntimeSession(request.runId, AgentRunController(), resultSink = {
                storedBeforeDelivery = runBlocking { AgentRuntimeResultStore.list(context) }.any { it.result.runId == request.runId }
                delivered.countDown()
            }))
            @Suppress("UNCHECKED_CAST")
            val execution = AgentRuntimeService::class.java.getDeclaredMethod("getExecution")
                .apply { isAccessible = true }.invoke(serviceController.get()) as RuntimeServiceExecution<RuntimeServiceRun>
            execution.failBeforeExecution(run, "无法准备请求")
            execution.failBeforeExecution(run, "重复终态")
            assertTrue(delivered.await(10, TimeUnit.SECONDS))
            assertTrue(storedBeforeDelivery)
            assertTrue(AgentRunCheckpointStore.list(context, NexoToolDescriptors::replayVerdict).isEmpty())
            assertEquals("无法准备请求", AgentRuntimeResultStore.list(context).single().result.error)
            AgentRuntimeResultStore.remove(context, request.runId)
            assertTrue(AgentRuntimeResultStore.list(context).isEmpty())
        } finally {
            serviceController.destroy()
            NexoDatabase.closeForTests()
        }
    }
}
