package io.github.mangi.nexo.agent.terminal

import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.cli.NexoCliBridgeServer
import io.github.mangi.nexo.agent.runtime.AgentExecutionService
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import java.io.File

internal object AppTerminalHost : TerminalHost {
    override fun preferences() = Prefs.localAgentPreferences()
    override fun acquireUserTask(context: Context, id: String, onStop: () -> Unit) =
        AgentExecutionService.acquire(context, id, onStop = onStop)

    override fun releaseUserTask(id: String) {
        AgentExecutionService.release(id)
    }

    override fun adbEnv(context: Context): Map<String, String> =
        runCatching { NexoLocalAdbBridgeServer.envForContext(context) }.getOrDefault(emptyMap())

    override fun installError(context: Context, code: String): String = context.getString(
        when (code) {
            "APT_REPAIR_FAILED" -> R.string.linux_ubuntu_repair_failed
            "INSTALL_TIMEOUT" -> R.string.linux_ubuntu_install_timeout
            else -> R.string.linux_ubuntu_install_failed
        },
    )

    fun initialize(context: Context) {
        TerminalRuntime.initialize(context)
        io.github.mangi.nexo.agent.subagent.SubagentProfileCatalog.defaultAgentsDirProvider = {
            File(TerminalRuntime.userWorkspacePath, "agents")
        }
        NexoArtifactBus.shared.attachStorage(context.applicationContext.filesDir)
    }

    private var backgroundJobs: BackgroundTerminalJobs? = null

    @Synchronized
    fun backgroundJobs(context: Context): BackgroundTerminalJobs {
        val app = context.applicationContext
        return backgroundJobs ?: BackgroundTerminalJobs(
            supervisor = DetachedTaskSupervisor(AndroidAgentLogger, DetachedTaskSupervisor.defaultRecordsFile(app)),
            logger = AndroidAgentLogger,
            acquireLease = { onStop -> AgentExecutionService.acquire(app, "terminal-background-commands", onStop = onStop) },
            releaseLease = { AgentExecutionService.release("terminal-background-commands") },
            onCompleted = { BackgroundCommandNotification.show(app, it) },
            completionNotificationsEnabled = { app.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled() },
        ).also { backgroundJobs = it }
    }

    internal data class CliShellCallerContext(
        val origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
        val runId: String? = null,
        val sessionKey: String? = null,
        val a2aPeerId: String? = null,
        val a2aPeerAllowedTools: Set<String>? = null,
    )

    internal fun resolveCliCallerContext(
        controller: AgentRunController? = RuntimeInvocationScope.controller,
    ): CliShellCallerContext {
        if (controller == null) return CliShellCallerContext()
        val source = controller.executionIdentity?.source ?: controller.recoverySurface
        val runId = controller.executionIdentity?.runId?.value ?: controller.cliPolicy?.runId
        val origin = when {
            controller.isRemoteA2AInbound || source == RunSource.A2A_INBOUND -> PolicyOrigin.A2A_REMOTE
            controller.sourcePluginIds.isNotEmpty() -> PolicyOrigin.PLUGIN_DRAFT_CONFIRMED
            source == RunSource.AUTOMATION -> PolicyOrigin.AUTOMATION_TASK
            else -> PolicyOrigin.LOCAL_USER
        }
        val a2aPeerId = if (origin == PolicyOrigin.A2A_REMOTE) controller.recoveryActorId else null
        val a2aAllowedTools = if (origin == PolicyOrigin.A2A_REMOTE) {
            controller.cliPolicy?.toolPolicy?.allowedTools?.toSet() ?: emptySet()
        } else null
        return CliShellCallerContext(
            origin = origin,
            runId = runId,
            sessionKey = controller.conversationId,
            a2aPeerId = a2aPeerId,
            a2aPeerAllowedTools = a2aAllowedTools,
        )
    }

    override fun pluginCliBridgeEnv(pluginId: String): Map<String, String> =
        NexoCliBridgeServer.envForCurrentProcess(
            context = TerminalRuntime.applicationContextOrNull,
            origin = PolicyOrigin.PLUGIN_RUNTIME,
            runId = "plugin2:$pluginId",
        )

    internal fun cliBoundary(controller: AgentRunController?) = controller?.let {
        io.github.mangi.nexo.agent.cli.CliRunBoundary(
            active = { it.credentialsActive },
            allows = it::allowsCliTool,
            mode = { it.cliPolicy?.currentMode },
            sensitive = it.dataBoundary::containsSensitiveData,
            recordPrivateRead = it.dataBoundary::recordCliPrivateRead,
            onFinish = it::onCredentialCleanup,
        )
    }

    override fun defaultCliBridgeEnv(): Map<String, String> {
        val ctx = TerminalRuntime.applicationContextOrNull ?: return emptyMap()
        val controller = RuntimeInvocationScope.controller
        val caller = resolveCliCallerContext(controller)
        val cliEnv = runCatching {
            NexoCliBridgeServer.ensureStartedForContext(ctx).envForShell(
                origin = caller.origin,
                runId = caller.runId,
                sessionKey = caller.sessionKey,
                a2aPeerId = caller.a2aPeerId,
                a2aPeerAllowedTools = caller.a2aPeerAllowedTools,
                boundary = cliBoundary(controller),
            )
        }.getOrDefault(emptyMap())
        val adbEnv = adbEnv(ctx)
        return cliEnv + adbEnv
    }

    override fun defaultDaemonCliBridgeEnv(daemonId: String?): Map<String, String> {
        val ctx = TerminalRuntime.applicationContextOrNull ?: return emptyMap()
        val controller = RuntimeInvocationScope.controller
        val caller = resolveCliCallerContext(controller)
        val effectiveOrigin = if (controller != null) caller.origin else PolicyOrigin.AUTOMATION_TASK
        val effectiveRunId = caller.runId ?: daemonId?.takeIf(String::isNotBlank)?.let { "daemon:$it" }
        return runCatching {
            NexoCliBridgeServer.ensureStartedForContext(ctx).envForShell(
                origin = effectiveOrigin,
                runId = effectiveRunId,
                sessionKey = caller.sessionKey,
                a2aPeerId = caller.a2aPeerId,
                a2aPeerAllowedTools = caller.a2aPeerAllowedTools,
                boundary = cliBoundary(controller),
            )
        }.getOrDefault(emptyMap())
    }
}
