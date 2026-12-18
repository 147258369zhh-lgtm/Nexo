package io.github.mangi.nexo.agent.model.runtime

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LocalModelRuntimeStateCoordinatorTest {
    private val starting = LocalModelRuntimeSnapshot("model", LocalModelRuntimeState.STARTING)

    @Test
    fun failureAndCancellationSettleAndPropagate() = runBlocking {
        val coordinator = LocalModelRuntimeStateCoordinator { it is RunCancellation }
        val failure = IllegalStateException("load failed")

        val failed = runCatching {
            coordinator.trackRuntimeStartup<Unit>(starting) { throw failure }
        }

        assertSame(failure, failed.exceptionOrNull())
        assertEquals(
            starting.copy(state = LocalModelRuntimeState.FAILED, message = "load failed"),
            coordinator.runtime.value,
        )

        val cancellation = CancellationException("cancelled")
        val cancelled = runCatching {
            coordinator.trackRuntimeStartup<Unit>(starting) { throw cancellation }
        }
        assertSame(cancellation, cancelled.exceptionOrNull())
        assertEquals(starting.copy(state = LocalModelRuntimeState.STOPPED), coordinator.runtime.value)

        val runCancellation = RunCancellation()
        val stopped = runCatching {
            coordinator.trackRuntimeStartup<Unit>(starting) { throw runCancellation }
        }
        assertSame(runCancellation, stopped.exceptionOrNull())
        assertEquals(starting.copy(state = LocalModelRuntimeState.STOPPED), coordinator.runtime.value)
    }

    @Test
    fun generationCompletionUpdatesOnlyTheMatchingLoadedInstance() {
        val coordinator = LocalModelRuntimeStateCoordinator()
        val generating = starting.copy(
            state = LocalModelRuntimeState.GENERATING,
            backend = "CPU",
            loadedAt = 100L,
            liveGeneratedTokens = 3,
        )
        coordinator.publishRuntimeSnapshot(generating)

        coordinator.finishRuntimeGeneration("other", "CPU", 100L)
        coordinator.finishRuntimeGeneration("model", "GPU", 99L)
        assertEquals(generating, coordinator.runtime.value)

        coordinator.finishRuntimeGeneration("model", "CPU", 100L)
        assertEquals(
            LocalModelRuntimeSnapshot("model", LocalModelRuntimeState.READY, "CPU", "已就绪", 100L),
            coordinator.runtime.value,
        )
    }

    @Test
    fun olderStartupCannotClearANewerAttemptForTheSameModel() = runBlocking {
        val coordinator = LocalModelRuntimeStateCoordinator()
        val finishOld = CompletableDeferred<Unit>()
        val oldStarted = CompletableDeferred<Unit>()
        val old = async {
            runCatching {
                coordinator.trackRuntimeStartup<Unit>(starting) {
                    oldStarted.complete(Unit)
                    finishOld.await()
                    throw CancellationException("older attempt")
                }
            }
        }
        oldStarted.await()

        coordinator.trackRuntimeStartup(starting) { current ->
            finishOld.complete(Unit)
            old.await()
            assertEquals(starting, coordinator.runtime.value)
            current.publish(starting.copy(state = LocalModelRuntimeState.READY))
        }

        assertEquals(starting.copy(state = LocalModelRuntimeState.READY), coordinator.runtime.value)
    }

    private class RunCancellation : RuntimeException("run cancelled")
}
