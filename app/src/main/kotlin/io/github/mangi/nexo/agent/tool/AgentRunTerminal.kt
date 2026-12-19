package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.terminal.DetachedTaskSupervisor
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.agent.terminal.LinuxExecutionSelection
import io.github.mangi.nexo.agent.terminal.LinuxExecutionSettings
import io.github.mangi.nexo.agent.terminal.LinuxRunHost
import io.github.mangi.nexo.agent.terminal.RootShellTerminalController
import io.github.mangi.nexo.agent.terminal.SharedFolderMounts
import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.agent.terminal.AppTerminalHost
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.terminal.terminalEnvironment
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.fork.projects.ProjectWorkspace
import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import java.util.Locale
import org.json.JSONObject

/** A run's terminal tools and Linux host share one execution context and process supervisor. */
internal class AgentRunTerminal(
    context: Context,
    logger: AgentLogger,
    executionSelection: LinuxExecutionSelection?,
    projectWorkspace: ProjectWorkspace?,
    terminalToolsEnabled: () -> Boolean,
    private val rootAvailable: () -> Boolean,
    private val isClosed: () -> Boolean,
    artifactSubjectType: String?,
    artifactSubjectId: String?,
    private val processContext: () -> Context,
    attachedAndroidPaths: Set<String>,
) {
    private val linuxLimits = LinuxExecutionSettings.read(context)
    private val selectedLinux = executionSelection ?: LinuxEnvironmentSettingsRepository.current(context).let { distribution ->
        LinuxExecutionSelection(distribution, LinuxEnvironmentSettingsRepository.backend(context, distribution))
    }
    val terminalExecutionContext = selectedLinux.distribution.terminalEnvironment.let { environment ->
        TerminalExecutionContext(
            linuxEnvironment = environment,
            linuxRootfsPath = LinuxEnvironmentPaths.rootfsDir(context, selectedLinux.distribution, selectedLinux.backend).absolutePath,
            sharedMounts = SharedFolderMounts.current(),
            userWorkspacePath = projectWorkspace?.binding?.hostPath ?: TerminalRuntime.userWorkspacePath,
            workspaceBinding = projectWorkspace?.binding,
            limits = linuxLimits,
            attachedAndroidPaths = attachedAndroidPaths.toSet(),
            linuxBackendOverride = selectedLinux.backend,
        )
    }
    private val shellSupervisor = ShellProcessSupervisor(workspacePath = projectWorkspace?.binding?.hostPath, linuxLimits = linuxLimits)
    private val terminalController = RootShellTerminalController(
        logger = logger,
        rootAvailable = rootAvailable,
        processSupervisor = shellSupervisor,
        linuxMemoryPressure = { LinuxExecutionSettings.memoryPressure(context) },
        executionContext = terminalExecutionContext,
        backgroundJobs = AppTerminalHost.backgroundJobs(context),
        detachedSupervisor = DetachedTaskSupervisor(
            logger = logger,
            recordsFile = DetachedTaskSupervisor.defaultRecordsFile(context),
            linuxRootfsPath = terminalExecutionContext.linuxRootfsPath,
            linuxSharedMountsProvider = { SharedFolderMounts.current() },
            rootAvailable = rootAvailable,
            workspacePath = projectWorkspace?.binding?.hostPath,
            linuxLimits = linuxLimits,
            linuxBackend = selectedLinux.backend,
        ),
        linuxSharedMountsProvider = { SharedFolderMounts.current() },
    )
    val dispatcher = AgentTerminalFileToolDispatcher(
        context = context,
        enabled = terminalToolsEnabled,
        terminalController = terminalController,
        terminalContext = terminalExecutionContext,
        projectWorkspace = projectWorkspace,
        artifactSubjectType = artifactSubjectType,
        artifactSubjectId = artifactSubjectId,
        checkRoot = ::checkRoot,
    )

    fun linuxHost(directory: CapabilityDirectory) = LinuxRunHost.binding(
        terminalExecutionContext, linuxLimits, directory, isClosed, rootAvailable,
        terminalController::sessionEnvironment, activeProcesses = shellSupervisor::activeProcessCount,
    )

    private suspend fun checkRoot(): String {
        val probe = RootAccess.request(processContext())
        while (probe.isActive && !isClosed()) kotlinx.coroutines.delay(100)
        if (isClosed()) return JSONObject().put("ok", false).put("code", "CANCELLED").put("message", "已取消等待 Root 检测").toString()
        val state = RootAccess.state.value
        return JSONObject().put("ok", true).put("tool", "terminal").put("action", "check_root")
            .put("root_available", state.isGranted).put("status", state.status.name.lowercase(Locale.ROOT))
            .put("checking", state.isChecking).put("su_present", state.suPresent)
            .put("uid", if (state.isGranted) 0 else JSONObject.NULL)
            .put("message", if (state.isGranted) "已确认 Root 授权；后续新命令默认使用 Root" else
                "尚未确认 Root 授权；请根据 status 检查授权或检测结果，默认 user 不表示终端不支持 Root")
            .toString()
    }

    fun interruptAll() = terminalController.interruptAll()
}
