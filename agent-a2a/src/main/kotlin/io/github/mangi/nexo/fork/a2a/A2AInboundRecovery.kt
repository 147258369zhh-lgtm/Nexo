package io.github.mangi.nexo.fork.a2a

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The service holds lifecycleMutex for all *Locked calls. Only close may run concurrently. */
class A2AInboundRecovery internal constructor(
    scope: CoroutineScope,
    private val lifecycleMutex: Mutex,
    private val waitMs: suspend (Long) -> Unit,
    private val probe: (Int) -> Boolean,
) {
    constructor(scope: CoroutineScope, lifecycleMutex: Mutex) :
        this(scope, lifecycleMutex, { delay(it) }, ::probeLocalPort)

    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val worker = scope + owner
    private var retryJob: Job? = null
    private var healthJob: Job? = null
    private var nextDelayMs = INITIAL_DELAY_MS

    fun close() = owner.cancel()

    fun cancelLocked() {
        retryJob?.cancel()
        retryJob = null
        healthJob?.cancel()
        healthJob = null
    }

    fun scheduleRetryLocked(onScheduled: () -> Unit, retry: suspend () -> Unit) {
        if (!owner.isActive || retryJob?.isActive == true) return
        cancelLocked()
        onScheduled()
        val backoff = nextDelayMs
        nextDelayMs = (backoff * 2).coerceAtMost(MAX_DELAY_MS)
        retryJob = worker.launch {
            waitMs(backoff)
            lifecycleMutex.withLock {
                if (!isActive || retryJob !== coroutineContext.job) return@withLock
                // A failed start may schedule the next attempt from inside this callback.
                retryJob = null
                retry()
            }
        }
    }

    fun monitorLocked(
        enabledPort: () -> Int?,
        onDisabled: () -> Unit,
        onProbe: (port: Int, healthy: Boolean, consecutiveFailures: Int) -> Unit,
    ) {
        if (!owner.isActive || healthJob?.isActive == true) return
        cancelLocked()
        nextDelayMs = INITIAL_DELAY_MS
        healthJob = worker.launch {
            var failures = 0
            while (isActive) {
                waitMs(PROBE_INTERVAL_MS)
                val port = enabledPort()
                // Blocking socket I/O must not hold up a stop or replacement listener.
                val healthy = port != null && probe(port)
                lifecycleMutex.withLock {
                    if (!isActive || healthJob !== coroutineContext.job) return@launch
                    if (port == null) {
                        onDisabled()
                        return@launch
                    }
                    failures = if (healthy) 0 else failures + 1
                    onProbe(port, healthy, failures)
                }
            }
        }
    }

    private companion object {
        const val INITIAL_DELAY_MS = 1_000L
        const val MAX_DELAY_MS = 30_000L
        const val PROBE_INTERVAL_MS = 15_000L
        const val PROBE_TIMEOUT_MS = 1_000

        fun probeLocalPort(port: Int): Boolean = try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), PROBE_TIMEOUT_MS)
            }
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
