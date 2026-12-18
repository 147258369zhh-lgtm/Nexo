package io.github.mangi.nexo.agent.model.runtime

import io.github.mangi.nexo.agent.model.LocalEngineKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LocalEngineStopCoordinatorTest {
    @Test
    fun successfulStopReapsCapturedHostWhenPidIsUnchanged() = runBlocking {
        val events = mutableListOf<String>()
        val coordinator = coordinator(
            activeHostPid = { _, _ -> events += "pid"; 101 },
            stopEngine = { kind, id -> events += "stop:$kind:$id" },
            reapHost = { pid -> events += "reap:$pid" },
        )

        coordinator.stop(LocalEngineKind.LITERT_TEXT, "model-a")

        assertEquals(
            listOf("pid", "stop:LITERT_TEXT:model-a", "pid", "reap:101"),
            events,
        )
    }

    @Test
    fun successfulStopDoesNotReapAReplacementHost() = runBlocking {
        var pidReads = 0
        val reaped = mutableListOf<Int>()
        val coordinator = coordinator(
            activeHostPid = { _, _ -> if (pidReads++ == 0) 101 else 202 },
            reapHost = { reaped += it },
        )

        coordinator.stop(LocalEngineKind.GGUF_TEXT, "model-a")

        assertEquals(emptyList<Int>(), reaped)
    }

    @Test
    fun failedStopReapsCapturedHostAndPropagatesFailure() = runBlocking {
        val failure = IllegalStateException("engine stop failed")
        var pidReads = 0
        val reaped = mutableListOf<Int>()
        val coordinator = coordinator(
            activeHostPid = { _, _ -> if (pidReads++ == 0) 101 else 202 },
            stopEngine = { _, _ -> throw failure },
            reapHost = { reaped += it },
        )

        val actual = runCatching { coordinator.stop(LocalEngineKind.MNN_TEXT, "model-a") }.exceptionOrNull()

        assertSame(failure, actual)
        assertEquals(listOf(101), reaped)
    }

    @Test
    fun cancelledStopStillReapsInsideNonCancellableCleanup() = runBlocking {
        val cancellation = CancellationException("stop cancelled")
        val reaped = mutableListOf<Int>()
        val coordinator = coordinator(
            activeHostPid = { _, _ -> 303 },
            stopEngine = { _, _ -> throw cancellation },
            reapHost = { reaped += it },
        )

        val actual = runCatching { coordinator.stop(LocalEngineKind.EMBEDDING, "model-a") }.exceptionOrNull()

        assertSame(cancellation, actual)
        assertEquals(listOf(303), reaped)
    }

    private fun coordinator(
        activeHostPid: (LocalEngineKind, String) -> Int? = { _, _ -> 101 },
        stopEngine: suspend (LocalEngineKind, String) -> Unit = { _, _ -> },
        reapHost: (Int) -> Unit = {},
    ) = LocalEngineStopCoordinator(
        activeHostPid = activeHostPid,
        stopEngine = stopEngine,
        reapHost = reapHost,
    )
}
