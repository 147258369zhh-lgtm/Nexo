package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Releases lower-priority speech first and checks pressure before evicting the text model. */
class LocalModelMemoryRelief(
    private val releaseSpeech: suspend (Int) -> Unit,
    private val stillLowMemory: () -> Boolean,
    private val releaseText: (Boolean) -> Unit,
) {
    private val mutex = Mutex()

    suspend fun relieve(level: Int) = mutex.withLock {
        val critical = LocalModelMemoryTrimPolicy.isCritical(level)
        releaseSpeech(level)
        val low = stillLowMemory()
        if (low || critical || LocalModelMemoryTrimPolicy.isBackgroundTrim(level)) {
            releaseText(critical)
        }
    }
}
