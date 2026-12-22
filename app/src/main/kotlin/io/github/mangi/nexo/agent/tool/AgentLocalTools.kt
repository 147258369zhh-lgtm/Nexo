package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.device.LauncherAppCatalog
import android.view.Display
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.device.DeviceControlUnavailableException
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.web.AgentWebTools
import io.github.mangi.nexo.agent.web.WebHttpTransport
import io.github.mangi.nexo.agent.model.AgentScreenObservationContract
import io.github.mangi.nexo.agent.model.AgentSensitiveToolPolicy
import io.github.mangi.nexo.agent.workflow.WorkflowToolExecutor
import io.github.mangi.nexo.agent.runtime.AgentAppContext
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.runtime.OnDeviceToolBoundary
import io.github.mangi.nexo.agent.runtime.GuiControlCoordinator
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.plugin2.GitHubPluginProject
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import io.github.mangi.nexo.agent.skill.SkillIndexService
import io.github.mangi.nexo.agent.skill.SkillLoader
import io.github.mangi.nexo.agent.skill.SkillPackageInstaller
import io.github.mangi.nexo.agent.skill.SkillResourceReader
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.data.repository.WebToolsSettingsRepository
import io.github.mangi.nexo.agent.learning.AgentLearningFeedbackStore
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal class AgentLocalTools(
    private val context: Context,
    private val logger: AgentLogger,
    private val browserRunId: String = "",
    executionSelection: io.github.mangi.nexo.agent.terminal.LinuxExecutionSelection? = null,
    private val browserToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS)
    },
    private val terminalToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS)
    },
    private val deviceDirectToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS)
    },
    private val deviceSensitiveReadToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS)
    },
    private val deviceSensitiveActionToolsEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS)
    },
    private val memoryToolsEnabled: suspend () -> Boolean = {
        AgentMemoryRepository.isEnabled()
    },
    private val memoryWritable: Boolean = true,
    private val memoryScope: AgentMemoryScope = AgentMemoryScope.GLOBAL,
    private val allowGlobalMemoryScope: Boolean = true,
    private val memoryWriteSource: String = "agent",
    private val memoryWriteEvidence: String = "",
    private val projectMemoryScope: AgentMemoryScope? = null,
    private val runMemoryScope: AgentMemoryScope? = null,
    private val workflowScopeId: String? = null,
    private val artifactSubjectType: String? = null,
    private val artifactSubjectId: String? = workflowScopeId,
    private val screenshotExcludedPackages: () -> Set<String> = { emptySet() },
    screenObservationProvider: (
        (AgentScreenObservationContract.Options) -> RootShellDeviceController.Observation
    )? = null,
    private val beforeGuiAcquisition: (String) -> ToolExecutionDecision = { ToolExecutionDecision.Allow },
    accessibilityDisconnectCount: () -> Int = {
        io.github.mangi.nexo.agent.accessibility.AgentAccessibilityHealth.history.value.disconnectCount
    },
    private val beforeToolExecution: (String) -> ToolExecutionDecision = {
        ToolExecutionDecision.Allow
    },
    skillIndexService: SkillIndexService? = null,
    skillLoader: SkillLoader? = null,
    skillResourceReader: SkillResourceReader? = null,
    githubSkillSource: PublicGitHubSkillSource? = null,
    skillPackageInstaller: SkillPackageInstaller? = null,
    runAvailableSkillIds: Set<String> = emptySet(),
    pendingSkillConflict: PendingSkillConflictCapability? = null,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val virtualDisplayEnabled: () -> Boolean = {
        Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED)
    },
    private val lsposedAvailable: () -> Boolean = { NexoApp.serviceInstance != null },
    private val guiControl: GuiControlCoordinator.RunControl? = null,
    browserSession: AgentBrowserSession? = null,
    private val automationWritesAllowed: () -> Boolean = { true },
    private val scheduledTaskToolScope: io.github.mangi.nexo.agent.runtime.ScheduledTaskToolScope? = null,
    private val projectWorkspace: io.github.mangi.nexo.fork.projects.ProjectWorkspace? = null,
    attachedAndroidPaths: Set<String> = emptySet(),
) : AgentToolProtocol.ToolExecutor, AutoCloseable {

    private val scheduleTools = agentScheduleToolHandlers(context, automationWritesAllowed)
    private val memoryTools = AgentMemoryToolHandler(
        context = context,
        enabled = memoryToolsEnabled,
        writable = memoryWritable,
        memoryScope = memoryScope,
        allowGlobalScope = allowGlobalMemoryScope,
        writeSource = memoryWriteSource,
        writeEvidence = memoryWriteEvidence,
        projectScope = projectMemoryScope,
        runScope = runMemoryScope,
    )
    private val permissionGate = AgentToolPermissionGate(
        rootAvailable = rootAvailable,
        directEnabled = deviceDirectToolsEnabled,
        sensitiveReadEnabled = deviceSensitiveReadToolsEnabled,
        sensitiveActionEnabled = deviceSensitiveActionToolsEnabled,
        memoryPermissionError = memoryTools::permissionError,
    )

    private val closed = AtomicBoolean(false)
    private val browserSessionRef = lazy { browserSession ?: AgentBrowserSession() }
    private val deviceController = RootShellDeviceController(logger, screenshotExcludedPackages, rootAvailable, context = context)
    private val rootCommandExecutor = BoundedRootCommandExecutor(logger, rootAvailable = rootAvailable)
    private val structuredDeviceTools = AgentStructuredDeviceTools(
        context = context, logger = logger, root = rootCommandExecutor, rootAvailable = rootAvailable,
        foregroundAction = ::executeForegroundIntent, runIdProvider = { OtpRunKeyNormalizer.current(browserRunId) },
    )
    private val imageTools = AgentImageTools(context, rootAvailable) { command, timeoutMs, maxBytes ->
        rootCommandExecutor.execute(command, timeoutMs, maxBytes).takeUnless { it.ok }?.exitCode
    }
    private val webTools = AgentWebTools(
        renderer = io.github.mangi.nexo.agent.web.UbuntuPageRenderer(context),
        transport = WebHttpTransport(AgentHttpClient.client),
        localNetworkAccess = { LocalNetworkPermission.accessState(context).name.lowercase(Locale.ROOT) },
        runtimeConfig = { WebToolsSettingsRepository.resolveRuntimeConfig(context) },
    )
    private val terminal = AgentRunTerminal(
        context = context, logger = logger, executionSelection = executionSelection, projectWorkspace = projectWorkspace,
        terminalToolsEnabled = terminalToolsEnabled, rootAvailable = rootAvailable, isClosed = closed::get,
        artifactSubjectType = artifactSubjectType, artifactSubjectId = artifactSubjectId, processContext = ::requireContext,
        attachedAndroidPaths = attachedAndroidPaths,
    )
    val terminalExecutionContext: TerminalExecutionContext get() = terminal.terminalExecutionContext

    internal val observations = RunScreenObservations(
        context, deviceController, logger, closed::get, screenObservationProvider, accessibilityDisconnectCount,
        browserRunId, VirtualDisplayController, virtualDisplayEnabled,
    ) { snapshot ->
        io.github.mangi.nexo.agent.artifact.projectActiveVirtualDisplay(
            io.github.mangi.nexo.agent.artifact.NexoArtifactBus.shared, snapshot,
        )
    }
    private val display = observations.display
    internal fun guiObservation(): GuiTargetInspector.Observation = observations.guiObservation()

    private val deviceInteractionTools = AgentDeviceInteractionHandler(
        observations, runIdProvider = { OtpRunKeyNormalizer.current(browserRunId) },
    )
    init { if (attachedAndroidPaths.isNotEmpty()) io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges.registerRunAttachments(attachedAndroidPaths, OtpRunKeyNormalizer.current(browserRunId), artifactSubjectType.takeIf { artifactSubjectId != null }, artifactSubjectId) }
    private val displayTools = RunDisplayTools(
        context, browserRunId, display, observations::clear, ::requireContext,
        rootAvailable, virtualDisplayEnabled, lsposedAvailable,
        foregroundPackage = {
            io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge.client(context)
                ?.currentPackageName(Display.DEFAULT_DISPLAY)
        },
        resolvesActivity = HookSupport::resolvesActivity,
        controller = VirtualDisplayController,
        apps = LauncherAppCatalog,
        logger = logger,
        ensureOpen = { if (closed.get()) throw AgentRunCancelledException() },
    )
    fun linuxHost(directory: io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory) =
        terminal.linuxHost(directory)
    private val preparedGitHubPlugins = ConcurrentHashMap<String, GitHubPluginProject>()
    private val skillTools = AgentSkillToolsHandler(
        context = context,
        skillIndexService = skillIndexService,
        skillLoader = skillLoader,
        skillResourceReader = skillResourceReader,
        githubSkillSource = githubSkillSource,
        skillPackageInstaller = skillPackageInstaller,
        runAvailableSkillIds = runAvailableSkillIds,
        pendingSkillConflict = pendingSkillConflict,
        preparedGitHubPlugins = preparedGitHubPlugins,
        terminalExecutionContext = terminalExecutionContext,
        prepareWorkspace = { projectWorkspace?.ensurePrepared() },
        isClosed = closed::get,
    )

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            observations.clear()
            if (browserSessionRef.isInitialized()) browserSessionRef.value.interruptAgentAction(browserRunId)
            webTools.close()
            terminal.interruptAll()
            deviceController.close()
            rootCommandExecutor.close()
            skillTools.close()
            preparedGitHubPlugins.values.forEach { it.close() }
            preparedGitHubPlugins.clear()
        } finally {
            try {
                display.releaseLeases()
            } finally {
                guiControl?.close()
            }
        }
    }

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult = executeChecked(toolCall).let { result ->
        val transcriptSensitive = AgentSensitiveToolPolicy.isSensitive(toolCall.name, toolCall.argumentsJson)
        val boundarySensitive = result.boundarySensitive
            ?: io.github.mangi.nexo.agent.runtime.RunDataBoundary.isSensitiveTool(toolCall.name, toolCall.argumentsJson)
        if (!transcriptSensitive && result.boundarySensitive == boundarySensitive) result
        else result.copy(
            sensitive = result.sensitive || transcriptSensitive,
            boundarySensitive = boundarySensitive,
        )
    }

    private suspend fun executeChecked(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        if (closed.get()) throw AgentRunCancelledException()
        val controller = RuntimeInvocationScope.controller
        if (!(scheduledTaskToolScope != null && toolCall.name in io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.NAMES) &&
            !OnDeviceToolBoundary.allows(toolCall.name, controller)) {
            return textResult(errorResult("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "工具不在本次运行权限范围内"))
        }
        val control = guiControl
        val screenOcrArgs = if (toolCall.name == "cloud_document") {
            runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }.getOrNull()
        } else null
        if (guiControl == null && screenOcrArgs?.let { isCurrentScreenOcr(toolCall.name, it) } == true) {
            return textResult(errorResult("GUI_CONTROL_UNAVAILABLE", "当前运行未取得屏幕控制上下文，不能读取当前屏幕截图"))
        }
        return if (control != null && AgentToolRequirements.requiresGuiControl(toolCall.name, screenOcrArgs ?: JSONObject())) {
            try {
                val args = JSONObject(toolCall.argumentsJson.ifBlank { "{}" })
                if (toolCall.name == "cloud_document") validateCloudDocumentScreenInput(args)
                preflightPermissionError(toolCall.name, args)?.let { return it }
                AgentAccessibilityToolArguments.validate(toolCall.name, args)
                observations.clearIfDisconnected()
                if (toolCall.name in setOf("tap", "long_press", "tap_area", "swipe") &&
                    args.optString("coordinate_space").trim().equals("screenshot", ignoreCase = true) &&
                    observations.coordinateSpace() == null) {
                    throw InvalidToolArgumentException("最近一次观察没有截图坐标系，请先带截图重新观察")
                }
                when (val decision = beforeGuiAcquisition(toolCall.name)) {
                    ToolExecutionDecision.Allow -> Unit
                    is ToolExecutionDecision.Reject -> {
                        if (decision.code.startsWith("ACCESSIBILITY_")) observations.clear()
                        return textResult(errorResult(decision.code, decision.message))
                    }
                }
                if (isCurrentScreenOcr(toolCall.name, args)) {
                    return executeCurrentScreenOcr(toolCall, args, control)
                }
                control.withActionSuspend { generation -> executeLocal(toolCall, generation) }
            } catch (error: org.json.JSONException) {
                textResult(errorResult("INVALID_ARGUMENT", error.message.orEmpty()))
            } catch (error: InvalidToolArgumentException) {
                textResult(errorResult("INVALID_ARGUMENT", error.message.orEmpty()))
            }
        } else {
            executeLocal(toolCall, null)
        }
    }

    private suspend fun executeCurrentScreenOcr(
        toolCall: AgentToolProtocol.ToolCall,
        args: JSONObject,
        control: GuiControlCoordinator.RunControl,
    ): AgentToolProtocol.ToolResult = AgentCloudScreenOcrHandler(
        claimScreenshot = { request, expectedToken, consume ->
            control.withAction { generation ->
                observations.claimScreenshot(request, generation, expectedToken, consume) { frame, error ->
                    AgentCloudScreenOcrHandler.ScreenshotClaim(frame, frame.screenshot, error)
                }
            }
        },
        recognizeOffline = ScreenVision::recognize,
        beforeUpload = { beforeToolExecution(toolCall.name) },
        isClosed = closed::get,
        isDisplayCurrent = { token ->
            token is PublishedObservation && observations.isObservationDisplayCurrent(token)
        },
        executeCloudDocumentOcr = { call, request, image ->
            AgentCloudTools.execute(
                context,
                call,
                request,
                artifactSubjectType,
                artifactSubjectId,
                projectWorkspace?.binding?.hostPath,
                screenImage = image,
            )
        },
    ).execute(toolCall, args)

    private suspend fun executeLocal(
        toolCall: AgentToolProtocol.ToolCall,
        guiGeneration: Long?,
    ): AgentToolProtocol.ToolResult =
        runCatching {
            if (closed.get()) throw AgentRunCancelledException()
            val args = JSONObject(toolCall.argumentsJson.ifBlank { "{}" })
            if (toolCall.name == "cloud_document") validateCloudDocumentScreenInput(args)
            preflightPermissionError(toolCall.name, args)?.let { return@runCatching it }
            observations.beforeExecution(toolCall.name, guiGeneration)?.let { return@runCatching it }
            val preparation = if (AgentToolRequirements.hasForegroundIntentFallback(toolCall.name)) {
                ToolExecutionDecision.Allow
            } else {
                beforeToolExecution(toolCall.name)
            }
            when (val decision = preparation) {
                ToolExecutionDecision.Allow -> Unit
                is ToolExecutionDecision.Reject -> {
                    if (decision.code.startsWith("ACCESSIBILITY_")) observations.clear()
                    return@runCatching textResult(
                        errorResult(
                            code = decision.code,
                            message = decision.message,
                        ),
                    )
                }
            }
            if (toolCall.name !in io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.NAMES &&
                !OnDeviceToolBoundary.allows(toolCall.name, RuntimeInvocationScope.controller)
            ) return@runCatching textResult(errorResult("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "工具不在本次运行权限范围内"))
            when (toolCall.name) {
                "get_current_context" -> textResult(DeviceContextTool.current(context, args))
                "search_apps" -> textResult(displayTools.searchApps(args))
                "launch_app" -> textResult(displayTools.launchApp(args))
                "present_to_user" -> textResult(displayTools.presentToUser(args))
                "open_uri" -> textResult(displayTools.openUri(args))
                "browser_use" -> browserToolHandler.execute(args, toolCall.id)
                "web_search", "fetch_url" -> {
                    if (!browserToolsEnabled()) textResult(errorResult("BROWSER_TOOLS_DISABLED", "请先启用网页搜索、读取与浏览器工具"))
                    else webTools.executeReceipt(toolCall.name, args).let { receipt ->
                        textResult(receipt.content).copy(publicDocument = receipt.publicDocument)
                    }
                }
                "cloud_document", "cloud_media" -> AgentCloudTools.execute(context, toolCall, args,
                    artifactSubjectType, artifactSubjectId, projectWorkspace?.binding?.hostPath)
                "observe_screen" -> observations.observeScreen(args, guiGeneration)
                "release_gui" -> {
                    observations.clear()
                    display.releaseGui()
                    guiControl?.release()
                    textResult(JSONObject().put("ok", true).put("tool", "release_gui").toString())
                }
                "tap" -> observations.afterAction { deviceInteractionTools.tap(args) }
                "tap_area" -> observations.afterAction { deviceInteractionTools.tapArea(args) }
                "tap_element" -> observations.afterAction { deviceInteractionTools.tapElement(args) }
                "long_press" -> observations.afterAction { deviceInteractionTools.longPress(args) }
                "long_press_element" -> observations.afterAction { deviceInteractionTools.longPressElement(args) }
                "swipe" -> observations.afterAction { deviceInteractionTools.swipe(args) }
                "scroll" -> observations.afterAction { deviceInteractionTools.scroll(args) }
                "scroll_element" -> observations.afterAction { deviceInteractionTools.scrollElement(args) }
                "type_text" -> observations.afterAction { deviceInteractionTools.typeText(args) }
                // 旧会话或旧入口仍可能请求这些工具名；保留执行路径，但不再出现在模型目录里。
                "input_text" -> observations.afterAction { deviceInteractionTools.inputText(args) }
                "replace_text" -> observations.afterAction { deviceInteractionTools.replaceText(args) }
                "clear_text" -> observations.afterAction { deviceInteractionTools.clearText(args) }
                "set_clipboard" -> textResult(deviceInteractionTools.setClipboard(args))
                "get_clipboard" -> textResult(deviceInteractionTools.getClipboard())
                "paste_text" -> observations.afterAction { deviceInteractionTools.pasteText(args) }
                "press_key" -> observations.afterAction { deviceInteractionTools.pressKey(args) }
                "wait" -> textResult(deviceInteractionTools.wait(args))
                "wait_for_text" -> textResult(deviceInteractionTools.waitForText(args))
                "wait_for_package" -> textResult(deviceInteractionTools.waitForPackage(args))
                "open_system_panel" -> {
                    observations.clear()
                    display.selectMainDisplay()
                    textResult(deviceController.openSystemPanel(args.optString("panel")))
                }
                in AgentToolPermissionGate.TOOL_NAMES ->
                    structuredDeviceTools.execute(toolCall.name, args)
                        ?: textResult(errorResult("UNKNOWN_TOOL", "未知设备工具"))
                "read_image" -> fileVisionTool { imageTools.readImage(args) }
                in AgentTerminalFileToolDispatcher.names -> terminal.dispatcher.execute(toolCall, args)
                "memory_get" -> textResult(memoryTools.read(args))
                "memory_write" -> textResult(memoryTools.write(args))
                in io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseTools.NAMES -> textResult(io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseTools.execute(context, toolCall.name, args))
                "request_user_input" -> AgentToolProtocol.ToolResult(io.github.mangi.nexo.agent.runtime.RunUserInput.executeSuspend(context, args).toString(), sensitive = true)
                "goal_manage" -> textResult(workflowTool("goal_manage", args))
                "plan_manage" -> textResult(workflowTool("plan_manage", args))
                "voice_synthesize" -> textResult(io.github.mangi.nexo.data.repository.RunArtifactCapture.fileResult(
                    context, toolCall, VoiceSynthesisTool.execute(context, args).toString(), artifactSubjectType, artifactSubjectId))
                "learning_feedback" -> textResult(learningFeedback(args) { AgentLearningFeedbackStore(context).append(it) })
                "schedule_create" -> {
                    val create = scheduleTools.prepareCreate(args)
                    textResult(create())
                }
                "automation_manage" -> textResult(io.github.mangi.nexo.fork.tasks.AgentAutomationTools.execute(context, args, automationWritesAllowed()))
                "nexo_control" -> textResult(io.github.mangi.nexo.agent.control.NexoAppControlRegistry.tool.execute(context, args))
                in io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.NAMES ->
                    textResult(scheduledTaskToolScope?.execute(toolCall.name, args) ?: errorResult("TOOL_NOT_AVAILABLE", "该工具仅在自动任务运行期间可用"))
                "plugin" -> io.github.mangi.nexo.agent.plugin2.Plugin2AgentTool.executeResult(context, args, preparedGitHubPlugins)
                "connector_call" -> textResult(io.github.mangi.nexo.agent.connector.connectorTool(context).execute(args).toString())
                "schedule_list" -> textResult(scheduleTools.list())
                "schedule_pause" -> textResult(scheduleTools.pause(args))
                "schedule_delete" -> textResult(scheduleTools.delete(args))
                "skills_list" -> textResult(skillTools.skillsList(args))
                "skills_read" -> textResult(skillTools.skillsRead(args))
                "skills_read_resource" -> textResult(skillTools.skillsReadResource(args))
                "skills_prepare_runtime" -> textResult(terminalTool { skillTools.skillsPrepareRuntime(args) })
                "skills_list_curated" -> textResult(skillTools.skillsListCurated())
                "skills_inspect_github" -> textResult(skillTools.skillsInspectGitHub(args))
                "skills_install_from_github" -> textResult(skillTools.skillsInstallFromGitHub(args))
                else -> textResult(
                    errorResult(
                        code = "UNKNOWN_TOOL",
                        message = "未知工具：${toolCall.name}"
                    )
                )
            }
        }.getOrElse { throwable ->
            if (throwable is AgentRunCancelledException ||
                throwable is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException ||
                throwable is kotlinx.coroutines.CancellationException
            ) throw throwable
            textResult(
                errorResult(
                    code = when (throwable) {
                        is ToolPreconditionException -> throwable.code
                        is InvalidToolArgumentException, is ScheduleToolHandlers.InvalidKind, is org.json.JSONException -> "INVALID_ARGUMENT"
                        is IllegalArgumentException -> "INVALID_ARGUMENT"
                        is DeviceControlUnavailableException -> throwable.code
                        is DisplayRoutingException -> "DISPLAY_GONE"
                        is DisplayOwnedByAnotherRunException -> "DISPLAY_OWNED_BY_ANOTHER_RUN"
                        else -> "TOOL_ERROR"
                    },
                    message = throwable.message ?: throwable.javaClass.simpleName
                )
            )
        }.let { result ->
            if (result.sensitive || !AgentSensitiveToolPolicy.isSensitive(toolCall.name)) {
                result
            } else {
                result.copy(sensitive = true)
            }
        }

    private suspend fun preflightPermissionError(name: String, args: JSONObject): AgentToolProtocol.ToolResult? {
        return permissionGate.preflight(name, args)
    }

    private fun executeForegroundIntent(toolName: String, action: () -> JSONObject): JSONObject {
        fun execute(): JSONObject {
            if (closed.get()) throw AgentRunCancelledException()
            permissionGate.deviceError(toolName)?.let { return JSONObject(it.content) }
            return when (val decision = beforeToolExecution(toolName)) {
                ToolExecutionDecision.Allow -> {
                    observations.clear()
                    action()
                }
                is ToolExecutionDecision.Reject -> JSONObject(errorResult(decision.code, decision.message))
            }
        }
        return guiControl?.withAction { execute() } ?: execute()
    }

    private suspend fun workflowTool(name: String, args: JSONObject): String {
        val scope = workflowScopeId?.takeIf(String::isNotBlank)
            ?: return errorResult("WORKFLOW_SCOPE_REQUIRED", "当前运行没有可绑定的会话、会议或任务作用域")
        return WorkflowToolExecutor.execute(context, scope, name, args).toString()
    }

    private fun terminalTool(block: () -> String): String {
        if (!terminalToolsEnabled()) {
            return errorResult("TERMINAL_TOOLS_DISABLED", "请先启用终端/文件工具")
        }
        return block()
    }

    private fun fileVisionTool(block: () -> AgentToolProtocol.ToolResult): AgentToolProtocol.ToolResult {
        if (!terminalToolsEnabled()) {
            return textResult(errorResult("TERMINAL_TOOLS_DISABLED", "请先启用终端/文件工具"))
        }
        return block()
    }

    private val browserToolHandler = AgentBrowserToolHandler(
        context = context,
        enabled = browserToolsEnabled,
        executeBrowser = { browserContext, args, runId, toolCallId, checkCancellation, localPreviewResolver ->
            BrowserSessionArtifactWiring.executeBound(
                browserContext, browserSessionRef.value, args, runId, toolCallId, checkCancellation, localPreviewResolver,
                listOfNotNull(projectWorkspace?.binding?.hostPath?.let { java.io.File(it) }),
            )
        },
        runId = browserRunId,
        otpRunIdProvider = { OtpRunKeyNormalizer.current(browserRunId) },
        checkCancellation = { if (closed.get()) throw AgentRunCancelledException() },
        localPreviewResolver = { requestedPath ->
            WorkspaceLocalPreviewResolver.resolve(
                requestedPath = requestedPath,
                androidWorkspaceRoot = io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage.workspace(context.filesDir),
                linuxWorkspacePath = terminalExecutionContext.linuxWorkspacePath,
                linuxHostWorkspacePath = terminalExecutionContext.linuxHostWorkspacePath,
                projectHostPath = projectWorkspace?.binding?.hostPath,
            )
        },
    )

    private fun requireContext(): Context =
        AgentAppContext.resolve()
            ?: error("无法获取 Android 进程 Context")

    private fun errorResult(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()

    private fun textResult(content: String): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(content)
}
