package io.github.mangi.nexo.agent.terminal

import android.content.Context
import android.os.Build
import io.github.mangi.nexo.core.AndroidAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface LinuxBackendSwitchResult {
    data class Switched(
        val backend: LinuxExecutionBackend,
        val preparedOffline: Boolean,
        val summary: String,
    ) : LinuxBackendSwitchResult

    data class Failed(
        val backend: LinuxExecutionBackend,
        val reason: String,
    ) : LinuxBackendSwitchResult
}

/**
 * 在 PRoot（普通模式）与 Root chroot（Root 模式）间切换并自动准备目标运行时：
 * - Ubuntu 24.04 LTS 共享单一物理 rootfs 与 `/workspace`；
 * - CHROOT -> PROOT 切换时将共享 rootfs 与工作区中 root 属主文件无损归还给 App UID，
 *   实现零拷贝瞬切，无需重新解压；
 * - 首次切换若底座未就绪，严格从本地校验包仓离线物化。
 */
object LinuxBackendSwitchManager {
    suspend fun switchAndPrepare(
        context: Context,
        distribution: LinuxDistribution,
        targetBackend: LinuxExecutionBackend,
        onProgress: suspend (String) -> Unit = {},
    ): LinuxBackendSwitchResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (targetBackend == LinuxExecutionBackend.CHROOT && !TerminalRuntime.rootAvailable) {
            return@withContext LinuxBackendSwitchResult.Failed(
                targetBackend,
                "未授予 Root 权限，无法切换到 Root chroot 模式（普通模式不受影响）。",
            )
        }

        val effectiveDist = LinuxDistribution.UBUNTU
        val sourceBackend = if (targetBackend == LinuxExecutionBackend.CHROOT) {
            LinuxExecutionBackend.PROOT
        } else {
            LinuxExecutionBackend.CHROOT
        }
        val sourceRootfs = LinuxEnvironmentPaths.rootfsDir(appContext, effectiveDist, sourceBackend)
        val targetRootfs = LinuxEnvironmentPaths.rootfsDir(appContext, effectiveDist, targetBackend)

        if (LinuxEnvironmentPaths.rootfsReady(sourceRootfs.absolutePath)) {
            onProgress("正在同步共享 Ubuntu 底座与工作区权限…")
            LinuxOfflinePackageStore.harvestFromRootfs(appContext, effectiveDist, sourceRootfs)
        }
        if (targetBackend == LinuxExecutionBackend.PROOT) {
            // CHROOT -> PROOT：归还共享 rootfs 与工作区的 App UID 属主，保障瞬切零拷贝可用。
            if (targetRootfs.isDirectory) {
                UbuntuEnvironmentInstaller.normalizeSharedRootfsOwnership(appContext, targetRootfs)
            }
            LinuxOfflinePackageStore.restoreWorkspaceOwnership(appContext)
        }

        val targetInstaller = UbuntuEnvironmentInstaller(appContext, backend = targetBackend)
        val targetStatus = targetInstaller.status()
        if (targetStatus.state == DebianEnvironmentState.READY) {
            LinuxOfflinePackageStore.harvestFromRootfs(appContext, effectiveDist, targetRootfs)
            val sharedHint = if (sourceRootfs.canonicalPath == targetRootfs.canonicalPath) {
                "已瞬切至 ${targetBackend.wireName}，继续共享同一 Ubuntu 24.04 系统与所有已装工具"
            } else {
                "已切换到 ${targetBackend.wireName}，并保留原有系统配置与已安装工具"
            }
            LinuxEnvironmentSettingsRepository.selectBackend(effectiveDist, targetBackend)
            return@withContext LinuxBackendSwitchResult.Switched(
                backend = targetBackend,
                preparedOffline = false,
                summary = sharedHint,
            )
        }

        val rootfsArtifact = UbuntuEnvironmentInstaller.artifactForAbis(Build.SUPPORTED_ABIS.toList())
        val archiveReady = rootfsArtifact != null &&
            VerifiedArtifactDownloader().verify(rootfsArtifact, LinuxOfflinePackageStore.rootfsFile(appContext, rootfsArtifact))

        if (!archiveReady && !LinuxEnvironmentPaths.rootfsReady(targetRootfs.absolutePath)) {
            LinuxEnvironmentSettingsRepository.selectBackend(effectiveDist, targetBackend)
            return@withContext LinuxBackendSwitchResult.Switched(
                backend = targetBackend,
                preparedOffline = false,
                summary = "已切换到 ${targetBackend.wireName}；本地尚未缓存 ${rootfsArtifact?.fileName ?: "Ubuntu 24.04"} 校验包，请点击安装一次后即可离线切换",
            )
        }

        onProgress("正在从本地校验包离线准备 Ubuntu 24.04 (${targetBackend.wireName})…")
        val baseResult = targetInstaller.materializeOffline { progress ->
            val hint = when (progress.stage) {
                DebianInstallStage.CHECKING -> "校验本地安装包完整性…"
                DebianInstallStage.EXTRACTING -> "离线解压 Ubuntu 24.04 系统底座…"
                DebianInstallStage.INSTALLING_TOOLS -> "离线安装基础 CLI 工具链…"
                else -> "准备中…"
            }
            onProgress(hint)
        }
        when (baseResult) {
            is DebianInstallResult.Failed -> {
                return@withContext LinuxBackendSwitchResult.Failed(
                    targetBackend,
                    baseResult.message ?: "离线准备 Ubuntu 24.04 失败",
                )
            }
            DebianInstallResult.RootUnavailable,
            DebianInstallResult.BusyBoxUnavailable,
            DebianInstallResult.EnvironmentUnavailable,
            is DebianInstallResult.UnsupportedAbi,
            DebianInstallResult.BaseNotInstalled -> {
                return@withContext LinuxBackendSwitchResult.Failed(
                    targetBackend,
                    "目标运行环境条件不满足（$baseResult）",
                )
            }
            is DebianInstallResult.ToolsInstalled,
            is DebianInstallResult.BaseInstalled,
            DebianInstallResult.AlreadyReady -> Unit
        }

        val manifest = LinuxOfflinePackageStore.readManifest(appContext, effectiveDist)
        val replayed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val profileLookup = (LinuxPackageProfiles.ALL +
            listOfNotNull(
                LinuxPlaywrightProfile.profile.takeIf { it.specs.containsKey(effectiveDist) },
                LinuxFridaClientProbe.profile(targetBackend).takeIf { LinuxFridaClientProbe.supports(effectiveDist) },
            )).associateBy { it.id }

        val orderedIds = resolveProfileOrder(manifest.installedProfiles, profileLookup)
        for (profileId in orderedIds) {
            val profile = profileLookup[profileId] ?: continue
            onProgress("正在离线部署 ${profile.displayName}…")
            val res = LinuxPackageProfileInstaller(appContext, effectiveDist, profile, targetBackend)
                .install(force = false, repair = false, offlineOnly = true) { }
            when (res) {
                PackageProfileInstallResult.Installed,
                PackageProfileInstallResult.AlreadyReady -> replayed += profileId
                else -> {
                    AndroidAgentLogger.warn("Offline switch skipped profile=$profileId target=${targetBackend.wireName} result=$res")
                    skipped += profileId
                }
            }
        }

        if (manifest.apkAnalysisInstalled) {
            onProgress("正在离线部署 APK 分析与回编译工具链…")
            val apkRes = LinuxApkAnalysisInstaller(appContext, effectiveDist, backend = targetBackend)
                .install(force = false, offlineOnly = true)
            if (apkRes == ApkAnalysisInstallResult.Installed || apkRes == ApkAnalysisInstallResult.AlreadyReady) {
                replayed += "apk_analysis"
            } else {
                skipped += "apk_analysis"
            }
        }

        LinuxOfflinePackageStore.restoreStoreOwnership(appContext)
        val detail = buildString {
            append("已断网完成 ${targetBackend.wireName} 自动准备与切换")
            if (replayed.isNotEmpty()) append("（已离线恢复 ${replayed.size} 项工具：${replayed.joinToString(", ")}）")
            if (skipped.isNotEmpty()) append("；部分未缓存离线包待联网后可补齐：${skipped.joinToString(", ")}")
        }
        LinuxEnvironmentSettingsRepository.selectBackend(effectiveDist, targetBackend)
        LinuxBackendSwitchResult.Switched(targetBackend, preparedOffline = true, summary = detail)
    }

    fun resolveProfileOrder(
        profileIds: List<String>,
        catalog: Map<String, LinuxPackageProfile>,
    ): List<String> {
        val result = linkedSetOf<String>()
        val visiting = mutableSetOf<String>()
        fun visit(id: String) {
            if (id in result || !visiting.add(id)) return
            catalog[id]?.dependsOn?.let { dep -> visit(dep.id) }
            visiting.remove(id)
            if (id in catalog) result += id
        }
        profileIds.forEach(::visit)
        return result.toList()
    }
}
