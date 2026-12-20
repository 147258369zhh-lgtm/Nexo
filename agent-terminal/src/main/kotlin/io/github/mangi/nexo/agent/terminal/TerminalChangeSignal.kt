package io.github.mangi.nexo.agent.terminal

internal class TerminalChangeSignal {
    private val monitor = Object()
    private var version = 0L

    fun snapshot(): Long = synchronized(monitor) { version }

    fun signal() = synchronized(monitor) {
        version++
        monitor.notifyAll()
    }

    fun awaitChange(previous: Long, timeoutMs: Long) = synchronized(monitor) {
        if (version == previous && timeoutMs > 0) monitor.wait(timeoutMs)
    }
}
