package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.ui.screens.browser.AgentBrowserActivity
import io.github.mangi.nexo.fork.projects.projectFile
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.nexo.agent.terminal.*
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.fork.projects.workspaceForConversation
import io.github.zhh_lgtm.nexo.ui.terminal.ProjectTerminalPanel
import io.github.zhh_lgtm.nexo.ui.terminal.projectPreviewPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ProjectTerminalHost(conversationId: String, projectId: String, directory: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var controller by remember(conversationId) { mutableStateOf<UserTerminalController?>(null) }
    var session by remember(conversationId) { mutableStateOf<String?>(null) }
    var cwd by remember(conversationId) { mutableStateOf("") }
    var output by remember(conversationId) { mutableStateOf("") }
    var error by remember(conversationId) { mutableStateOf<String?>(null) }
    var busy by remember(conversationId) { mutableStateOf(false) }
    var lease by remember(conversationId) { mutableStateOf<TerminalSessionLease?>(null) }
    DisposableEffect(conversationId) {
        onDispose { controller?.close(); lease?.release() }
    }
    LaunchedEffect(conversationId) {
        try {
            val path = withContext(Dispatchers.IO) {
                check(io.github.mangi.nexo.agent.runtime.AgentRuntimePolicy.permissions(
                    io.github.mangi.nexo.config.Prefs.localAgentPreferences(),
                ).terminalTools) { "请先开启终端工具权限" }
                val workspace = checkNotNull(ProjectRepository.workspaceForConversation(context.applicationContext, conversationId)) { "项目不存在" }
                check(workspace.binding.projectId == projectId) { "项目关联已变更" }
                check(workspace.projectFile(directory).isDirectory) { "目录不可用" }
                workspace.binding.hostPath
            }
            val environment = TerminalEnvironment.UBUNTU
            val rootfs = LinuxEnvironmentPaths.rootfsDir(context, checkNotNull(environment.linuxDistribution)).absolutePath
            val backend = LinuxEnvironmentSettingsRepository.backend(context, checkNotNull(environment.linuxDistribution))
            val terminal = UserTerminalController(AndroidAgentLogger, processSupervisor = ShellProcessSupervisor(workspacePath = path), linuxSharedMountsProvider = { SharedFolderMounts.current() }, onSessionExit = { id -> scope.launch { if (session == id) { session = null; error = "终端会话已关闭" }; lease?.release(); lease = null } })
            controller = terminal
            val identity = TerminalRuntime.defaultIdentity(environment, rootfs, backend)
            val acquired = if (identity == "user") TerminalSessionLease.acquire(context) { id -> terminal.stopSession(id) } else null
            if (identity == "user") checkNotNull(acquired) { "无法启动终端前台服务" }
            lease = acquired
            val opened = withContext(Dispatchers.IO) { terminal.openSession(environment, cwd = if (directory.isBlank()) "/workspace" else "/workspace/$directory", identity = identity, linuxRootfsPathOverride = rootfs, linuxBackendOverride = backend) }
            when (opened) {
                is UserTerminalController.OpenResult.Failed -> { acquired?.release(); lease = null; error = opened.message }
                is UserTerminalController.OpenResult.Ready -> {
                    if (acquired != null && (!acquired.attach(opened.sessionId) || !terminal.sessionAlive(opened.sessionId))) {
                        terminal.stopSession(opened.sessionId); acquired.release(); lease = null; error = "终端已关闭"
                    } else { session = opened.sessionId; cwd = opened.cwd }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (failure: Exception) {
            lease?.release()
            lease = null
            controller?.close()
            controller = null
            error = failure.localizedMessage ?: "终端启动失败"
        }
    }
    ProjectTerminalPanel(output, cwd, busy, error, projectPreviewPort(output), session != null, onCommand = { command ->
        val terminal = controller
        val id = session
        if (terminal != null && id != null && !busy) {
            busy = true
            output = (output + "\n$ $command\n").takeLast(64000)
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        terminal.exec(id, command) { text, _ -> scope.launch { output = (output + text).takeLast(64000) } }
                    }
                    cwd = result.cwd
                    if (result.sessionClosed) { session = null; error = "终端会话已关闭" }
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (failure: Exception) { error = failure.localizedMessage ?: "命令执行失败" }
                finally { busy = false }
            }
        }
    }, onInput = { input -> session?.let { id -> scope.launch(Dispatchers.IO) { controller?.writeInput(id, input + "\n") } } },
        onStop = { session?.let { id -> scope.launch(Dispatchers.IO) { controller?.stopSession(id) }; session = null; error = "终端已停止" } },
        onOpen = { port -> try { context.startActivity(AgentBrowserActivity.createIntent(context, "project-$projectId", "http://127.0.0.1:$port")) } catch (failure: Exception) { error = failure.localizedMessage ?: "无法打开预览" } })
}
