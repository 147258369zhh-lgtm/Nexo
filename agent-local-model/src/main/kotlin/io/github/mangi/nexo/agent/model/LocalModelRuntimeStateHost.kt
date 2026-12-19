package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.runtime.LocalModelRuntimeStateCoordinator
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import kotlinx.coroutines.flow.StateFlow

/** Shares one runtime state coordinator across local-model engines. */
object LocalModelRuntimeStateHost {
    private val coordinator = LocalModelRuntimeStateCoordinator {
        it is AgentRunCancelledException
    }

    val runtime: StateFlow<LocalModelRuntimeSnapshot> = coordinator.runtime

    fun publishRuntimeSnapshot(snapshot: LocalModelRuntimeSnapshot) =
        coordinator.publishRuntimeSnapshot(snapshot)

    fun finishRuntimeGeneration(recordId: String, backend: String, loadedAt: Long) =
        coordinator.finishRuntimeGeneration(recordId, backend, loadedAt)

    suspend fun <T> trackRuntimeStartup(
        snapshot: LocalModelRuntimeSnapshot,
        load: suspend (LocalModelRuntimeStateCoordinator.RuntimeStartup) -> T,
    ): T = coordinator.trackRuntimeStartup(snapshot, load)
}
