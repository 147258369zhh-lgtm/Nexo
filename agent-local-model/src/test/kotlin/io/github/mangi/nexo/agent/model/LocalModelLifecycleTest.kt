package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalModelLifecycleTest {
    private val record = LocalModelRecord("fixture", "Test", "test.gguf", LocalModelFormat.GGUF, 1, "hash")
    private val events = mutableListOf<String>()

    private fun lifecycle(speech: Boolean, onStop: () -> Unit = {}) = LocalModelLifecycle(
        isSpeech = { speech },
        stopSpeech = { events.add("speech:$it") },
        withSpeechStopped = { id, action ->
            events.add("stop-speech:$id")
            try { action() } finally { events.add("release-speech") }
        },
        blockInference = { id ->
            events.add("block:$id")
            AutoCloseable { events.add("release") }
        },
        stopEngine = { kind, id -> events.add("$kind:$id"); onStop() },
        detachSpeech = { events.add("detach:$it") },
    )

    @Test fun embeddingTakesPriorityAndRetainsTheStopLeaseUntilRemoval() = runBlocking {
        lifecycle(true).delete(record.copy(outputModalities = listOf("audio", "embedding"))) { events.add("delete") }
        assertEquals(listOf("block:fixture", "EMBEDDING:fixture", "detach:fixture", "delete", "release"), events)
    }

    @Test fun cancelledStopReleasesTheLeaseWithoutDetachingOrDeleting() = runBlocking {
        val cancelled = CancellationException("cancel")
        val result = runCatching {
            lifecycle(false) { throw cancelled }.delete(record) { events.add("delete") }
        }
        assertSame(cancelled, result.exceptionOrNull())
        assertEquals(listOf("block:fixture", "GGUF_TEXT:fixture", "release"), events)
    }

    @Test fun speechRemovalRunsEntirelyInsideItsOwnStopScope() = runBlocking {
        val failure = java.io.IOException("storage")
        val result = runCatching {
            lifecycle(true).delete(record) { events.add("delete"); throw failure }
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(listOf("stop-speech:fixture", "detach:fixture", "delete", "release-speech"), events)
    }
}
