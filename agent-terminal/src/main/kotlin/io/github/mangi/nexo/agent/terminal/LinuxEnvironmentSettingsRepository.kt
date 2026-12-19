package io.github.mangi.nexo.agent.terminal

import android.content.Context
import io.github.mangi.nexo.data.datastore.LinuxSettingsStorage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class LinuxExecutionSelection(val distribution: LinuxDistribution, val backend: LinuxExecutionBackend)

/** Linux 发行版与执行后端选择的单一持久化入口。旧 `"debian"` 配置自动平滑迁移至 `UBUNTU`。 */
object LinuxEnvironmentSettingsRepository {
    private val storage get() = LinuxSettingsStorage.current()

    private val selectionMutex = Mutex()
    @Volatile
    private var cachedSelection: LinuxDistribution? = null
    private val cachedBackends = java.util.concurrent.ConcurrentHashMap<LinuxDistribution, LinuxExecutionBackend>()

    fun backend(context: Context, distribution: LinuxDistribution): LinuxExecutionBackend =
        cachedBackends[distribution] ?: defaultBackend(context, distribution)

    @Suppress("DEPRECATION")
    fun backendFlow(context: Context, distribution: LinuxDistribution): Flow<LinuxExecutionBackend> {
        val primary = storage.linuxBackendFlow(distribution.wireName)
        if (distribution != LinuxDistribution.UBUNTU) {
            return primary.map { value ->
                decodeBackend(value)
                    ?.also { cachedBackends[distribution] = it }
                    ?: defaultBackend(context, distribution)
            }
        }
        val legacyDebian = storage.linuxBackendFlow(LinuxDistribution.DEBIAN.wireName)
        return combine(primary, legacyDebian) { ubuntuVal, debianVal ->
            (decodeBackend(ubuntuVal) ?: decodeBackend(debianVal))
                ?.also { cachedBackends[distribution] = it }
                ?: defaultBackend(context, distribution)
        }
    }

    suspend fun selectBackend(distribution: LinuxDistribution, backend: LinuxExecutionBackend) = selectionMutex.withLock {
        storage.setLinuxBackend(distribution.wireName, backend.wireName)
        cachedBackends[distribution] = backend
    }

    @Suppress("DEPRECATION")
    private fun defaultBackend(context: Context, distribution: LinuxDistribution): LinuxExecutionBackend = resolveBackend(
        legacyReady = LinuxEnvironmentPaths.rootfsReady(
            LinuxEnvironmentPaths.legacyRootfsDir(context, distribution).absolutePath,
        ),
        prootReady = LinuxEnvironmentPaths.rootfsReady(
            LinuxEnvironmentPaths.rootfsDir(context, distribution, LinuxExecutionBackend.PROOT).absolutePath,
        ),
        rootAvailable = TerminalRuntime.rootAvailable,
        chrootReady = LinuxEnvironmentPaths.rootfsReady(
            LinuxEnvironmentPaths.rootfsDir(context, distribution, LinuxExecutionBackend.CHROOT).absolutePath,
        ),
    )

    fun resolveBackend(
        legacyReady: Boolean,
        prootReady: Boolean,
        rootAvailable: Boolean,
        chrootReady: Boolean = false,
    ): LinuxExecutionBackend = when {
        rootAvailable && chrootReady -> LinuxExecutionBackend.CHROOT
        legacyReady -> LinuxExecutionBackend.CHROOT
        prootReady -> LinuxExecutionBackend.PROOT
        rootAvailable -> LinuxExecutionBackend.CHROOT
        else -> LinuxExecutionBackend.PROOT
    }

    fun selectedFlow(context: Context): Flow<LinuxDistribution> =
        storage.linuxDistributionFlow()
            .map { persisted ->
                decode(persisted) ?: defaultSelection(context.applicationContext)
            }
            .onEach { cachedSelection = it }

    fun current(context: Context): LinuxDistribution =
        cachedSelection ?: defaultSelection(context.applicationContext)

    @Suppress("DEPRECATION")
    suspend fun initialize(context: Context) = selectionMutex.withLock {
        val legacyDebianBackend = decodeBackend(storage.linuxBackendFlow(LinuxDistribution.DEBIAN.wireName).first())
        LinuxDistribution.entries.forEach { distribution ->
            val value = storage.linuxBackendFlow(distribution.wireName).first()
            val selected = decodeBackend(value)
                ?: if (distribution == LinuxDistribution.UBUNTU) legacyDebianBackend else null
            if (selected != null) cachedBackends[distribution] = selected else cachedBackends.remove(distribution)
        }
        cachedSelection = selectedFlow(context.applicationContext).first()
    }

    /** First runs must read persisted settings rather than freeze the startup fallback. */
    @Suppress("DEPRECATION")
    suspend fun executionSelection(context: Context): LinuxExecutionSelection = selectionMutex.withLock {
        val distribution = decode(storage.linuxDistributionFlow().first()) ?: defaultSelection(context.applicationContext)
        val primaryValue = storage.linuxBackendFlow(distribution.wireName).first()
        val legacyValue = if (distribution == LinuxDistribution.UBUNTU && primaryValue == null) {
            storage.linuxBackendFlow(LinuxDistribution.DEBIAN.wireName).first()
        } else {
            null
        }
        val selected = decodeBackend(primaryValue)
            ?: decodeBackend(legacyValue)
            ?: defaultBackend(context, distribution)
        val prootReady = LinuxEnvironmentPaths.rootfsReady(
            LinuxEnvironmentPaths.rootfsDir(context.applicationContext, distribution, LinuxExecutionBackend.PROOT).absolutePath,
        )
        val backend = if (selected == LinuxExecutionBackend.CHROOT && !TerminalRuntime.rootAvailable && prootReady) {
            LinuxExecutionBackend.PROOT
        } else {
            selected
        }
        cachedBackends[distribution] = backend
        cachedSelection = distribution
        LinuxExecutionSelection(distribution, backend)
    }

    suspend fun select(distribution: LinuxDistribution) = selectionMutex.withLock {
        val normalized = normalizeSelection(distribution)
        storage.setLinuxDistribution(normalized.wireName)
        cachedSelection = normalized
    }

    internal fun decode(value: String?): LinuxDistribution? = when (value?.trim()?.lowercase()) {
        "ubuntu" -> LinuxDistribution.UBUNTU
        // 历史 "debian" 持久化值平滑迁移为单一主发行版 Ubuntu 24.04 LTS。
        "debian" -> LinuxDistribution.UBUNTU
        else -> null
    }

    @Suppress("DEPRECATION")
    private fun normalizeSelection(distribution: LinuxDistribution): LinuxDistribution = when (distribution) {
        LinuxDistribution.UBUNTU, LinuxDistribution.DEBIAN -> LinuxDistribution.UBUNTU
    }

    private fun decodeBackend(value: String?): LinuxExecutionBackend? =
        LinuxExecutionBackend.entries.firstOrNull { it.wireName == value }

    private fun defaultSelection(context: Context): LinuxDistribution = LinuxDistribution.UBUNTU
}
