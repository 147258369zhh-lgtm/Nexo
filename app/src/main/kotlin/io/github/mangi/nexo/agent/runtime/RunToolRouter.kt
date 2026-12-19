package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AccessibilityRunGate
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityKeeper
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.capability.NexoCapabilityDirectory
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
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentPromptBuilder
import io.github.mangi.nexo.agent.model.AgentRunBudgetGuard
import io.github.mangi.nexo.agent.model.AgentRunExtensions
import io.github.mangi.nexo.agent.model.beforeChildToolCall
import io.github.mangi.nexo.agent.model.deferredForSteering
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
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.tool.AgentToolRequirements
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
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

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
    private val onEvent: (AgentEvent) -> Unit,
) {
    val usedSkillIds = ConcurrentHashMap.newKeySet<String>()
    @Volatile var skillEvidenceTools: List<String> = emptyList()
        private set
    private val selectedSkillPolicy = SkillCoordination.executionPolicy(
        env.skillContext,
        request.preloadedWorkflowSkill?.id?.takeIf { request.handoff?.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE },
    )
    private val authorizedModes = ConcurrentHashMap<String, AgentPermissionMode>()
    private val executionAudit = AgentToolExecutionAudit(
        env.approvalStore,
        RuntimeInvocationScope::withDeviceExecutionTrace,
        RuntimeInvocationScope::withDeviceExecutionTraceSuspend,
    )
    val plugin2Runtime: Plugin2RuntimeManager = Plugin2RuntimeManager.get(appContext)

    init {
        VirtualDisplayController.registerRunGuiControl(
            runId = request.runId,
            pause = {
                if (runController.isCancelled) false
                else {
                    runController.pause()
                    true
                }
            },
            resume = { runController.resume() },
        )
        runController.register { VirtualDisplayController.unregisterRunGuiControl(request.runId) }
    }

    private fun privilegedFallbackAvailable(toolName: String): Boolean {
        if (!AgentToolRequirements.supportsPrivilegedFallback(toolName)) return false
        val serverHealth = NexoPrivilegedServerClient.default().currentHealth()
        val tier1Available = RootAccess.isGranted ||
            (serverHealth.isConnected && serverHealth.tier == PrivilegedTier.TIER_1_ROOT)
        if (tier1Available) return true
        val tier2Available = AgentToolCapabilities.isWirelessAdbAvailable(appContext) ||
            (serverHealth.isConnected && serverHealth.tier == PrivilegedTier.TIER_2_WIRELESS_ADB)
        if (!tier2Available) return false
        return toolName == "open_system_panel" ||
            VirtualDisplayController.snapshotForRun(request.runId)?.ownerRunId != request.runId
    }

    private val accessibilityGate = AccessibilityRunGate(
        controller = runController,
        gui = guiRun,
        serviceAvailable = { AgentAccessibilityBridge.isAvailable(appContext) },
        requestRecovery = { AgentAccessibilityKeeper.ensureEnabledForGuiOperation(appContext) },
        onEvent = onEvent,
        privilegedFallbackAvailable = ::privilegedFallbackAvailable,
    )

    val localExecutor = AgentLocalTools(
        context = appContext,
        logger = AndroidAgentLogger,
        browserRunId = request.runId,
        executionSelection = env.executionSelection,
        browserSession = appBrowserSessions.get(browserKey),
        guiControl = guiRun,
        automationWritesAllowed = { request.handoff?.source != "scheduled_task" },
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
    )

    private val bindings = env.toolSnapshots.bindings(appContext)

    private val externalTools = JSONArray().also { tools ->
        bindings.forEach { binding ->
            for (i in 0 until binding.schemas.length()) tools.put(binding.schemas.getJSONObject(i))
        }
    }

    val runHosts = NexoRunHosts(
        NexoCapabilityDirectory.get(appContext),
        bindings,
        localHosts = listOf(localExecutor.linuxHost(NexoCapabilityDirectory.get(appContext))),
        captureResult = { call, result ->
            RunArtifactCapture.externalResult(
                appContext, call, result,
                when { env.meetingId != null -> "meeting"; env.conversationId != null -> "conversation"; env.taskId != null -> "task"; else -> null },
                env.meetingId ?: env.conversationId ?: env.taskId,
            )
        },
        beforeDispatch = checkDispatch@{ call ->
            if ((RuntimeInvocationScope.controller ?: runController).instructionsPending) {
                return@checkDispatch deferredForSteering(call)
            }
            val code = when {
                System.currentTimeMillis() >= grantExpiresAt() -> "GRANT_EXPIRED"
                !modelToolAvailable(call.name) -> "TOOL_NOT_OFFERED"
                !currentRunToolPolicy().isAllowed(call.name) -> "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY"
                authorizedModes[call.id]?.let { it != AgentPermissionPolicy.effectiveMode(runController) } == true ->
                    "APPROVAL_POLICY_CHANGED"
                else -> null
            }
            code?.let {
                AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", it)
                    .put("message", "等待期间工具授权已变化，本次未执行").toString())
            }
        },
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
    }

    private val additionalToolSchemas: Map<String, JSONObject> = buildMap {
        for (index in 0 until runTools.length()) {
            val function = runTools.getJSONObject(index).getJSONObject("function")
            put(function.getString("name"), function.getJSONObject("parameters"))
        }
    }

    fun currentRunToolPolicy(controller: AgentRunController = RuntimeInvocationScope.controller ?: runController): AgentToolPolicy =
        OnDeviceToolBoundary.restrict(
            request.toolPolicy.intersect(env.approvalPolicy.toolPolicy).intersect(env.learningIsolation)
                .intersect(AgentBoundaryStore.load()).intersect(selectedSkillPolicy),
            controller,
        )

    fun modelToolAvailable(name: String): Boolean =
        RuntimeToolGroups.allowed(name, request.config, currentPermissions) && visibleToRun(name)

    private fun visibleToRun(name: String): Boolean {
        if (env.simpleChatMode) return false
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
            toolAllowed = { name -> currentRunToolPolicy().isAllowed(name) && visibleToRun(name) },
            groupEnabled = { name -> RuntimeToolGroups.allowed(name, request.config, currentPermissions) },
            stageAllowed = { name -> env.workflowPolicy?.visible(name, runHosts.describe(name)) != false },
            discoveryAllowed = { currentRunToolPolicy().allowsToolDiscovery(NexoToolDiscoveryCatalog.NAMES) },
            authorize = { descriptor -> authorizeSchema(descriptor, AgentToolCapabilities.capture(appContext)) },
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
                ) + skillEvidenceTools.take(6)
            },
        )
    } else null

    private val subagentExecutor = SubagentExecutor(
        conversationKey = browserKey,
        parentController = runController,
        promptScope = env.promptScope,
        configProvider = { profileName, explicitProviderId, explicitModelId, explicitReasoningEffort, estimatedInputTokens ->
            val resolved = RuntimeConfigRepository.subagentRuntimeConfig(
                primaryConfig = request.config, profileName = profileName,
                explicitProviderId = explicitProviderId, explicitModelId = explicitModelId,
                explicitReasoningEffort = explicitReasoningEffort,
                allowCandidateRouting = true, estimatedInputTokens = estimatedInputTokens,
            )
            resolved.copy(config = AgentRuntimePolicy.constrain(resolved.config, currentPermissions()))
        },
        capabilitiesProvider = { AgentToolCapabilities.capture(appContext) },
        baseToolExecutor = AgentToolProtocol.ToolExecutor { call ->
            val owner = requireNotNull(RuntimeInvocationScope.controller)
            val childRunId = requireNotNull(owner.executionIdentity).runId.value
            executionAudit.executeSuspend(childRunId, owner, call) { onDispatch ->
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
                        routingExecutor.execute(call)
                    }
                }
            }
        },
        authorizeChildTool = { call, childController ->
            runBudgetGuard.beforeChildToolCall(runController)
            childController.workflowPolicy = env.workflowPolicy
            authorizeToolCall(call, childController)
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
        inheritedToolPolicy = currentRunToolPolicy(),
        currentToolPolicy = { currentRunToolPolicy() },
        capabilityDirectory = runHosts,
        toolAvailable = ::modelToolAvailable,
        allowHighRiskTools = request.handoff?.source != "a2a",
        extensionsFactory = { _, _, _ -> AgentRunExtensions.NONE },
        registeredSchema = runHosts::modelSchema,
        fallbackConfigsProvider = { cfg ->
            RuntimeConfigRepository.orderedFallbackConfigs(
                cfg, io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest(
                    purpose = io.github.mangi.nexo.data.model.ModelCandidatePurpose.SUBAGENT,
                    estimatedInputTokens = 0,
                    requiredTools = cfg.supportsTools,
                ),
            )
        },
        onProgress = onEvent,
    )

    suspend fun authorizeToolCall(
        call: AgentToolProtocol.ToolCall,
        controller: AgentRunController = runController,
    ): AgentToolProtocol.ToolResult? {
        controller.throwIfCancelled()
        if (env.simpleChatMode) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "SIMPLE_MODE_TOOLS_DISABLED")
                .put("message", "当前处于简单模式（纯聊天），不允许调用任何工具").toString(),
        )
        if (controller.instructionsPending) return deferredForSteering(call)
        if (controller.approvalPolicy == null) controller.bindApprovalPolicy(env.approvalPolicy, session = env.approvalSession)
        if (!RuntimeToolGroups.allowed(call.name, request.config, currentPermissions)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_GROUP_DISABLED")
                .put("message", "当前运行未启用该工具组，请先核对工具开关").toString(),
        )
        if (call.name == "skills_read") {
            val identifier = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }).optString("skillId") }.getOrDefault("")
            env.skillCoordination.blockFor(identifier)?.let { blocked ->
                return AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", blocked.code).put("message", blocked.message).toString())
            }
        }
        if (!env.memoryToolAvailable(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "MEMORY_SCOPE_UNAVAILABLE").put("message", "当前运行没有可用的记忆权限").toString(),
            sensitive = true,
        )
        if (!currentRunToolPolicy(controller).isAllowed(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY").put("message", "工具不在本次运行权限范围内").toString(),
        )
        if (!runHosts.isAvailable(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "HOST_TOOL_UNAVAILABLE").put("message", "该外部工具已停用或连接配置已变化").toString(),
        )
        val arguments = if (call.invalidArgumentShape) null else runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
        if (arguments == null) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "INVALID_TOOL_ARGUMENT").put("argument_error", "not_object")
                .put("message", "工具参数必须是完整的 JSON object，请按该工具的定义重新生成参数。").toString(),
        )
        val recoveredInput = env.recoveredInput
        if ((recoveredInput?.uncertainTools?.isNotEmpty() == true ||
                (recoveredInput != null && !env.safeInputReplay && env.canonicalRun.mode !in setOf(RunMode.CHAT, RunMode.SIMPLE))) &&
            call.name != "request_user_input" &&
            runHosts.descriptor(call.name, arguments)?.effectClass != EffectClass.READ
        ) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "RECOVERY_EFFECT_VERIFICATION_REQUIRED")
                .put("message", "中断批次含执行状态未知的操作，本次恢复仅核对资料和整理答复；需用户检查后另行明确下达操作，未重放副作用").toString(),
        )
        val effect = runHosts.descriptor(call.name, arguments)?.effectClass ?: NexoToolEffectClassifier.classify(call.name)
        recoveredInput?.settledReplayDenial(call, effect)?.let { return it }
        if (controller.isSettledA2ACall(call.name, effect, A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson))) {
            return AgentToolProtocol.ToolResult(
                JSONObject().put("ok", false).put("code", "A2A_ALREADY_SETTLED").put("status", "already_settled")
                    .put("message", "该调用在本机审批前已经执行；为避免重复副作用，本次未再次执行。").toString(),
            )
        }
        if (!runHosts.isAvailable(call.name, arguments)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "HOST_TOOL_UNAVAILABLE")
                .put("message", "所选 Linux 环境未就绪、权限已变化或连接不可用，本次未执行").toString(),
        )
        val authorization = NexoExecutionGate.authorize(
            context = appContext, request = request, toolName = call.name, arguments = arguments,
            controller = controller, grantExpiresAt = grantExpiresAt(),
            inputSchema = runHosts.schema(call.name) ?: additionalToolSchemas[call.name],
            toolDescriptor = runHosts.descriptor(call.name, arguments), toolHostId = runHosts.hostId(call.name, arguments),
            workflowScopeId = env.workflowScopeId, toolCallId = call.id,
            guiObservation = localExecutor::guiObservation,
            resolveRecipient = { runHosts.recipientDigest(call.name) },
            onSensitiveEgressApproved = { runHosts.approveSensitiveEgress(controller, call.id, it) },
        )
        if (authorization is CapabilityAuthorization.Denied) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", authorization.code).put("message", authorization.reason).toString(),
        )
        controller.throwIfCancelled()
        if (controller.instructionsPending) return deferredForSteering(call)
        if (!selectedSkillPolicy.isAllowed(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "SKILL_POLICY_REVOKED").toString(),
        )
        if (!modelToolAvailable(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_NOT_OFFERED")
                .put("message", "等待期间工具或权限已变化，本次未执行").toString(),
        )
        if (!currentRunToolPolicy(controller).isAllowed(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY").toString(),
        )
        authorizedModes[call.id] = AgentPermissionPolicy.effectiveMode(controller)
        return null
    }

    private fun recordSettledA2AToolCall(call: AgentToolProtocol.ToolCall) {
        if (!runController.isRemoteA2AInbound) return
        val args = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
        val effect = args?.let { runHosts.descriptor(call.name, it)?.effectClass } ?: NexoToolEffectClassifier.classify(call.name)
        runController.recordSettledA2AToolCall(call.name, effect, A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson))
    }

    private suspend fun executeRoutedToolCall(
        call: AgentToolProtocol.ToolCall,
        onDispatch: (AgentToolProtocol.ToolCall, String) -> Unit,
    ): AgentToolProtocol.ToolResult {
        authorizeToolCall(call)?.let { return it }
        if (call.name in AgentSubagentToolCatalog.names) {
            return if (!subagentAllowed()) {
                AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", "SUBAGENT_DISABLED").put("message", "Subagent 权限已关闭").toString())
            } else if (call.name == AgentSubagentToolCatalog.PROFILE_TOOL_NAME) {
                onDispatch(call, "subagent"); subagentExecutor.executeProfileManagement(call)
            } else {
                onDispatch(call, "subagent"); subagentExecutor.execute(call.round, call)
            }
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
            return RunPlugin2ToolBridge.execute(
                plugin2Runtime = plugin2Runtime,
                plugin2Entry = plugin2Entry,
                call = call,
                runController = runController,
                runHosts = runHosts,
                authorizeToolCall = ::authorizeToolCall,
                onDispatch = onDispatch,
            )
        }
        val routedArguments = runCatching { JSONObject(call.argumentsJson) }.getOrElse { JSONObject() }
        onDispatch(call, runHosts.hostId(call.name, routedArguments).value)
        return routingExecutor.execute(call).also { result ->
            if (call.name == "skills_read") runCatching { JSONObject(result.content) }.getOrNull()
                ?.takeIf { it.optBoolean("ok") }?.optString("id")?.takeIf(String::isNotBlank)?.let { id ->
                    usedSkillIds.add(id)
                    val recipe = SkillEvolution.runtimeRecipe(appContext, id)
                    val declared = env.skillContext.installedSkills.firstOrNull { it.id == id }?.declaration?.allowedTools.orEmpty()
                    skillEvidenceTools = (declared + recipe?.tools.orEmpty().lines()).filter(String::isNotBlank).distinct()
                }
        }
    }

    private val routedRunToolExecutor = AgentToolProtocol.ToolExecutor { requestedCall ->
        val normalized = RunToolArguments.normalizeWorkflowToolCall(requestedCall)
        val call = RunToolArguments.bindExplicitFile(normalized, env.promptScope.explicitFilePaths)
        executionAudit.executeSuspend(env.canonicalRun.runId.value, runController, call, ::recordSettledA2AToolCall) { onDispatch ->
            executeRoutedToolCall(call, onDispatch)
        }
    }

    val runToolExecutor = AgentToolProtocol.ToolExecutor { call ->
        RuntimeInvocationScope.withControllerSuspend(runController) {
            RuntimeInvocationScope.withNestedToolsSuspend(AgentToolProtocol.ToolExecutor { nested ->
                runBudgetGuard.beforeToolCall()
                routedRunToolExecutor.execute(nested)
            }) {
                routedRunToolExecutor.execute(call)
            }
        }
    }

    suspend fun resumeMcpContinuationIfNeeded(config: ModelConfig) =
        RunMcpContinuationResumer.resumeIfNeeded(
            appContext = appContext,
            config = config,
            env = env,
            runController = runController,
            runBudgetGuard = runBudgetGuard,
            authorizeToolCall = ::authorizeToolCall,
            onEvent = onEvent,
        )
}
