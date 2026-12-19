package io.github.mangi.nexo.agent.model

import android.content.ComponentCallbacks2
import android.content.Context
import kotlinx.coroutines.*

import io.github.mangi.nexo.agent.model.runtime.LocalEngineStopCoordinator
import io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling

object LocalModelResourceOwner {
    private val localEngineStopCoordinator = LocalEngineStopCoordinator(
        activeHostPid = { kind, recordId -> NexoLocalEngines.activeHostPid(kind, recordId) },
        stopEngine = { kind, recordId ->
            LocalInferenceScheduling.stopModel(recordId).use {
                withContext(Dispatchers.IO) {
                    withTimeout(5_000) {
                        NexoLocalEngines.arbiter.stop(kind, recordId)
                    }
                }
            }
        },
        reapHost = { pid -> LocalHostProcessReaper.reap(pid) },
    )

    suspend fun stop(kind: LocalEngineKind, recordId: String) = localEngineStopCoordinator.stop(kind, recordId)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun memoryPressure(context: Context, level: Int) {
        val app = context.applicationContext
        NexoLocalEngines.bindContext(app)
        val critical = LocalModelMemoryTrimPolicy.isCritical(level) ||
            (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && NexoLocalEngines.isTightMemory(app))
        scope.launch {
            try {
                NexoLocalEngines.arbiter.onMemoryPressure(
                    level = level,
                    critical = critical,
                    includeExclusive = critical,
                )
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Nexo model memory relief failed: type=${failure.javaClass.simpleName}")
            }
        }
    }
}
