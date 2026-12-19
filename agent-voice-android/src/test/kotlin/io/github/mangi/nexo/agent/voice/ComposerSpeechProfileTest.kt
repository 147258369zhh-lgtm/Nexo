package io.github.mangi.nexo.agent.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComposerSpeechProfileTest {
    @Test fun correctionPreservesRawTextWhenUnavailable() = runBlocking {
        assertEquals("原文", finishSpeechTranscript("原文", false) { error("not called") })
        assertEquals("原文", finishSpeechTranscript("原文", true) { "  " })
        assertEquals("原文", finishSpeechTranscript("原文", true) { error("failed") })
        assertEquals("修正", finishSpeechTranscript("原文", true) { "修正" })
    }

    @Test fun stoppedSegmentNeverBecomesSendableRawText() = runBlocking {
        for (failure in listOf(io.github.mangi.nexo.agent.runtime.AgentRunCancelledException(), InterruptedException())) {
            var calls = 0
            val refiner = SpeechTranscriptRefiner(
                loadConfig = { io.github.mangi.nexo.agent.model.ModelConfig(
                    baseUrl = "https://fixture.invalid", apiKey = "", model = "fixture", systemPrompt = "",
                ) },
                request = { _, _ -> calls++; throw failure },
            )
            val result = runCatching { finishSpeechTranscript("字".repeat(2_015), true, refiner::refine) }
            assertTrue(result.exceptionOrNull()?.javaClass == failure.javaClass)
            assertEquals(1, calls)
        }
    }

    @Test fun splittingMakesProgressAndKeepsSurrogatePairs() {
        val text = "a\uD83D\uDE00" + "bc"
        val spans = SpeechTranscriptRefiner.splitTranscript(text, 2)
        assertEquals(text, spans.joinToString(""))
        assertTrue(spans.all { it.length in 1..2 && !it.last().isHighSurrogate() })
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SpeechTranscriptRefiner.splitTranscript(text, 1)
        }
    }

    @Test fun cancellationIsNotConvertedIntoSendableRawText() = runBlocking {
        val result = runCatching { finishSpeechTranscript("原文", true) { throw CancellationException("cancel") } }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }
}
