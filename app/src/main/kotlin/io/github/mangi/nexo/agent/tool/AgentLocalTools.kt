package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.agent.device.LauncherAppCatalog
import io.github.mangi.nexo.agent.device.LauncherAppInfo
import android.net.Uri
import android.os.SystemClock
import android.view.Display
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityService
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.device.DeviceControlUnavailableException
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.model.AgentModelClient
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
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLaunchResult
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayReadiness
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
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
import io.github.mangi.nexo.agent.learning.AgentLearningFeedback
import io.github.mangi.nexo.agent.learning.AgentLearningFeedbackStore
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

internal class ToolPreconditionException(
    val code: String,
    message: String,
) : IllegalArgumentException(message)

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
    private val screenObservationProvider: (
        (AgentScreenObservationContract.Options) -> RootShellDeviceController.Observation
    )? = null,
    private val beforeGuiAcquisition: (String) -> ToolExecutionDecision = { ToolExecutionDecision.Allow },
    private val accessibilityDisconnectCount: () -> Int = {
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
    /** 纯 AI 自动任务运行时的运行时 runId；仅在该运行内暴露自作用域工具。 */
    private val scheduledTaskRuntimeRunId: String = "",
    private val updateScheduledTaskMemo: (suspend (String) -> Boolean)? = null,
    private val projectWorkspace: io.github.mangi.nexo.fork.projects.ProjectWorkspace? = null,
    attachedAndroidPaths: Set<String> = emptySet(),
) : AgentModelClient.ToolExecutor, AutoCloseable {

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
    @Volatile
    private var activeDisplayId: Int = Display.DEFAULT_DISPLAY
    private val ownedDisplayLeases = ConcurrentHashMap<String, VirtualDisplayLease>()
    @Volatile
    private var activeDisplayLease: VirtualDisplayLease? = null
        set(value) {
            field = value
            if (value != null) { ownedDisplayLeases[value.sessionId] = value; VirtualDisplayController.snapshotFor(value)?.let { io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges.projectActiveVirtualDisplay(snapshot = it) } }
        }
    private class DisplayRoutingException : IllegalStateException("虚拟屏已断开；本次未操作主屏，请重新打开目标应用并观察")
    private class DisplayOwnedByAnotherRunException : IllegalStateException(
        "虚拟屏正由另一个运行使用；本次未操作屏幕，请等待该运行结束或由用户释放。",
    )
    private val browserSessionRef = lazy { browserSession ?: AgentBrowserSession() }
    private val deviceController = RootShellDeviceController(logger, screenshotExcludedPackages, rootAvailable, context = context)
    private val rootCommandExecutor = BoundedRootCommandExecutor(logger, rootAvailable = rootAvailable)
    private val structuredDeviceTools = AgentStructuredDeviceTools(
        context = context, logger = logger, root = rootCommandExecutor, rootAvailable = rootAvailable,
        foregroundAction = ::executeForegroundIntent, runIdProvider = { OtpRunKeyNormalizer.current(browserRunId) },
    )
    private val imageTools = AgentImageTools(context, rootCommandExecutor, rootAvailable)
    private val webTools = AgentWebTools(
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

    private val publishedObservation = AtomicReference(PublishedObservation())
    private val deviceInteractionTools = AgentDeviceInteractionHandler(object : AgentDeviceInteractionHandler.Host {
        override val context: Context get() = this@AgentLocalTools.context
        override val deviceController: RootShellDeviceController get() = this@AgentLocalTools.deviceController
        override fun activeDisplayLease(): VirtualDisplayLease? = this@AgentLocalTools.activeDisplayLease
        override fun activeDisplayId(): Int = currentActiveDisplayId()
        override fun displayLeaseForAction(displayId: Int): VirtualDisplayLease? = this@AgentLocalTools.displayLeaseForAction(displayId)
        override fun coordinateSpace(): RootShellDeviceController.CoordinateSpace? = publishedObservation.get().coordinateSpace
        override fun elementObservation(args: JSONObject): RootShellDeviceController.ElementObservation? = requireElementObservation(args)
        override fun observationError(args: JSONObject): String = this@AgentLocalTools.observationError(args)
    }, runIdProvider = { OtpRunKeyNormalizer.current(browserRunId) })
    init { if (attachedAndroidPaths.isNotEmpty()) io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges.registerRunAttachments(attachedAndroidPaths, OtpRunKeyNormalizer.current(browserRunId), artifactSubjectType.takeIf { artifactSubjectId != null }, artifactSubjectId) }
    private val presentToUserHandler = AgentPresentToUserHandler(object : AgentPresentToUserHandler.Host {
        override fun selectRequestedSessionError(args: JSONObject): String? = selectRequestedSession(args)
        override fun currentDisplaySnapshot(): VirtualDisplaySnapshot = this@AgentLocalTools.currentDisplaySnapshot()
        override fun activeDisplayId(): Int = this@AgentLocalTools.activeDisplayId
        override fun handoffToMainDisplay(): Boolean = VirtualDisplayController.handoffToMainDisplay(
            context,
            rootAvailable,
            ownerRunId = browserRunId,
            lease = reacquireActiveDisplayLease(),
        )
        override fun clearPublishedObservation() { publishedObservation.set(PublishedObservation()) }
        override fun selectMainDisplayAndReleaseLease() {
            activeDisplayId = Display.DEFAULT_DISPLAY
            activeDisplayLease = null
            deviceController.updateDisplayLease(null)
        }
        override fun addDisplaySessions(result: JSONObject): JSONObject = this@AgentLocalTools.addDisplaySessions(result)
    })
    private val openUriHandler = AgentOpenUriHandler(object : AgentOpenUriHandler.Host {
        override fun requireLaunchContext(): Context = requireContext()
        override fun selectRequestedSessionError(args: JSONObject): String? = selectRequestedSession(args)
        override fun additionalSessionAvailable(): Boolean = VirtualDisplayController.additionalSessionAvailable(browserRunId)
        override fun canResolveActivity(context: Context, intent: Intent): Boolean = HookSupport.resolvesActivity(context, intent)
        override fun resolvedPackage(context: Context, intent: Intent): String? =
            context.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        override fun planDisplayLaunch(
            requested: CanvasRoutingPolicy.RequestedDisplay,
            targetPackage: String?,
            virtualSessionRequested: Boolean,
        ): CanvasRoutingPolicy.LaunchPlan = this@AgentLocalTools.planDisplayLaunch(
            requested, targetPackage, virtualSessionRequested,
        )
        override fun hasActiveVirtualDisplay(): Boolean = currentDisplaySnapshot().active
        override fun reacquireActiveDisplayLease(): VirtualDisplayLease? = this@AgentLocalTools.reacquireActiveDisplayLease()
        override fun launchOnVirtualDisplay(
            context: Context,
            intent: Intent,
            targetLabel: String,
            lease: VirtualDisplayLease?,
            newSession: Boolean,
        ): VirtualDisplayLaunchResult = VirtualDisplayController.openUriOnVirtualDisplay(
            context = context,
            intent = intent,
            targetLabel = targetLabel,
            rootAvailable = rootAvailable,
            ownerRunId = browserRunId,
            lease = lease,
            newSession = newSession,
        )
        override fun finishVirtualLaunch(
            result: VirtualDisplayLaunchResult,
            previous: VirtualDisplayLease?,
        ): VirtualDisplaySnapshot? = this@AgentLocalTools.finishVirtualLaunch(result, previous)
        override fun virtualLaunchError(code: String, snapshot: VirtualDisplaySnapshot?): String =
            this@AgentLocalTools.virtualLaunchError(code, snapshot)
        override fun startOnMainDisplay(context: Context, intent: Intent): Int {
            context.startActivity(intent)
            activeDisplayId = Display.DEFAULT_DISPLAY
            activeDisplayLease = null
            deviceController.updateDisplayLease(null)
            return Display.DEFAULT_DISPLAY
        }
        override fun addDisplaySessions(result: JSONObject): JSONObject = this@AgentLocalTools.addDisplaySessions(result)
        override fun logStarted(canvas: String, displayId: Int) {
            logger.info("Agent local tool action=open_uri outcome=started canvas=$canvas")
        }
    })
    private val launchAppHandler = AgentLaunchAppHandler(object : AgentLaunchAppHandler.Host {
        override fun selectRequestedSessionError(args: JSONObject): String? = selectRequestedSession(args)
        override fun additionalSessionAvailable(): Boolean = VirtualDisplayController.additionalSessionAvailable(browserRunId)
        override fun findAppByPackage(packageName: String): LauncherAppInfo? = this@AgentLocalTools.findAppByPackage(packageName)
        override fun findAppsByName(query: String, includeSystem: Boolean): List<LauncherAppInfo> =
            this@AgentLocalTools.findAppsByName(query, includeSystem)
        override fun candidatesJson(apps: List<LauncherAppInfo>): JSONArray = apps.toJsonArray()
        override fun requireLaunchContext(): Context = requireContext()
        override fun launchIntent(context: Context, packageName: String): Intent? = context.packageManager.getLaunchIntentForPackage(packageName)
        override fun planDisplayLaunch(
            requested: CanvasRoutingPolicy.RequestedDisplay,
            targetPackage: String,
            virtualSessionRequested: Boolean,
        ): CanvasRoutingPolicy.LaunchPlan = this@AgentLocalTools.planDisplayLaunch(requested, targetPackage, virtualSessionRequested)
        override fun hasActiveVirtualDisplay(): Boolean = currentDisplaySnapshot().active
        override fun reacquireActiveDisplayLease(): VirtualDisplayLease? = this@AgentLocalTools.reacquireActiveDisplayLease()
        override fun launchOnVirtualDisplay(
            context: Context,
            app: LauncherAppInfo,
            intent: Intent,
            lease: VirtualDisplayLease?,
            newSession: Boolean,
        ): VirtualDisplayLaunchResult = VirtualDisplayController.launchAppOnVirtualDisplay(
            context = context,
            packageName = app.packageName,
            appName = app.appName,
            launchIntent = intent,
            rootAvailable = rootAvailable,
            ownerRunId = browserRunId,
            lease = lease,
            newSession = newSession,
        )
        override fun finishVirtualLaunch(
            result: VirtualDisplayLaunchResult,
            previous: VirtualDisplayLease?,
        ): VirtualDisplaySnapshot? = this@AgentLocalTools.finishVirtualLaunch(result, previous)
        override fun virtualLaunchError(code: String, snapshot: VirtualDisplaySnapshot?): String =
            this@AgentLocalTools.virtualLaunchError(code, snapshot)
        override fun startOnMainDisplay(context: Context, intent: Intent): Int {
            context.startActivity(intent)
            activeDisplayId = Display.DEFAULT_DISPLAY
            activeDisplayLease = null
            deviceController.updateDisplayLease(null)
            return Display.DEFAULT_DISPLAY
        }
        override fun addDisplaySessions(result: JSONObject): JSONObject = this@AgentLocalTools.addDisplaySessions(result)
        override fun logStarted(canvas: String, displayId: Int) {
            logger.info("Agent local tool action=launch_app outcome=started canvas=$canvas display=$displayId")
        }
    })
    fun linuxHost(directory: io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory) =
        terminal.linuxHost(directory)
    private val observationPlanner = AgentObservationPlanner()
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
        publishedObservation.set(PublishedObservation())
        if (browserSessionRef.isInitialized()) browserSessionRef.value.interruptAgentAction(browserRunId)
        webTools.close()
        terminal.interruptAll()
        deviceController.close()
        // A late close of an old executor must not drop a newer session of the same Run.
        VirtualDisplayController.releaseLease(activeDisplayLease)
        ownedDisplayLeases.values.forEach(VirtualDisplayController::releaseLease)
        ownedDisplayLeases.clear()
        activeDisplayLease = null
        rootCommandExecutor.close()
        skillTools.close()
        preparedGitHubPlugins.values.forEach { it.close() }
        preparedGitHubPlugins.clear()
        guiControl?.close()
    }

    override suspend fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult = executeChecked(toolCall).let { result ->
        val transcriptSensitive = AgentSensitiveToolPolicy.isSensitive(toolCall.name, toolCall.argumentsJson)
        val boundarySensitive = result.boundarySensitive
            ?: io.github.mangi.nexo.agent.runtime.RunDataBoundary.isSensitiveTool(toolCall.name, toolCall.argumentsJson)
        if (!transcriptSensitive && result.boundarySensitive == boundarySensitive) result
        else result.copy(
            sensitive = result.sensitive || transcriptSensitive,
            boundarySensitive = boundarySensitive,
        )
    }

    private suspend fun executeChecked(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        if (closed.get()) throw AgentRunCancelledException()
        val controller = RuntimeInvocationScope.controller
        if (!OnDeviceToolBoundary.allows(toolCall.name, controller)) {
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
                if (publishedObservation.get().disconnectCount != accessibilityDisconnectCount()) {
                    publishedObservation.set(PublishedObservation())
                }
                when (val decision = beforeGuiAcquisition(toolCall.name)) {
                    ToolExecutionDecision.Allow -> Unit
                    is ToolExecutionDecision.Reject -> {
                        if (decision.code.startsWith("ACCESSIBILITY_")) publishedObservation.set(PublishedObservation())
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
        toolCall: AgentModelClient.ToolCall,
        args: JSONObject,
        control: GuiControlCoordinator.RunControl,
    ): AgentModelClient.ToolResult = AgentCloudScreenOcrHandler(
        claimScreenshot = { request, expectedToken, consume ->
            control.withAction { generation ->
                val current = publishedObservation.get()
                currentScreenOcrError(request, generation, current)?.let {
                    return@withAction AgentCloudScreenOcrHandler.ScreenshotClaim(current, current.screenshot, it)
                }
                if (expectedToken != null && current !== expectedToken) {
                    return@withAction AgentCloudScreenOcrHandler.ScreenshotClaim(
                        current, current.screenshot,
                        errorResult("NO_OBSERVATION", "屏幕观察已变化，请重新观察屏幕后再识别"),
                    )
                }
                if (consume && !publishedObservation.compareAndSet(
                        current,
                        current.copy(screenshot = null, observedAtElapsedRealtime = 0L),
                    )) {
                    return@withAction AgentCloudScreenOcrHandler.ScreenshotClaim(
                        current, current.screenshot,
                        errorResult("NO_OBSERVATION", "屏幕观察已变化，请重新观察屏幕后再识别"),
                    )
                }
                AgentCloudScreenOcrHandler.ScreenshotClaim(current, current.screenshot)
            }
        },
        beforeUpload = { beforeToolExecution(toolCall.name) },
        isClosed = closed::get,
        isDisplayCurrent = { token ->
            token is PublishedObservation && isScreenOcrDisplayCurrent(token)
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

    private fun currentScreenOcrError(args: JSONObject, generation: Long, published: PublishedObservation): String? {
        val currentDisconnectCount = accessibilityDisconnectCount()
        if (published.generation != generation || published.disconnectCount != currentDisconnectCount) {
            publishedObservation.compareAndSet(published, PublishedObservation())
            return errorResult("NO_OBSERVATION", "手机操作权已变化，请重新观察屏幕后再识别")
        }
        if (!isScreenOcrDisplayCurrent(published)) {
            publishedObservation.compareAndSet(published, PublishedObservation())
            return errorResult("NO_OBSERVATION", "屏幕观察已因用户接管或显示变化失效，请重新观察")
        }

        val elementId = published.elements?.id
        val state = AgentScreenObservationPolicy.validateCloudOcr(
            currentId = elementId,
            requestedId = args.optString("observation_id").trim(),
            hasScreenshot = published.screenshot != null,
            observedAtElapsedRealtime = published.observedAtElapsedRealtime,
            nowElapsedRealtime = SystemClock.elapsedRealtime(),
        )
        return when (state) {
            null -> null
            "NO_OBSERVATION" -> errorResult("NO_OBSERVATION", "请先调用 observe_screen 获取带 observation_id 的屏幕观察")
            "OBSERVATION_ID_REQUIRED" -> errorResult(
                state,
                "当前屏幕 OCR 必须携带最近一次 observe_screen 返回的 observation_id",
            )
            "STALE_OBSERVATION" -> errorResult(state, "observation_id 已过期或与最近观察不一致，请重新观察屏幕")
            "SCREENSHOT_REQUIRED" -> errorResult(
                state,
                "最近一次观察没有可用截图，请先调用 observe_screen(include_screenshot=true)",
            )
            else -> errorResult("NO_OBSERVATION", "屏幕观察状态无效，请重新观察")
        }
    }

    private fun isScreenOcrDisplayCurrent(published: PublishedObservation): Boolean {
        val lease = published.displayLease
        return AgentScreenObservationPolicy.isPublishedObservationOnCurrentDisplay(
            publishedLease = lease,
            activeDisplayId = activeDisplayId,
            activeLease = activeDisplayLease,
            virtualDisplayEnabled = virtualDisplayEnabled,
            currentSnapshot = VirtualDisplayController::snapshotFor,
            publishedManualInputGeneration = published.manualInputGeneration,
            publishedWidth = published.displayWidth,
            publishedHeight = published.displayHeight,
        )
    }

    private fun validateCloudDocumentScreenInput(args: JSONObject) {
        val inputSource = args.optString("input_source")
        if (inputSource.isBlank()) {
            if (args.has("observation_id")) throw InvalidToolArgumentException(
                "observation_id 仅能与 input_source=current_screen 一起用于当前屏幕 OCR",
            )
            return
        }
        if (args.optString("operation") != "ocr" || inputSource != "current_screen") {
            throw InvalidToolArgumentException("input_source=current_screen 仅支持 OCR 操作")
        }
        if (args.has("file")) throw InvalidToolArgumentException(
            "当前屏幕 OCR 使用最近观察截图，不得同时指定 file",
        )
        if (!args.optString("request_id").matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{7,127}"))) {
            throw InvalidToolArgumentException("当前屏幕 OCR 必须提供 8–128 位 request_id")
        }
    }

    private fun isCurrentScreenOcr(name: String, args: JSONObject): Boolean =
        name == "cloud_document" && args.optString("operation") == "ocr" &&
            args.optString("input_source") == "current_screen"

    private suspend fun executeScheduledSelfTool(name: String, args: JSONObject): String {
        val runId = scheduledTaskRuntimeRunId
        if (runId.isBlank()) return errorResult("TOOL_NOT_AVAILABLE", "该工具仅在自动任务运行期间可用")
        return when (name) {
            io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.REPORT_TOOL -> {
                val outcome = io.github.mangi.nexo.fork.tasks.ScheduledTaskReportOutcome.fromWire(args.optString("outcome"))
                    ?: return errorResult("INVALID_ARGUMENT", "outcome 必须是 deliver 或 no_change")
                val summary = args.optString("summary").trim()
                if (summary.length > io.github.mangi.nexo.fork.tasks.ScheduledTaskContext.MAX_REPORT_SUMMARY_CHARS) {
                    return errorResult("INVALID_ARGUMENT", "summary 不能超过 300 字")
                }
                io.github.mangi.nexo.fork.tasks.ScheduledTaskRunReportRegistry.record(runId, outcome, summary)
                JSONObject().put("ok", true).put("outcome", outcome.wire).toString()
            }
            io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.UPDATE_MEMO_TOOL -> {
                val content = args.optString("content")
                if (content.length > io.github.mangi.nexo.fork.tasks.ScheduledTaskContext.MAX_MEMO_CHARS) {
                    return errorResult("INVALID_ARGUMENT", "content 不能超过 16000 字")
                }
                val updater = updateScheduledTaskMemo
                    ?: return errorResult("TOOL_NOT_AVAILABLE", "当前任务不支持更新记事本")
                if (!updater(content)) return errorResult("TOOL_NOT_AVAILABLE", "任务不存在或已删除，记事本未保存")
                JSONObject().put("ok", true).put("chars", content.length).toString()
            }
            else -> errorResult("UNKNOWN_TOOL", "未知工具：$name")
        }
    }

    private suspend fun executeLocal(
        toolCall: AgentModelClient.ToolCall,
        guiGeneration: Long?,
    ): AgentModelClient.ToolResult =
        runCatching {
            if (closed.get()) throw AgentRunCancelledException()
            val args = JSONObject(toolCall.argumentsJson.ifBlank { "{}" })
            if (toolCall.name == "cloud_document") validateCloudDocumentScreenInput(args)
            preflightPermissionError(toolCall.name, args)?.let { return@runCatching it }
            requireAccessibleDisplayIfActive()
            val virtual = if (guiGeneration != null && CanvasRoutingPolicy.isVirtualDisplay(activeDisplayId)) {
                currentDisplaySnapshot()
            } else null
            if (virtual?.userControlling == true && toolCall.name != "release_gui") {
                publishedObservation.set(PublishedObservation())
                return@runCatching textResult(errorResult(
                    "DISPLAY_USER_CONTROLLING", "用户正在操作虚拟屏，归还后请先重新观察。",
                ))
            }
            val published = publishedObservation.get()
            if (guiGeneration != null && (published.generation != guiGeneration ||
                    published.disconnectCount != accessibilityDisconnectCount() ||
                    virtual != null && (published.manualInputGeneration != virtual.manualInputGeneration ||
                        published.displayWidth != virtual.width || published.displayHeight != virtual.height))) {
                publishedObservation.set(PublishedObservation())
                if (AgentToolRequirements.requiresFreshObservation(toolCall.name)) {
                    return@runCatching textResult(errorResult(
                        "NO_OBSERVATION", "手机操作权已变化，请先调用 observe_screen 重新观察，再操作当前页面",
                    ))
                }
            }
            val preparation = if (AgentToolRequirements.hasForegroundIntentFallback(toolCall.name)) {
                ToolExecutionDecision.Allow
            } else {
                beforeToolExecution(toolCall.name)
            }
            when (val decision = preparation) {
                ToolExecutionDecision.Allow -> Unit
                is ToolExecutionDecision.Reject -> {
                    if (decision.code.startsWith("ACCESSIBILITY_")) publishedObservation.set(PublishedObservation())
                    return@runCatching textResult(
                        errorResult(
                            code = decision.code,
                            message = decision.message,
                        ),
                    )
                }
            }
            // 自作用域工具（上报结论/更新小记事本）只在纯 AI 自动任务运行内由自身上下文校验，不受 on-device 边界限制。
            if (!io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.isSelfTool(toolCall.name) &&
                !OnDeviceToolBoundary.allows(toolCall.name, RuntimeInvocationScope.controller)
            ) {
                return@runCatching textResult(errorResult("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "工具不在本次运行权限范围内"))
            }
            when (toolCall.name) {
                "get_current_context" -> textResult(DeviceContextTool.current(context, args))
                "search_apps" -> textResult(searchApps(args))
                "launch_app" -> {
                    publishedObservation.set(PublishedObservation())
                    textResult(launchApp(args))
                }
                "present_to_user" -> {
                    publishedObservation.set(PublishedObservation())
                    textResult(presentToUser(args))
                }
                "open_uri" -> {
                    publishedObservation.set(PublishedObservation())
                    textResult(openUri(args))
                }
                "browser_use" -> browserToolHandler.execute(args, toolCall.id)
                "web_search", "fetch_url" -> {
                    if (!browserToolsEnabled()) textResult(errorResult("BROWSER_TOOLS_DISABLED", "请先启用网页搜索、读取与浏览器工具"))
                    else textResult(webTools.execute(toolCall.name, args))
                }
                "cloud_document", "cloud_media" -> AgentCloudTools.execute(context, toolCall, args,
                    artifactSubjectType, artifactSubjectId, projectWorkspace?.binding?.hostPath)
                "observe_screen" -> observeScreen(args, guiGeneration)
                "release_gui" -> {
                    publishedObservation.set(PublishedObservation())
                    VirtualDisplayController.releaseLease(activeDisplayLease)
                    ownedDisplayLeases.values.forEach(VirtualDisplayController::releaseLease)
                    ownedDisplayLeases.clear()
                    activeDisplayLease = null
                    deviceController.updateDisplayLease(null)
                    guiControl?.release()
                    textResult(JSONObject().put("ok", true).put("tool", "release_gui").toString())
                }
                "tap" -> afterAction { deviceInteractionTools.tap(args) }
                "tap_area" -> afterAction { deviceInteractionTools.tapArea(args) }
                "tap_element" -> afterAction { deviceInteractionTools.tapElement(args) }
                "long_press" -> afterAction { deviceInteractionTools.longPress(args) }
                "long_press_element" -> afterAction { deviceInteractionTools.longPressElement(args) }
                "swipe" -> afterAction { deviceInteractionTools.swipe(args) }
                "scroll" -> afterAction { deviceInteractionTools.scroll(args) }
                "scroll_element" -> afterAction { deviceInteractionTools.scrollElement(args) }
                "type_text" -> afterAction { deviceInteractionTools.typeText(args) }
                // 旧会话或旧入口仍可能请求这些工具名；保留执行路径，但不再出现在模型目录里。
                "input_text" -> afterAction { deviceInteractionTools.inputText(args) }
                "replace_text" -> afterAction { deviceInteractionTools.replaceText(args) }
                "clear_text" -> afterAction { deviceInteractionTools.clearText(args) }
                "set_clipboard" -> textResult(deviceInteractionTools.setClipboard(args))
                "get_clipboard" -> textResult(deviceInteractionTools.getClipboard())
                "paste_text" -> afterAction { deviceInteractionTools.pasteText(args) }
                "press_key" -> afterAction { deviceInteractionTools.pressKey(args) }
                "wait" -> textResult(deviceInteractionTools.wait(args))
                "wait_for_text" -> textResult(deviceInteractionTools.waitForText(args))
                "wait_for_package" -> textResult(deviceInteractionTools.waitForPackage(args))
                "open_system_panel" -> {
                    publishedObservation.set(PublishedObservation())
                    activeDisplayId = Display.DEFAULT_DISPLAY
                    activeDisplayLease = null
                    deviceController.updateDisplayLease(null)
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
                "request_user_input" -> AgentModelClient.ToolResult(io.github.mangi.nexo.agent.runtime.RunUserInput.executeSuspend(context, args).toString(), sensitive = true)
                "goal_manage" -> textResult(workflowTool("goal_manage", args))
                "plan_manage" -> textResult(workflowTool("plan_manage", args))
                "notepad_manage" -> textResult(workflowTool("notepad_manage", args))
                "voice_synthesize" -> textResult(io.github.mangi.nexo.data.repository.RunArtifactCapture.fileResult(
                    context, toolCall, VoiceSynthesisTool.execute(context, args).toString(), artifactSubjectType, artifactSubjectId))
                "learning_feedback" -> textResult(learningFeedback(args))
                "schedule_create" -> {
                    val create = scheduleTools.prepareCreate(args)
                    textResult(create())
                }
                "automation_manage" -> textResult(io.github.mangi.nexo.fork.tasks.AgentAutomationTools.execute(context, args, automationWritesAllowed()))
                in io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.NAMES ->
                    textResult(executeScheduledSelfTool(toolCall.name, args))
                "nexo_control" -> textResult(io.github.mangi.nexo.agent.control.NexoAppControlTool.execute(context, args))
                "plugin" -> io.github.mangi.nexo.agent.plugin2.Plugin2AgentTool.executeResult(context, args, preparedGitHubPlugins)
                "connector_call" -> textResult(io.github.mangi.nexo.agent.connector.ConnectorTool.execute(context, args).toString())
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

    private suspend fun preflightPermissionError(name: String, args: JSONObject): AgentModelClient.ToolResult? {
        return permissionGate.preflight(name, args)
    }

    private fun executeForegroundIntent(toolName: String, action: () -> JSONObject): JSONObject {
        fun execute(): JSONObject {
            if (closed.get()) throw AgentRunCancelledException()
            permissionGate.deviceError(toolName)?.let { return JSONObject(it.content) }
            return when (val decision = beforeToolExecution(toolName)) {
                ToolExecutionDecision.Allow -> {
                    publishedObservation.set(PublishedObservation())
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

    private fun learningFeedback(args: JSONObject): String {
        val runId = args.optString("run_id").trim()
        val outcome = args.optString("outcome").trim().lowercase(Locale.ROOT)
        require(runId.isNotBlank()) { "run_id 不能为空" }
        require(outcome in setOf("success", "failure", "correction")) { "outcome 无效" }
        val tags = args.optJSONArray("tags")?.let { array ->
            (0 until array.length()).mapNotNull { index -> array.optString(index).trim().takeIf(String::isNotBlank) }
        }.orEmpty()
        AgentLearningFeedbackStore(context).append(
            AgentLearningFeedback(
                runId = runId,
                outcome = outcome,
                rating = args.optInt("rating").takeIf { it > 0 },
                correction = args.optString("correction").trim(),
                tags = tags,
            ),
        )
        return JSONObject().put("ok", true).put("run_id", runId).put("stored", true).toString()
    }

    private fun terminalTool(block: () -> String): String {
        if (!terminalToolsEnabled()) {
            return errorResult("TERMINAL_TOOLS_DISABLED", "请先启用终端/文件工具")
        }
        return block()
    }

    private fun fileVisionTool(block: () -> AgentModelClient.ToolResult): AgentModelClient.ToolResult {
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
    private fun currentActiveDisplayId(): Int {
        val id = activeDisplayId
        if (!CanvasRoutingPolicy.isVirtualDisplay(id)) return Display.DEFAULT_DISPLAY
        val lease = reacquireActiveDisplayLease()
        // Recovery may hand the replacement session a new numeric displayId, so trust the lease.
        if (virtualDisplayEnabled() && lease != null &&
            lease.ownerRunId == browserRunId && VirtualDisplayController.validate(lease)
        ) {
            activeDisplayId = lease.displayId
            return lease.displayId
        }
        publishedObservation.set(PublishedObservation())
        activeDisplayLease = null
        deviceController.updateDisplayLease(null)
        throw DisplayRoutingException()
    }

    /** Snapshot the exact lease for one gesture; the service revalidates it when dispatching. */
    private fun displayLeaseForAction(displayId: Int): VirtualDisplayLease? =
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) null else activeDisplayLease?.takeIf {
            it.ownerRunId == browserRunId && it.displayId == displayId
        }

    /**
     * Lease for a display this Run already drives. A health recovery recreates the session under the
     * same owner, so reacquire only while this Run still owns the display; an owner transfer stays
     * rejected. Callers must keep using the lease they already handed to a queued action.
     */
    private fun currentDisplaySnapshot(): io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot =
        activeDisplayLease?.let(VirtualDisplayController::snapshotFor)
            ?: VirtualDisplayController.snapshotForRun(browserRunId)
            ?: io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot.Inactive

    private fun selectRequestedSession(args: JSONObject): String? {
        val sessionId = args.optString("session_id").trim()
        if (sessionId.isBlank()) return null
        if (args.optBoolean("new_session")) return errorResult("INVALID_ARGUMENT", "new_session 与 session_id 不能同时使用")
        val lease = VirtualDisplayController.chooseSession(browserRunId, sessionId)
            ?: return errorResult("DISPLAY_LEASE_EXPIRED", "该虚拟屏不存在、已恢复替换或不属于当前运行，请使用当前运行返回的 session_id")
        if (activeDisplayLease != lease) publishedObservation.set(PublishedObservation())
        activeDisplayLease = lease
        activeDisplayId = lease.displayId
        deviceController.updateDisplayLease(lease)
        return null
    }

    private fun addDisplaySessions(result: JSONObject): JSONObject = result.apply {
        activeDisplayLease?.takeIf(VirtualDisplayController::validate)?.let { put("session_id", it.sessionId) }
        put("display_sessions", org.json.JSONArray().apply {
            VirtualDisplayController.snapshotsForRun(browserRunId).forEach { snapshot ->
                put(JSONObject().put("session_id", snapshot.sessionId).put("display_id", snapshot.displayId)
                    .put("app_name", snapshot.appName).put("package_name", snapshot.packageName)
                    .put("lifecycle", snapshot.lifecycle.name.lowercase()))
            }
        })
    }

    private fun reacquireActiveDisplayLease(): VirtualDisplayLease? {
        if (!virtualDisplayEnabled()) return activeDisplayLease
        val vd = currentDisplaySnapshot()
        if (!vd.active) return activeDisplayLease
        val lease = activeDisplayLease
        if (lease != null && VirtualDisplayController.validate(lease)) {
            val selected = VirtualDisplayController.currentLease(browserRunId)
            if (selected != null && selected != lease) {
                publishedObservation.set(PublishedObservation())
                activeDisplayLease = selected
                activeDisplayId = selected.displayId
                deviceController.updateDisplayLease(selected)
                return selected
            }
            return lease
        }
        // Renew only a lease this Run already held for a session that was replaced; never claim a
        // display this Run never used, and never follow an owner transfer.
        if (lease == null || lease.ownerRunId != browserRunId) return lease
        if (vd.ownerRunId.isBlank() || vd.ownerRunId != browserRunId) return lease
        val renewed = VirtualDisplayController.claimLease(browserRunId) ?: return lease
        activeDisplayLease = renewed
        activeDisplayId = renewed.displayId
        deviceController.updateDisplayLease(renewed)
        return renewed
    }

    /** The launch may have created a fresh session, so take the lease this Run just established. */
    private fun resolveLeaseAfterLaunch(previous: VirtualDisplayLease?): VirtualDisplayLease? {
        val current = VirtualDisplayController.currentLease(browserRunId)
        if (current != null) return current.takeIf { it.ownerRunId == browserRunId }
        return previous?.takeIf(VirtualDisplayController::validate)
    }

    /** A failed attempt by a non-owner cannot replace the active Run's observation state. */
    private fun preservePublishedObservationUntilOwnerRejects() {
        val vd = currentDisplaySnapshot()
        if (vd.active && CanvasRoutingPolicy.isVirtualDisplay(activeDisplayId) &&
            vd.ownerRunId.isNotBlank() && vd.ownerRunId != browserRunId
        ) return
        publishedObservation.set(PublishedObservation())
    }

    /** Reject before a protected tool reads or acts on another Run's display. */
    private fun requireAccessibleDisplayIfActive(expectedDisplayId: Int? = null) {
        val vd = currentDisplaySnapshot()
        if (!vd.active || expectedDisplayId != null && vd.displayId != expectedDisplayId) return
        val lease = reacquireActiveDisplayLease()
        if (lease == null || lease.ownerRunId != browserRunId || !VirtualDisplayController.validate(lease)) {
            publishedObservation.set(PublishedObservation())
            throw DisplayOwnedByAnotherRunException()
        }
    }

    private fun observeScreen(args: JSONObject, generation: Long?): AgentModelClient.ToolResult {
        selectRequestedSession(args)?.let { return textResult(it) }
        preservePublishedObservationUntilOwnerRejects()
        val startedAt = SystemClock.elapsedRealtime()
        val disconnectCount = accessibilityDisconnectCount()
        val options = AgentScreenObservationContract.resolve(args)
        val displayId = currentActiveDisplayId()
        val displayBefore = if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            val snapshot = VirtualDisplayController.refreshLaunchObservation(activeDisplayLease)
                ?: throw DisplayRoutingException()
            if (snapshot.userControlling) return textResult(errorResult(
                "DISPLAY_USER_CONTROLLING", "用户正在操作虚拟屏，归还后请先重新观察。",
            ))
            if (snapshot.readiness !in setOf(VirtualDisplayReadiness.READY, VirtualDisplayReadiness.VIEW_ONLY)) {
                return textResult(JSONObject(errorResult(snapshot.failureReason ?: "DISPLAY_NOT_READY",
                    "虚拟屏尚未准备好；请依据 readiness 和故障码等待或处理，再重新观察，不要盲目重启。"))
                    .let { AgentVirtualDisplayResultContract.addReadiness(it, snapshot) }.toString())
            }
            snapshot
        } else null
        val observation = screenObservationProvider?.invoke(options)
            ?: deviceController.observe(
                includeScreenshot = options.includeScreenshot,
                includeUiTree = options.includeUiTree,
                maxNodes = options.maxNodes,
                displayId = displayId,
            )
        if (disconnectCount != accessibilityDisconnectCount()) {
            return textResult(errorResult("ACCESSIBILITY_OBSERVATION_INTERRUPTED", "观察期间无障碍连接发生变化，请重新观察。"))
        }
        if (displayBefore != null) {
            val current = currentDisplaySnapshot()
            if (current.lease != displayBefore.lease || current.userControlling ||
                current.manualInputGeneration != displayBefore.manualInputGeneration ||
                current.width != displayBefore.width || current.height != displayBefore.height) {
                publishedObservation.set(PublishedObservation())
                return textResult(errorResult("DISPLAY_OBSERVATION_INTERRUPTED", "观察期间虚拟屏发生变化，请重新观察。"))
            }
        }
        publishedObservation.set(
            PublishedObservation(
                disconnectCount = disconnectCount,
                elements = observation.elementObservation,
                coordinateSpace = observation.coordinateSpace,
                generation = generation.takeIf { JSONObject(observation.content).optBoolean("ok") },
                screenshot = observation.image.takeIf {
                    (options.includeScreenshot || observation.image != null) &&
                        JSONObject(observation.content).optBoolean("ok")
                },
                observedAtElapsedRealtime = SystemClock.elapsedRealtime(),
                displayLease = displayBefore?.lease,
                manualInputGeneration = displayBefore?.manualInputGeneration ?: -1,
                displayWidth = displayBefore?.width,
                displayHeight = displayBefore?.height,
            ),
        )
        observation.elementObservation?.let { observationPlanner.record(observationSignature(it), changed = true) }
        logger.debug {
            "Agent local tool action=observe_screen outcome=completed " +
                "display=$displayId observation=${observation.elementObservation?.id} " +
                "nodes=${observation.elementObservation?.nodes?.size ?: 0} " +
                "image=${observation.image?.bytes ?: 0} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt} " +
                "coordinate=${observation.coordinateSpace?.summary()}"
        }
        return AgentModelClient.ToolResult(
            content = addDisplaySessions(JSONObject(observation.content)).toString(),
            images = listOfNotNull(observation.image)
        )
    }

    private fun afterAction(action: () -> String): AgentModelClient.ToolResult {
        val lease = activeDisplayLease.takeIf { screenObservationProvider == null }
        val previousRevision = lease?.let(deviceController::displayChangeRevision)
        val started = SystemClock.elapsedRealtime()
        val raw = action()
        if (lease != null) {
            logger.debug { "Agent device action=virtual_input display=${lease.displayId} elapsed_ms=${SystemClock.elapsedRealtime() - started}" }
        }
        return afterAction(raw, previousRevision.takeIf { lease == activeDisplayLease })
    }

    /**
     * 成功的 GUI 动作附带一次轻量观察：只读 UI 树、不截图，节点数减半。
     * 模型据此确认动作生效并直接用新的 observation_id 继续操作，不必再单独 observe_screen；
     * 失败或结果未知的动作不附带，保持"先重新观察"的既有约束。
     */
    @JvmOverloads
    private fun afterAction(raw: String, previousRevision: Long? = null): AgentModelClient.ToolResult {
        if (closed.get()) throw AgentRunCancelledException()
        val result = runCatching { JSONObject(raw) }.getOrNull()
        if (result == null) return textResult(raw)
        if (!result.optBoolean("ok")) {
            if (result.optString("code") == "ACTION_OUTCOME_UNKNOWN") {
                publishedObservation.set(PublishedObservation())
            }
            if (result.optString("tool") == "tap_element" && result.optString("code") == "STALE_CONTENT") {
                result.put("source_display_id", activeDisplayId)
                return textResult(result.toString())
            }
            return textResult(raw)
        }
        val before = publishedObservation.get().elements
        val disconnectCount = accessibilityDisconnectCount()
        val actionLease = activeDisplayLease
        val displayId = activeDisplayId
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId) &&
            (actionLease == null || !VirtualDisplayController.validate(actionLease) ||
                VirtualDisplayController.currentLease(browserRunId) != actionLease)) {
            publishedObservation.set(PublishedObservation())
            result.put("after_observation_error", "DISPLAY_SESSION_CHANGED")
            actionLease?.let { result.put("source_session_id", it.sessionId).put("source_display_id", it.displayId) }
            return textResult(result.toString())
        }
        val displayBefore = actionLease?.let { currentDisplaySnapshot() }
        if (displayBefore?.userControlling == true) {
            publishedObservation.set(PublishedObservation())
            result.put("after_observation_error", "DISPLAY_USER_CONTROLLING")
            return textResult(result.toString())
        }
        val after = runCatching {
            screenObservationProvider?.invoke(AFTER_ACTION_OPTIONS) ?: if (actionLease != null) {
                deviceController.observeVirtualDisplayAfterAction(actionLease, previousRevision, AFTER_ACTION_OPTIONS.maxNodes)
            } else {
                deviceController.observe(includeScreenshot = false, includeUiTree = true,
                    maxNodes = AFTER_ACTION_OPTIONS.maxNodes, displayId = displayId)
            }
        }.getOrElse { throwable ->
            logger.debug { "Agent local tool after-action observation failed: type=${throwable.javaClass.simpleName}" }
            publishedObservation.set(PublishedObservation())
            result.put("after_observation_error", "SCREEN_OBSERVATION_UNAVAILABLE")
            return textResult(result.toString())
        }
        if (disconnectCount != accessibilityDisconnectCount()) {
            publishedObservation.set(PublishedObservation())
            result.put("after_observation_error", "ACCESSIBILITY_OBSERVATION_INTERRUPTED")
            return textResult(result.toString()) // 动作已成功，不因后续观察失败诱发模型重放。
        }
        if (actionLease != null && (!VirtualDisplayController.validate(actionLease) ||
                VirtualDisplayController.currentLease(browserRunId) != actionLease)) {
            publishedObservation.set(PublishedObservation())
            result.put("after_observation_error", "DISPLAY_SESSION_CHANGED")
            return textResult(result.toString())
        }
        if (displayBefore != null) {
            val current = currentDisplaySnapshot()
            if (current.userControlling || current.manualInputGeneration != displayBefore.manualInputGeneration ||
                current.width != displayBefore.width || current.height != displayBefore.height) {
                publishedObservation.set(PublishedObservation())
                result.put("after_observation_error", "DISPLAY_OBSERVATION_INTERRUPTED")
                return textResult(result.toString())
            }
        }
        val elements = after.elementObservation ?: run {
            if (actionLease == null) return textResult(raw)
            publishedObservation.set(PublishedObservation())
            result.put("after_observation_error", "UI_TREE_UNAVAILABLE")
            return textResult(result.toString())
        }
        // 新快照取代动作前的快照：旧 index 在界面变化后本就不可靠，继续保留只会让模型误用。
        publishedObservation.set(publishedObservation.get().copy(
            elements = elements,
            displayLease = actionLease.takeIf { CanvasRoutingPolicy.isVirtualDisplay(displayId) },
            screenshot = null,
            observedAtElapsedRealtime = 0L,
        ))
        val previousSignature = before?.let(::observationSignature)
        val nextSignature = observationSignature(elements)
        observationPlanner.record(nextSignature, changed = previousSignature != nextSignature)
        val summary = AgentAfterActionSummary.build(before, elements, after.screenSize)
        if (before != null && previousSignature != nextSignature && actionLease != null) {
            deviceController.recordVerifiedInput(actionLease)
        }
        result.put("after", summary.put("display_id", displayId))
        if (observationPlanner.shouldBreakLoop()) {
            result.put("observation_loop", true)
                .put("observation_loop_note", "连续动作没有产生可见变化；请停止重复动作，换目标或请求用户确认")
        }
        return textResult(result.toString())
    }

    private fun observationSignature(observation: RootShellDeviceController.ElementObservation): String =
        observation.nodes.joinToString("\u001f") { node ->
            listOf(node.className, node.viewId, node.text, node.desc, node.bounds.toShortString()).joinToString("|")
        }

    private fun searchApps(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isBlank()) {
            return errorResult("INVALID_ARGUMENT", "query 不能为空")
        }
        val includeSystem = args.optBoolean("include_system", false)
        val limit = args.optInt("limit", 10).coerceIn(1, 20)
        val apps = findAppsByName(query, includeSystem).take(limit)
        return JSONObject()
            .put("ok", true)
            .put("tool", "search_apps")
            .put("query", query)
            .put("apps", apps.toJsonArray())
            .toString()
    }

    private fun planDisplayLaunch(requested: CanvasRoutingPolicy.RequestedDisplay, targetPackage: String?, virtualSessionRequested: Boolean): CanvasRoutingPolicy.LaunchPlan {
        return CanvasRoutingPolicy.planLaunch(
            enabled = virtualDisplayEnabled(),
            backendAvailable = VirtualDisplayController.isBackendAvailable(rootAvailable(), lsposedAvailable()),
            requested = requested,
            keepVirtual = virtualSessionRequested || CanvasRoutingPolicy.isVirtualDisplay(activeDisplayId),
            targetPackage = targetPackage,
            foregroundPackage = io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge.client(context)?.currentPackageName(Display.DEFAULT_DISPLAY),
            ownPackage = requireContext().packageName,
        )
    }

    private fun virtualLaunchError(code: String, snapshot: VirtualDisplaySnapshot? = null): String {
        val marker = "Virtual display tool failed: code=$code state=${snapshot?.readiness?.name ?: "NO_SESSION"}"
        logger.warn(marker)
        return AgentVirtualDisplayResultContract.failure(code, snapshot)
    }

    private fun finishVirtualLaunch(result: VirtualDisplayLaunchResult, previous: VirtualDisplayLease?): VirtualDisplaySnapshot? {
        val id = result.acceptedDisplayId?.takeIf(CanvasRoutingPolicy::isVirtualDisplay) ?: return null
        // Pin the actual destination even if the display is lost between accepting launch and observing.
        activeDisplayId = id
        activeDisplayLease = resolveLeaseAfterLaunch(previous)?.takeIf { it.displayId == id }
        deviceController.updateDisplayLease(activeDisplayLease)
        return result.snapshot
    }

    private fun launchApp(args: JSONObject): String {
        return launchAppHandler.execute(args)
    }

    private fun presentToUser(args: JSONObject): String {
        return presentToUserHandler.execute(args)
    }

    private fun openUri(args: JSONObject): String {
        return openUriHandler.execute(args)
    }

    private fun findAppByPackage(packageName: String): LauncherAppInfo? =
        LauncherAppCatalog.findByPackage(requireContext(), packageName)

    private fun findAppsByName(query: String, includeSystem: Boolean): List<LauncherAppInfo> =
        LauncherAppCatalog.search(requireContext(), query, includeSystem)

    private fun requireContext(): Context =
        AgentAppContext.resolve()
            ?: error("无法获取 Android 进程 Context")

    private fun List<LauncherAppInfo>.toJsonArray(): JSONArray =
        JSONArray().also { array ->
            forEach { app ->
                array.put(
                    JSONObject()
                        .put("app_name", app.appName)
                        .put("package_name", app.packageName)
                        .put("is_system_app", app.isSystemApp)
                )
            }
        }

    private fun String.isOkJson(): Boolean =
        runCatching { JSONObject(this).optBoolean("ok", false) }.getOrDefault(false)

    private fun JSONObject.optNullableInt(name: String): Int? =
        if (has(name) && !isNull(name)) optInt(name) else null

    private fun requireElementObservation(
        args: JSONObject,
    ): RootShellDeviceController.ElementObservation? {
        val current = publishedObservation.get().elements ?: return null
        val requestedId = args.optString("observation_id").trim()
        return current.takeIf {
            ObservationReferencePolicy.validate(current.id, requestedId) ==
                ObservationReferencePolicy.Status.MATCH
        }
    }

    private fun observationError(args: JSONObject): String {
        val current = publishedObservation.get().elements
        val requestedId = args.optString("observation_id").trim()
        return when (ObservationReferencePolicy.validate(current?.id, requestedId)) {
            ObservationReferencePolicy.Status.NO_OBSERVATION ->
                errorResult("NO_OBSERVATION", "请先调用 observe_screen 获取 UI 节点")
            ObservationReferencePolicy.Status.ID_REQUIRED -> errorResult(
                "OBSERVATION_ID_REQUIRED",
                "节点动作必须携带同一次 observe_screen 返回的 observation_id",
            )
            ObservationReferencePolicy.Status.STALE -> errorResult(
                "STALE_OBSERVATION",
                "observation_id=$requestedId 已过期；当前为 ${current?.id}，请重新观察屏幕",
            )
            ObservationReferencePolicy.Status.MATCH -> errorResult(
                "OBSERVATION_ERROR",
                "观察快照状态异常，请重新观察屏幕",
            )
        }
    }

    private fun errorResult(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()

    private fun textResult(content: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(content)

    private data class PublishedObservation(
        val elements: RootShellDeviceController.ElementObservation? = null,
        val coordinateSpace: RootShellDeviceController.CoordinateSpace? = null,
        val generation: Long? = null,
        val screenshot: AgentModelClient.ModelImage? = null,
        val observedAtElapsedRealtime: Long = 0L,
        val disconnectCount: Int = -1,
        val displayLease: VirtualDisplayLease? = null,
        val manualInputGeneration: Long = -1,
        val displayWidth: Int? = null,
        val displayHeight: Int? = null,
    )

    /** 手势经过状态胶囊时让它暂时穿透并淡出；在虚拟屏内操作时不干扰物理屏胶囊。 */
    private companion object {
    }
}

private val AFTER_ACTION_OPTIONS = AgentScreenObservationContract.Options(
    includeScreenshot = false,
    includeUiTree = true,
    maxNodes = 30,
)

/** 归一化坐标上界：0–999，与主流 GUI 模型的输出习惯一致。 */
