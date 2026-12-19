package io.github.mangi.nexo.agent.artifact

import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Concurrent file tools wait for the same subject scan. Retry failed scans on the next call. */
class SubjectArtifactProjection {
    private val lock = Mutex()
    private var projected = false

    suspend fun ensureProjected(project: suspend () -> Unit): Unit = lock.withLock {
        currentCoroutineContext().ensureActive()
        if (!projected) {
            try {
                project()
                currentCoroutineContext().ensureActive()
                projected = true
            } catch (failure: Exception) {
                if (failure is RunStopSignal || failure is CancellationException || failure is InterruptedException) throw failure
                // The artifact index is optional. Avoid logging private paths or attachment content.
                android.util.Log.w("SubjectProjection", "Artifact scan failed: ${failure.javaClass.simpleName}")
            }
        }
    }
}
