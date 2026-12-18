package io.github.mangi.nexo.agent.model

import android.content.ComponentCallbacks2
import android.content.Context
import kotlinx.coroutines.*

internal fun isCriticalMemoryTrimLevel(level: Int): Boolean = LocalModelMemoryTrimPolicy.isCritical(level)

internal fun isBackgroundMemoryTrimLevel(level: Int): Boolean =
    LocalModelMemoryTrimPolicy.isBackgroundOrUiHidden(level)

internal object LocalModelResourceOwner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var context: Context? = null

    fun memoryPressure(context: Context, level: Int) {
        val app = context.applicationContext
        this.context = app
        NexoLocalEngines.bindContext(app)
        val critical = isCriticalMemoryTrimLevel(level) ||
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

    /** Called inside the existing text slot, so competing text engines yield; embedding stays alive unless memory is tight. */
    suspend fun prepareText(providerId: String) {
        val target = LocalEngineKind.fromProviderId(providerId) ?: return
        if (NexoLocalEngines.isTightMemory(context)) {
            NexoLocalEngines.arbiter.stop(LocalEngineKind.EMBEDDING)
        }
        LocalEngineKind.entries
            .filter { it.slotClass == LocalEngineSlotClass.TEXT_LLM && it != target }
            .forEach { other -> NexoLocalEngines.arbiter.stop(other) }
    }

    /** Called from an embedding inference slot before loading its native engine; keeps text loaded when RAM permits. */
    suspend fun prepareEmbedding() {
        if (NexoLocalEngines.isTightMemory(context)) {
            LocalEngineKind.entries
                .filter { it.slotClass == LocalEngineSlotClass.TEXT_LLM }
                .forEach { kind -> NexoLocalEngines.arbiter.stop(kind) }
        }
    }
}
