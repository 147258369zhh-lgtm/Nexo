package io.github.mangi.nexo.agent.voice

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Test

@Suppress("DEPRECATION")
class LocalVoiceResourcePolicyTest {
    @Test
    fun playbackIsReleasedBeforeRecognitionAndTextModelIsNeverTouched() {
        assertEquals(
            listOf(LocalSpeechKind.TTS),
            LocalVoiceResourcePolicy.releaseTargets(
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, speaking = false, listening = false,
            ),
        )
        assertEquals(
            listOf(LocalSpeechKind.TTS, LocalSpeechKind.ASR),
            LocalVoiceResourcePolicy.releaseTargets(
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, speaking = false, listening = false,
            ),
        )
        assertEquals(
            emptyList<LocalSpeechKind>(),
            LocalVoiceResourcePolicy.releaseTargets(
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, speaking = true, listening = false,
            ),
        )
        assertEquals(
            emptyList<LocalSpeechKind>(),
            LocalVoiceResourcePolicy.releaseTargets(
                ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, speaking = false, listening = false,
            ),
        )
        assertEquals(
            listOf(LocalSpeechKind.TTS, LocalSpeechKind.ASR),
            LocalVoiceResourcePolicy.releaseTargets(
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, speaking = true, listening = false,
            ),
        )
        assertEquals(
            listOf(LocalSpeechKind.TTS),
            LocalVoiceResourcePolicy.releaseTargets(
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, speaking = false, listening = true,
            ),
        )
        assertEquals(listOf(LocalSpeechKind.TTS, LocalSpeechKind.ASR), io.github.zhh_lgtm.nexo.voice.LocalVoiceResourcePolicy.evictionOrder)
    }
}
