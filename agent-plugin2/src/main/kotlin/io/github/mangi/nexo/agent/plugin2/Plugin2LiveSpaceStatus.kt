package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.LinuxPackageProfiles
import io.github.mangi.nexo.agent.terminal.ProotCommandBuilder
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.terminal.linuxPackageProfileReady
import kotlinx.coroutines.flow.StateFlow

/**
 * Concise read-only UI projection for Live Space plugins (resident status, watcher freshness,
 * and missing Linux profiles) keeping UI screens free of runtime/storage/terminal internals.
 */
data class Plugin2LiveSpaceInfo(
    val isResident: Boolean,
    val residentStatus: ResidentStatus?,
    val watcherCount: Int,
    val latestWatcherSummary: String,
    val latestWatcherRunAt: Long,
    val requiredLinuxProfiles: List<String>,
    val missingLinuxProfiles: List<String>,
) {
    val hasWatchers: Boolean get() = watcherCount > 0
    val hasMissingLinuxProfiles: Boolean get() = missingLinuxProfiles.isNotEmpty()
}

class Plugin2LiveSpaceStatus(private val runtime: (Context) -> Plugin2Runtime) {
    fun residentStatusFlow(context: Context): StateFlow<Map<String, ResidentStatus>> =
        runtime(context).residentStatuses

    fun watcherSnapshotsFlow(context: Context): StateFlow<Map<String, Plugin2WatcherSnapshot>> =
        runtime(context).watcherEngine.snapshotsFlow

    suspend fun refreshPluginWatchers(context: Context, pluginId: String): List<Plugin2WatcherRunOutcome> =
        runtime(context).watcherEngine.runDueWatchers(
            eventFilter = null,
            force = true,
            pluginIdFilter = pluginId,
        )

    fun missingLinuxProfiles(context: Context, requiredProfiles: List<String>): List<String> {
        if (requiredProfiles.isEmpty()) return emptyList()
        val app = context.applicationContext
        val distribution = LinuxEnvironmentSettingsRepository.current(app)
        val preferred = LinuxEnvironmentSettingsRepository.backend(app, distribution)
        val backend = if (preferred == LinuxExecutionBackend.CHROOT &&
            !TerminalRuntime.rootAvailable &&
            ProotCommandBuilder.available()
        ) {
            LinuxExecutionBackend.PROOT
        } else {
            preferred
        }
        val rootfs = LinuxEnvironmentPaths.rootfsDir(app, distribution, backend)
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)) {
            return requiredProfiles
        }
        val byId = LinuxPackageProfiles.ALL.associateBy { it.id }
        return requiredProfiles.filter { id ->
            val profile = byId[id] ?: return@filter true
            !linuxPackageProfileReady(rootfs, profile)
        }
    }

    fun inspect(
        context: Context,
        record: Plugin2Record,
        residentStatuses: Map<String, ResidentStatus>,
        watcherSnapshots: Map<String, Plugin2WatcherSnapshot>,
    ): Plugin2LiveSpaceInfo {
        val m = record.manifest
        val isResident = m.runtime?.resident == true
        val residentStatus = if (isResident) {
            residentStatuses[record.id] ?: ResidentStatus(record.id, ResidentDaemonState.STOPPED)
        } else null
        val latestSnap = watcherSnapshots.values
            .filter { it.pluginId == record.id }
            .maxByOrNull { it.lastRunAt }
        val requiredProfiles = m.requires.linuxProfiles
        val missingProfiles = missingLinuxProfiles(context, requiredProfiles)
        return Plugin2LiveSpaceInfo(
            isResident = isResident,
            residentStatus = residentStatus,
            watcherCount = m.watchers.size,
            latestWatcherSummary = latestSnap?.lastSummary.orEmpty(),
            latestWatcherRunAt = latestSnap?.lastRunAt ?: 0L,
            requiredLinuxProfiles = requiredProfiles,
            missingLinuxProfiles = missingProfiles,
        )
    }
}
