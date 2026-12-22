package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import okhttp3.Request
import io.github.mangi.nexo.agent.model.LocalEngineSlotArbiter
import io.github.mangi.nexo.agent.overlay.OverlayHost
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeRealtimeVoiceProviderTest {
    @Test fun rejectsUnsupportedAudioBeforeReadingCredentials() = runBlocking {
        var credentialRequested = false
        val provider = NativeRealtimeVoiceProvider(
            NativeRealtimeVoiceProvider.Service.OPENAI_REALTIME, "gpt-realtime", this,
        ) { credentialRequested = true; "unused" }
        val failure = runCatching { provider.openSession(RealtimeVoiceSessionConfig()) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertFalse(credentialRequested)
    }

    @Test fun blankModelIsUnavailable() = runBlocking {
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.GEMINI_LIVE, "", this) { "unused" }
        assertFalse(provider.isAvailable())
    }

    @Test fun nativeCallEnablesServerVadWithoutChangingRegularSessions() = runBlocking {
        suspend fun setup(metadata: Map<String, String>): JSONObject {
            val socket = FakeSocket()
            val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.OPENAI_REALTIME,
                "gpt-realtime", this, { "secret" }) { socket }
            val opening = async { provider.openSession(RealtimeVoiceSessionConfig(sampleRateHz = 24_000, metadata = metadata)) }
            socket.awaitSent(1)
            val session = JSONObject(socket.sent[0]).getJSONObject("session")
            socket.receive("""{"type":"session.updated"}""")
            opening.await().close()
            return session
        }
        val live = setup(mapOf("nexo_native_call_server_vad" to "true")).getJSONObject("audio").getJSONObject("input")
        assertEquals("server_vad", live.getJSONObject("turn_detection").getString("type"))
        assertFalse(live.has("transcription"))
        assertTrue(setup(emptyMap()).getJSONObject("audio").getJSONObject("input").isNull("turn_detection"))
    }

    @Test fun geminiLifecycleUsesManualTurnsAndParsesEvents() = runBlocking {
        val socket = FakeSocket()
        var request: Request? = null
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.GEMINI_LIVE, "live", this, { "secret" }) {
            request = it
            socket
        }
        val opening = async { provider.openSession(RealtimeVoiceSessionConfig(systemInstruction = "help")) }
        socket.awaitSent(1)
        val setup = JSONObject(socket.sent[0]).getJSONObject("setup")
        assertEquals("models/live", setup.getString("model"))
        assertFalse(setup.has("tools"))
        assertEquals("secret", request!!.header("x-goog-api-key"))
        socket.receive("""{"setupComplete":{}}""")
        val session = opening.await()
        val events = async { withTimeout(3000) { session.events.take(5).toList() } }
        session.sendAudioIn(byteArrayOf(1, 2))
        session.commitAudioIn()
        assertTrue(JSONObject(socket.sent[1]).getJSONObject("realtimeInput").has("activityStart"))
        assertEquals("AQI=", JSONObject(socket.sent[2]).getJSONObject("realtimeInput").getJSONObject("audio").getString("data"))
        assertTrue(JSONObject(socket.sent[3]).getJSONObject("realtimeInput").has("activityEnd"))
        socket.receive("""{"serverContent":{"inputTranscription":{"text":"hello"},"outputTranscription":{"text":"hi"},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQI="}}]},"turnComplete":true}}""")
        val received = events.await()
        assertEquals(RealtimeVoiceEvent.SessionReady, received[0])
        assertEquals(RealtimeVoiceEvent.TranscriptDelta("hello"), received[1])
        assertEquals(RealtimeVoiceEvent.ResponseTextDelta("hi"), received[2])
        assertArrayEquals(byteArrayOf(1, 2), (received[3] as RealtimeVoiceEvent.AudioOut).pcmChunk)
        assertEquals(RealtimeVoiceEvent.TurnCompleted, received[4])
        session.close()
        assertTrue(socket.closed)
    }

    @Test fun openAiLifecycleHandlesErrorsAndCancellation() = runBlocking {
        val socket = FakeSocket()
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.OPENAI_REALTIME, "gpt-realtime", this, { "secret" }) { socket }
        val opening = async { provider.openSession(RealtimeVoiceSessionConfig(sampleRateHz = 24_000)) }
        socket.awaitSent(1)
        val setup = JSONObject(socket.sent[0]).getJSONObject("session")
        assertFalse(setup.has("tools"))
        socket.receive("""{"type":"session.created"}""")
        socket.receive("""{"type":"session.updated"}""")
        val session = opening.await()
        val events = async { withTimeout(3000) { session.events.take(5).toList() } }
        session.commitAudioIn()
        assertEquals(1, socket.sent.size)
        session.sendAudioIn(byteArrayOf(1, 2))
        session.commitAudioIn()
        session.cancelBargeIn("interrupt")
        assertEquals("input_audio_buffer.append", JSONObject(socket.sent[1]).getString("type"))
        assertEquals("input_audio_buffer.commit", JSONObject(socket.sent[2]).getString("type"))
        assertEquals("response.create", JSONObject(socket.sent[3]).getString("type"))
        assertEquals("response.cancel", JSONObject(socket.sent[4]).getString("type"))
        socket.receive("""{"type":"conversation.item.input_audio_transcription.completed","transcript":"hello"}""")
        socket.receive("""{"type":"response.output_audio.delta","delta":"AQI="}""")
        socket.receive("""{"type":"error","error":{"message":"sensitive"}}""")
        val received = events.await()
        assertTrue(received.contains(RealtimeVoiceEvent.BargeInCancelled("interrupt")))
        assertTrue(received.contains(RealtimeVoiceEvent.TranscriptDelta("hello", true)))
        assertTrue(received.any { it is RealtimeVoiceEvent.AudioOut })
        assertTrue(received.contains(RealtimeVoiceEvent.Error("REALTIME_SERVER", "Realtime service rejected request")))
        session.close()
        assertTrue(socket.closed)
    }

    @Test fun engineOptInOpensNativeProviderAndReleaseClosesIt() = runBlocking {
        val socket = FakeSocket()
        val registry = SpeechVendorRegistry()
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.GEMINI_LIVE, "live", this, { "secret" }) { socket }
        registry.registerRealtimeProvider(provider)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val arbiter = LocalEngineSlotArbiter(emptyMap(), scope)
        val engine = VoiceSessionEngine({ arbiter }, OverlayHost { false }, registry, scope, aecAvailability = { false })
        val opening = async {
            engine.openRealtimeSession(VoiceSessionSurface.CHAT_COMPOSER, "owner", RealtimeVoiceSessionConfig(), providerId = provider.id)
        }
        socket.awaitSent(1)
        socket.receive("""{"setupComplete":{}}""")
        val session = opening.await()
        session.sendAudioIn(byteArrayOf(1, 2))
        session.commitAudioIn()
        assertEquals(4, socket.sent.size)
        engine.release()
        assertTrue(socket.closed)
    }

    @Test fun disconnectAfterTransitionReleasesExclusiveSlot() = runBlocking {
        val socket = FakeSocket()
        val registry = SpeechVendorRegistry()
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.GEMINI_LIVE, "live", this, { "secret" }) { socket }
        registry.registerRealtimeProvider(provider)
        val arbiter = LocalEngineSlotArbiter(emptyMap(), this)
        val engine = VoiceSessionEngine({ arbiter }, OverlayHost { false }, registry, this, aecAvailability = { false })
        val surface = VoiceSessionSurface.CHAT_COMPOSER
        val opening = async {
            engine.openRealtimeSession(surface, "owner", RealtimeVoiceSessionConfig(), reserveExclusiveLocalSlot = true)
        }
        socket.awaitSent(1)
        socket.receive("""{"setupComplete":{}}""")
        opening.await()
        assertTrue(engine.publishListening(surface, "owner").accepted)
        assertNotNull(engine.state.value.localVoiceReservation)
        socket.disconnect()
        withTimeout(3000) {
            while (engine.state.value.localVoiceReservation != null || arbiter.state.value.voiceReservations.isNotEmpty()) delay(1)
        }
        assertEquals("REALTIME_CONNECTION", engine.state.value.session.errorCode)
        assertEquals(1, socket.closeCount.get())
        engine.release()
    }

    @Test fun cancellingOpeningClosesSocket() = runBlocking {
        val socket = FakeSocket()
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.GEMINI_LIVE, "live", this, { "secret" }) { socket }
        val opening = async { provider.openSession(RealtimeVoiceSessionConfig()) }
        socket.awaitSent(1)
        opening.cancelAndJoin()
        assertTrue(socket.closed)
    }

    @Test fun disconnectBeforeReadyClosesSocketOnce() = runBlocking {
        val socket = FakeSocket()
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.GEMINI_LIVE, "live", this, { "secret" }) { socket }
        val opening = async { runCatching { provider.openSession(RealtimeVoiceSessionConfig()) } }
        socket.awaitSent(1)
        socket.disconnect()
        assertTrue(withTimeout(3000) { opening.await() }.isFailure)
        assertEquals(1, socket.closeCount.get())
    }

    @Test fun disconnectAfterReadyDeliversErrorAndClosesOnce() = runBlocking {
        val socket = FakeSocket()
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.GEMINI_LIVE, "live", this, { "secret" }) { socket }
        val opening = async { provider.openSession(RealtimeVoiceSessionConfig()) }
        socket.awaitSent(1)
        socket.receive("""{"setupComplete":{}}""")
        val session = opening.await()
        socket.disconnect()
        val events = withTimeout(3000) { session.events.toList() }
        assertTrue(events.contains(RealtimeVoiceEvent.Error("REALTIME_CONNECTION", "Realtime connection failed")))
        session.close()
        session.close()
        assertEquals(1, socket.closeCount.get())
    }

    @Test fun backpressureKeepsEventsAndDoesNotBlockCancellationOrClose() = runBlocking {
        val socket = FakeSocket()
        val provider = NativeRealtimeVoiceProvider(NativeRealtimeVoiceProvider.Service.OPENAI_REALTIME, "gpt-realtime", this, { "secret" }) { socket }
        val opening = async { provider.openSession(RealtimeVoiceSessionConfig(sampleRateHz = 24_000)) }
        socket.awaitSent(1)
        socket.receive("""{"type":"session.updated"}""")
        val session = opening.await()
        repeat(100) { socket.receive("""{"type":"response.output_text.delta","delta":"x"}""") }
        socket.awaitFullBacklog()
        withTimeout(3000) { session.cancelBargeIn("interrupt") }
        socket.disconnect()
        val events = withTimeout(3000) { session.events.toList() }
        assertEquals(100, events.count { it == RealtimeVoiceEvent.ResponseTextDelta("x") })
        assertTrue(events.contains(RealtimeVoiceEvent.BargeInCancelled("interrupt")))
        assertTrue(events.contains(RealtimeVoiceEvent.Error("REALTIME_CONNECTION", "Realtime connection failed")))
        withTimeout(3000) { session.close() }
        assertEquals(1, socket.closeCount.get())
    }

    @Test fun nativeEngineEntryIsExplicitAndValidatesBeforeCredentials() = runBlocking {
        var requested = false
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val arbiter = LocalEngineSlotArbiter(emptyMap(), scope)
        val engine = VoiceSessionEngine({ arbiter }, OverlayHost { false }, SpeechVendorRegistry(), scope, aecAvailability = { false })
        val result = runCatching {
            engine.openNativeRealtimeSession(
                VoiceSessionSurface.CHAT_COMPOSER, "owner", RealtimeVoiceSessionConfig(),
                NativeRealtimeVoiceProvider.Service.OPENAI_REALTIME, "gpt-realtime", { requested = true; "secret" },
            )
        }
        assertTrue(result.isFailure)
        assertFalse(requested)
        engine.release()
    }

    private class FakeSocket : RealtimeSocket {
        private val pending = Channel<ByteArray>(Channel.UNLIMITED)
        val receivedCount = java.util.concurrent.atomic.AtomicInteger()
        override val messages: kotlinx.coroutines.channels.ReceiveChannel<ByteArray> = object : kotlinx.coroutines.channels.ReceiveChannel<ByteArray> by pending {
            override fun iterator(): kotlinx.coroutines.channels.ChannelIterator<ByteArray> {
                val source = pending.iterator()
                return object : kotlinx.coroutines.channels.ChannelIterator<ByteArray> by source {
                    override fun next(): ByteArray = source.next().also { receivedCount.incrementAndGet() }
                }
            }
        }
        suspend fun awaitFullBacklog() = withTimeout(3000) {
            while (receivedCount.get() < 33) delay(1)
        }
        fun disconnect() { pending.close() }
        val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
        @Volatile var closed = false
        val closeCount = java.util.concurrent.atomic.AtomicInteger()
        override suspend fun awaitReady() = Unit
        override fun text(value: String) { sent.add(value) }
        override fun close() { closeCount.incrementAndGet(); closed = true; pending.close() }
        suspend fun receive(value: String) { pending.send(value.toByteArray()) }
        suspend fun awaitSent(count: Int) = withTimeout(3000) {
            while (sent.size < count) delay(1)
        }
    }
}
