package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRuntimeClientCancellationTest {
    @Test fun cancellationDuringStagingDoesNotStartOrCancelTheRunId() = runBlocking {
        val main = Looper.getMainLooper()
        val messages = mutableListOf<Int>()
        val service = Messenger(Handler(main) { messages += it.what; true })
        val host = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            lateinit var call: Job
            lateinit var registration: ServiceConnection
            var unbound = 0
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                registration = connection
                connection.onServiceConnected(ComponentName(this, "Runtime"), service.binder)
                return true
            }
            override fun getCacheDir(): File {
                call.cancel()
                return super.getCacheDir()
            }
            override fun unbindService(connection: ServiceConnection) { unbound++ }
        }
        val client = AgentRuntimeClient(host, AndroidAgentLogger, AgentRuntimeConnection(host.packageName))
        val request = AgentRuntimeWire.RunRequest(
            runId = "cancel-before-wire", prompt = "hello", images = emptyList(),
            config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "fixture", systemPrompt = ""),
        )
        val runner = launch(start = CoroutineStart.UNDISPATCHED) {
            host.call = requireNotNull(coroutineContext[Job])
            client.runSuspend(request, onEvent = {})
        }
        shadowOf(main).idle()
        withTimeout(2_000) { runner.join() }
        assertTrue(runner.isCancelled)
        host.registration.onBindingDied(ComponentName(host, "Runtime"))
        shadowOf(main).idle()
        assertEquals(1, host.unbound)
        assertTrue("Unexpected messages sent: $messages", messages.isEmpty())
    }
}
