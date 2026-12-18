package io.github.mangi.nexo.agent.terminal

import java.io.File
import org.json.JSONObject

/** 同一次运行固定目录和 Linux 环境；Android 默认身份根据已确认的授权选择。 */
internal data class TerminalExecutionContext(
    val linuxEnvironment: TerminalEnvironment,
    val linuxRootfsPath: String?,
    val userWorkspacePath: String = TerminalRuntime.userWorkspacePath,
    val sharedMounts: List<SharedFolderMount> = emptyList(),
    val workspaceBinding: io.github.zhh_lgtm.nexo.application.api.WorkspaceBinding? = null,
    val limits: LinuxExecutionLimits? = null,
    val attachedAndroidPaths: Set<String> = emptySet(),
    val linuxBackendOverride: LinuxExecutionBackend? = null,
) : io.github.mangi.nexo.agent.model.PromptExecutionContext {
    init {
        require(linuxEnvironment.isLinux)
    }

    val androidWorkspacePath: String
        get() = userWorkspacePath

    val linuxBackend: LinuxExecutionBackend
        get() = linuxBackendOverride ?: LinuxEnvironmentPaths.backendOf(linuxRootfsPath)

    val linuxIdentity: String
        get() = if (linuxBackend == LinuxExecutionBackend.PROOT) "user" else "root"

    val linuxWorkspacePath: String
        get() = TerminalRuntime.LINUX_WORKSPACE_PATH

    /** 两种模式共用同一已授权项目/用户工作区物理目录。 */
    val linuxHostWorkspacePath: String
        get() = workspaceBinding?.hostPath ?: userWorkspacePath

    override val linuxReady: Boolean
        get() = LinuxEnvironmentPaths.rootfsReady(linuxRootfsPath)

    val linuxCommonToolsReady: Boolean
        get() = linuxEnvironment.linuxDistribution?.let { LinuxEnvironmentPaths.commonToolsReady(linuxRootfsPath, it) } == true

    val linuxInstalledProfiles: List<String>
        get() {
            if (!linuxReady || linuxRootfsPath.isNullOrBlank()) return emptyList()
            val rootfs = File(linuxRootfsPath)
            return buildList {
                LinuxPackageProfiles.ALL.forEach { profile ->
                    if (linuxPackageProfileReady(rootfs, profile)) add(profile.id)
                }
                if (linuxApkAnalysisReady(rootfs)) add(APK_ANALYSIS_PROFILE_ID)
            }
        }

    fun identityFor(environment: TerminalEnvironment, rootAvailable: Boolean): String =
        if (environment.isLinux) linuxIdentity else if (rootAvailable) "root" else "user"

    override fun mediaToolDescription(): String {
        val instance = "Linux ${linuxEnvironment.wireName}/${linuxBackend.wireName}"
        if (!linuxReady) return "$instance 环境未就绪。"
        val verified = linuxPackageProfileReady(File(requireNotNull(linuxRootfsPath)), LinuxCapabilityCatalog.MEDIA)
        return if (verified) "$instance 已通过 FFmpeg 转码探测，ffmpeg 和 ffprobe 文件仍在。"
        else "$instance 的 FFmpeg 转码能力尚未确认，使用前请在该实例检查。"
    }

    override fun description(rootAvailable: Boolean): String = buildString {
        val profiles = linuxInstalledProfiles
        append("本次运行的命令和文件工具共用默认执行上下文：environment=android，identity=")
        append(identityFor(TerminalEnvironment.ANDROID, rootAvailable))
        append("，工作区=")
        append(JSONObject.quote(androidWorkspacePath))
        append("。已授权 Root 时直接使用 Root，未确认授权时使用 App 身份。identity=user 可显式选择普通身份；工作目录不因身份变化而移动。\n")
        append("environment=linux 使用已选择的 ")
        append(linuxEnvironment.wireName)
        append("，backend=")
        append(linuxBackend.wireName)
        append("，identity=")
        append(linuxIdentity)
        append("，ready=")
        append(linuxReady)
        append("，common_tools=")
        append(linuxCommonToolsReady)
        append("，profiles=")
        append(profiles.ifEmpty { listOf("none") }.joinToString("/"))
        append("。Linux 工作区 ")
        append(JSONObject.quote(linuxWorkspacePath))
        append(" 映射宿主目录 ")
        append(JSONObject.quote(linuxHostWorkspacePath))
        append("（bind mount 同一个物理文件夹，双向实时同步）；")
        if (linuxHostWorkspacePath == androidWorkspacePath) {
            append("与默认 Android 工作区完全同目录，两边修改直接互通。")
        } else {
            append("与默认 Android 工作区不同目录，Android 侧可直接通过 ")
            append(JSONObject.quote(linuxHostWorkspacePath))
            append(" 访问同一文件夹。")
        }
        append("会话输入目录 ")
        append(JSONObject.quote(TerminalRuntime.userWorkspacePath))
        append(" 也以 bind mount 出现在 Linux ")
        append(JSONObject.quote(TerminalRuntime.LINUX_INPUTS_PATH))
        append("。Linux 读取本次会话的 Android 文本附件时，使用 read_file(environment=linux, android_input=true, path=原 Android 路径)。查询挂载可使用同样参数的 stat_file。")
        append("手机 content:// URI 不是 Linux 路径；未取得映射时需使用已授权的 Android 输入。")
        if (sharedMounts.isEmpty()) {
            append("当前未配置额外共享目录（/workspace/mounts 仅在配置挂载项后挂载）；")
        } else {
            append("已配置的额外共享目录（Linux 挂载点 <-> Android 源目录，底层为同一物理文件夹，双向实时同步）：")
            append(
                sharedMounts.joinToString("，") { mount ->
                    "${JSONObject.quote("${SharedFolderMounts.LINUX_MOUNTS_ROOT}/${mount.name}")} <-> ${JSONObject.quote(mount.sourcePath)}"
                },
            )
            append("；")
        }
        if (linuxBackend == LinuxExecutionBackend.CHROOT) {
            append("chroot 下宿主 \"/storage/emulated/0\"（及符号链接 \"/sdcard\"）与 \"/data/local/tmp\" 已默认挂载至 Linux 同路径；支持真实 mount 挂载，完整 systemd 与原生 dockerd 仍受 Android 内核配置限制。")
        } else {
            append("PRoot 下若已授予所有文件访问权限，宿主 \"/storage/emulated/0\" 也会默认挂载至 Linux 同路径；不支持真实内核挂载、systemd 与 Docker 守护进程，且避免在 PRoot 下使用 strace。")
        }
        if (linuxCommonToolsReady) {
            append(" Linux 基础 CLI 已就绪：rg/fd/jq/tree/7z/aria2c/curl/git/sqlite3/rsync/uv/node/nexo。")
        }
        if (linuxReady) {
            val cliLine = LinuxCliInventoryProbe.compactPromptLineForRootfs(linuxRootfsPath)
            if (cliLine.isNotEmpty()) {
                append(' ').append(cliLine).append('。')
            }
        }
        if (APK_ANALYSIS_PROFILE_ID in profiles) {
            append(" 该实例有 APK 分析工具的安装记录，已探测 apktool、aapt2、jadx、smali 和 baksmali 的版本。")
        }
        append("Linux 路径按 Linux 环境解释。")
        limits?.let { append(" Linux 单进程 CPU 时间上限 ${it.cpuSeconds}s、内存策略阈值 ${it.memoryMb}MiB、当前执行器最多 ${it.maxShells} 个活动 Shell。") }
        workspaceBinding?.let { binding ->
            append("\n项目 ").append(JSONObject.quote(binding.projectId)).append(" 使用本次运行的私有工作副本，首次文件/命令调用时从已授权目录读取。")
            append("原目录默认不写入；修改只在副本内生效。要写回请先调用 project_workspace_status，核对变更指纹，再调用 project_workspace_publish 并等待本机确认。")
            append("未确认的发布不得自动重发，删除项不会自动删除原文件。")
        }
    }

    private companion object {
        const val APK_ANALYSIS_PROFILE_ID = "apk_analysis"
    }
}
