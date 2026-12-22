package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.skill.SkillRunEvidence
import io.github.mangi.nexo.agent.capability.inspectToolTarget
import io.github.mangi.nexo.agent.mcp.mcpRuntime
import io.github.mangi.nexo.agent.device.deviceRuntime
import io.github.mangi.nexo.agent.device.toolCapabilities
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import io.github.mangi.nexo.agent.accessibility.AccessibilityRunGate
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityKeeper
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.capability.appCapabilityDirectory
import io.github.mangi.nexo.agent.capability.NexoCapabilityPolicyAdapter
import io.github.mangi.nexo.agent.capability.NexoExecutionGate
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.capability.NexoRunHosts
import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.mcp.RoutingToolExecutor
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.memory.MemorySearchTool
import io.github.mangi.nexo.agent.memory.TaskMemoryContextLoader
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentConversationToolCatalog
import io.github.mangi.nexo.agent.model.FreeHandTools
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentRunBudgetGuard
import io.github.mangi.nexo.agent.model.AgentRunExtensions
import io.github.mangi.nexo.agent.model.beforeChildToolCall
import io.github.mangi.nexo.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.mangi.nexo.agent.plugin2.Plugin2ToolCatalog
import io.github.mangi.nexo.agent.roleplay.CharacterMemoryTools
import io.github.mangi.nexo.agent.skill.SkillCoordination
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.nexo.agent.subagent.SubagentExecutor
import io.github.mangi.nexo.agent.tool.AgentLocalTools
import io.github.mangi.nexo.agent.tool.AgentToolRequirements
import io.github.mangi.nexo.agent.tool.PhoneMacroEngine
import io.github.mangi.nexo.agent.tool.ConversationHistoryTool
import io.github.mangi.nexo.agent.tool.ToolExecutionDecision
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.learning.AgentLearningTools
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext

/**
 * Coroutine-native tool authorization, routing, subagent, plugin2 and MCP continuation bridge
 * extracted from [AgentRuntimeRunExecutor], zero `runBlocking`.
 */
internal class RunToolRouter(
    private val appContext: Context,
    private val request: AgentRuntimeWire.RunRequest,
    private val session: AgentRuntimeSession,
    private val runController: AgentRunController,
    private val env: PreparedRunEnvironment,
    private val runBudgetGuard: AgentRunBudgetGuard,
    private val grantExpiresAt: () -> Long,
    private val currentPermissions: () -> AgentRuntimePolicy.Permissions,
    private val entrySurfaceGuard: EntrySurfaceGuard?,
    private val guiRun: GuiControlCoordinator.RunControl,
    private val browserKey: String,
    private val skillEvidence: SkillRunEvidence,
    private val onEvent: (AgentEvent) -> Unit,
    retainDuringSetup: (AutoCloseable) -> Unit,
) {
    private class MacroReplayContext : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<MacroReplayContext>
    }

    private val phoneMacros = PhoneMacroEngine(appContext, env.conversationId.orEmpty())
    private val selectedSkillPolicy = SkillCoordination.executionPolicy(
        env.skillContext,
        request.preloadedWorkflowSkill?.id?.takeIf { request.handoff?.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE },
    )
    private val scheduledSelfContext = scheduledTaskRunContextFromHandoff(request.handoff)
    private fun selfScopedTool(name: String, controller: AgentRunController?): Boolean =
        controller === runController && scheduledSelfContext != null &&
            name in io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.NAMES

    val access = RunToolAccess(
        request, runController, env.approvalPolicy, env.learningIsolation, selectedSkillPolicy,
        env.simpleChatMode, currentPermissions, grantExpiresAt,
        loadBoundary = AgentBoundaryStore::load,
        effectiveMode = AgentPermissionPolicy::effectiveMode,
        visibleToRun = ::visibleToRun,
        activeController = RuntimeInvocationScope::controller,
        adjustPolicy = { policy, controller ->
            if (controller === runController) scheduledTaskSelfToolPolicy(policy, scheduledSelfContext) else policy
        },
    )
    private val executionAudit = AgentToolExecutionAudit(
        env.approvalStore,
        RuntimeInvocationScope::withDeviceExecutionTrace,
        RuntimeInvocationScope::withDeviceExecutionTraceSuspend,
    )
    val plugin2Runtime: Plugin2RuntimeManager = Plugin2RuntimeManager.get(appContext)

    init {
        retainDuringSetup(VirtualDisplayController.registerRunGuiControl(
            runId = request.runId,
            pause = {
                if (runController.isCancelled) false
                else {
                    runController.pause()
                    true
                }
            },
            resume = { runController.resume() },
        ))
    }

    private fun privilegedFallbackAvailable(toolName: String): Boolean {
        if (!AgentToolRequirements.supportsPrivilegedFallback(toolName)) return false
        val serverHealth = NexoPrivilegedServerClient.default().currentHealth()
        val tier1Available = RootAccess.isGranted ||
            (serverHealth.isConnected && serverHealth.tier == PrivilegedTier.TIER_1_ROOT)
        if (tier1Available) return true
        val tier2Available = deviceRuntime.canAttemptWirelessAdb(appContext) ||
            (serverHealth.isConnected && serverHealth.tier == PrivilegedTier.TIER_2_WIRELESS_ADB)
        if (!tier2Available) return false
        return toolName == "open_system_panel" ||
            VirtualDisplayController.snapshotForRun(request.runId)?.ownerRunId != request.runId
    }

    private val accessibilityGate = AccessibilityRunGate(
        controller = runController,
        gui = guiRun,
        serviceAvailable = { AgentAccessibilityBridge.isAvailable(appContext) },
        observeAvailability = { notify ->
            val resolver = appContext.contentResolver
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = notify()
            }
            try {
                resolver.registerContentObserver(AgentAccessibilityBridge.stateUri(appContext), false, observer)
                AutoCloseable { resolver.unregisterContentObserver(observer) }
            } catch (_: RuntimeException) {
                AutoCloseable {}
            }
        },
        requestRecovery = { AgentAccessibilityKeeper.ensureEnabledForGuiOperation(appContext) },
        onEvent = onEvent,
        requiresAccessibility = AgentToolRequirements::requiresAccessibility,
        requiresFreshObservation = AgentToolRequirements::requiresFreshObservation,
        privilegedFallbackAvailable = ::privilegedFallbackAvailable,
    )

    private val projectGit = env.projectWorkspace?.let { workspace ->
        runProjectGit(appContext, workspace) { request.config.terminalTools && currentPermissions().terminalTools }
    }

    private suspend fun withProjectSnapshot(
        call: AgentToolProtocol.ToolCall,
        dispatch: suspend () -> AgentToolProtocol.ToolResult,
    ): AgentToolProtocol.ToolResult {
        val git = projectGit ?: return dispatch()
        val edits = call.name in io.github.mangi.nexo.agent.model.AgentFileToolNames.writeNames ||
            call.name in setOf("terminal", "terminal_job", "terminal_daemon") &&
            JSONObject(call.argumentsJson).optString("action", "exec") in setOf("exec", "start", "open", "write")
        val conversation = env.conversationId
        if (conversation != null && call.name in setOf("edit_file", "write_file")) {
            val path = JSONObject(call.argumentsJson).optString("path")
            val execution = NexoExecutionIds.tool(request.runId, call.round, call.id)
            return git.beforeEdit(conversation, execution, path, dispatch)
        }
        return if (edits) git.beforeEdit(dispatch) else dispatch()
    }
    val localExecutor = AgentLocalTools(
        context = appContext,
        logger = AndroidAgentLogger,
        browserRunId = request.runId,
        projectWorkspace = env.projectWorkspace,
        executionSelection = env.executionSelection,
        browserSession = appBrowserSessions.get(browserKey),
        guiControl = guiRun,
        automationWritesAllowed = { request.handoff?.source != "scheduled_task" },
        scheduledTaskToolScope = scheduledTaskToolScope(appContext, scheduledSelfContext, request.runId),
        browserToolsEnabled = { request.config.browserTools && currentPermissions().browserTools },
        terminalToolsEnabled = { request.config.terminalTools && currentPermissions().terminalTools },
        deviceDirectToolsEnabled = { request.config.deviceDirectTools && currentPermissions().deviceDirectTools },
        deviceSensitiveReadToolsEnabled = { request.config.deviceSensitiveReadTools && currentPermissions().deviceSensitiveReadTools },
        deviceSensitiveActionToolsEnabled = { request.config.deviceSensitiveActionTools && currentPermissions().deviceSensitiveActionTools },
        memoryToolsEnabled = { AgentMemoryRepository.isEnabled() },
        memoryWritable = env.trustedMemoryTurn,
        memoryScope = io.github.zhh_lgtm.nexo.memory.AgentMemoryScope.GLOBAL,
        allowGlobalMemoryScope = env.personalMemoryAllowed,
        projectMemoryScope = env.subjectMemory.project,
        memoryWriteSource = "${env.runMemoryScope.key}/run:${env.canonicalRun.runId.value}",
        memoryWriteEvidence = request.prompt.takeIf { env.trustedMemoryTurn }.orEmpty(),
        runMemoryScope = env.runMemoryScope,
        workflowScopeId = env.workflowScopeId,
        artifactSubjectType = when {
            env.meetingId != null -> "meeting"
            env.conversationId != null -> "conversation"
            env.taskId != null -> "task"
            else -> null
        },
        artifactSubjectId = env.meetingId ?: env.conversationId ?: env.taskId,
        attachedAndroidPaths = env.promptScope.explicitFilePaths.toSet(),
        screenshotExcludedPackages = { entrySurfaceGuard?.consumeScreenshotExcludedPackages().orEmpty() },
        beforeGuiAcquisition = accessibilityGate::prepare,
        beforeToolExecution = checkTool@{ toolName ->
            if ((RuntimeInvocationScope.controller ?: runController).instructionsPending) {
                return@checkTool ToolExecutionDecision.Reject("USER_UPDATED_TASK", "用户已补充要求，本次调用未执行。")
            }
            val requiresAccessibility = AgentToolRequirements.requiresAccessibility(toolName)
            if (!requiresAccessibility && !AgentOverlayVisibilityPolicy.requiresEntrySurfaceDismissal(toolName)) {
                ToolExecutionDecision.Allow
            } else {
                val accessibility = if (requiresAccessibility) AgentAccessibilityBridge.isAvailable(appContext) else null
                when {
                    accessibility == false && !privilegedFallbackAvailable(toolName) -> ToolExecutionDecision.Reject(
                        code = "ACCESSIBILITY_DISCONNECTED",
                        message = "无障碍在取得屏幕操作权后断开，本次未执行；请勿重复刚才的点击或输入，可重试前先重新截图确认界面。",
                    )
                    entrySurfaceGuard?.dismissOnce() == false -> ToolExecutionDecision.Reject(
                        code = "ENTRY_SURFACE_NOT_READY",
                        message = "入口窗口关闭未完成；本次工具未执行，请勿在当前任务中重复调用",
                    )
                    else -> ToolExecutionDecision.Allow
                }
            }
        },
        skillIndexService = env.skillIndexService,
        skillLoader = env.skillLoader,
        skillResourceReader = env.skillResourceReader,
        githubSkillSource = env.githubSkillSource,
        skillPackageInstaller = env.skillPackageInstaller,
        runAvailableSkillIds = env.skillContext.installedSkills.mapTo(mutableSetOf()) { it.id },
        pendingSkillConflict = env.pendingSkillConflict,
        virtualDisplayEnabled = { currentPermissions().virtualDisplay },
    ).also(retainDuringSetup)

    private val bindings = env.toolSnapshots.bindings(appContext)

    private val externalTools = JSONArray().also { tools ->
        bindings.forEach { binding ->
            for (i in 0 until binding.schemas.length()) tools.put(binding.schemas.getJSONObject(i))
        }
    }

    private fun captureExternalResult(call: AgentToolProtocol.ToolCall, result: AgentToolProtocol.ToolResult) =
        RunArtifactCapture.externalResult(
            appContext, call, result,
            when { env.meetingId != null -> "meeting"; env.conversationId != null -> "conversation"; env.taskId != null -> "task"; else -> null },
            env.meetingId ?: env.conversationId ?: env.taskId,
        )

    val runHosts = NexoRunHosts(
        appCapabilityDirectory(appContext),
        bindings,
        localHosts = listOf(localExecutor.linuxHost(appCapabilityDirectory(appContext))),
        captureResult = ::captureExternalResult,
        beforeDispatch = access::beforeDispatch,
    ).also { hosts -> runController.bindHostSnapshot { JSONArray(hosts.snapshot()) } }

    val routingExecutor = RoutingToolExecutor(local = localExecutor, providers = listOf(runHosts))

    private val historyTool = env.conversationId?.let { id ->
        ConversationHistoryTool.forRun(request.runId, runController) {
            val checkpoint = NexoDatabase.get(appContext).conversationDao().contextCheckpoint(id)
            val journal = AgentConversationCodec.decodeTranscript(checkpoint?.journalJson)
                .ifEmpty { AgentConversationCodec.decodeTranscript(checkpoint?.historyJson) }
            journal + session.transcript
        }
    }

    private fun subagentAllowed(): Boolean = request.config.subagentTools && currentPermissions().subagentTools

    private val plugin2Tools = if (!env.simpleChatMode && !runController.isOnDeviceOnly &&
        request.operation in setOf(AgentRuntimeWire.OP_CHAT, AgentRuntimeWire.OP_RESUME_INPUT) &&
        request.config.supportsTools
    ) plugin2Runtime.store.activeTools().associateBy { it.qualifiedName } else emptyMap()

    val runTools: JSONArray = if (env.simpleChatMode) JSONArray() else JSONArray().also { tools ->
        for (i in 0 until externalTools.length()) tools.put(externalTools.getJSONObject(i))
        if (subagentAllowed()) AgentSubagentToolCatalog.appendSchemas(tools, maxParallelAgents = env.subagentParallelism)
        if (historyTool != null) tools.put(AgentConversationToolCatalog.schema())
        if (request.operation in setOf(AgentRuntimeWire.OP_CHAT, AgentRuntimeWire.OP_RESUME_INPUT)) {
            tools.put(FreeHandTools.schema())
        }
        if (env.characterMemoryTools != null && env.memoryEnabled) CharacterMemoryTools.appendSchemas(tools)
        if (env.memoryToolAvailable("memory_search")) tools.put(MemorySearchTool.schema())
        plugin2Tools.values.forEach { entry ->
            tools.put(
                JSONObject().put("type", "function").put(
                    "function",
                    JSONObject()
                        .put("name", entry.qualifiedName)
                        .put("description", "[插件 ${entry.plugin.manifest.name.resolve()}] ${entry.tool.description.resolve()}")
                        .put("parameters", entry.schemaJson),
                ),
            )
        }
        appendScheduledTaskSelfToolSchemas(tools, scheduledSelfContext)
    }

    private val additionalToolSchemas: Map<String, JSONObject> = buildMap {
        for (index in 0 until runTools.length()) {
            val function = runTools.getJSONObject(index).getJSONObject("function")
            put(function.getString("name"), function.getJSONObject("parameters"))
        }
    }

    private fun visibleToRun(name: String): Boolean {
        if (env.simpleChatMode) return false
        if (name == FreeHandTools.COMPACT && !FreeHandTools.strong(env.currentModel.get())) return false
        val plugin = plugin2Tools[name]
        return env.memoryToolAvailable(name) && runHosts.isAvailable(name) &&
            (plugin == null || Plugin2ToolCatalog.isCurrent(plugin, plugin2Runtime.store))
    }

    private fun authorizeSchema(descriptor: io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor, capabilities: io.github.zhh_lgtm.nexo.toolpermissions.ToolCapabilityFacts) =
        NexoCapabilityPolicyAdapter.authorize(
            descriptor = descriptor,
            capabilities = capabilities,
            taskId = env.canonicalRun.runId.value,
            highRiskApproved = request.handoff?.source != "a2a",
            validUntil = grantExpiresAt(),
            resolvedHostId = runHosts.hostId(descriptor.id),
        )

    val lazyToolCatalog: NexoLazyToolCatalog? = if (!env.simpleChatMode && request.config.supportsTools) {
        NexoLazyToolCatalog(
            directory = runHosts,
            toolAllowed = { name -> access.currentRunToolPolicy().isAllowed(name) && visibleToRun(name) },
            groupEnabled = access::groupEnabled,
            stageAllowed = { name -> env.workflowPolicy?.visible(name, runHosts.describe(name)) != false },
            discoveryAllowed = { access.currentRunToolPolicy().allowsToolDiscovery(NexoToolDiscoveryCatalog.NAMES) },
            authorize = { descriptor -> authorizeSchema(descriptor, toolCapabilities.capture(appContext)) },
            modelAuthorization = ::authorizeSchema,
            builtinSchema = { io.github.mangi.nexo.agent.capability.NexoToolDescriptors.schemas[it] },
            additionalSchemas = runTools,
            registeredSchema = runHosts::modelSchema,
            validUntil = grantExpiresAt(),
            validUntilProvider = grantExpiresAt,
            initialToolIdsProvider = {
                RunToolSelection.computeInitialToolIds(
                    request = request,
                    mode = env.workflowPolicy?.mode ?: env.canonicalRun.mode,
                    hasWorkflowPolicy = env.workflowPolicy != null,
                    allowAutoEscalation = env.workflowPolicy?.allowAutoEscalation == true,
                    hasWorkflowScope = env.workflowScopeId != null,
                    hasMeeting = env.meetingId != null,
                    hasUiPayload = env.uiPayload != null,
                    hasRecoveredInput = env.recoveredInput != null,
                    hasRoleplay = env.roleplayContext != null,
                    hasProject = env.canonicalRun.projectId != null || env.subjectMemory.project != null,
                    hasInstalledSkills = env.skillContext.installedSkills.isNotEmpty(),
                    memoryEnabled = env.memoryEnabled,
                    hasMemoryScopes = env.memoryScopes.isNotEmpty(),
                    trustedMemoryTurn = env.trustedMemoryTurn,
                    subagentAllowed = subagentAllowed(),
                ) + skillEvidence.evidenceTools.take(6)
            },
        )
    } else null

    private val replay = RunToolReplay(
        mode = env.canonicalRun.mode,
        safeInputReplay = env.safeInputReplay,
        currentInput = env::recoveredInput,
        descriptorEffect = { name, arguments -> runHosts.descriptor(name, arguments)?.effectClass },
        classify = NexoToolEffectClassifier::classify,
        digest = A2AToolCallIdentity::canonicalArgumentsDigest,
    )
    private val authorization = RunToolAuthorization(
        access, replay, env.approvalSession, env::memoryToolAvailable,
        selfScopedTool = ::selfScopedTool,
        blockedSkill = { identifier ->
            env.skillCoordination.blockFor(identifier)?.let { blocked ->
                AgentToolProtocol.ToolResult(
                    JSONObject().put("ok", false).put("code", blocked.code).put("message", blocked.message).toString(),
                )
            }
        },
        hostAvailable = { name, args ->
            if (args == null) runHosts.isAvailable(name) else runHosts.isAvailable(name, args)
        },
        authorizeExecution = { call, arguments, controller ->
            if (selfScopedTool(call.name, controller) && System.currentTimeMillis() < grantExpiresAt()) {
                io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization.Allowed
            } else NexoExecutionGate.authorize(
                context = appContext, request = request, toolName = call.name, arguments = arguments,
                controller = controller, grantExpiresAt = grantExpiresAt(),
                inputSchema = runHosts.schema(call.name) ?: additionalToolSchemas[call.name],
                toolDescriptor = runHosts.descriptor(call.name, arguments), toolHostId = runHosts.hostId(call.name, arguments),
                workflowScopeId = env.workflowScopeId, toolCallId = call.id,
                inspectGui = { context, args -> inspectToolTarget(context, args, localExecutor::guiObservation) },
                resolveRecipient = { runHosts.recipientDigest(call.name) },
                onSensitiveEgressApproved = { runHosts.approveSensitiveEgress(controller, call.id, it) },
            )
        },
    )

    private val subagentExecutor = SubagentExecutor(
        conversationKey = browserKey,
        sessionPersistence = io.github.mangi.nexo.agent.subagent.SubagentSqlitePersistence.get(appContext),
        parentController = runController,
        promptScope = env.promptScope,
        configProvider = { profileName, explicitProviderId, explicitModelId, explicitReasoningEffort, estimatedInputTokens ->
            val resolved = RuntimeConfigRepository.subagentRuntimeConfig(
                primaryConfig = env.currentModel.get(), profileName = profileName,
                explicitProviderId = explicitProviderId, explicitModelId = explicitModelId,
                explicitReasoningEffort = explicitReasoningEffort,
                allowCandidateRouting = false, estimatedInputTokens = estimatedInputTokens,
            )
            resolved.copy(config = AgentRuntimePolicy.constrain(resolved.config, currentPermissions()))
        },
        capabilitiesProvider = { toolCapabilities.capture(appContext) },
        baseToolExecutor = AgentToolProtocol.ToolExecutor { call ->
            if (call.name == "project_git") {
                return@ToolExecutor AgentToolProtocol.ToolResult(
                    JSONObject().put("ok", false).put("code", "PROJECT_OWNER_REQUIRED").toString(),
                )
            }
            if (call.name == "phone_macro") {
                phoneMacros.invalidateRecording()
                return@ToolExecutor AgentToolProtocol.ToolResult(
                    JSONObject().put("ok", false).put("code", "SUBAGENT_MACRO_DISABLED").toString(),
                )
            }
            if (NexoToolEffectClassifier.classify(call.name) != io.github.zhh_lgtm.nexo.kernel.api.EffectClass.READ) {
                phoneMacros.invalidateRecording()
            }
            val owner = requireNotNull(RuntimeInvocationScope.controller)
            val childRunId = requireNotNull(owner.executionIdentity).runId.value
            executionAudit.executeSuspend(childRunId, owner, call) { onDispatch ->
                RunToolAdmission.execute(call, owner) {
                    when {
                        call.name == AgentConversationToolCatalog.READ_HISTORY && historyTool != null -> {
                            onDispatch(call, "conversation-history"); historyTool.execute(call)
                        }
                        call.name == "memory_search" && env.roleplayContext == null && env.memoryEnabled -> {
                            onDispatch(call, "memory"); env.memorySearch.execute(call)
                        }
                        else -> {
                            val arguments = runCatching { JSONObject(call.argumentsJson) }.getOrElse { JSONObject() }
                            onDispatch(call, runHosts.hostId(call.name, arguments).value)
                            withProjectSnapshot(call) { routingExecutor.execute(call) }
                        }
                    }
                }
            }
        },
        authorizeChildTool = { call, childController ->
            runBudgetGuard.beforeChildToolCall(runController)
            childController.workflowPolicy = env.workflowPolicy
            authorization.authorizeToolCall(call, childController)
        },
        recordRejectedChildTool = { call, childController ->
            val childRunId = requireNotNull(childController.executionIdentity).runId.value
            executionAudit.rejected(childRunId, childController, call)
        },
        childExecutionFactory = session::openChildExecution,
        skillContext = env.skillContext,
        memoryContext = env.memoryContext,
        memoryContextForTask = { query, window ->
            if (env.roleplayContext != null) AgentMemoryContext.DISABLED
            else TaskMemoryContextLoader.build(appContext, env.memoryScopes, query, window)
        },
        mcpTools = JSONArray().apply {
            for (i in 0 until externalTools.length()) put(externalTools.get(i))
            if (env.memoryToolAvailable("memory_search")) put(MemorySearchTool.schema())
        },
        executionContext = localExecutor.terminalExecutionContext,
        metricsScope = session.telemetry?.scope,
        inheritedToolPolicy = access.currentRunToolPolicy(),
        currentToolPolicy = { access.currentRunToolPolicy() },
        capabilityDirectory = runHosts,
        toolAvailable = access::modelToolAvailable,
        allowHighRiskTools = request.handoff?.source != "a2a",
        extensionsFactory = { _, _, _ -> AgentRunExtensions.NONE },
        registeredSchema = runHosts::modelSchema,
        parentPrefix = { env.currentModel.get().systemPrompt },
        fallbackConfigsProvider = { profileName, _ ->
            val parent = env.currentModel.get()
            val default = try {
                RuntimeConfigRepository.subagentRuntimeConfig(
                    primaryConfig = parent, profileName = profileName, allowCandidateRouting = false,
                ).config
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException ||
                    failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
                parent
            }
            listOf(AgentRuntimePolicy.constrain(default, currentPermissions()), parent)
        },
        onProgress = onEvent,
    )

    private suspend fun executeRoutedToolCall(
        call: AgentToolProtocol.ToolCall,
        onDispatch: (AgentToolProtocol.ToolCall, String) -> Unit,
    ): AgentToolProtocol.ToolResult {
        runController.throwIfCancelled()
        authorization.authorizeToolCall(call, runController)?.let {
            if (NexoToolEffectClassifier.classify(call.name) == io.github.zhh_lgtm.nexo.kernel.api.EffectClass.GUI_ACTION) {
                phoneMacros.invalidateRecording()
            }
            return it
        }
        if (call.name == "phone_macro") {
            access.beforeDispatch(call)?.let { return it }
            onDispatch(call, "native-android")
            return executePhoneMacro(call)
        }
        val recording = phoneMacros.isRecording() && coroutineContext[MacroReplayContext] == null
        val guiAction = NexoToolEffectClassifier.classify(call.name) == io.github.zhh_lgtm.nexo.kernel.api.EffectClass.GUI_ACTION
        val frame = if (recording && call.name == "tap_element") localExecutor.guiObservation().elements else null
        if (recording && call.name != "tap_element" &&
            NexoToolEffectClassifier.classify(call.name) != io.github.zhh_lgtm.nexo.kernel.api.EffectClass.READ) {
            phoneMacros.invalidateRecording()
        }
        return try {
            RunToolAdmission.execute(call, runController, onResourceBusy = {
                if (env.roleplayContext == null && env.memoryEnabled &&
                    io.github.mangi.nexo.fork.learning.LearningSettingsStore.automaticCaptureEnabled(appContext) &&
                    io.github.mangi.nexo.agent.capability.NexoToolDescriptors.describe(call.name) != null &&
                    call.name.matches(Regex("[a-z][a-z0-9_]{0,79}"))) {
                    try {
                        io.github.mangi.nexo.fork.learning.LearningRepository.get(appContext).recordFailure(
                            "TOOL_RESOURCE_BUSY", call.name, "automation:tool_failure",
                        )
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        android.util.Log.w("RunToolRouter", "Failure learning unavailable", failure)
                    }
                }
            }) { withProjectSnapshot(call) { dispatchAuthorized(call, onDispatch) } }.also { result ->
                if (recording && call.name == "tap_element") {
                    if (frame == null) phoneMacros.invalidateRecording() else {
                        val args = runCatching { JSONObject(call.argumentsJson) }.getOrNull()
                        val receipt = runCatching { JSONObject(result.content) }.getOrNull()
                        if (args == null || receipt == null) phoneMacros.invalidateRecording() else {
                            args.put("action", "tap_element")
                            phoneMacros.record(args, frame, receipt.optBoolean("ok", false) &&
                                !receipt.has("after_observation_error") && !receipt.has("intervention"))
                        }
                    }
                }
            }
        } catch (failure: Exception) {
            if (recording && guiAction) phoneMacros.invalidateRecording()
            throw failure
        }
    }

    suspend fun replayUserPhoneMacro(name: String): AgentToolProtocol.ToolResult {
        if (!request.config.supportsTools || env.simpleChatMode ||
            listOf("phone_macro", "observe_screen", "tap_element").any {
                !access.modelToolAvailable(it) || !access.currentRunToolPolicy().isAllowed(it)
            }) {
            return AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", "TOOL_NOT_OFFERED").toString())
        }
        runBudgetGuard.beforeToolCall()
        return runToolExecutor.execute(AgentToolProtocol.ToolCall(
            UUID.randomUUID().toString(), "phone_macro", JSONObject().put("action", "replay").put("name", name).toString(),
        ))
    }

    private suspend fun executePhoneMacro(call: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrNull()
        val result = when (args?.optString("action")) {
            "start" -> phoneMacros.start(args.optString("name"))
            "stop" -> phoneMacros.stop(args.optString("name"))
            "replay" -> {
                if (env.recoveredInput != null || request.resumeFromApproval || request.resumedFromRunId != null) {
                    return AgentToolProtocol.ToolResult(
                        JSONObject().put("ok", false).put("code", "REOBSERVE_AFTER_RESUME")
                            .put("message", "恢复后不能从头重放手机宏，请先确认已完成的步骤。").toString(),
                    )
                }
                val nested = RuntimeInvocationScope.nestedToolExecutor
                if (nested == null || coroutineContext[MacroReplayContext] != null) {
                    JSONObject().put("ok", false).put("code", "NESTED_EXECUTOR_UNAVAILABLE")
                        .put("fallback_to_model", false)
                } else withContext(MacroReplayContext()) {
                    var nestedSequence = 0
                    fun nextId(): String = UUID.nameUUIDFromBytes(
                        "phone_macro:${request.runId}:${call.id}:${nestedSequence++}".toByteArray(Charsets.UTF_8),
                    ).toString()
                    phoneMacros.replay(args.optString("name"), observe = {
                        val observation = nested.execute(AgentToolProtocol.ToolCall(
                            nextId(), "observe_screen", JSONObject().put("max_nodes", 120).toString(), call.round,
                        ))
                        val receipt = runCatching { JSONObject(observation.content) }.getOrNull()
                        val frame = localExecutor.guiObservation().elements
                        frame?.takeIf { receipt?.optBoolean("ok", false) == true &&
                            receipt.optString("observation_id") == it.id }
                    }, tap = { tapArgs ->
                        val receipt = nested.execute(AgentToolProtocol.ToolCall(
                            nextId(), "tap_element", tapArgs.toString(), call.round,
                        ))
                        runCatching { JSONObject(receipt.content) }.getOrElse { JSONObject().put("ok", false) }
                    })
                }
            }
            else -> JSONObject().put("ok", false).put("code", "INVALID_ACTION")
        }
        return AgentToolProtocol.ToolResult(result.toString())
    }

    private suspend fun dispatchAuthorized(
        call: AgentToolProtocol.ToolCall,
        onDispatch: (AgentToolProtocol.ToolCall, String) -> Unit,
    ): AgentToolProtocol.ToolResult {
        if (call.name == "project_git") {
            access.beforeDispatch(call)?.let { return it }
            val git = projectGit ?: return AgentToolProtocol.ToolResult(
                JSONObject().put("ok", false).put("code", "NO_PROJECT_WORKSPACE").toString(),
            )
            onDispatch(call, "project-git")
            val content = try {
                git.execute(JSONObject(call.argumentsJson))
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException || failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
                JSONObject().put("ok", false).put("code", "PROJECT_GIT_FAILED")
                    .put("type", failure.javaClass.simpleName).toString()
            }
            return AgentToolProtocol.ToolResult(content)
        }
        if (call.name in AgentSubagentToolCatalog.names) {
            return if (!subagentAllowed()) {
                AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", "SUBAGENT_DISABLED").put("message", "Subagent 权限已关闭").toString())
            } else if (call.name == AgentSubagentToolCatalog.PROFILE_TOOL_NAME) {
                onDispatch(call, "subagent"); subagentExecutor.executeProfileManagement(call)
            } else {
                onDispatch(call, "subagent"); subagentExecutor.execute(call.round, call)
            }
        }
        if (call.name == FreeHandTools.COMPACT) {
            onDispatch(call, "context")
            return FreeHandTools.request(env.currentModel.get())
        }
        if (call.name == AgentConversationToolCatalog.READ_HISTORY && historyTool != null) {
            onDispatch(call, "conversation-history"); return historyTool.execute(call)
        }
        if (call.name in CharacterMemoryTools.NAMES && env.characterMemoryTools != null) {
            onDispatch(call, "character-memory"); return env.characterMemoryTools.execute(call)
        }
        if (call.name in AgentLearningTools.NAMES) {
            return AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", "LEARNING_DISABLED")
                .put("message", "旧经验工具已停用，请使用记忆工具或 Skill").toString())
        }
        if (call.name == "memory_search" && env.roleplayContext == null && env.memoryEnabled) {
            onDispatch(call, "memory"); return env.memorySearch.execute(call)
        }
        val plugin2Entry = plugin2Tools[call.name]
        if (plugin2Entry != null) {
            return RuntimeInvocationScope.withControllerSuspend(runController) {
                plugin2Runtime.executeRunTool(
                    plugin2Entry = plugin2Entry,
                    call = call,
                    authorizeToolCall = { authorization.authorizeToolCall(it, runController) },
                    throwIfCancelled = runController::throwIfCancelled,
                    instructionsPending = runController::instructionsPending,
                    onDispatch = { onDispatch(it, runHosts.hostId(it.name)?.value ?: "plugin2") },
                )
            }
        }
        val routedArguments = runCatching { JSONObject(call.argumentsJson) }.getOrElse { JSONObject() }
        onDispatch(call, runHosts.hostId(call.name, routedArguments).value)
        return routingExecutor.execute(call).also { result ->
            if (call.name == "skills_read") {
                skillEvidence.readResult(result.content, env.skillContext) { id ->
                    SkillEvolution.runtimeRecipe(appContext, id)?.tools
                }
            }
        }
    }

    val runToolExecutor = RuntimeInvocationScope.auditedTools(
        env.canonicalRun.runId.value, runController, env.promptScope.explicitFilePaths, executionAudit, replay,
        beforeNestedCall = runBudgetGuard::beforeToolCall,
        dispatch = ::executeRoutedToolCall,
    )

    suspend fun resumeMcpContinuationIfNeeded(config: ModelConfig) =
        mcpRuntime.recovery.resumeIfNeeded(
            appContext = appContext,
            config = config,
            input = env.recoveredInput,
            mode = env.canonicalRun.mode,
            safeInputReplay = env.safeInputReplay,
            onContinued = { env.recoveredInput = it },
            captureResult = ::captureExternalResult,
            invocationContext = { RuntimeInvocationScope.coroutineContext(runController) },
            runController = runController,
            runBudgetGuard = runBudgetGuard,
            authorizeToolCall = authorization::authorizeToolCall,
            onEvent = onEvent,
        )
}
