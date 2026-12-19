package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import android.app.Application
import android.content.ComponentName
import android.os.Looper
import io.github.mangi.nexo.agent.model.LocalEngineHost
import io.github.mangi.nexo.agent.model.LocalEngineKind
import io.github.mangi.nexo.agent.model.LocalEnginePhase
import io.github.mangi.nexo.agent.model.LocalEngineSlotArbiter
import io.github.mangi.nexo.agent.model.LocalEngineSlotRejectedException
import io.github.mangi.nexo.agent.model.LocalEngineStatus
import io.github.mangi.nexo.agent.model.LocalVoiceSlotMode
import io.github.mangi.nexo.agent.model.NativeLaunchKind
import io.github.mangi.nexo.agent.model.NexoLocalEngines
import io.github.mangi.nexo.agent.overlay.OverlayHost
import io.github.mangi.nexo.agent.overlay.OverlaySurface
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider as SettingsTtsProvider
import io.github.zhh_lgtm.nexo.kernel.api.RealtimeVoiceEvent
import io.github.zhh_lgtm.nexo.kernel.api.RealtimeVoiceProvider
import io.github.zhh_lgtm.nexo.kernel.api.RealtimeVoiceSession
import io.github.zhh_lgtm.nexo.kernel.api.RealtimeVoiceSessionConfig
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionState as KernelVoiceSessionState
import io.github.zhh_lgtm.nexo.kernel.api.VoiceSessionSurface
import io.github.zhh_lgtm.nexo.kernel.api.VoiceTransportMode
import io.github.zhh_lgtm.nexo.kernel.api.VoiceVendorId
import io.github.zhh_lgtm.nexo.voice.BARGE_IN_FADE_MS
import io.github.zhh_lgtm.nexo.voice.BargeInMonitor
import io.github.zhh_lgtm.nexo.voice.BargeInMonitorStatus
import io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VoiceSessionEngineTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Before
    fun setUp() {
        shadowOf(context).declareComponentUnbindable(
            ComponentName(context, "androidx.room.MultiInstanceInvalidationService"),
        )
    }

    @After
    fun tearDown() {
        NexoLocalEngines.resetForTesting()
        testScope.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        NexoMetricsDatabase.closeForTests(context)
    }

    @Test
    fun chatAndAssistantOverlayShareOneCanonicalStateMachineWithSingleSurfaceMutualExclusion() {
        val overlayHost = OverlayHost(isAppForeground = { false })
        val engine = VoiceSessionEngine(overlayHost = overlayHost, scope = testScope)
        var chatPreempted = 0
        var overlayPreempted = 0

        val chatAttach = engine.attachSurface(
            surface = VoiceSessionSurface.CHAT_COMPOSER,
            ownerId = "chat-owner",
            activateImmediately = true,
            onPreempted = { chatPreempted++ },
        )
        assertTrue(chatAttach.accepted)
        engine.publishStarting(VoiceSessionSurface.CHAT_COMPOSER, "chat-owner", sttVendor = VoiceVendorId.QWEN)
        engine.publishListening(VoiceSessionSurface.CHAT_COMPOSER, "chat-owner", sttVendor = VoiceVendorId.QWEN)
        assertEquals(KernelVoiceSessionState.LISTENING, engine.state.value.state)
        assertEquals(VoiceSessionSurface.CHAT_COMPOSER, engine.state.value.surface)
        assertEquals("chat-owner", engine.state.value.activeOwnerId)

        // System assistant overlay attaches and preempts chat composer cleanly.
        val overlayAttach = engine.attachSurface(
            surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
            ownerId = "overlay-owner",
            overlaySurface = OverlaySurface.VOICE_ASSISTANT_PANEL,
            activateImmediately = true,
            onPreempted = { overlayPreempted++ },
        )
        assertTrue(overlayAttach.accepted)
        assertEquals(1, chatPreempted)
        assertEquals(0, overlayPreempted)
        assertEquals("overlay-owner", engine.state.value.activeOwnerId)
        assertEquals(OverlaySurface.VOICE_ASSISTANT_PANEL, engine.state.value.activeOverlaySurface)
        assertEquals(KernelVoiceSessionState.IDLE, engine.state.value.state)

        // Stale non-activating transition from preempted chat owner is rejected.
        val stale = engine.publishTranscribing(VoiceSessionSurface.CHAT_COMPOSER, "chat-owner")
        assertFalse(stale.accepted)

        // Overlay drives canonical speaking turn through the same state machine.
        engine.publishStarting(VoiceSessionSurface.ASSISTANT_OVERLAY, "overlay-owner", ttsVendor = VoiceVendorId.DOUBAO)
        engine.publishSpeaking(VoiceSessionSurface.ASSISTANT_OVERLAY, "overlay-owner", ttsVendor = VoiceVendorId.DOUBAO)
        assertEquals(KernelVoiceSessionState.SPEAKING, engine.state.value.state)
        assertEquals(VoiceSessionSurface.ASSISTANT_OVERLAY, engine.state.value.surface)
        assertEquals(VoiceVendorId.DOUBAO, engine.state.value.session.ttsVendor)
    }

    @Test
    fun bargeInWithAecHandsOffInterruptionCleanlyAndRejectsAutoArmWithoutAec() = runBlocking {
        val monitor = FakeBargeInMonitor()
        val engine = VoiceSessionEngine(
            overlayHost = OverlayHost { false },
            scope = testScope,
            monitorFactory = { monitor },
            aecAvailability = { true },
        )
        engine.attachSurface(VoiceSessionSurface.ASSISTANT_OVERLAY, "overlay-1", OverlaySurface.VOICE_ASSISTANT_PANEL)
        engine.publishSpeaking(VoiceSessionSurface.ASSISTANT_OVERLAY, "overlay-1", ttsVendor = VoiceVendorId.QWEN)

        // Without AEC, monitor must not arm automatic barge-in and is stopped immediately.
        monitor.status = BargeInMonitorStatus(canHearUser = false, effects = "NS", reason = "设备未提供回声消除")
        assertTrue(engine.armBargeIn(context, "overlay-1", VoiceSessionSurface.ASSISTANT_OVERLAY) {})
        assertFalse(engine.state.value.bargeInArmed)
        assertFalse(engine.state.value.aecActive)
        assertEquals("设备未提供回声消除", engine.state.value.bargeInDetail)
        assertEquals(1, monitor.stops)

        // With AEC available, barge-in arms and hands off capture during interruption.
        val handoffCapture = FakeAudioCapture()
        monitor.status = BargeInMonitorStatus(canHearUser = true, effects = "AEC+NS+AGC")
        monitor.captureToTransfer = handoffCapture
        assertTrue(engine.armBargeIn(context, "overlay-1", VoiceSessionSurface.ASSISTANT_OVERLAY) {})
        assertTrue(engine.state.value.bargeInArmed)
        assertTrue(engine.state.value.aecActive)

        var observedFadeMs = -1
        var receivedCapture: SpeechAudioCapture? = null
        val interrupted = engine.interruptSpeaking(
            ownerId = "overlay-1",
            surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
            stopSpeaking = { fadeMs -> observedFadeMs = fadeMs },
            resumeWithCapture = { capture ->
                receivedCapture = capture
                engine.publishListening(VoiceSessionSurface.ASSISTANT_OVERLAY, "overlay-1", sttVendor = VoiceVendorId.QWEN)
            },
        )
        assertTrue(interrupted)
        assertEquals(BARGE_IN_FADE_MS, observedFadeMs)
        assertSame(handoffCapture, receivedCapture)
        assertEquals(KernelVoiceSessionState.LISTENING, engine.state.value.state)
        assertFalse(engine.state.value.bargeInArmed)
    }

    @Test
    fun localEngineSlotArbiterHandlesCooperativeAndExclusiveReservationsWithGuaranteedRelease() = runBlocking {
        val hosts = fakeLocalHosts()
        val arbiter = LocalEngineSlotArbiter(hosts = hosts, scope = testScope)
        val engine = VoiceSessionEngine(arbiterProvider = { arbiter }, overlayHost = OverlayHost { false }, scope = testScope)

        // Load active text LLM and embedding engines first.
        arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "llm-1")
        arbiter.acquireEmbedding("embed-1")
        assertEquals(1, arbiter.state.value.activeTextCount)
        assertEquals(2, arbiter.state.value.activeProcessCount)

        // COOPERATIVE mode keeps text LLM alive and releases on IDLE (completeSession).
        engine.attachSurface(VoiceSessionSurface.CHAT_COMPOSER, "local-coop")
        val coop = engine.reserveLocalVoiceSlot("local-coop", LocalVoiceSlotMode.COOPERATIVE, estimatedRamBytes = 128_000_000L)
        assertEquals(LocalVoiceSlotMode.COOPERATIVE, coop.mode)
        assertEquals(1, arbiter.state.value.voiceReservations.size)
        assertEquals(1, arbiter.state.value.activeTextCount)
        assertEquals(coop, engine.state.value.localVoiceReservation)

        engine.completeSession(VoiceSessionSurface.CHAT_COMPOSER, "local-coop")
        assertEquals(KernelVoiceSessionState.IDLE, engine.state.value.state)
        assertNull(engine.state.value.localVoiceReservation)
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())

        // EXCLUSIVE mode evicts text LLM + embedding, blocks new text loads, and releases on FAILED & release().
        engine.attachSurface(VoiceSessionSurface.ASSISTANT_OVERLAY, "local-excl", OverlaySurface.VOICE_ASSISTANT_PANEL)
        val excl = engine.reserveLocalVoiceSlot("local-excl", LocalVoiceSlotMode.EXCLUSIVE, estimatedRamBytes = 512_000_000L)
        assertEquals(LocalVoiceSlotMode.EXCLUSIVE, excl.mode)
        assertEquals(0, arbiter.state.value.activeTextCount)
        assertEquals(0, arbiter.state.value.activeProcessCount)
        assertTrue(arbiter.state.value.hasExclusiveVoiceReservation)
        val rejected = runCatching { arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "llm-2") }.exceptionOrNull()
        assertTrue(rejected is LocalEngineSlotRejectedException)

        engine.failSession(VoiceSessionSurface.ASSISTANT_OVERLAY, "local-excl", "AUDIO", "boom")
        assertEquals(KernelVoiceSessionState.FAILED, engine.state.value.state)
        assertNull(engine.state.value.localVoiceReservation)
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())
        assertEquals("llm-2", arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "llm-2").recordId)

        // Guaranteed release on engine.release().
        engine.reserveLocalVoiceSlot("local-excl", LocalVoiceSlotMode.EXCLUSIVE, 256_000_000L)
        assertEquals(1, arbiter.state.value.voiceReservations.size)
        engine.release()
        assertEquals(KernelVoiceSessionState.IDLE, engine.state.value.state)
        assertNull(engine.state.value.localVoiceReservation)
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())

        // Host installation shares the arbiter with the voice session engine.
        LocalSpeechRuntime.bindHost(AppLocalSpeechHost)
        NexoLocalEngines.overrideForTesting(arbiter)
        val runtimeExcl = LocalSpeechRuntime.reserveSlot(LocalSpeechKind.ASR, "asr-model-1", LocalVoiceSlotMode.EXCLUSIVE)
        assertNotNull(runtimeExcl)
        assertEquals(LocalVoiceSlotMode.EXCLUSIVE, runtimeExcl.mode)
        assertTrue(arbiter.state.value.hasExclusiveVoiceReservation)
        LocalSpeechRuntime.releaseSlot(LocalSpeechKind.ASR, "asr-model-1")
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())
    }

    @Test
    fun nonVoiceOverlaySurfacesAreRejectedFromVoiceSessionEngine() = runBlocking {
        val engine = VoiceSessionEngine(overlayHost = OverlayHost { false }, scope = testScope)
        engine.attachSurface(VoiceSessionSurface.CHAT_COMPOSER, "chat-active")
        engine.publishListening(VoiceSessionSurface.CHAT_COMPOSER, "chat-active")

        for (forbidden in listOf(OverlaySurface.RUNNING_CAPSULE, OverlaySurface.VIRTUAL_DISPLAY_BAR)) {
            assertFalse("Expected $forbidden to reject voice controls", engine.canAttachOverlay(forbidden))
            val result = engine.attachSurface(
                surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
                ownerId = "bad-${forbidden.name}",
                overlaySurface = forbidden,
            )
            assertFalse(result.accepted)
            assertNotNull(result.reason)
            assertTrue(runCatching { engine.requireVoiceOverlay(forbidden) }.exceptionOrNull() is IllegalArgumentException)
            val rtErr = runCatching {
                engine.openRealtimeSession(
                    surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
                    ownerId = "bad-rt",
                    config = RealtimeVoiceSessionConfig(),
                    overlaySurface = forbidden,
                )
            }.exceptionOrNull()
            assertTrue(rtErr is IllegalArgumentException)
        }

        // Rejected overlays must not disturb the currently active voice surface.
        assertEquals("chat-active", engine.state.value.activeOwnerId)
        assertEquals(KernelVoiceSessionState.LISTENING, engine.state.value.state)

        // Voice-capable assistant panel is accepted.
        assertTrue(engine.canAttachOverlay(OverlaySurface.VOICE_ASSISTANT_PANEL))
        assertTrue(
            engine.attachSurface(
                surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
                ownerId = "voice-panel",
                overlaySurface = OverlaySurface.VOICE_ASSISTANT_PANEL,
            ).accepted,
        )
    }

    @Test
    fun controllersAndRealtimeDirectSlotDriveUnifiedEngineEndToEnd() = runBlocking {
        val arbiter = LocalEngineSlotArbiter(hosts = fakeLocalHosts(), scope = testScope)
        val registry = SpeechVendorRegistry.withQwenSynthesis { _, _, _, cb -> cb(byteArrayOf(1, 2, 3, 4)) }
        val engine = VoiceSessionEngine(arbiterProvider = { arbiter }, vendorRegistry = registry, scope = testScope)

        fun idleUntil(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 3_000_000_000L
            while (!condition() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(25))
                Thread.sleep(2)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(condition())
        }

        // 1. SpeechInputController wired to unified engine drives STARTING -> LISTENING -> TRANSCRIBING -> IDLE.
        val transcriptReady = CompletableDeferred<String>()
        val results = mutableListOf<String>()
        val stopCapture = CompletableDeferred<Unit>()
        val input = SpeechInputController(
            context = context,
            scope = testScope,
            measurePhase = { _, block -> block() },
            createRecorder = {
                object : SpeechAudioCapture {
                    override val frames = Channel<ByteArray>(Channel.UNLIMITED)
                    override suspend fun record(onReady: () -> Unit, onLevel: (Float) -> Unit) {
                        onReady()
                        try { stopCapture.await() } finally { frames.close() }
                    }
                    override fun finish() { stopCapture.complete(Unit) }
                    override fun cancel() { finish(); frames.cancel() }
                }
            },
            recognizeStream = { _, _, _, onReady, _, _, _ -> onReady(); transcriptReady.await() },
            vendorRegistry = registry,
            sessionEngine = engine,
            sessionSurface = VoiceSessionSurface.CHAT_COMPOSER,
            sessionOwnerId = "composer-1",
            onResult = results::add,
        )
        input.start(SpeechSettings(), SpeechCredentials(qwenAsr = "key-1"))
        idleUntil { engine.state.value.state == KernelVoiceSessionState.LISTENING }
        assertEquals(VoiceSessionSurface.CHAT_COMPOSER, engine.state.value.surface)
        input.finish()
        idleUntil { engine.state.value.state == KernelVoiceSessionState.TRANSCRIBING }
        transcriptReady.complete("统一语音引擎")
        idleUntil { results.size == 1 && engine.state.value.state == KernelVoiceSessionState.IDLE }
        assertEquals(listOf("统一语音引擎"), results)
        input.cancel()

        // 2. SpeechPlaybackController wired to unified engine drives SPEAKING -> IDLE deterministically.
        val allowDrain = AtomicBoolean(false)
        val fakeOutput = object : SpeechAudioOutput {
            @Volatile var closed = false
            @Volatile var finished = false
            override fun write(bytes: ByteArray) = Unit
            override fun finish() { finished = true }
            override fun drained(): Boolean = finished && allowDrain.get()
            override fun close() { closed = true }
        }
        val playback = SpeechPlaybackController(
            context = context,
            scope = testScope,
            streamSynthesize = null,
            createOutput = { fakeOutput },
            vendorRegistry = registry,
            sessionEngine = engine,
            sessionSurface = VoiceSessionSurface.READ_ALOUD,
            sessionOwnerId = "read-aloud-1",
        )
        playback.speak("msg-1", "你好世界", SpeechSettings(tts = SettingsTtsProvider.QWEN), SpeechCredentials(qwenTts = "key-1"))
        idleUntil { engine.state.value.state == KernelVoiceSessionState.SPEAKING }
        assertEquals(VoiceSessionSurface.READ_ALOUD, engine.state.value.surface)
        allowDrain.set(true)
        idleUntil { fakeOutput.closed && engine.state.value.state == KernelVoiceSessionState.IDLE }

        // 3. Realtime direct slot opens with EXCLUSIVE reservation and cleans up on engine.release().
        var realtimeClosed = false
        registry.registerRealtimeProvider(
            object : RealtimeVoiceProvider {
                override val id: String = "rt-direct-local"
                override val displayName: String = "Local Realtime Direct"
                override fun isAvailable(): Boolean = true
                override suspend fun openSession(config: RealtimeVoiceSessionConfig): RealtimeVoiceSession = object : RealtimeVoiceSession {
                    override val sessionId: String = "s-rt"
                    override val providerId: String = id
                    override val events: Flow<RealtimeVoiceEvent> = MutableSharedFlow<RealtimeVoiceEvent>().asSharedFlow()
                    override suspend fun sendAudioIn(pcmChunk: ByteArray) = Unit
                    override suspend fun commitAudioIn() = Unit
                    override suspend fun cancelBargeIn(reason: String) = Unit
                    override suspend fun close() { realtimeClosed = true }
                }
            },
        )
        engine.openRealtimeSession(
            surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
            ownerId = "rt-owner",
            config = RealtimeVoiceSessionConfig(),
            overlaySurface = OverlaySurface.VOICE_ASSISTANT_PANEL,
            reserveExclusiveLocalSlot = true,
            estimatedRamBytes = 400_000_000L,
        )
        assertEquals(VoiceTransportMode.REALTIME_DIRECT, engine.state.value.session.transportMode)
        assertEquals("rt-direct-local", engine.state.value.session.realtimeProviderId)
        assertTrue(arbiter.state.value.hasExclusiveVoiceReservation)

        engine.release()
        assertTrue(realtimeClosed)
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())
        assertEquals(KernelVoiceSessionState.IDLE, engine.state.value.state)
        playback.stop()
    }

    @Test
    fun reserveLocalVoiceSlotReleasesPriorOwnerReservationBeforeOverwriting() = runBlocking {
        val arbiter = LocalEngineSlotArbiter(hosts = fakeLocalHosts(), scope = testScope)
        val engine = VoiceSessionEngine(arbiterProvider = { arbiter }, overlayHost = OverlayHost { false }, scope = testScope)

        val first = engine.reserveLocalVoiceSlot("owner-a", LocalVoiceSlotMode.EXCLUSIVE, 256_000_000L)
        assertEquals("owner-a", first.ownerId)
        assertEquals(1, arbiter.state.value.voiceReservations.size)
        assertTrue(arbiter.state.value.hasExclusiveVoiceReservation)

        // A second owner reserving the voice slot must release owner-a's prior reservation cleanly.
        val second = engine.reserveLocalVoiceSlot("owner-b", LocalVoiceSlotMode.COOPERATIVE, 128_000_000L)
        assertEquals("owner-b", second.ownerId)
        assertEquals(1, arbiter.state.value.voiceReservations.size)
        assertEquals("owner-b", arbiter.state.value.voiceReservations.single().ownerId)
        assertFalse(arbiter.state.value.hasExclusiveVoiceReservation)

        engine.releaseLocalVoiceSlot("owner-b")
        assertTrue(arbiter.state.value.voiceReservations.isEmpty())
    }

    @Test
    fun interruptSpeakingTearsDownSpeakingAudioLeaseBeforeResumeWithCapture() = runBlocking {
        val monitor = FakeBargeInMonitor().apply {
            status = BargeInMonitorStatus(canHearUser = true, effects = "AEC")
            captureToTransfer = FakeAudioCapture()
        }
        val engine = VoiceSessionEngine(
            overlayHost = OverlayHost { false },
            scope = testScope,
            monitorFactory = { monitor },
            aecAvailability = { true },
        )
        engine.attachSurface(VoiceSessionSurface.ASSISTANT_OVERLAY, "overlay-lease", OverlaySurface.VOICE_ASSISTANT_PANEL)
        engine.publishSpeaking(VoiceSessionSurface.ASSISTANT_OVERLAY, "overlay-lease", ttsVendor = VoiceVendorId.QWEN)
        engine.armBargeIn(context, "overlay-lease", VoiceSessionSurface.ASSISTANT_OVERLAY) {}

        var speakingLeaseInterrupted = 0
        engine.acquireAudioLease(context, "overlay-lease", playback = true) { speakingLeaseInterrupted++ }
        assertTrue(engine.state.value.audioLeaseActive)
        assertTrue(SpeechAudioLease.occupied.value)

        var occupiedBeforeResume = true
        var captureLease: SpeechAudioLease? = null
        var captureLeaseInterrupted = 0
        try {
            val interrupted = engine.interruptSpeaking(
                ownerId = "overlay-lease",
                surface = VoiceSessionSurface.ASSISTANT_OVERLAY,
                stopSpeaking = {},
                resumeWithCapture = {
                    occupiedBeforeResume = SpeechAudioLease.occupied.value
                    captureLease = SpeechAudioLease(context, interruptOnBecomingNoisy = false) {
                        captureLeaseInterrupted++
                    }.also { it.acquire(playback = false, requestFocus = true) }
                },
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(interrupted)
            assertFalse("Speaking lease must be closed before resumeWithCapture runs", occupiedBeforeResume)
            assertEquals(0, speakingLeaseInterrupted)
            assertEquals(0, captureLeaseInterrupted)
            assertTrue(SpeechAudioLease.occupied.value)
        } finally {
            captureLease?.close()
            engine.release()
        }
        assertFalse(SpeechAudioLease.occupied.value)
    }

    private class FakeBargeInMonitor : BargeInMonitor {
        var status = BargeInMonitorStatus(canHearUser = true, effects = "AEC")
        var captureToTransfer: SpeechAudioCapture? = null
        var stops = 0
        override fun start(onArmed: (BargeInMonitorStatus) -> Unit, onLevel: (Float) -> Unit, onTriggered: () -> Unit) {
            onArmed(status)
        }
        override fun stop() { stops++ }
        override suspend fun awaitStopped(timeoutMs: Long) = Unit
        override fun takeSpeechCapture(): SpeechAudioCapture? = captureToTransfer
    }

    private class FakeAudioCapture : SpeechAudioCapture {
        override val frames = Channel<ByteArray>(Channel.UNLIMITED)
        override suspend fun record(onReady: () -> Unit, onLevel: (Float) -> Unit) { onReady() }
        override fun finish() { frames.close() }
        override fun cancel() { frames.cancel() }
    }

    private fun fakeLocalHosts(): Map<LocalEngineKind, LocalEngineHost> = mapOf(
        LocalEngineKind.LITERT_TEXT to FakeLocalEngineHost(LocalEngineKind.LITERT_TEXT, 1001),
        LocalEngineKind.GGUF_TEXT to FakeLocalEngineHost(LocalEngineKind.GGUF_TEXT, 2001),
        LocalEngineKind.MNN_TEXT to FakeLocalEngineHost(LocalEngineKind.MNN_TEXT, 3001),
        LocalEngineKind.EMBEDDING to FakeLocalEngineHost(LocalEngineKind.EMBEDDING, 4001),
    )

    private class FakeLocalEngineHost(
        override val kind: LocalEngineKind,
        private val pid: Int,
    ) : LocalEngineHost {
        private val mutableStatus = MutableStateFlow(LocalEngineStatus(kind))
        override val status: StateFlow<LocalEngineStatus> = mutableStatus.asStateFlow()
        private var currentId: String? = null
        override fun activeRecordId(): String? = currentId
        override fun activeHostPid(): Int? = currentId?.let { pid }
        override fun isBusy(): Boolean = false
        override fun idleTimeoutMs(): Long = 60_000L
        override fun estimatedRamBytes(recordId: String?): Long = 200_000_000L
        override suspend fun warmUp(recordId: String, launchKind: NativeLaunchKind): LocalEngineStatus {
            currentId = recordId
            return LocalEngineStatus(kind, LocalEnginePhase.READY, recordId, pid, 200_000_000L).also { mutableStatus.value = it }
        }
        override suspend fun stop(recordId: String?) {
            if (recordId == null || recordId == currentId) {
                currentId = null
                mutableStatus.value = LocalEngineStatus(kind, LocalEnginePhase.STOPPED)
            }
        }
        override suspend fun releaseForMemory(critical: Boolean) = stop(null)
    }
}
