package io.github.zhh_lgtm.nexo.run

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Orders observation, foreground registration, durable submission and runtime handoff for one run. */
object ChatRunStartupPolicy {
    class Dispatch internal constructor() {
        internal var requested = false
            private set

        @PublishedApi internal fun markRequested() {
            requested = true
        }

        inline fun <T> toRuntime(checkRunning: () -> Unit, dispatch: () -> T): T {
            checkRunning()
            markRequested()
            return dispatch()
        }
    }

    fun start(
        scope: CoroutineScope, worker: CoroutineContext, observe: (Job) -> Unit,
        acquireLease: (() -> Boolean)?, releaseLease: () -> Unit, leaseDenied: () -> Unit,
        awaitSave: suspend () -> Boolean, saveFailed: suspend () -> Unit,
        onFailure: suspend (Exception, runtimeRequested: Boolean) -> Unit,
        prepare: suspend Dispatch.() -> Unit,
    ) {
        val job = scope.launch(worker, start = CoroutineStart.LAZY) {
            val dispatch = Dispatch()
            try {
                if (awaitSave()) dispatch.prepare() else saveFailed()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onFailure(failure, dispatch.requested)
            }
        }
        observe(job)
        if (acquireLease != null) {
            if (!acquireLease()) {
                job.cancel()
                leaseDenied()
                return
            }
            job.invokeOnCompletion { releaseLease() }
        }
        job.start()
    }
}
