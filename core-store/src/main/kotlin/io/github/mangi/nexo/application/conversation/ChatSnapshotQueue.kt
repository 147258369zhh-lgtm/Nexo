package io.github.mangi.nexo.application.conversation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async

/** Serializes chat snapshots. Restore can replace the writer only after its outstanding work drains. */
class ChatSnapshotQueue<W : Any>(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    initialWriter: W,
    private val onFailure: (Throwable) -> Unit,
) {
    private val lock = Any()
    private var tail: Job? = null
    private var paused = false
    private var writer = initialWriter

    fun currentWriter(): W = synchronized(lock) { writer }

    suspend fun awaitPending() = synchronized(lock) { tail }?.join()

    fun pauseForRestore(): Job? = synchronized(lock) {
        check(!paused) { "备份正在导入" }
        paused = true
        tail
    }

    fun replaceRestoreBaseline(newWriter: () -> W) = synchronized(lock) {
        check(paused && tail?.isCompleted != false)
        writer = newWriter()
    }

    fun resumeAfterRestore() = synchronized(lock) { paused = false }

    fun enqueue(save: suspend (W) -> Unit, afterCommit: () -> Unit): Deferred<Boolean> = synchronized(lock) {
        if (paused) return@synchronized CompletableDeferred(false)
        val previous = tail
        val target = writer
        scope.async(dispatcher) {
            try {
                previous?.join()
                save(target)
                afterCommit()
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                onFailure(failure)
                false
            }
        }.also { tail = it }
    }
}
