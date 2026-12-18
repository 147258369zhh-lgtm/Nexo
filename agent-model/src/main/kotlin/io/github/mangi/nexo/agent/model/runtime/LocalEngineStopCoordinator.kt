package io.github.mangi.nexo.agent.model.runtime

import io.github.mangi.nexo.agent.model.LocalEngineKind
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Keeps host-process cleanup aligned with one isolated-engine stop attempt. */
class LocalEngineStopCoordinator(
    private val activeHostPid: (LocalEngineKind, String) -> Int?,
    private val stopEngine: suspend (LocalEngineKind, String) -> Unit,
    private val reapHost: (Int) -> Unit,
) {
    suspend fun stop(kind: LocalEngineKind, recordId: String) {
        val capturedPid = activeHostPid(kind, recordId)
        var completed = false
        try {
            stopEngine(kind, recordId)
            completed = true
        } finally {
            withContext(NonCancellable) {
                val currentPid = activeHostPid(kind, recordId)
                val pidToReap = capturedPid ?: currentPid
                if (pidToReap != null && (!completed || currentPid == pidToReap)) {
                    reapHost(pidToReap)
                }
            }
        }
    }
}
