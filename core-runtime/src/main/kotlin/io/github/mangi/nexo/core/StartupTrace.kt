package io.github.mangi.nexo.core

import android.os.Trace
import java.util.concurrent.atomic.AtomicInteger

private val startupTraceCookie = AtomicInteger()

/** An async slice survives suspension, cancellation and a switch between Room and UI threads. */
suspend fun <T> traceStartup(name: String, block: suspend () -> T): T {
    if (!Trace.isEnabled()) return block()
    val cookie = startupTraceCookie.incrementAndGet()
    Trace.beginAsyncSection(name, cookie)
    return try {
        block()
    } finally {
        Trace.endAsyncSection(name, cookie)
    }
}
