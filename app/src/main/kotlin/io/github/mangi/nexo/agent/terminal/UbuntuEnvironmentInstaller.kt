package io.github.mangi.nexo.agent.terminal

import android.content.Context
import android.os.Build
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.cli.NexoCliScriptDeployer
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

internal typealias UbuntuEnvironmentState = DebianEnvironmentState
internal typealias UbuntuEnvironmentStatus = DebianEnvironmentStatus
internal typealias UbuntuInstallStage = DebianInstallStage
internal typealias UbuntuInstallProgress = DebianInstallProgress
internal typealias UbuntuInstallResult = DebianInstallResult

/**
 * Nexo 单一主发行版 Ubuntu 24.04 LTS (`noble`) 安装器：
 * - Chroot (Root) 与 PRoot (免 Root) 共用 `filesDir/terminal-user/ubuntu/rootfs` 与 `/workspace`；
 * - 完整启用 `main restricted universe multiverse` 四组件 DEB822 源并自动测速国内镜像；
 * - 默认 `C.UTF-8`、`uv` + 全局预激活 `/opt/nexo/venv` + PyPI 国内源、Node.js LTS + npm 国内源、
 *   精简基础 CLI + `/usr/local/bin/nexo`（`build-essential` 改为按需安装）。
 */
internal class UbuntuEnvironmentInstaller(
    private val context: Context,
    httpClient: OkHttpClient = VerifiedArtifactDownloader.defaultHttpClient(),
    private val backend: LinuxExecutionBackend = LinuxEnvironmentSettingsRepository.backend(context, LinuxDistribution.UBUNTU),
) {
    private val artifactDownloader = VerifiedArtifactDownloader(httpClient)
    private val managedToolInstaller = PinnedLinuxToolInstaller(context)

    fun status(): UbuntuEnvironmentStatus {
        val rootfs = rootfsDir()
        val version = readInstalledVersion(rootfs)
        val state = when {
            commonToolsReady(rootfs) -> DebianEnvironmentState.READY
            baseRootfsReady(rootfs) -> DebianEnvironmentState.BASE_READY
            else -> DebianEnvironmentState.NOT_INSTALLED
        }
        return DebianEnvironmentStatus(state, version)
    }

    suspend fun installBase(
        onProgress: suspend (UbuntuInstallProgress) -> Unit = {},
    ): UbuntuInstallResult {
        installMutex.lock()
        return try {
            installBaseLocked(onProgress)
        } finally {
            installMutex.unlock()
        }
    }

    suspend fun installTools(
        onProgress: suspend (UbuntuInstallProgress) -> Unit = {},
    ): UbuntuInstallResult {
        installMutex.lock()
        return try {
            installToolsLocked(onProgress)
        } finally {
            installMutex.unlock()
        }
    }

    suspend fun materializeOffline(
        onProgress: suspend (UbuntuInstallProgress) -> Unit = {},
    ): UbuntuInstallResult {
        installMutex.lock()
        return try {
            materializeOfflineLocked(onProgress)
        } finally {
            installMutex.unlock()
        }
    }

    suspend fun upgradeBase(
        onProgress: suspend (UbuntuInstallProgress) -> Unit = {},
    ): UbuntuInstallResult {
        installMutex.lock()
        return try {
            withContext(Dispatchers.IO) {
                val rootfs = rootfsDir()
                if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)) return@withContext DebianInstallResult.BaseNotInstalled
                onProgress(DebianInstallProgress(DebianInstallStage.CHECKING))
                preflightFailure()?.let { return@withContext it }
                onProgress(DebianInstallProgress(DebianInstallStage.INSTALLING_TOOLS))
                val mirrors = resolvedAptMirrors(probeLatency = true)
                val result = runGuestToolsScript(rootfs, mirrors, action = "upgrade", offlineOnly = false)
                if (result.exitCode != 0) {
                    return@withContext DebianInstallResult.Failed(
                        DebianInstallStage.INSTALLING_TOOLS,
                        "SYSTEM_UPGRADE_FAILED",
                        "Ubuntu 24.04 系统升级失败；保留现有数据与软件包，请检查软件源和包管理状态",
                    )
                }
                NexoCliScriptDeployer.deployToRootfs(rootfs, backend)
                if (backend == LinuxExecutionBackend.CHROOT) normalizeSharedRootfsOwnership(context, rootfs)
                val version = readInstalledVersion(rootfs)
                    ?: return@withContext DebianInstallResult.Failed(
                        DebianInstallStage.CHECKING,
                        "VERSION_UNVERIFIED",
                        "无法读取升级后的 Ubuntu 系统版本",
                    )
                LinuxOfflinePackageStore.harvestFromRootfs(context, LinuxDistribution.UBUNTU, rootfs)
                LinuxOfflinePackageStore.restoreStoreOwnership(context)
                LinuxOfflinePackageStore.sealDebStore(context, LinuxDistribution.UBUNTU)
                LinuxOfflinePackageStore.recordBaseInstalled(
                    context,
                    LinuxDistribution.UBUNTU,
                    version,
                    artifactForAbis(Build.SUPPORTED_ABIS.toList())?.fileName.orEmpty(),
                )
                LinuxOfflinePackageStore.recordCommonToolsInstalled(context, LinuxDistribution.UBUNTU, UBUNTU_TOOLSET_REVISION)
                onProgress(DebianInstallProgress(DebianInstallStage.COMPLETE))
                DebianInstallResult.BaseInstalled(version)
            }
        } finally {
            installMutex.unlock()
        }
    }

    private suspend fun installBaseLocked(
        onProgress: suspend (UbuntuInstallProgress) -> Unit,
    ): UbuntuInstallResult = withContext(Dispatchers.IO) {
        val rootfs = rootfsDir()
        if (baseRootfsReady(rootfs)) return@withContext DebianInstallResult.AlreadyReady
        LinuxEnvironmentSettingsRepository.selectBackend(LinuxDistribution.UBUNTU, backend)
        val abis = Build.SUPPORTED_ABIS.toList()
        val artifact = artifactForAbis(
            abis = abis,
            customRootfsUrls = LinuxSourceSettings.sourceUrls(context, LinuxDistribution.UBUNTU, LinuxSourceSettings.ROOTFS),
        ) ?: return@withContext DebianInstallResult.UnsupportedAbi(
            abis.firstOrNull().orEmpty().ifBlank { "unknown" },
        )

        onProgress(DebianInstallProgress(DebianInstallStage.CHECKING))
        preflightFailure()?.let { return@withContext it }

        if (TerminalRuntime.rootAvailable) {
            LinuxOfflinePackageStore.restoreStoreOwnership(context)
            rootfs.parentFile?.takeIf { it.isDirectory }?.let { normalizeSharedRootfsOwnership(context, it) }
        }
        LinuxOfflinePackageStore.prepareStoreLayout(context)
        val archive = LinuxOfflinePackageStore.rootfsFile(context, artifact)
        archive.parentFile?.mkdirs()
        try {
            if (!artifactDownloader.verify(artifact, archive)) {
                onProgress(DebianInstallProgress(DebianInstallStage.DOWNLOADING))
                val downloadResult = artifactDownloader.downloadDetailed(artifact, archive) { downloadedBytes, totalBytes ->
                    onProgress(DebianInstallProgress(DebianInstallStage.DOWNLOADING, downloadedBytes, totalBytes))
                }
                if (!downloadResult.succeeded) {
                    return@withContext DebianInstallResult.Failed(
                        stage = DebianInstallStage.DOWNLOADING,
                        code = "DOWNLOAD_FAILED",
                        message = downloadResult.failureSummary?.let { "Ubuntu 底座镜像下载失败：$it" },
                    )
                }
            } else {
                onProgress(DebianInstallProgress(DebianInstallStage.DOWNLOADING, artifact.sizeBytes, artifact.sizeBytes))
            }
            coroutineContext.ensureActive()
            onProgress(DebianInstallProgress(DebianInstallStage.EXTRACTING))
            val mirrors = resolvedAptMirrors(probeLatency = true)
            if (!installRootfs(artifact, archive, rootfs, mirrors)) {
                return@withContext DebianInstallResult.Failed(DebianInstallStage.EXTRACTING)
            }
            runCatching {
                LinuxOfflinePackageStore.recordBaseInstalled(context, LinuxDistribution.UBUNTU, artifact.version, artifact.fileName)
            }.onFailure { err ->
                AndroidAgentLogger.warn("Ubuntu recordBaseInstalled failed: ${err.javaClass.simpleName}: ${err.message}")
            }
            LinuxOfflinePackageStore.restoreStoreOwnership(context)
        } catch (failure: RootlessInstallFailure) {
            return@withContext DebianInstallResult.Failed(DebianInstallStage.EXTRACTING, failure.code, failure.message)
        } catch (error: java.io.IOException) {
            return@withContext classifyInstallIoFailure(error, archive, rootfs, offline = false)
        } catch (error: IllegalArgumentException) {
            val detail = error.message?.trim()?.take(180)?.takeIf(String::isNotBlank)
            return@withContext DebianInstallResult.Failed(
                DebianInstallStage.EXTRACTING,
                "INVALID_ARCHIVE",
                if (detail != null) "Ubuntu 归档解压校验失败：$detail" else "Ubuntu 归档无效或包含不安全路径，请重新下载后重试",
            )
        }

        onProgress(DebianInstallProgress(DebianInstallStage.COMPLETE))
        DebianInstallResult.BaseInstalled(artifact.version)
    }

    internal suspend fun materializeOfflineLocked(
        onProgress: suspend (UbuntuInstallProgress) -> Unit = {},
    ): UbuntuInstallResult = withContext(Dispatchers.IO) {
        val rootfs = rootfsDir()
        if (commonToolsReady(rootfs)) {
            if (backend == LinuxExecutionBackend.PROOT) normalizeSharedRootfsOwnership(context, rootfs)
            onProgress(DebianInstallProgress(DebianInstallStage.COMPLETE))
            return@withContext DebianInstallResult.ToolsInstalled(readInstalledVersion(rootfs) ?: UBUNTU_VERSION)
        }
        val abis = Build.SUPPORTED_ABIS.toList()
        val artifact = artifactForAbis(abis)
            ?: return@withContext DebianInstallResult.UnsupportedAbi(abis.firstOrNull().orEmpty().ifBlank { "unknown" })
        val archive = LinuxOfflinePackageStore.rootfsFile(context, artifact)
        if (!baseRootfsReady(rootfs) && !artifactDownloader.verify(artifact, archive)) {
            return@withContext DebianInstallResult.Failed(
                DebianInstallStage.CHECKING,
                "OFFLINE_ARCHIVE_MISSING",
                "本地尚未保存已校验的 Ubuntu 24.04 安装包（${artifact.fileName}），请先在联网状态下完成一次安装",
            )
        }
        onProgress(DebianInstallProgress(DebianInstallStage.CHECKING))
        preflightFailure()?.let { return@withContext it }
        if (TerminalRuntime.rootAvailable) {
            LinuxOfflinePackageStore.restoreStoreOwnership(context)
            rootfs.parentFile?.takeIf { it.isDirectory }?.let { normalizeSharedRootfsOwnership(context, it) }
        }
        val mirrors = resolvedAptMirrors(probeLatency = false)
        if (!baseRootfsReady(rootfs)) {
            onProgress(DebianInstallProgress(DebianInstallStage.EXTRACTING))
            try {
                if (!installRootfs(artifact, archive, rootfs, mirrors)) {
                    return@withContext DebianInstallResult.Failed(DebianInstallStage.EXTRACTING)
                }
            } catch (failure: RootlessInstallFailure) {
                return@withContext DebianInstallResult.Failed(DebianInstallStage.EXTRACTING, failure.code, failure.message)
            } catch (error: java.io.IOException) {
                return@withContext classifyInstallIoFailure(error, archive, rootfs, offline = true)
            }
        }
        if (!commonToolsReady(rootfs)) {
            val debReport = LinuxOfflinePackageStore.verifyDebStoreForOfflineInstall(context, LinuxDistribution.UBUNTU)
            if (debReport.rejectedCount > 0 || debReport.verifiedCount == 0) {
                return@withContext DebianInstallResult.Failed(
                    DebianInstallStage.INSTALLING_TOOLS,
                    "OFFLINE_DEBS_MISSING",
                    if (debReport.rejectedCount > 0) "本地离线包校验未通过，为保护系统安全已中止离线安装" else "本地尚无已校验的离线系统包，请先联网安装一次",
                )
            }
            onProgress(DebianInstallProgress(DebianInstallStage.INSTALLING_TOOLS))
            val result = runGuestToolsScript(rootfs, mirrors, action = "install", offlineOnly = true)
            if (result.exitCode != 0) {
                return@withContext DebianInstallResult.Failed(
                    DebianInstallStage.INSTALLING_TOOLS,
                    "OFFLINE_APT_FAILED",
                    "离线安装 Ubuntu 基础工具失败（exit=${result.exitCode}）",
                )
            }
            installBundledToolchains(rootfs, offlineOnly = true)
            NexoCliScriptDeployer.deployToRootfs(rootfs, backend)
        }
        if (backend == LinuxExecutionBackend.CHROOT) normalizeSharedRootfsOwnership(context, rootfs)
        LinuxOfflinePackageStore.restoreStoreOwnership(context)
        LinuxOfflinePackageStore.recordBaseInstalled(context, LinuxDistribution.UBUNTU, artifact.version, artifact.fileName)
        LinuxOfflinePackageStore.recordCommonToolsInstalled(context, LinuxDistribution.UBUNTU, UBUNTU_TOOLSET_REVISION)
        onProgress(DebianInstallProgress(DebianInstallStage.COMPLETE))
        DebianInstallResult.ToolsInstalled(readInstalledVersion(rootfs) ?: UBUNTU_VERSION)
    }

    private suspend fun installToolsLocked(
        onProgress: suspend (UbuntuInstallProgress) -> Unit,
    ): UbuntuInstallResult = withContext(Dispatchers.IO) {
        val rootfs = rootfsDir()
        if (!baseRootfsReady(rootfs)) return@withContext DebianInstallResult.BaseNotInstalled
        if (commonToolsReady(rootfs)) return@withContext DebianInstallResult.AlreadyReady
        onProgress(DebianInstallProgress(DebianInstallStage.CHECKING))
        preflightFailure()?.let { return@withContext it }
        onProgress(DebianInstallProgress(DebianInstallStage.INSTALLING_TOOLS))
        val mirrors = resolvedAptMirrors(probeLatency = true)
        val result = runGuestToolsScript(rootfs, mirrors, action = "install", offlineOnly = false)
        if (result.exitCode != 0) {
            val (code, messageRes) = when (result.exitCode) {
                APT_REPAIR_FAILED_EXIT_CODE -> "APT_REPAIR_FAILED" to R.string.linux_ubuntu_repair_failed
                -2 -> "INSTALL_TIMEOUT" to R.string.linux_ubuntu_install_timeout
                else -> "APT_INSTALL_FAILED" to R.string.linux_ubuntu_install_failed
            }
            val tail = result.output.trim().takeLast(240).takeIf(String::isNotBlank)
            val baseMsg = context.getString(messageRes)
            return@withContext DebianInstallResult.Failed(
                DebianInstallStage.INSTALLING_TOOLS,
                code,
                if (tail != null) "$baseMsg（exit=${result.exitCode}）\n$tail" else "$baseMsg（exit=${result.exitCode}）",
            )
        }
        installBundledToolchains(rootfs, offlineOnly = false)
        NexoCliScriptDeployer.deployToRootfs(rootfs, backend)
        if (backend == LinuxExecutionBackend.CHROOT) normalizeSharedRootfsOwnership(context, rootfs)
        LinuxOfflinePackageStore.restoreStoreOwnership(context)
        LinuxOfflinePackageStore.sealDebStore(context, LinuxDistribution.UBUNTU)
        LinuxOfflinePackageStore.recordCommonToolsInstalled(context, LinuxDistribution.UBUNTU, UBUNTU_TOOLSET_REVISION)
        onProgress(DebianInstallProgress(DebianInstallStage.COMPLETE))
        DebianInstallResult.ToolsInstalled(readInstalledVersion(rootfs) ?: UBUNTU_VERSION)
    }

    private suspend fun installBundledToolchains(rootfs: File, offlineOnly: Boolean) {
        val uvOk = managedToolInstaller.install(
            tool = ManagedLinuxTool.UV,
            distribution = LinuxDistribution.UBUNTU,
            rootfs = rootfs,
            offlineOnly = offlineOnly,
            backend = backend,
        ) { _, _ -> }
        if (uvOk) {
            val pyMirrors = LinuxSourceSettings.sourceUrls(context, LinuxDistribution.UBUNTU, LinuxSourceSettings.PYTHON)
            InstallerShellRunner.run(
                command = uvGlobalVenvBootstrapScript(pyMirrors, offlineOnly),
                timeoutSeconds = 300,
                environment = TerminalEnvironment.UBUNTU,
                linuxRootfsPath = rootfs.absolutePath,
                identity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root",
                linuxBackend = backend,
            )
        }
        managedToolInstaller.install(
            tool = ManagedLinuxTool.NODE,
            distribution = LinuxDistribution.UBUNTU,
            rootfs = rootfs,
            offlineOnly = offlineOnly,
            backend = backend,
        ) { _, _ -> }
    }

    private suspend fun preflightFailure(): UbuntuInstallResult? {
        val preflight = runPreflight()
        return when (preflight.exitCode) {
            0 -> null
            PREFLIGHT_ROOT_UNAVAILABLE -> DebianInstallResult.RootUnavailable
            PREFLIGHT_BUSYBOX_UNAVAILABLE, PREFLIGHT_BUSYBOX_INCOMPLETE -> DebianInstallResult.BusyBoxUnavailable
            PREFLIGHT_ENVIRONMENT_UNAVAILABLE -> if (backend == LinuxExecutionBackend.PROOT) {
                DebianInstallResult.Failed(
                    DebianInstallStage.CHECKING,
                    "PROOT_UNAVAILABLE",
                    "免 Root 运行组件 PRoot 不可用，请确认安装的是 64 位（arm64-v8a / x86_64）完整安装包",
                )
            } else {
                DebianInstallResult.EnvironmentUnavailable
            }
            else -> {
                val tail = preflight.output.trim().takeLast(200).takeIf(String::isNotBlank)
                DebianInstallResult.Failed(
                    DebianInstallStage.CHECKING,
                    "PREFLIGHT_FAILED",
                    if (tail != null) "安装前环境检查失败（exit=${preflight.exitCode}）：$tail" else null,
                )
            }
        }
    }

    private suspend fun runPreflight(): InstallerCommandResult {
        if (backend == LinuxExecutionBackend.PROOT) {
            return InstallerCommandResult(if (ProotCommandBuilder.available()) 0 else PREFLIGHT_ENVIRONMENT_UNAVAILABLE, "")
        }
        if (!TerminalRuntime.rootAvailable) return InstallerCommandResult(PREFLIGHT_ROOT_UNAVAILABLE, "")
        val requiredApplets = listOf("ash", "chroot", "grep", "gzip", "mount", "sha256sum", "tar", "unshare").joinToString(" ")
        val command = """
            if [ "${'$'}(id -u)" != 0 ]; then exit $PREFLIGHT_ROOT_UNAVAILABLE; fi
            ${AndroidBusyBox.discoveryScript()}
            if [ -z "${'$'}nexo_busybox" ]; then exit $PREFLIGHT_BUSYBOX_UNAVAILABLE; fi
            for nexo_applet in $requiredApplets; do
              "${'$'}nexo_busybox" --list | "${'$'}nexo_busybox" grep -qx "${'$'}nexo_applet" || exit $PREFLIGHT_BUSYBOX_INCOMPLETE
            done
            "${'$'}nexo_busybox" unshare -m --propagation private \
              "${'$'}nexo_busybox" chroot / /system/bin/sh -c ':' || exit $PREFLIGHT_ENVIRONMENT_UNAVAILABLE
        """.trimIndent()
        return InstallerShellRunner.run(command, 15, TerminalEnvironment.ANDROID)
    }

    private suspend fun installRootfs(
        artifact: VerifiedArtifact,
        archive: File,
        rootfs: File,
        mirrors: List<DebianAptMirror>,
    ): Boolean {
        if (backend == LinuxExecutionBackend.PROOT) {
            return RootlessLinuxInstaller.installBase(artifact, archive, rootfs, LinuxDistribution.UBUNTU, mirrors)
        }
        val parent = rootfs.parentFile ?: return false
        val temporaryRootfs = File(parent, "rootfs.installing")
        val markerBody = "version=${artifact.version}\\ndistribution=ubuntu\\nsuite=$UBUNTU_SUITE\\nsha256=${artifact.sha256}\\n"
        val command = """
            ${AndroidBusyBox.discoveryScript()}
            [ -n "${'$'}nexo_busybox" ] || exit 127
            nexo_archive=${shellQuote(archive.absolutePath)}
            nexo_parent=${shellQuote(parent.absolutePath)}
            nexo_rootfs=${shellQuote(rootfs.absolutePath)}
            nexo_temporary=${shellQuote(temporaryRootfs.absolutePath)}
            nexo_actual_sha=${'$'}("${'$'}nexo_busybox" sha256sum "${'$'}nexo_archive" | "${'$'}nexo_busybox" awk '{print ${'$'}1}')
            [ "${'$'}nexo_actual_sha" = ${shellQuote(artifact.sha256)} ] || exit 65
            "${'$'}nexo_busybox" mkdir -p "${'$'}nexo_parent" || exit 66
            "${'$'}nexo_busybox" rm -rf "${'$'}nexo_temporary"
            "${'$'}nexo_busybox" mkdir -p "${'$'}nexo_temporary" || exit 66
            "${'$'}nexo_busybox" tar -xzf "${'$'}nexo_archive" -C "${'$'}nexo_temporary" || exit 67
            "${'$'}nexo_busybox" mkdir -p \
              "${'$'}nexo_temporary/proc" "${'$'}nexo_temporary/sys" "${'$'}nexo_temporary/dev" \
              "${'$'}nexo_temporary/dev/shm" "${'$'}nexo_temporary/workspace" \
              "${'$'}nexo_temporary/storage/emulated/0" "${'$'}nexo_temporary/data/local/tmp" \
              "${'$'}nexo_temporary/tmp" "${'$'}nexo_temporary/etc/apt/apt.conf.d" \
              "${'$'}nexo_temporary/etc/apt/sources.list.d" "${'$'}nexo_temporary/etc/profile.d" \
              "${'$'}nexo_temporary/etc/uv" "${'$'}nexo_temporary/usr/local/bin" \
              "${'$'}nexo_temporary/usr/sbin" "${'$'}nexo_temporary${LinuxOfflinePackageStore.GUEST_STORE_PATH}"
            "${'$'}nexo_busybox" chmod 1777 "${'$'}nexo_temporary/tmp"
            "${'$'}nexo_busybox" rm -f "${'$'}nexo_temporary/sdcard" "${'$'}nexo_temporary/etc/apt/sources.list" "${'$'}nexo_temporary/etc/apt/sources.list.d/ubuntu.sources"
            "${'$'}nexo_busybox" ln -s /storage/emulated/0 "${'$'}nexo_temporary/sdcard"
            printf '%s\n' 'nameserver 223.5.5.5' 'nameserver 119.29.29.29' 'nameserver 1.1.1.1' > "${'$'}nexo_temporary/etc/resolv.conf"
            printf '#!/bin/sh\nexit 101\n' > "${'$'}nexo_temporary/usr/sbin/policy-rc.d"
            "${'$'}nexo_busybox" chmod 0755 "${'$'}nexo_temporary/usr/sbin/policy-rc.d"
            printf '%s\n' 'Acquire::Retries "2";' 'Acquire::http::Pipeline-Depth "0";' 'Acquire::https::Pipeline-Depth "0";' > "${'$'}nexo_temporary/etc/apt/apt.conf.d/99nexo-network"
            printf %s ${shellQuote(deb822SourcesText(mirrors.first().archiveBaseUrl))} > "${'$'}nexo_temporary/etc/apt/sources.list.d/nexo-ubuntu.sources"
            printf %s ${shellQuote(nexoEnvProfileScript())} > "${'$'}nexo_temporary/etc/profile.d/nexo-env.sh"
            "${'$'}nexo_busybox" chmod 0644 "${'$'}nexo_temporary/etc/profile.d/nexo-env.sh"
            printf %s ${shellQuote(etcEnvironmentText())} > "${'$'}nexo_temporary/etc/environment"
            printf %s ${shellQuote(pipConfText())} > "${'$'}nexo_temporary/etc/pip.conf"
            printf %s ${shellQuote(uvTomlText())} > "${'$'}nexo_temporary/etc/uv/uv.toml"
            printf %s ${shellQuote(npmrcText())} > "${'$'}nexo_temporary/etc/npmrc"
            printf %s ${shellQuote(aptMirrorScript(mirrors))} > "${'$'}nexo_temporary/usr/local/bin/nexo-apt" || exit 67
            "${'$'}nexo_busybox" chmod 0755 "${'$'}nexo_temporary/usr/local/bin/nexo-apt"
            printf %s ${shellQuote(NexoCliScriptDeployer.renderPosixScript())} > "${'$'}nexo_temporary/usr/local/bin/nexo"
            "${'$'}nexo_busybox" chmod 0755 "${'$'}nexo_temporary/usr/local/bin/nexo"
            printf ${shellQuote(markerBody)} > "${'$'}nexo_temporary/${LinuxEnvironmentPaths.READY_MARKER}"
            "${'$'}nexo_busybox" chmod 0644 "${'$'}nexo_temporary/${LinuxEnvironmentPaths.READY_MARKER}"
            "${'$'}nexo_busybox" rm -rf "${'$'}nexo_rootfs"
            "${'$'}nexo_busybox" mv "${'$'}nexo_temporary" "${'$'}nexo_rootfs" || exit 69
        """.trimIndent()
        val result = InstallerShellRunner.run(command, 180, TerminalEnvironment.ANDROID)
        if (result.exitCode == 0) normalizeSharedRootfsOwnership(context, rootfs)
        AndroidAgentLogger.info(
            "Ubuntu environment action=extract outcome=${if (result.exitCode == 0) "succeeded" else "failed"} " +
                "exitCode=${result.exitCode} outputChars=${result.output.length}",
        )
        if (result.exitCode != 0) {
            val tail = result.output.trim().takeLast(240).takeIf(String::isNotBlank)
            val reason = when (result.exitCode) {
                65 -> "归档 SHA-256 校验失败"
                66 -> "无法创建目标目录（权限或存储不足）"
                67 -> "tar 解压归档失败"
                69 -> "无法移动解压后的 rootfs"
                127 -> "未找到可用 BusyBox"
                -1 -> "Root Shell 启动失败"
                -2 -> "解压超时（180 秒）"
                else -> "解压退出码 ${result.exitCode}"
            }
            throw RootlessInstallFailure(
                "CHROOT_EXTRACT_FAILED_${result.exitCode}",
                if (tail != null) "Ubuntu 底座解压失败：$reason\n$tail" else "Ubuntu 底座解压失败：$reason",
            )
        }
        return true
    }

    private suspend fun runGuestToolsScript(
        rootfs: File,
        mirrors: List<DebianAptMirror>,
        action: String,
        offlineOnly: Boolean,
    ): InstallerCommandResult {
        val packages = AGENT_PACKAGES.joinToString(" ")
        val aptFlag = if (offlineOnly) "--offline " else ""
        val upgradeStep = if (action == "upgrade") "/usr/local/bin/nexo-apt upgrade || exit ${'$'}?\n" else ""
        val command = """
            export LANG=C.UTF-8 LC_ALL=C.UTF-8 DEBIAN_FRONTEND=noninteractive
            mkdir -p /usr/local/bin /etc/profile.d /etc/uv
            printf %s ${shellQuote(aptMirrorScript(mirrors))} > /usr/local/bin/nexo-apt || exit 70
            chmod 0755 /usr/local/bin/nexo-apt || exit 70
            printf %s ${shellQuote(nexoEnvProfileScript())} > /etc/profile.d/nexo-env.sh
            printf %s ${shellQuote(etcEnvironmentText())} > /etc/environment
            printf %s ${shellQuote(pipConfText())} > /etc/pip.conf
            printf %s ${shellQuote(uvTomlText())} > /etc/uv/uv.toml
            printf %s ${shellQuote(npmrcText())} > /etc/npmrc
            $upgradeStep/usr/local/bin/nexo-apt install $aptFlag$packages || exit ${'$'}?
            if command -v fdfind >/dev/null 2>&1; then ln -sf /usr/bin/fdfind /usr/local/bin/fd; fi
            if command -v batcat >/dev/null 2>&1; then ln -sf /usr/bin/batcat /usr/local/bin/bat; fi
            cat > /${COMMON_TOOLS_MARKER} <<'NEXO_TOOLSET_EOF'
            ubuntu=$UBUNTU_VERSION
            suite=$UBUNTU_SUITE
            toolset=$TOOLSET_REVISION
            ubuntu_toolset=$UBUNTU_TOOLSET_REVISION
            profiles=agent
            NEXO_TOOLSET_EOF
            chmod 0644 /${COMMON_TOOLS_MARKER}
        """.trimIndent()
        return InstallerShellRunner.run(
            command = command,
            timeoutSeconds = COMMON_TOOLS_TIMEOUT_SECONDS,
            environment = TerminalEnvironment.UBUNTU,
            linuxRootfsPath = rootfs.absolutePath,
            identity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root",
            linuxBackend = backend,
        )
    }

    private suspend fun resolvedAptMirrors(probeLatency: Boolean): List<DebianAptMirror> {
        val abis = Build.SUPPORTED_ABIS.toList()
        val custom = LinuxSourceSettings.entries(context)
            .filter { it.distribution == LinuxDistribution.UBUNTU && it.kind == LinuxSourceSettings.APT }
            .map { DebianAptMirror(it.id, it.archiveUrl, it.securityUrl ?: it.archiveUrl) }
        val rankedBuiltins = if (probeLatency) {
            UbuntuMirrorProber.rankMirrors(abis = abis)
        } else {
            UbuntuMirrorProber.BUILTIN_MIRRORS
        }.map { mirror ->
            val url = mirror.aptBaseUrlForAbis(abis)
            DebianAptMirror(mirror.id, url, url)
        }
        return (custom + rankedBuiltins).distinctBy { it.id }
    }

    private fun rootfsDir(): File = LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.UBUNTU, backend)

    private fun commonToolsReady(rootfs: File): Boolean =
        LinuxEnvironmentPaths.commonToolsReady(rootfs.absolutePath, LinuxDistribution.UBUNTU)

    private suspend fun classifyInstallIoFailure(
        error: java.io.IOException,
        archive: File,
        rootfs: File,
        offline: Boolean,
    ): DebianInstallResult.Failed {
        val rawMessage = error.message.orEmpty()
        AndroidAgentLogger.warn(
            "Ubuntu installBase IO failure offline=$offline type=${error.javaClass.simpleName} message=${linuxPackageDiagnosticText(rawMessage, 320)}",
        )
        if (error is java.util.zip.ZipException ||
            error is java.io.EOFException ||
            rawMessage.contains("归档内容不完整")
        ) {
            if (!offline) runCatching { archive.delete() }
            return DebianInstallResult.Failed(
                DebianInstallStage.EXTRACTING,
                "CORRUPT_ARCHIVE",
                if (offline) "本地离线安装包损坏或不完整，请在联网状态下重新下载" else "安装包校验或解压异常，已清理缓存，请点击重试重新下载",
            )
        }
        if (rawMessage.contains("ENOSPC", ignoreCase = true) ||
            rawMessage.contains("No space left", ignoreCase = true) ||
            rawMessage.contains("EDQUOT", ignoreCase = true)
        ) {
            return DebianInstallResult.Failed(
                DebianInstallStage.EXTRACTING,
                "INSUFFICIENT_STORAGE",
                "内部存储可用空间不足，请清理空间后重试",
            )
        }
        if (error is java.nio.file.AccessDeniedException ||
            rawMessage.contains("EACCES", ignoreCase = true) ||
            rawMessage.contains("Permission denied", ignoreCase = true) ||
            rawMessage.contains("EPERM", ignoreCase = true)
        ) {
            if (TerminalRuntime.rootAvailable) {
                rootfs.parentFile?.takeIf { it.isDirectory }?.let { normalizeSharedRootfsOwnership(context, it) }
                LinuxOfflinePackageStore.restoreStoreOwnership(context)
            }
            return DebianInstallResult.Failed(
                DebianInstallStage.EXTRACTING,
                "INSTALL_PERMISSION_DENIED",
                "环境目录权限受限（如曾切换 Root 模式，请点击「修复权限 / SELinux」后重试）",
            )
        }
        val detail = linuxPackageDiagnosticText(rawMessage, 160).ifBlank { error.javaClass.simpleName }
        return DebianInstallResult.Failed(
            DebianInstallStage.EXTRACTING,
            "INSTALL_IO_FAILED",
            if (offline) "离线准备 Ubuntu 系统目录失败（$detail）" else "安装文件读写异常（$detail），请重试",
        )
    }

    companion object {
        const val UBUNTU_VERSION: String = UbuntuEnvironmentScripts.UBUNTU_VERSION
        const val UBUNTU_SUITE: String = UbuntuEnvironmentScripts.UBUNTU_SUITE
        const val DEFAULT_PYPI_INDEX: String = UbuntuEnvironmentScripts.DEFAULT_PYPI_INDEX
        const val DEFAULT_NPM_REGISTRY: String = UbuntuEnvironmentScripts.DEFAULT_NPM_REGISTRY

        private const val COMMON_TOOLS_MARKER = LinuxEnvironmentPaths.COMMON_TOOLS_MARKER
        private const val TOOLSET_REVISION = LinuxEnvironmentPaths.TOOLSET_REVISION
        internal const val UBUNTU_TOOLSET_REVISION = LinuxEnvironmentPaths.UBUNTU_TOOLSET_REVISION
        private const val COMMON_TOOLS_TIMEOUT_SECONDS = 900L
        internal const val APT_REPAIR_FAILED_EXIT_CODE = UbuntuEnvironmentScripts.APT_REPAIR_FAILED_EXIT_CODE
        private const val PREFLIGHT_ROOT_UNAVAILABLE = 40
        private const val PREFLIGHT_BUSYBOX_UNAVAILABLE = 41
        private const val PREFLIGHT_BUSYBOX_INCOMPLETE = 42
        private const val PREFLIGHT_ENVIRONMENT_UNAVAILABLE = 43
        private const val SELINUX_MCS_MARKER = ".nexo-mcs-normalized-v1"
        private val installMutex = Mutex()

        internal val AGENT_PACKAGES: List<String> get() = UbuntuEnvironmentScripts.AGENT_PACKAGES
        internal fun baseRootfsReady(rootfs: File): Boolean = LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)
        internal fun defaultAptMirrors(abis: List<String> = listOf("arm64-v8a")) = UbuntuEnvironmentScripts.defaultAptMirrors(abis)
        internal fun deb822SourcesText(baseUrl: String) = UbuntuEnvironmentScripts.deb822SourcesText(baseUrl)
        internal fun nexoEnvProfileScript() = UbuntuEnvironmentScripts.nexoEnvProfileScript()
        internal fun etcEnvironmentText() = UbuntuEnvironmentScripts.etcEnvironmentText()
        internal fun pipConfText(indexUrl: String = DEFAULT_PYPI_INDEX) = UbuntuEnvironmentScripts.pipConfText(indexUrl)
        internal fun uvTomlText(indexUrl: String = DEFAULT_PYPI_INDEX) = UbuntuEnvironmentScripts.uvTomlText(indexUrl)
        internal fun npmrcText(registryUrl: String = DEFAULT_NPM_REGISTRY) = UbuntuEnvironmentScripts.npmrcText(registryUrl)
        internal fun uvGlobalVenvBootstrapScript(pythonMirrors: List<String> = emptyList(), offlineOnly: Boolean = false) =
            UbuntuEnvironmentScripts.uvGlobalVenvBootstrapScript(pythonMirrors, offlineOnly)
        internal fun readInstalledVersion(rootfs: File) = UbuntuEnvironmentScripts.readInstalledVersion(rootfs)
        internal fun aptMirrorScript(customMirrors: List<DebianAptMirror> = emptyList(), abis: List<String> = listOf("arm64-v8a")) =
            UbuntuEnvironmentScripts.aptMirrorScript(customMirrors, abis)
        internal fun artifactForAbis(abis: List<String>, customRootfsUrls: List<String> = emptyList()) =
            UbuntuEnvironmentScripts.artifactForAbis(abis, customRootfsUrls)

        internal fun sharedRootfsOwnershipScript(
            rootfs: File,
            contextSourceDir: File,
            owner: String,
        ): String {
            val quoted = shellQuote(rootfs.absolutePath)
            val rootHome = shellQuote(File(rootfs, "root").absolutePath)
            val parentQuoted = shellQuote(contextSourceDir.absolutePath)
            return """
                ${AndroidBusyBox.discoveryScript()}
                if [ -d $quoted ]; then
                  if [ -n "${'$'}nexo_busybox" ]; then
                    "${'$'}nexo_busybox" find $quoted -user 0 -exec "${'$'}nexo_busybox" chown -h $owner {} + 2>/dev/null || true
                    "${'$'}nexo_busybox" chmod -R a+rX $quoted 2>/dev/null || true
                    if [ -d $rootHome ]; then "${'$'}nexo_busybox" chmod 0755 $rootHome 2>/dev/null || true; fi
                  else
                    chown -hR $owner $quoted 2>/dev/null || true
                    chmod -R a+rX $quoted 2>/dev/null || true
                    if [ -d $rootHome ]; then chmod 0755 $rootHome 2>/dev/null || true; fi
                  fi
                  ${AndroidBusyBox.readSelinuxContextScript(parentQuoted, variable = "nexo_ctx")}
                  ${AndroidBusyBox.applySelinuxContextScript(quoted, variable = "nexo_ctx")}
                fi
            """.trimIndent()
        }

        internal fun needsSharedRootfsSelinuxRepair(rootfs: File): Boolean {
            if (!rootfs.isDirectory) {
                // 如果父目录能列举到 rootfs 但当前 App UID 连 stat(rootfs) 都被 SELinux 拒绝，则必须立刻自愈。
                val presentInParent = rootfs.parentFile?.list()?.contains(rootfs.name) == true
                return presentInParent
            }
            if (!baseRootfsReady(rootfs)) return false
            if (!File(rootfs, SELINUX_MCS_MARKER).isFile) return true
            val binDir = File(rootfs, "bin")
            if (!binDir.canRead()) return true
            val rootHome = File(rootfs, "root")
            if (rootHome.exists() && !rootHome.canRead()) return true
            return false
        }

        internal suspend fun normalizeSharedRootfsOwnership(context: Context, rootfs: File) {
            if (!TerminalRuntime.rootAvailable) return
            val owner = LinuxOfflinePackageStore.appOwnerSpec(context) ?: return
            if (owner == "0:0") return
            val script = sharedRootfsOwnershipScript(rootfs, context.applicationContext.filesDir, owner)
            val result = InstallerShellRunner.run(script, 120, TerminalEnvironment.ANDROID, identity = "root")
            if (result.exitCode == 0 && File(rootfs, "bin").canRead()) {
                runCatching { File(rootfs, SELINUX_MCS_MARKER).writeText("1\n") }
            }
        }

        internal suspend fun repairLegacySharedRootfsSelinuxIfNeeded(context: Context) {
            if (!TerminalRuntime.rootAvailable) return
            val rootfs = LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.UBUNTU, LinuxExecutionBackend.CHROOT)
            if (!needsSharedRootfsSelinuxRepair(rootfs)) return
            normalizeSharedRootfsOwnership(context, rootfs)
        }
    }
}
