package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
class RuntimeBackupAdmissionTest {
    @Test fun backupRequiresAnExplicitlyEmptySnapshot() {
        val main = Looper.getMainLooper()
        val pending = ArrayDeque(listOf(
            Bundle(),
            AgentRuntimeWire.activeRunsToBundle(listOf(AgentRuntimeWire.ActiveRunSnapshot("run", "scope"))),
            AgentRuntimeWire.activeRunsToBundle(emptyList()),
        ))
        val service = Messenger(Handler(main) { msg ->
            assertEquals(AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS, msg.what)
            msg.replyTo.send(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS_RESPONSE).apply {
                data = pending.removeFirst()
            })
            true
        })
        val host = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            lateinit var registration: ServiceConnection
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                registration = connection
                connection.onServiceConnected(ComponentName(this, "Runtime"), service.binder)
                return true
            }
            override fun unbindService(connection: ServiceConnection) = Unit
        }
        val worker = Executors.newSingleThreadExecutor()
        try {
            for (shouldAllow in listOf(false, false, true)) {
                val future = worker.submit<Throwable?> {
                    runCatching { runBlocking { NexoBackupOperations.requireIdle(host) } }.exceptionOrNull()
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!future.isDone && System.nanoTime() < deadline) {
                    shadowOf(main).idle()
                    Thread.sleep(2)
                }
                val failure = future.get(1, TimeUnit.SECONDS)
                if (shouldAllow) assertNull(failure) else {
                    assertTrue(failure is IllegalStateException)
                    assertEquals("Agent 正在运行或状态不可用，稍后重试", failure?.message)
                }
            }
            assertTrue(pending.isEmpty())
        } finally {
            worker.shutdownNow()
            host.registration.onBindingDied(ComponentName(host, "Runtime"))
            shadowOf(main).idle()
        }
    }
}
