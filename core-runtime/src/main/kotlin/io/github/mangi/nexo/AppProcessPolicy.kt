package io.github.mangi.nexo

import android.app.Application
import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.NexoProcess
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership

object AppProcessPolicy {
    private val lightweightIsolatedProcesses: Set<NexoProcess> = setOf(
        NexoProcess.PLUGIN2_SANDBOX,
        NexoProcess.PLUGIN_LOGIN,
        NexoProcess.RESTORE,
        NexoProcess.ACCESSIBILITY,
        NexoProcess.GGUF,
        NexoProcess.MNN,
        NexoProcess.EMBEDDING,
        NexoProcess.LITERT,
    )

    fun isPlugin2Sandbox(processName: String, packageName: String): Boolean =
        ProcessOwnership.resolve(processName, packageName) == NexoProcess.PLUGIN2_SANDBOX

    fun isAccessibilityProcess(processName: String, packageName: String): Boolean =
        ProcessOwnership.resolve(processName, packageName) == NexoProcess.ACCESSIBILITY

    fun isPluginLoginProcess(processName: String, packageName: String): Boolean =
        ProcessOwnership.resolve(processName, packageName) == NexoProcess.PLUGIN_LOGIN

    fun isRestoreProcess(processName: String, packageName: String): Boolean =
        ProcessOwnership.resolve(processName, packageName) == NexoProcess.RESTORE

    fun isSecondaryProcess(processName: String?): Boolean =
        !processName.isNullOrBlank() && processName.contains(':')

    fun isLightweightIsolatedProcess(processName: String, packageName: String): Boolean =
        ProcessOwnership.resolve(processName, packageName) in lightweightIsolatedProcesses

    fun shouldInitializeFullRuntime(processName: String, packageName: String): Boolean =
        ProcessOwnership.resolve(processName, packageName) == NexoProcess.MAIN

    fun currentProcessName(): String? =
        runCatching { Application.getProcessName() }.getOrNull()

    fun requireMainProcess(context: Context) {
        val processName = currentProcessName()
        val resolved = resolveForEnforcement(processName, context.packageName)
        check(resolved == NexoProcess.MAIN) {
            "Main process required for this operation, got process=${processName ?: "<unknown>"}"
        }
    }

    fun requireDatabaseAccess(context: Context, dbName: String) {
        val processName = currentProcessName()
        val resolved = resolveForEnforcement(processName, context.packageName)
            ?: error("Unregistered process ${processName ?: "<unknown>"} cannot access database $dbName")
        check(ProcessOwnership.canAccessDatabase(resolved, dbName)) {
            "Process ${resolved.name} (${processName ?: context.packageName}) is not allowed to access database $dbName"
        }
    }

    private fun resolveForEnforcement(processName: String?, packageName: String): NexoProcess? {
        if (processName.isNullOrBlank()) return NexoProcess.MAIN
        ProcessOwnership.resolve(processName, packageName)?.let { return it }
        if (!isSecondaryProcess(processName)) return NexoProcess.MAIN
        return null
    }
}
