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
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRuntimeConnectionRecoveryTest {
    private class Host(private val accepted: Boolean = true) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val connections = CopyOnWriteArrayList<ServiceConnection>()
        val unbound = CopyOnWriteArrayList<ServiceConnection>()
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            connections.add(connection)
            return accepted
        }
        override fun unbindService(connection: ServiceConnection) { unbound.add(connection) }
    }

    @Test fun declinedBindReleasesItsRegistrationExactlyOnce() = runBlocking {
        val host = Host(accepted = false)
        val owner = AgentRuntimeConnection(host.packageName)
        repeat(2) { index ->
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                owner.acquireSuspend(host, AndroidAgentLogger)
            }
            await { host.connections.size == index + 1 }
            assertNull(withTimeout(2_000) { pending.await() })
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(host.connections.toList(), host.unbound.toList())
        }
    }

    @Test fun timedOutRegistrationCannotPoisonNextBindOrAcceptStaleCallback() {
        val host = Host()
        val owner = AgentRuntimeConnection(host.packageName, bindTimeoutMs = 400)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit<AgentRuntimeConnection.Lease?> { owner.acquire(host, AndroidAgentLogger) }
            await { host.connections.size == 1 }
            assertNull(first.get(2, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(host.connections[0]), host.unbound.toList())

            val next = executor.submit<AgentRuntimeConnection.Lease?> { owner.acquire(host, AndroidAgentLogger) }
            await { host.connections.size == 2 }
            val stale = Messenger(Handler(Looper.getMainLooper()))
            val valid = Messenger(Handler(Looper.getMainLooper()))
            val component = ComponentName(host, "Runtime")
            host.connections[0].onServiceConnected(component, stale.binder)
            host.connections[1].onServiceConnected(component, valid.binder)
            val lease = next.get(2, TimeUnit.SECONDS)!!
            assertSame(valid.binder, lease.binder)
            lease.close()
            host.connections[1].onBindingDied(component)
            shadowOf(Looper.getMainLooper()).idle()
        } finally { executor.shutdownNow() }
    }

    @Test fun interruptedWaitReleasesItsRegistrationWithoutBlockingNextAttempt() {
        val host = Host()
        val owner = AgentRuntimeConnection(host.packageName)
        val interrupted = java.util.concurrent.atomic.AtomicBoolean()
        val thread = Thread {
            try { owner.acquire(host, AndroidAgentLogger) }
            catch (_: InterruptedException) { interrupted.set(true) }
        }
        thread.start()
        await { host.connections.size == 1 }
        thread.interrupt()
        thread.join(2_000)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(thread.isAlive)
        assertTrue(interrupted.get())
        assertEquals(host.connections.toList(), host.unbound.toList())
    }

    @Test fun disconnectedLastLeaseIsReleasedBeforeANewRegistrationCanBeUsed() {
        val host = Host()
        val owner = AgentRuntimeConnection(host.packageName)
        val executor = Executors.newSingleThreadExecutor()
        val component = ComponentName(host, "Runtime")
        try {
            val first = executor.submit<AgentRuntimeConnection.Lease?> { owner.acquire(host, AndroidAgentLogger) }
            await { host.connections.size == 1 }
            host.connections[0].onServiceConnected(component, Messenger(Handler(Looper.getMainLooper())).binder)
            val oldLease = first.get(2, TimeUnit.SECONDS)!!
            host.connections[0].onServiceDisconnected(component)
            oldLease.close()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(host.connections[0]), host.unbound.toList())

            val next = executor.submit<AgentRuntimeConnection.Lease?> { owner.acquire(host, AndroidAgentLogger) }
            await { host.connections.size == 2 }
            val valid = Messenger(Handler(Looper.getMainLooper()))
            host.connections[1].onServiceConnected(component, valid.binder)
            val nextLease = next.get(2, TimeUnit.SECONDS)!!
            oldLease.close()
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(valid.binder, nextLease.binder)
            assertEquals(1, host.unbound.size)
            nextLease.close()
            host.connections[1].onBindingDied(component)
            shadowOf(Looper.getMainLooper()).idle()
        } finally { executor.shutdownNow() }
    }

    @Test fun suspendRuntimeConnectionNeverReturnsStaleMessengerAfterDisconnectRace() = runBlocking {
        val host = Host()
        val owner = AgentRuntimeConnection(host.packageName, bindTimeoutMs = 2_000L)
        val component = ComponentName(host, "Runtime")
        // Start UNDISPATCHED on the runBlocking event loop so acquire() suspends at deferred.await(),
        // then onServiceConnected + onServiceDisconnected both execute before acquire() resumes.
        val acquired = async(start = CoroutineStart.UNDISPATCHED) {
            owner.acquireSuspend(host, AndroidAgentLogger)
        }
        await { host.connections.size == 1 }
        val connection = host.connections[0]
        val deadMessenger = Messenger(Handler(Looper.getMainLooper()))
        connection.onServiceConnected(component, deadMessenger.binder)
        connection.onServiceDisconnected(component)
        val lease = withTimeout(3_000L) { acquired.await() }
        // Because attempt.messenger became null on disconnect, Owner must NOT return the dead messenger.
        assertNull("Disconnected attempt must never yield a stale Messenger lease", lease)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun cancelledWaiterCannotTearDownSharedBindingOrStealAnotherLease() = runBlocking {
        val host = Host()
        val owner = AgentRuntimeConnection(host.packageName)
        val executor = Executors.newSingleThreadExecutor()
        val component = ComponentName(host, "Runtime")
        try {
            val abandoned = async(start = CoroutineStart.UNDISPATCHED) {
                owner.acquireSuspend(host, AndroidAgentLogger)
            }
            val active = async(start = CoroutineStart.UNDISPATCHED) {
                owner.acquireSuspend(host, AndroidAgentLogger)
            }
            val blocking = executor.submit<AgentRuntimeConnection.Lease?> { owner.acquire(host, AndroidAgentLogger) }
            await { host.connections.size == 1 }
            abandoned.cancelAndJoin()
            val target = Messenger(Handler(Looper.getMainLooper()))
            host.connections.single().onServiceConnected(component, target.binder)
            val first = requireNotNull(withTimeout(2_000) { active.await() })
            val second = requireNotNull(blocking.get(2, TimeUnit.SECONDS))
            assertSame(target.binder, first.binder)
            assertSame(first.binder, second.binder)
            first.close()
            first.close()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(host.unbound.isEmpty())
            second.close()
            host.connections.single().onBindingDied(component)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(host.connections.toList(), host.unbound.toList())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun replacementConnectionCannotSatisfyAnEarlierSignal() = runBlocking {
        val host = Host()
        val owner = AgentRuntimeConnection(host.packageName)
        val old = async(start = CoroutineStart.UNDISPATCHED) { owner.acquireSuspend(host, AndroidAgentLogger) }
        await { host.connections.size == 1 }
        val connection = host.connections.single()
        val component = ComponentName(host, "Runtime")
        connection.onServiceConnected(component, Messenger(Handler(Looper.getMainLooper())).binder)
        connection.onServiceDisconnected(component)
        val replacement = Messenger(Handler(Looper.getMainLooper()))
        connection.onServiceConnected(component, replacement.binder)
        assertNull(withTimeout(2_000) { old.await() })
        val current = requireNotNull(owner.acquireSuspend(host, AndroidAgentLogger))
        assertSame(replacement.binder, current.binder)
        current.close()
        connection.onBindingDied(component)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
        assertTrue(condition())
    }
}
