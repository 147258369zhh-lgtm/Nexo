package io.github.mangi.nexo.agent.browser

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlinx.coroutines.Dispatchers

/** Synchronous tool boundary. One non-suspending turn per tab, no permanent worker.
 * Closing or switching a tab still uses the registry directly. */
internal class BrowserTabQueue {
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val stateLock = ReentrantLock()
    private val changed = stateLock.newCondition()
    @Volatile var revision = 0L
        private set

    fun signal() = stateLock.withLock {
        revision++
        changed.signalAll()
    }

    fun awaitChange(previous: Long, timeoutMs: Long, check: () -> Unit) {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (revision == previous) {
            check()
            val remaining = until - System.nanoTime()
            if (remaining <= 0) return
            stateLock.withLock {
                if (revision == previous) changed.awaitNanos(minOf(remaining, 50_000_000L))
            }
        }
        check()
    }

    fun <T> execute(check: () -> Unit, action: (() -> Unit) -> T): T {
        val scope = RunExecutionScope.current()
        val result = CompletableFuture<T>()
        val started = AtomicBoolean()
        val verify = {
            if (result.isCancelled) throw java.util.concurrent.CancellationException("Browser caller stopped")
            scope?.throwIfStopped()
            check()
        }
        val turn: suspend () -> T = {
            started.set(true)
            verify()
            action(verify)
        }
        // RunExecutionScope is a ThreadContextElement and follows the turn onto the IO worker.
        turn.startCoroutine(Continuation(if (scope == null) dispatcher else dispatcher + scope) { outcome ->
            outcome.fold(result::complete, result::completeExceptionally)
        })
        try {
            while (!started.get()) {
                try {
                    return result.get(50, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    if (!started.get()) verify()
                }
            }
            return result.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } finally {
            if (!result.isDone) result.cancel(false)
        }
    }
}
