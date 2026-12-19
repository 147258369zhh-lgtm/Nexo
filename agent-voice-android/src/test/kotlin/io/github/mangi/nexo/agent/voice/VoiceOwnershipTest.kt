package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.agent.model.LocalEngineSlotArbiter
import io.github.mangi.nexo.agent.overlay.OverlayHost
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.*
import org.junit.Test

class VoiceOwnershipTest {
    private val composer = VoiceSessionSurface.CHAT_COMPOSER
    private val assistant = VoiceSessionSurface.ASSISTANT_OVERLAY
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val arbiter = LocalEngineSlotArbiter(emptyMap(), scope)
    private val registry = SpeechVendorRegistry()
    private fun engine(cleanup: CoroutineScope = scope) =
        VoiceSessionEngine({ arbiter }, OverlayHost { false }, registry, cleanup, aecAvailability = { false })

    @Test fun delayedDetachCannotRetireReplacementWithSameOwner() = runBlocking {
        val tasks = ArrayDeque<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.addLast(block) }
        }
        val engine = engine(CoroutineScope(dispatcher))
        engine.attachSurface(composer, "owner")
        engine.reserveLocalVoiceSlot("owner")
        engine.detachSurface("owner")
        val current = engine.reserveLocalVoiceSlot("owner")
        assertTrue(tasks.isNotEmpty())
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
        assertEquals(listOf(current), arbiter.state.value.voiceReservations)
        engine.release()
    }

    @Test fun preemptionClosesPreviousRealtimeOnly() = runBlocking {
        val engine = engine()
        val first = TestSession("first")
        val second = TestSession("second")
        register { first }
        engine.openRealtimeSession(composer, "a", RealtimeVoiceSessionConfig())
        register { second }
        engine.openRealtimeSession(assistant, "b", RealtimeVoiceSessionConfig())
        assertEquals(1, first.closeCount)
        assertEquals(0, second.closeCount)
        engine.release()
        assertEquals(1, second.closeCount)
    }

    @Test fun lateProviderCannotReclaimReusedOwnerAfterDetach() = runBlocking {
        val engine = engine()
        val opening = CompletableDeferred<Unit>()
        val stale = TestSession("stale")
        register { opening.await(); stale }
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { engine.openRealtimeSession(composer, "same", RealtimeVoiceSessionConfig(), reserveExclusiveLocalSlot = true) }
        }
        engine.detachSurface("same")
        engine.attachSurface(assistant, "same")
        val replacement = engine.reserveLocalVoiceSlot("same")
        opening.complete(Unit)
        assertTrue(pending.await().exceptionOrNull() is CancellationException)
        assertEquals(1, stale.closeCount)
        assertEquals(listOf(replacement), arbiter.state.value.voiceReservations)
        engine.release()
    }

    @Test fun providerFailureReleasesExclusiveReservation() = runBlocking {
        val engine = engine()
        register { error("open failed") }
        val result = runCatching {
            engine.openRealtimeSession(composer, "owner", RealtimeVoiceSessionConfig(), reserveExclusiveLocalSlot = true)
        }
        assertEquals("open failed", result.exceptionOrNull()?.message)
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())
        assertNull(engine.state.value.localVoiceReservation)
    }

    private fun register(open: suspend () -> RealtimeVoiceSession) {
        registry.registerRealtimeProvider(object : RealtimeVoiceProvider {
            override val id = "test"
            override val displayName = id
            override fun isAvailable() = true
            override suspend fun openSession(config: RealtimeVoiceSessionConfig) = open()
        })
    }

    private class TestSession(override val sessionId: String) : RealtimeVoiceSession {
        var closeCount = 0
        override val providerId = "test"
        override val events = emptyFlow<RealtimeVoiceEvent>()
        override suspend fun sendAudioIn(pcmChunk: ByteArray) = Unit
        override suspend fun commitAudioIn() = Unit
        override suspend fun cancelBargeIn(reason: String) = Unit
        override suspend fun close() { closeCount++ }
    }
}
