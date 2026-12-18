package io.github.mangi.nexo.agent.model.runtime

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owns process-local model runtime status transitions independently of Android storage. */
class LocalModelRuntimeStateCoordinator(
    private val isRunCancellation: (Throwable) -> Boolean = { false },
) {
    private val runtimeSnapshotLock = Any()
    private var runtimeStartup: RuntimeStartup? = null
    private val mutableRuntime = MutableStateFlow(LocalModelRuntimeSnapshot())

    val runtime: StateFlow<LocalModelRuntimeSnapshot> = mutableRuntime.asStateFlow()

    inner class RuntimeStartup(val recordId: String) {
        fun publish(snapshot: LocalModelRuntimeSnapshot) {
            require(snapshot.recordId == recordId)
            synchronized(runtimeSnapshotLock) {
                if (runtimeStartup !== this) return
                mutableRuntime.value = snapshot
                if (snapshot.state != LocalModelRuntimeState.STARTING) runtimeStartup = null
            }
        }

        fun fail(message: String, cause: Throwable? = null): Nothing =
            throw IllegalStateException(message, cause)
    }

    fun publishRuntimeSnapshot(snapshot: LocalModelRuntimeSnapshot) {
        synchronized(runtimeSnapshotLock) {
            runtimeStartup = null
            mutableRuntime.value = snapshot
        }
    }

    /** A cancelled generation can leave a usable engine resident. Preserve its ready status. */
    fun finishRuntimeGeneration(recordId: String, backend: String, loadedAt: Long) {
        synchronized(runtimeSnapshotLock) {
            val current = mutableRuntime.value
            if (current.recordId == recordId && current.state == LocalModelRuntimeState.GENERATING &&
                current.loadedAt == loadedAt
            ) {
                mutableRuntime.value = LocalModelRuntimeSnapshot(
                    recordId = recordId,
                    state = LocalModelRuntimeState.READY,
                    backend = backend,
                    message = "已就绪",
                    loadedAt = loadedAt,
                )
            }
        }
    }

    suspend fun <T> trackRuntimeStartup(
        snapshot: LocalModelRuntimeSnapshot,
        load: suspend (RuntimeStartup) -> T,
    ): T {
        require(snapshot.state == LocalModelRuntimeState.STARTING)
        val startup = RuntimeStartup(requireNotNull(snapshot.recordId))
        synchronized(runtimeSnapshotLock) {
            runtimeStartup = startup
            mutableRuntime.value = snapshot
        }
        try {
            return load(startup)
        } catch (cancelled: CancellationException) {
            startup.publish(LocalModelRuntimeSnapshot(startup.recordId, LocalModelRuntimeState.STOPPED))
            throw cancelled
        } catch (failure: Throwable) {
            if (isRunCancellation(failure)) {
                startup.publish(LocalModelRuntimeSnapshot(startup.recordId, LocalModelRuntimeState.STOPPED))
            } else {
                startup.publish(
                    LocalModelRuntimeSnapshot(
                        startup.recordId,
                        LocalModelRuntimeState.FAILED,
                        message = failure.message ?: failure.javaClass.simpleName,
                    ),
                )
            }
            throw failure
        } finally {
            // A successful load must publish READY before returning the usable runtime.
            startup.publish(LocalModelRuntimeSnapshot(startup.recordId, LocalModelRuntimeState.STOPPED))
        }
    }
}
