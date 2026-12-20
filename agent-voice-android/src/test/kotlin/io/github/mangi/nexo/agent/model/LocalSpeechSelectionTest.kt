package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.voice.LocalSpeechKind
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalSpeechSelectionTest {
    private val record = LocalModelRecord(
        "new", "Speech", "new.onnx", LocalModelFormat.ONNX, 1, "test",
        inputModalities = listOf("text"), outputModalities = listOf("audio"),
    )
    private val previous = SpeechSettings(
        tts = TtsProvider.LOCAL, localTtsModelId = "old", localAsrModelId = "other",
        localTtsLocale = "en", localTtsVoiceId = "voice", recognitionEnabled = true,
    )

    @Test fun changingTheVoiceModelClearsItsLocaleAndVoiceAndPreservesTheRevision() = runBlocking {
        val writes = mutableListOf<Pair<SpeechSettings, Long>>()
        val warmed = mutableListOf<SpeechSettings>()
        val selection = LocalSpeechSelection(
            { previous to 42L },
            { settings, kind -> assertEquals(LocalSpeechKind.TTS, kind); warmed.add(settings) },
            { settings, revision -> writes.add(settings to revision) },
        )
        selection.start(record.copy(id = "old"), automatic = true)
        assertEquals(previous, warmed.single())
        assertTrue(writes.isEmpty())
        selection.start(record)
        val expected = previous.copy(localTtsModelId = "new", localTtsLocale = "", localTtsVoiceId = "")
        assertEquals(expected, warmed.last())
        assertEquals(expected to 42L, writes.single())
    }

    @Test fun cancelledWarmupNeverCommitsASelection() = runBlocking {
        val cancellation = CancellationException("cancel")
        val selection = LocalSpeechSelection(
            { previous to 42L }, { _, _ -> throw cancellation }, { _, _ -> error("unexpected save") },
        )
        assertSame(cancellation, runCatching { selection.start(record) }.exceptionOrNull())
    }

    @Test fun removalClearsOnlyMatchingReferencesAndDoesNotWriteForUnrelatedModels() {
        assertNull(previous.withoutLocalSpeechModel("new"))
        assertEquals(previous.copy(tts = TtsProvider.NONE, localTtsModelId = ""),
            previous.withoutLocalSpeechModel("old"))
        assertEquals(previous.copy(recognitionEnabled = false, localAsrModelId = ""),
            previous.withoutLocalSpeechModel("other"))
        assertEquals(previous.copy(tts = TtsProvider.NONE, recognitionEnabled = false,
            localTtsModelId = "", localAsrModelId = ""),
            previous.copy(localAsrModelId = "old").withoutLocalSpeechModel("old"))
    }
}
