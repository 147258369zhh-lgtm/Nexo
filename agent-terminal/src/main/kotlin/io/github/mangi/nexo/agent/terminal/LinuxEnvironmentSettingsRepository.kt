package io.github.mangi.nexo.agent.terminal

import android.content.Context
import io.github.mangi.nexo.data.datastore.LinuxSettingsStorage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import io.github.mangi.nexo.agent.device.RootAccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class LinuxExecutionSelection(val distribution: LinuxDistribution, val backend: LinuxExecutionBackend)

/** 单一 Ubuntu 文件系统。按最新授权选择后端，显式普通模式仅降低权限。 */
object LinuxEnvironmentSettingsRepository {
    private val storage get() = LinuxSettingsStorage.current()
    private val selectionMutex = Mutex()
    private const val OVERRIDE = "ubuntu.explicit"
    @Volatile private var rootless = false

    fun backend(context: Context, distribution: LinuxDistribution): LinuxExecutionBackend =
        resolveBackend(TerminalRuntime.rootAvailable, rootless)

    fun backendFlow(context: Context, distribution: LinuxDistribution): Flow<LinuxExecutionBackend> =
        combine(storage.linuxBackendFlow(OVERRIDE), RootAccess.state) { mode, state ->
            resolveBackend(state.isGranted, mode == LinuxExecutionBackend.PROOT.wireName)
        }.distinctUntilChanged()

    suspend fun selectBackend(distribution: LinuxDistribution, backend: LinuxExecutionBackend) = selectionMutex.withLock {
        storage.setLinuxBackend(OVERRIDE, backend.wireName)
        rootless = backend == LinuxExecutionBackend.PROOT
    }

    fun resolveBackend(rootAvailable: Boolean, requireRootless: Boolean = false): LinuxExecutionBackend =
        if (rootAvailable && !requireRootless) LinuxExecutionBackend.CHROOT else LinuxExecutionBackend.PROOT

    fun selectedFlow(context: Context): Flow<LinuxDistribution> = flowOf(LinuxDistribution.UBUNTU)

    fun current(context: Context): LinuxDistribution = LinuxDistribution.UBUNTU

    suspend fun initialize(context: Context) = selectionMutex.withLock {
        rootless = storage.linuxBackendFlow(OVERRIDE).first() == LinuxExecutionBackend.PROOT.wireName
    }

    suspend fun executionSelection(context: Context): LinuxExecutionSelection {
        initialize(context)
        return LinuxExecutionSelection(LinuxDistribution.UBUNTU, backend(context, LinuxDistribution.UBUNTU))
    }

    suspend fun select(distribution: LinuxDistribution) {
        storage.setLinuxDistribution(LinuxDistribution.UBUNTU.wireName)
    }
}
