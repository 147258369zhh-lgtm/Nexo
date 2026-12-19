package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import androidx.annotation.VisibleForTesting
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

object AgentMetricsWriters {
    private val pending = mutableMapOf<Pair<Context, String>, AgentRunTelemetrySnapshot>()
    private var phaseWriter: ExecutorService? = null
    private var runWriter: ExecutorService? = null
    private var terminatedApplications: WeakHashMap<Context, Unit>? = null

    @Synchronized
    fun recordPhase(app: Context, write: Runnable) {
        if (terminatedApplications?.containsKey(app) == true) return
        val writer = phaseWriter ?: ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(128),
            { job -> Thread(job, "nexo-phase-metrics").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardPolicy()).apply { allowCoreThreadTimeOut(true) }.also { phaseWriter = it }
        writer.execute(write)
    }

    @Synchronized
    fun <T> withRunWriter(app: Context, submit: (ExecutorService) -> T): T? {
        if (terminatedApplications?.containsKey(app) == true) return null
        val writer = runWriter ?: Executors.newSingleThreadExecutor { Thread(it, "nexo-metrics-io") }
            .also { runWriter = it }
        return submit(writer)
    }

    /** Coalesce queued snapshots only. A running save cannot monopolize the writer or delay a flush barrier. */
    fun enqueue(app: Context, snapshot: AgentRunTelemetrySnapshot, save: (AgentRunTelemetrySnapshot) -> Unit) {
        withRunWriter(app) { writer ->
            val key = app to snapshot.recordId
            synchronized(pending) {
                val old = pending[key]
                if (old != null) {
                    if (old.status == AgentMetricStatus.RUNNING && snapshot.revision > old.revision) pending[key] = snapshot
                    return@synchronized
                }
                pending[key] = snapshot
                writer.execute {
                    val latest = synchronized(pending) { checkNotNull(pending.remove(key)) }
                    save(latest)
                }
            }
        }
    }

    fun flushRuns() {
        val barrier = synchronized(this) { runWriter?.submit {} }
        barrier?.get(10, TimeUnit.SECONDS)
    }

    @VisibleForTesting
    @Synchronized
    fun drainAndClose(terminated: Context?, closeDatabase: () -> Unit) {
        if (terminated != null) {
            val retired = terminatedApplications ?: WeakHashMap<Context, Unit>().also { terminatedApplications = it }
            retired[terminated] = Unit
        }
        val writers = listOfNotNull(phaseWriter, runWriter)
        writers.forEach { it.shutdown() }
        // An enqueued writer needs the database monitor while it finishes its transaction.
        // The caller acquires that monitor only inside closeDatabase, after both queues drain.
        writers.forEach { check(it.awaitTermination(30, TimeUnit.SECONDS)) { "Metrics writer did not drain" } }
        phaseWriter = null
        runWriter = null
        closeDatabase()
    }
}
