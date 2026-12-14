package io.github.mangi.nexo.agent.terminal

import android.content.Context
import java.io.File

/** Linux rootfs 的磁盘布局和就绪判定。Ubuntu 24.04 LTS 在 Chroot 与 PRoot 间共享同一 rootfs。 */
internal object LinuxEnvironmentPaths {
    const val READY_MARKER = ".nexo-environment-ready"
    const val COMMON_TOOLS_MARKER = ".nexo-common-tools-ready"
    const val APK_ANALYSIS_MARKER = ".nexo-apk-analysis-ready"
    const val PYTHON_TOOLS_MARKER = ".nexo-python-tools-ready"
    const val NODE_TOOLS_MARKER = ".nexo-node-tools-ready"
    const val SSH_TOOLS_MARKER = ".nexo-ssh-tools-ready"
    const val KIMI_TOOLS_MARKER = ".nexo-kimi-tools-ready"
    const val TOOLSET_REVISION = 1
    const val DEBIAN_TOOLSET_REVISION = 2
    const val UBUNTU_TOOLSET_REVISION = 3
    const val APK_ANALYSIS_REVISION = 5
    const val PYTHON_TOOLS_REVISION = 3
    const val NODE_TOOLS_REVISION = 4
    const val SSH_TOOLS_REVISION = 1
    const val KIMI_TOOLS_REVISION = 1

    fun sharedUbuntuRootfsDir(context: Context): File =
        File(TerminalPrivateStorage.sharedUbuntuEnvironment(context.filesDir), "rootfs")

    fun environmentDir(context: Context, distribution: LinuxDistribution): File =
        environmentDir(context, distribution, LinuxEnvironmentSettingsRepository.backend(context, distribution))

    @Suppress("DEPRECATION")
    fun environmentDir(context: Context, distribution: LinuxDistribution, backend: LinuxExecutionBackend): File =
        when (distribution) {
            LinuxDistribution.UBUNTU -> TerminalPrivateStorage.sharedUbuntuEnvironment(context.filesDir)
            LinuxDistribution.DEBIAN -> legacyEnvironmentDir(context, distribution, backend)
        }

    fun legacyEnvironmentDir(context: Context, distribution: LinuxDistribution, backend: LinuxExecutionBackend): File =
        if (backend == LinuxExecutionBackend.CHROOT) {
            File(context.filesDir, "terminal/${distribution.wireName}")
        } else {
            TerminalPrivateStorage.prootEnvironment(context.filesDir, distribution)
        }

    fun rootfsDir(context: Context, distribution: LinuxDistribution): File =
        rootfsDir(context, distribution, LinuxEnvironmentSettingsRepository.backend(context, distribution))

    @Suppress("DEPRECATION")
    fun rootfsDir(context: Context, distribution: LinuxDistribution, backend: LinuxExecutionBackend): File =
        when (distribution) {
            LinuxDistribution.UBUNTU -> sharedUbuntuRootfsDir(context)
            LinuxDistribution.DEBIAN -> {
                val sharedUbuntu = sharedUbuntuRootfsDir(context)
                if (rootfsReady(sharedUbuntu.absolutePath)) {
                    sharedUbuntu
                } else {
                    File(legacyEnvironmentDir(context, distribution, backend), "rootfs")
                }
            }
        }

    @Suppress("DEPRECATION")
    fun legacyRootfsDir(context: Context, distribution: LinuxDistribution): File =
        File(legacyEnvironmentDir(context, distribution, LinuxExecutionBackend.CHROOT), "rootfs")

    fun artifactDir(context: Context): File =
        File(context.cacheDir, "linux-installer/artifacts")

    fun profileStagingDir(context: Context, profile: String): File {
        val primary = File(context.filesDir, "linux-environment/staging/$profile.installing")
        val parent = primary.parentFile
        if (parent != null && (parent.isDirectory || parent.mkdirs()) && parent.canWrite()) {
            return primary
        }
        return File(context.cacheDir, "linux-installer/profiles/$profile.installing")
    }

    /**
     * 仅作为旧版分离路径的兜底推导；对于共享 Ubuntu rootfs，调用方应显式传入 [LinuxExecutionBackend]。
     */
    fun backendOf(rootfsPath: String?): LinuxExecutionBackend =
        if (TerminalPrivateStorage.isProotPath(rootfsPath)) LinuxExecutionBackend.PROOT else LinuxExecutionBackend.CHROOT

    /**
     * 显式 backend 优先；若未显式传入且指向共享 Ubuntu rootfs，则根据执行身份推导（user -> PROOT, root -> CHROOT），
     * 保障未改动的旧调用方（如 MCP/Plugin 桥）在共享 rootfs 下正常分流。
     */
    fun resolveBackend(
        rootfsPath: String?,
        explicitBackend: LinuxExecutionBackend? = null,
        identity: String? = null,
    ): LinuxExecutionBackend {
        if (explicitBackend != null) return explicitBackend
        if (TerminalPrivateStorage.isProotPath(rootfsPath)) return LinuxExecutionBackend.PROOT
        if (TerminalPrivateStorage.isSharedUbuntuPath(rootfsPath) && identity == "user") {
            return LinuxExecutionBackend.PROOT
        }
        return LinuxExecutionBackend.CHROOT
    }

    fun rootfsReady(rootfsPath: String?): Boolean {
        if (rootfsPath.isNullOrBlank()) return false
        return File(rootfsPath, READY_MARKER).isFile
    }

    @Suppress("DEPRECATION")
    fun commonToolsReady(rootfsPath: String?, distribution: LinuxDistribution = LinuxDistribution.UBUNTU): Boolean {
        if (!rootfsReady(rootfsPath)) return false
        val marker = File(rootfsPath, COMMON_TOOLS_MARKER)
        if (!marker.isFile) return false
        return runCatching {
            val revisions = marker.readLines().map(String::trim)
            if ("toolset=$TOOLSET_REVISION" !in revisions) return false
            when (distribution) {
                LinuxDistribution.UBUNTU ->
                    "ubuntu_toolset=$UBUNTU_TOOLSET_REVISION" in revisions
                LinuxDistribution.DEBIAN ->
                    "ubuntu_toolset=$UBUNTU_TOOLSET_REVISION" in revisions ||
                        "debian_toolset=$DEBIAN_TOOLSET_REVISION" in revisions
            }
        }.getOrDefault(false)
    }
}
