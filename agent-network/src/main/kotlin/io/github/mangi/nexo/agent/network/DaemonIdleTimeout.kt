package io.github.mangi.nexo.agent.network

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Timer and resource transitions share the owner's monitor. Stale timers/leases cannot
 * tear down a replacement process. No thread runs while the daemon is disabled. */
class DaemonIdleTimeout(
    private val monitor: Any,
    private val timeoutMs: Long,
    private val expire: () -> Unit,
) {
    private var generation = 0L
    private var sequence = 0L
    private var active = 0
    private var armed = false
    private var timer: java.util.concurrent.ScheduledFuture<*>? = null

    fun start() = synchronized(monitor) {
        stop()
        armed = true
        schedule()
    }

    fun touch() = synchronized(monitor) {
        if (armed && active == 0) {
            cancelTimer()
            schedule()
        }
    }

    fun stop() = synchronized(monitor) {
        generation++
        armed = false
        active = 0
        cancelTimer()
    }

    fun acquire(): AutoCloseable = synchronized(monitor) {
        check(armed) { "Daemon has stopped" }
        val owner = generation
        val closed = AtomicBoolean()
        active++
        cancelTimer()
        AutoCloseable {
            synchronized(monitor) {
                if (closed.compareAndSet(false, true) && owner == generation && --active == 0) schedule()
            }
        }
    }

    private fun cancelTimer() {
        sequence++
        timer?.cancel(false)
        timer = null
    }

    private fun schedule() {
        val ticket = ++sequence
        timer = executor.schedule({
            synchronized(monitor) {
                if (armed && ticket == sequence && active == 0) {
                    stop()
                    expire()
                }
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)
    }

    private companion object {
        val executor by lazy {
            ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, "nexo-daemon-idle").apply { isDaemon = true }
            }.apply {
                removeOnCancelPolicy = true
                setKeepAliveTime(10, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
        }
    }
}
