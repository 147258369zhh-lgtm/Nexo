package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.LocalModelRuntimeStateHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LocalModelRuntimeStartupTest {
    private val starting = LocalModelRuntimeSnapshot("model", LocalModelRuntimeState.STARTING)

    @Test fun failedOrCancelledGenerationSettlesOnlyItsOwnLoadedInstance() {
        val before = LocalModelRuntimeStateHost.runtime.value
        val generating = starting.copy(state = LocalModelRuntimeState.GENERATING, backend = "CPU",
            loadedAt = 100L, liveGeneratedTokens = 3)
        try {
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(generating)
            LocalModelRuntimeStateHost.finishRuntimeGeneration("other", "CPU", 100L)
            LocalModelRuntimeStateHost.finishRuntimeGeneration("model", "GPU", 99L)
            assertEquals(generating, LocalModelRuntimeStateHost.runtime.value)
            LocalModelRuntimeStateHost.finishRuntimeGeneration("model", "CPU", 100L)
            assertEquals(LocalModelRuntimeSnapshot("model", LocalModelRuntimeState.READY, "CPU", "已就绪", 100L),
                LocalModelRuntimeStateHost.runtime.value)
            val complete = generating.copy(state = LocalModelRuntimeState.READY, liveTokensPerSecond = 11.5)
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(complete)
            LocalModelRuntimeStateHost.finishRuntimeGeneration("model", "CPU", 100L)
            assertEquals(complete, LocalModelRuntimeStateHost.runtime.value)
        } finally {
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(before)
        }
    }

    @Test fun preflightErrorAndCancellationSettleAndPropagate() = runBlocking {
        val before = LocalModelRuntimeStateHost.runtime.value
        try {
            val denied = IllegalStateException("memory budget denied")
            val failure = runCatching { LocalModelRuntimeStateHost.trackRuntimeStartup<Unit>(starting) { throw denied } }
            assertSame(denied, failure.exceptionOrNull())
            assertEquals(starting.copy(state = LocalModelRuntimeState.FAILED, message = denied.message.orEmpty()),
                LocalModelRuntimeStateHost.runtime.value)

            val cancelled = CancellationException("cancelled")
            val cancellation = runCatching { LocalModelRuntimeStateHost.trackRuntimeStartup<Unit>(starting) { throw cancelled } }
            assertSame(cancelled, cancellation.exceptionOrNull())
            assertEquals(starting.copy(state = LocalModelRuntimeState.STOPPED), LocalModelRuntimeStateHost.runtime.value)
            val stoppedRun = io.github.mangi.nexo.agent.runtime.AgentRunCancelledException()
            val runFailure = runCatching { LocalModelRuntimeStateHost.trackRuntimeStartup<Unit>(starting) { throw stoppedRun } }
            assertSame(stoppedRun, runFailure.exceptionOrNull())
            assertEquals(LocalModelRuntimeState.STOPPED, LocalModelRuntimeStateHost.runtime.value.state)
        } finally {
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(before)
        }
    }

    @Test fun olderAttemptForTheSameModelCannotClearTheNewAttempt() = runBlocking {
        val before = LocalModelRuntimeStateHost.runtime.value
        try {
            val finishOld = CompletableDeferred<Unit>()
            val oldStarted = CompletableDeferred<Unit>()
            val old = async {
                runCatching { LocalModelRuntimeStateHost.trackRuntimeStartup<Unit>(starting) {
                    oldStarted.complete(Unit)
                    finishOld.await()
                    throw CancellationException("older attempt")
                } }
            }
            oldStarted.await()
            LocalModelRuntimeStateHost.trackRuntimeStartup(starting) { current ->
                finishOld.complete(Unit)
                old.await()
                assertEquals(starting, LocalModelRuntimeStateHost.runtime.value)
                current.publish(starting.copy(state = LocalModelRuntimeState.READY))
            }
            assertEquals(starting.copy(state = LocalModelRuntimeState.READY), LocalModelRuntimeStateHost.runtime.value)
        } finally {
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(before)
        }
    }
}
