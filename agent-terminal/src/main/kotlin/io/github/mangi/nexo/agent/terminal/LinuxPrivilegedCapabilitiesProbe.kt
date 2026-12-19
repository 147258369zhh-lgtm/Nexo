package io.github.mangi.nexo.agent.terminal

import java.io.File

enum class PrivilegedCapabilityState {
    AVAILABLE,
    REQUIRES_ROOT_MODE,
    UNSUPPORTED_BY_KERNEL_OR_USERSPACE,
}

data class PrivilegedCapabilityCheck(
    val id: String,
    val title: String,
    val backend: LinuxExecutionBackend,
    val state: PrivilegedCapabilityState,
    val summary: String,
    val missingRequirements: List<String> = emptyList(),
)

data class LinuxPrivilegedCapabilityReport(
    val backend: LinuxExecutionBackend,
    val checks: List<PrivilegedCapabilityCheck>,
)

/**
 * 真实内核挂载、完整 systemd、Docker 守护进程等依赖 Root 与特定内核配置的能力探测。
 * 绝不以版本号冒充就绪，按当前模式如实给出可用条件与缺失内核项。
 */
object LinuxPrivilegedCapabilitiesProbe {
    val DOCKER_REQUIRED_CONFIGS = listOf(
        "CONFIG_NAMESPACES",
        "CONFIG_NET_NS",
        "CONFIG_PID_NS",
        "CONFIG_IPC_NS",
        "CONFIG_UTS_NS",
        "CONFIG_CGROUPS",
        "CONFIG_CGROUP_DEVICE",
        "CONFIG_OVERLAY_FS",
        "CONFIG_VETH",
        "CONFIG_BRIDGE",
        "CONFIG_BRIDGE_NETFILTER",
        "CONFIG_IP_NF_NAT",
    )

    internal val SYSTEMD_REQUIRED_CONFIGS = listOf(
        "CONFIG_PID_NS",
        "CONFIG_CGROUPS",
    )

    fun parseKernelConfig(rawConfig: String): Map<String, String> = buildMap {
        rawConfig.lineSequence().forEach { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("# ") && trimmed.endsWith(" is not set") -> {
                    val key = trimmed.removePrefix("# ").removeSuffix(" is not set").trim()
                    if (key.startsWith("CONFIG_")) put(key, "n")
                }
                trimmed.startsWith("CONFIG_") && '=' in trimmed -> {
                    val key = trimmed.substringBefore('=')
                    val value = trimmed.substringAfter('=')
                    put(key, value)
                }
            }
        }
    }

    fun evaluateKernelConfigs(
        configs: Map<String, String>,
        required: List<String>,
    ): List<String> = required.filter { key ->
        val value = configs[key]
        value != "y" && value != "m"
    }

    suspend fun probe(
        backend: LinuxExecutionBackend,
        rootfs: File,
        distribution: LinuxDistribution = LinuxDistribution.UBUNTU,
    ): LinuxPrivilegedCapabilityReport {
        if (backend == LinuxExecutionBackend.PROOT) {
            return LinuxPrivilegedCapabilityReport(
                backend = backend,
                checks = listOf(
                    PrivilegedCapabilityCheck(
                        id = "real_mount",
                        title = "真实内核挂载",
                        backend = backend,
                        state = PrivilegedCapabilityState.REQUIRES_ROOT_MODE,
                        summary = "普通 PRoot 模式运行在 ptrace 用户态虚拟化下，仅支持启动时 bind 映射，不支持在容器内执行真实 mount/tmpfs/loop 挂载（需要 Root chroot）。",
                        missingRequirements = listOf("ROOT_CHROOT_MODE"),
                    ),
                    PrivilegedCapabilityCheck(
                        id = "systemd",
                        title = "完整 systemd",
                        backend = backend,
                        state = PrivilegedCapabilityState.REQUIRES_ROOT_MODE,
                        summary = "普通 PRoot 模式不支持 PID 1 与 cgroup 服务管理（至少需要 Root + 内核 PID/cgroup 支持）。",
                        missingRequirements = listOf("ROOT_CHROOT_MODE", "CONFIG_PID_NS"),
                    ),
                    PrivilegedCapabilityCheck(
                        id = "dockerd",
                        title = "Docker 守护进程",
                        backend = backend,
                        state = PrivilegedCapabilityState.REQUIRES_ROOT_MODE,
                        summary = "普通 PRoot 模式无法启动 dockerd 守护进程（仅可用作连接外部 Docker Engine 的 CLI 客户端）。",
                        missingRequirements = listOf("ROOT_CHROOT_MODE", "CONFIG_PID_NS", "CONFIG_CGROUP_DEVICE"),
                    ),
                ),
            )
        }

        if (!TerminalRuntime.rootAvailable) {
            return LinuxPrivilegedCapabilityReport(
                backend = backend,
                checks = listOf("real_mount" to "真实内核挂载", "systemd" to "完整 systemd", "dockerd" to "Docker 守护进程").map { (id, title) ->
                    PrivilegedCapabilityCheck(
                        id = id,
                        title = title,
                        backend = backend,
                        state = PrivilegedCapabilityState.REQUIRES_ROOT_MODE,
                        summary = "当前未授予 Root 权限，无法探测或运行特权内核能力。",
                        missingRequirements = listOf("ROOT_GRANT"),
                    )
                },
            )
        }

        val probeScript = """
            echo "NEXO_MOUNT_PROBE_START"
            nexo_m_dir=$(mktemp -d /tmp/nexo-mount.XXXXXX)
            if mount -t tmpfs -o size=4m tmpfs "${'$'}nexo_m_dir" 2>/dev/null && grep -Fq "${'$'}nexo_m_dir" /proc/mounts && umount "${'$'}nexo_m_dir" 2>/dev/null; then
              echo "NEXO_TMPFS_OK=1"
            else
              echo "NEXO_TMPFS_OK=0"
            fi
            rmdir "${'$'}nexo_m_dir" 2>/dev/null || true
            echo "NEXO_SYSTEMD_BIN=$(command -v systemd 2>/dev/null || command -v systemctl 2>/dev/null || true)"
            echo "NEXO_DOCKERD_BIN=$(command -v dockerd 2>/dev/null || true)"
            echo "NEXO_KCONFIG_START"
            if [ -r /proc/config.gz ]; then
              zcat /proc/config.gz 2>/dev/null || gzip -dc /proc/config.gz 2>/dev/null || true
            fi
            echo "NEXO_KCONFIG_END"
        """.trimIndent()
        val result = InstallerShellRunner.run(
            probeScript,
            30,
            distribution.terminalEnvironment,
            rootfs.absolutePath,
            identity = "root",
            linuxBackend = backend,
        )
        val output = result.output
        val tmpfsOk = output.lineSequence().any { it.trim() == "NEXO_TMPFS_OK=1" }
        val kconfigText = output.substringAfter("NEXO_KCONFIG_START", "").substringBefore("NEXO_KCONFIG_END", "")
        val configs = parseKernelConfig(kconfigText)
        val hasKernelConfig = configs.isNotEmpty()
        val missingSystemd = if (hasKernelConfig) evaluateKernelConfigs(configs, SYSTEMD_REQUIRED_CONFIGS) else listOf("CONFIG_UNKNOWN")
        val missingDocker = if (hasKernelConfig) evaluateKernelConfigs(configs, DOCKER_REQUIRED_CONFIGS) else listOf("CONFIG_UNKNOWN")

        val mountCheck = if (tmpfsOk) {
            PrivilegedCapabilityCheck(
                id = "real_mount",
                title = "真实内核挂载",
                backend = backend,
                state = PrivilegedCapabilityState.AVAILABLE,
                summary = "Root chroot 独立 mount namespace 下实测 tmpfs 挂载与卸载成功（支持真实 bind / tmpfs 挂载）。",
            )
        } else {
            PrivilegedCapabilityCheck(
                id = "real_mount",
                title = "真实内核挂载",
                backend = backend,
                state = PrivilegedCapabilityState.UNSUPPORTED_BY_KERNEL_OR_USERSPACE,
                summary = "Root chroot 内 mount tmpfs 探测未通过（exit=${result.exitCode}）。",
                missingRequirements = listOf("MOUNT_TMPFS_FAILED"),
            )
        }

        val systemdCheck = if (missingSystemd.isEmpty()) {
            PrivilegedCapabilityCheck(
                id = "systemd",
                title = "完整 systemd",
                backend = backend,
                state = PrivilegedCapabilityState.UNSUPPORTED_BY_KERNEL_OR_USERSPACE,
                summary = "内核具备 PID/cgroup 支持，但 Nexo Root chroot 以按需 /bin/sh 会话进入且容器内不常驻 PID 1 systemd。",
                missingRequirements = listOf("PID_1_CONTAINER_INIT"),
            )
        } else {
            PrivilegedCapabilityCheck(
                id = "systemd",
                title = "完整 systemd",
                backend = backend,
                state = PrivilegedCapabilityState.UNSUPPORTED_BY_KERNEL_OR_USERSPACE,
                summary = "当前设备内核未启用完整 systemd 必需项（缺失：${missingSystemd.joinToString(", ")}），无法运行完整 PID 1 systemd。",
                missingRequirements = missingSystemd,
            )
        }

        val dockerCheck = if (missingDocker.isEmpty()) {
            PrivilegedCapabilityCheck(
                id = "dockerd",
                title = "Docker 守护进程",
                backend = backend,
                state = PrivilegedCapabilityState.UNSUPPORTED_BY_KERNEL_OR_USERSPACE,
                summary = "内核配置具备 Docker 基础要求；需安装 docker.io 且以独立守护进程并配置网络桥接/iptables 启动验证。",
                missingRequirements = listOf("DOCKERD_SERVICE_VERIFY"),
            )
        } else {
            PrivilegedCapabilityCheck(
                id = "dockerd",
                title = "Docker 守护进程",
                backend = backend,
                state = PrivilegedCapabilityState.UNSUPPORTED_BY_KERNEL_OR_USERSPACE,
                summary = "当前设备内核未启用 Docker 守护进程必需模块（缺失：${missingDocker.joinToString(", ")}），原生 dockerd 无法正常创建容器；需刷入启用对应选项的内核。",
                missingRequirements = missingDocker,
            )
        }

        return LinuxPrivilegedCapabilityReport(
            backend = backend,
            checks = listOf(mountCheck, systemdCheck, dockerCheck),
        )
    }
}
