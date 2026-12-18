package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.pcmToWav
import android.app.Application
import io.github.mangi.nexo.agent.model.LocalVoiceSlotMode
import io.github.mangi.nexo.data.model.AsrProvider as SettingsAsrProvider
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider as SettingsTtsProvider
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SpeechVendorRegistryTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun allElevenVendorsRegisteredWithAccurateSttTtsCapabilitiesAndTransportModes() {
        val registry = SpeechVendorRegistry()
        val descriptors = registry.descriptors()

        assertEquals(11, descriptors.size)
        assertEquals(VoiceVendorId.entries, descriptors.map { it.id })
        assertEquals(11, registry.ttsVendors().size)
        assertEquals(9, registry.sttVendors().size)

        // Gemini & MiniMax are TTS-only.
        assertFalse(registry.descriptor(VoiceVendorId.GEMINI).supportsStt)
        assertTrue(registry.descriptor(VoiceVendorId.GEMINI).supportsTts)
        assertNull(registry.createSttProvider(VoiceVendorId.GEMINI, context, SpeechSettings(), SpeechCredentials()))
        assertFalse(registry.descriptor(VoiceVendorId.MINIMAX).supportsStt)
        assertTrue(registry.descriptor(VoiceVendorId.MINIMAX).supportsTts)
        assertNull(registry.createSttProvider(VoiceVendorId.MINIMAX, context, SpeechSettings(), SpeechCredentials()))

        // Local uses LOCAL_MODEL; all other 10 use ONLINE.
        assertEquals(VoiceTransportMode.LOCAL_MODEL, registry.descriptor(VoiceVendorId.LOCAL).transportMode)
        descriptors.filter { it.id != VoiceVendorId.LOCAL }.forEach { desc ->
            assertEquals("Expected ONLINE transport for ${desc.id}", VoiceTransportMode.ONLINE, desc.transportMode)
        }

        // Live STT & streaming TTS capabilities.
        assertEquals(
            setOf(VoiceVendorId.QWEN, VoiceVendorId.DOUBAO, VoiceVendorId.LOCAL, VoiceVendorId.IFLYTEK),
            descriptors.filter { it.supportsLiveStt }.map { it.id }.toSet(),
        )
        assertEquals(
            setOf(VoiceVendorId.QWEN, VoiceVendorId.DOUBAO, VoiceVendorId.LOCAL),
            descriptors.filter { it.supportsStreamingTts }.map { it.id }.toSet(),
        )

        // Settings enum <-> VoiceVendorId mapping covers all enum entries.
        assertEquals(VoiceVendorId.QWEN, registry.vendorIdFor(SettingsAsrProvider.QWEN_REALTIME))
        assertEquals(VoiceVendorId.QWEN, registry.vendorIdFor(SettingsAsrProvider.QWEN_FLASH))
        assertEquals(VoiceVendorId.QWEN, registry.vendorIdFor(SettingsAsrProvider.QWEN_FILE))
        assertNull(registry.vendorIdFor(SettingsTtsProvider.NONE))
        SettingsAsrProvider.entries.forEach { asr -> assertNotNull(registry.vendorIdFor(asr)) }
        SettingsTtsProvider.entries.filter { it != SettingsTtsProvider.NONE }.forEach { tts ->
            assertNotNull(registry.vendorIdFor(tts))
        }
    }

    @Test
    fun allElevenTtsVendorsDelegateCleanlyToExactVendorImplementations() = runBlocking {
        val calls = mutableListOf<String>()
        var observedLocalSlotMode: LocalVoiceSlotMode? = null
        val registry = SpeechVendorRegistry(
            ttsDelegates = SpeechTtsDelegates(
                qwenSegment = { _, _, t, cb -> calls += "qwen:$t"; cb(byteArrayOf(1, 2)) },
                qwenStream = { _, _, chunks, cb -> calls += "qwen-stream:${chunks.size}"; cb(byteArrayOf(1, 2)) },
                doubaoSegment = { _, _, t, cb -> calls += "doubao:$t"; cb(byteArrayOf(3, 4)) },
                doubaoStream = { _, _, chunks, cb -> calls += "doubao-stream:${chunks.size}"; cb(byteArrayOf(3, 4)) },
                geminiSegment = { _, _, t, cb -> calls += "gemini:$t"; cb(byteArrayOf(5, 6)) },
                minimaxSegment = { _, _, t, cb -> calls += "minimax:$t"; cb(byteArrayOf(7, 8)) },
                localSegment = { _, t, cb, mode -> observedLocalSlotMode = mode; calls += "local:$t"; cb(byteArrayOf(9, 10)) },
                localStream = { _, chunks, cb, mode -> observedLocalSlotMode = mode; calls += "local-stream:${chunks.size}"; cb(byteArrayOf(9, 10)) },
                azureSegment = { _, _, t, cb -> calls += "azure:$t"; cb(byteArrayOf(11, 12)) },
                baiduSegment = { _, _, t, cb -> calls += "baidu:$t"; cb(byteArrayOf(13, 14)) },
                iflytekSegment = { _, _, t, cb -> calls += "iflytek:$t"; cb(byteArrayOf(15, 16)) },
                tencentSegment = { _, _, t, cb -> calls += "tencent:$t"; cb(byteArrayOf(17, 18)) },
                xiaomiSegment = { _, _, t, cb -> calls += "xiaomi:$t"; cb(byteArrayOf(19, 20)) },
                deepSeekSegment = { _, _, t, cb -> calls += "deepseek:$t"; cb(byteArrayOf(21, 22)) },
            ),
        )

        val expectedOrder = listOf(
            VoiceVendorId.QWEN to "qwen:hi",
            VoiceVendorId.DOUBAO to "doubao:hi",
            VoiceVendorId.GEMINI to "gemini:hi",
            VoiceVendorId.MINIMAX to "minimax:hi",
            VoiceVendorId.LOCAL to "local:hi",
            VoiceVendorId.AZURE to "azure:hi",
            VoiceVendorId.BAIDU to "baidu:hi",
            VoiceVendorId.IFLYTEK to "iflytek:hi",
            VoiceVendorId.TENCENT to "tencent:hi",
            VoiceVendorId.XIAOMI to "xiaomi:hi",
            VoiceVendorId.DEEPSEEK to "deepseek:hi",
        )
        for ((vendorId, expectedTag) in expectedOrder) {
            val mode = if (vendorId == VoiceVendorId.LOCAL) LocalVoiceSlotMode.EXCLUSIVE else LocalVoiceSlotMode.COOPERATIVE
            val provider = registry.createTtsProvider(vendorId, SpeechSettings(), SpeechCredentials(), slotMode = mode)
            assertEquals(vendorId, provider.vendorId)
            val audio = mutableListOf<ByteArray>()
            provider.synthesize(TtsRequest("hi")) { audio += it }
            assertEquals(1, audio.size)
            assertEquals(expectedTag, calls.last())
        }
        assertEquals(LocalVoiceSlotMode.EXCLUSIVE, observedLocalSlotMode)

        // Streaming TTS sessions delegate cleanly for Qwen, Doubao, Local and fail explicitly on segment-only vendors.
        for (vendorId in listOf(VoiceVendorId.QWEN, VoiceVendorId.DOUBAO, VoiceVendorId.LOCAL)) {
            val provider = registry.createTtsProvider(vendorId, SpeechSettings(), SpeechCredentials())
            assertTrue(provider.supportsStreamingSession)
            val chunksOut = mutableListOf<ByteArray>()
            provider.synthesizeStream(listOf("a", "b"), TtsRequest("ab")) { chunksOut += it }
            assertEquals(1, chunksOut.size)
        }
        assertTrue("qwen-stream:2" in calls)
        assertTrue("doubao-stream:2" in calls)
        assertTrue("local-stream:2" in calls)

        val gemini = registry.createTtsProvider(VoiceVendorId.GEMINI, SpeechSettings(), SpeechCredentials())
        assertFalse(gemini.supportsStreamingSession)
        val failure = runCatching { gemini.synthesizeStream(listOf("a"), TtsRequest("a")) {} }.exceptionOrNull()
        assertTrue(failure is SpeechFailure && failure.code == SpeechErrorCode.CONFIGURATION)
    }

    @Test
    fun allNineSttVendorsDelegateCleanlyForStreamAndFileRecognition() = runBlocking {
        val calls = mutableListOf<String>()
        var observedLocalSlotMode: LocalVoiceSlotMode? = null
        var observedLocalPcmSize = -1
        val registry = SpeechVendorRegistry(
            sttDelegates = SpeechSttDelegates(
                qwenStream = { _, _, _, ready, preview, _, _ -> ready(); preview("q"); calls += "qwen-stream"; "qwen-live" },
                qwenFile = { _, s, _, _, progress -> progress("p"); calls += "qwen-file:${s.asr.name}"; "qwen-file" },
                doubaoStream = { _, _, _, ready, _, _, _ -> ready(); calls += "doubao-stream"; "doubao-live" },
                localStream = { _, _, _, progress, mode -> observedLocalSlotMode = mode; progress("l"); calls += "local-stream"; "local-live" },
                localFile = { _, pcm, _, mode -> observedLocalSlotMode = mode; observedLocalPcmSize = pcm.size; calls += "local-file"; "local-file" },
                azureFile = { _, _, _ -> calls += "azure-file"; "azure-text" },
                baiduFile = { _, _, _ -> calls += "baidu-file"; "baidu-text" },
                iflytekStream = { _, _, _, ready, _, _, _ -> ready(); calls += "iflytek-stream"; "iflytek-live" },
                iflytekFile = { _, _, _ -> calls += "iflytek-file"; "iflytek-file" },
                tencentFile = { _, _, _ -> calls += "tencent-file"; "tencent-text" },
                xiaomiFile = { _, _, _ -> calls += "xiaomi-file"; "xiaomi-text" },
                deepSeekFile = { _, _, _ -> calls += "deepseek-file"; "deepseek-text" },
            ),
        )
        val wav = pcmToWav(byteArrayOf(1, 2, 3, 4, 5, 6))

        // Streaming STT vendors: QWEN_REALTIME, DOUBAO, IFLYTEK, LOCAL.
        listOf(
            SettingsAsrProvider.QWEN_REALTIME to "qwen-live",
            SettingsAsrProvider.DOUBAO to "doubao-live",
            SettingsAsrProvider.IFLYTEK to "iflytek-live",
            SettingsAsrProvider.LOCAL to "local-live",
        ).forEach { (asr, expectedText) ->
            val frames = Channel<ByteArray>(1).apply { close() }
            val provider = registry.createSttProvider(context, SpeechSettings(asr = asr), SpeechCredentials(), LocalVoiceSlotMode.EXCLUSIVE)
            assertTrue(provider.supportsLiveStreaming)
            val result = provider.transcribeStream(frames, SttRequest(liveStreaming = true))
            assertEquals(expectedText, result.text)
            assertEquals(registry.vendorIdFor(asr), result.vendorId)
        }
        assertEquals(LocalVoiceSlotMode.EXCLUSIVE, observedLocalSlotMode)

        // File STT vendors: QWEN_FLASH, QWEN_FILE, LOCAL (WAV stripped to PCM), AZURE, BAIDU, IFLYTEK, TENCENT, XIAOMI, DEEPSEEK.
        listOf(
            SettingsAsrProvider.QWEN_FLASH to "qwen-file",
            SettingsAsrProvider.QWEN_FILE to "qwen-file",
            SettingsAsrProvider.LOCAL to "local-file",
            SettingsAsrProvider.AZURE to "azure-text",
            SettingsAsrProvider.BAIDU to "baidu-text",
            SettingsAsrProvider.IFLYTEK to "iflytek-file",
            SettingsAsrProvider.TENCENT to "tencent-text",
            SettingsAsrProvider.XIAOMI to "xiaomi-text",
            SettingsAsrProvider.DEEPSEEK to "deepseek-text",
        ).forEach { (asr, expectedText) ->
            val provider = registry.createSttProvider(context, SpeechSettings(asr = asr), SpeechCredentials())
            val result = provider.transcribeFile(wav, SttRequest())
            assertEquals(expectedText, result.text)
            assertEquals(registry.vendorIdFor(asr), result.vendorId)
            assertTrue(result.isFinal)
        }
        assertEquals(6, observedLocalPcmSize)
        assertTrue("qwen-file:QWEN_FLASH" in calls)
        assertTrue("qwen-file:QWEN_FILE" in calls)
        assertTrue("azure-file" in calls)
        assertTrue("baidu-file" in calls)
        assertTrue("iflytek-file" in calls)
        assertTrue("tencent-file" in calls)
        assertTrue("xiaomi-file" in calls)
        assertTrue("deepseek-file" in calls)
    }

    @Test
    fun realtimeVoiceProviderSlotDefaultsToUnconfiguredAndSupportsRegistrationAndInvocation() = runBlocking {
        val registry = SpeechVendorRegistry()
        val initial = registry.activeRealtimeProvider()
        assertEquals(UnconfiguredRealtimeVoiceProvider.id, initial.id)
        assertEquals(VoiceTransportMode.REALTIME_DIRECT, initial.transportMode)
        assertFalse(initial.isAvailable())
        val unconfiguredError = runCatching { initial.openSession(RealtimeVoiceSessionConfig()) }.exceptionOrNull()
        assertTrue(unconfiguredError is SpeechFailure && unconfiguredError.code == SpeechErrorCode.CONFIGURATION)

        val cancelledReasons = mutableListOf<String>()
        val fakeProvider = object : RealtimeVoiceProvider {
            override val id: String = "gemini-live-direct"
            override val displayName: String = "Gemini Live Direct"
            override fun isAvailable(): Boolean = true
            override suspend fun openSession(config: RealtimeVoiceSessionConfig): RealtimeVoiceSession {
                val eventsFlow = MutableSharedFlow<RealtimeVoiceEvent>(replay = 4)
                return object : RealtimeVoiceSession {
                    override val sessionId: String = "live-1"
                    override val providerId: String = id
                    override val events: Flow<RealtimeVoiceEvent> = eventsFlow.asSharedFlow()
                    override suspend fun sendAudioIn(pcmChunk: ByteArray) { eventsFlow.emit(RealtimeVoiceEvent.AudioOut(pcmChunk)) }
                    override suspend fun commitAudioIn() { eventsFlow.emit(RealtimeVoiceEvent.TurnCompleted) }
                    override suspend fun cancelBargeIn(reason: String) {
                        cancelledReasons += reason
                        eventsFlow.emit(RealtimeVoiceEvent.BargeInCancelled(reason))
                    }
                    override suspend fun close() = Unit
                }
            }
        }

        registry.registerRealtimeProvider(fakeProvider)
        assertEquals("gemini-live-direct", registry.activeRealtimeProvider().id)
        assertEquals(1, registry.realtimeProviders().size)
        assertTrue(registry.resolveRealtimeProvider("gemini-live-direct").isAvailable())

        val session = registry.activeRealtimeProvider().openSession(RealtimeVoiceSessionConfig())
        session.sendAudioIn(byteArrayOf(42, 43))
        val firstEvent = session.events.first()
        assertTrue(firstEvent is RealtimeVoiceEvent.AudioOut)
        assertArrayEquals(byteArrayOf(42, 43), (firstEvent as RealtimeVoiceEvent.AudioOut).pcmChunk)
        session.cancelBargeIn("interrupt_now")
        assertEquals(listOf("interrupt_now"), cancelledReasons)

        registry.unregisterRealtimeProvider("gemini-live-direct")
        assertEquals(UnconfiguredRealtimeVoiceProvider.id, registry.activeRealtimeProvider().id)
        assertFalse(registry.activeRealtimeProvider().isAvailable())
    }
}
