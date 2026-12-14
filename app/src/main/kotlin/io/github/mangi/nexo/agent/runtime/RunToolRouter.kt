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
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.model.AgentModelClient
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    val usedSkillIds = linkedSetOf<String>()
    var skillEvidenceTools: List<String> = emptyList()
        private set
    var selectedSkillPolicy: AgentToolPolicy? = null
        private set
    private val authorizedModes = ConcurrentHashMap<String, AgentPermissionMode>()
    private val executionAudit = AgentToolExecutionAudit(env.approvalStore)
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

    private val scheduledSelfContext: io.github.mangi.nexo.fork.tasks.ScheduledTaskRunContext? =
        request.handoff?.takeIf { it.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE }
            ?.let { AgentExternalArchivePayload.from(it.payload) }
            ?.adapterPayload
            ?.let(io.github.mangi.nexo.fork.tasks.ScheduledTaskRunContext::fromAdapterPayload)

    val localExecutor = AgentLocalTools(
        context = appContext,
        logger = AndroidAgentLogger,
        browserRunId = request.runId,
        executionSelection = env.executionSelection,
        browserSession = appBrowserSessions.get(browserKey),
        guiControl = guiRun,
        automationWritesAllowed = { request.handoff?.source != "scheduled_task" },
        scheduledTaskRuntimeRunId = scheduledSelfContext?.let { request.runId }.orEmpty(),
        updateScheduledTaskMemo = scheduledSelfContext?.let { context ->
            val update: suspend (String) -> Boolean = { content ->
                io.github.mangi.nexo.fork.tasks.AgentTaskDatabase.get(appContext)
                    .agentTaskDao().updateDefinitionMemo(context.taskId, content) > 0
            }
            update
        },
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
                !currentRunToolPolicy().isAllowed(call.name) -> "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY"
                authorizedModes[call.id]?.let { it != AgentPermissionPolicy.effectiveMode(runController) } == true ->
                    "APPROVAL_POLICY_CHANGED"
                else -> null
            }
            code?.let {
                AgentModelClient.ToolResult(JSONObject().put("ok", false).put("code", it)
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
        if (scheduledSelfContext != null) {
            val selfTools = io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.schemas()
            for (i in 0 until selfTools.length()) tools.put(selfTools.getJSONObject(i))
        }
    }

    private val additionalToolSchemas: Map<String, JSONObject> = buildMap {
        for (index in 0 until runTools.length()) {
            val function = runTools.getJSONObject(index).getJSONObject("function")
            put(function.getString("name"), function.getJSONObject("parameters"))
        }
    }

    fun currentRunToolPolicy(controller: AgentRunController = RuntimeInvocationScope.controller ?: runController): AgentToolPolicy {
        val base = OnDeviceToolBoundary.restrict(
            request.toolPolicy.intersect(env.approvalPolicy.toolPolicy).intersect(env.learningIsolation)
                .intersect(AgentBoundaryStore.load()).intersect(selectedSkillPolicy ?: AgentToolPolicy.UNRESTRICTED),
            controller,
        )
        if (scheduledSelfContext == null) return base
        // 纯 AI 自动任务运行期：隐藏任务管理工具，自作用域工具不受任务 allowedTools 白名单和普通边界过滤影响。
        val selfTools = io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools
        val hidden = listOf("automation_manage", "schedule_*", "task_*", "tasks_*")
        return AgentToolPolicy(
            allowedTools = base.allowedTools?.let { (it + selfTools.NAMES).distinct() },
            disallowedTools = (base.disallowedTools + hidden)
                .filterNot(selfTools::isSelfTool)
                .distinct(),
        )
    }

    fun modelToolAvailable(name: String): Boolean {
        if (env.simpleChatMode) return false
        val plugin = plugin2Tools[name]
        return env.memoryToolAvailable(name) && runHosts.isAvailable(name) &&
            (plugin == null || Plugin2ToolCatalog.isCurrent(plugin, plugin2Runtime.store))
    }

    val lazyToolCatalog: NexoLazyToolCatalog? = if (!env.simpleChatMode && request.config.supportsTools && !request.config.isEmbeddedLocalTextModel()) {
        NexoLazyToolCatalog(
            directory = runHosts,
            toolAllowed = { toolName -> currentRunToolPolicy().isAllowed(toolName) && modelToolAvailable(toolName) },
            discoveryAllowed = { currentRunToolPolicy().allowsToolDiscovery(NexoToolDiscoveryCatalog.NAMES) },
            authorize = { descriptor ->
                NexoCapabilityPolicyAdapter.authorize(
                    descriptor = descriptor,
                    capabilities = AgentToolCapabilities.capture(appContext),
                    taskId = env.canonicalRun.runId.value,
                    highRiskApproved = request.handoff?.source != "a2a",
                    validUntil = grantExpiresAt(),
                    resolvedHostId = runHosts.hostId(descriptor.id),
                )
            },
            additionalSchemas = runTools,
            registeredSchema = runHosts::modelSchema,
            validUntil = grantExpiresAt(),
            validUntilProvider = grantExpiresAt,
            initialToolIdsProvider = {
                computeInitialToolIds(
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
                    cloudMediaReady = runHosts.isAvailable("cloud_media"),
                )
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
        baseToolExecutor = AgentModelClient.ToolExecutor { call ->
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
        toolAvailable = runHosts::isAvailable,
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
        call: AgentModelClient.ToolCall,
        controller: AgentRunController = runController,
    ): AgentModelClient.ToolResult? {
        controller.throwIfCancelled()
        if (env.simpleChatMode) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "SIMPLE_MODE_TOOLS_DISABLED")
                .put("message", "当前处于简单模式（纯聊天），不允许调用任何工具").toString(),
        )
        if (controller.instructionsPending) return deferredForSteering(call)
        if (controller.approvalPolicy == null) controller.bindApprovalPolicy(env.approvalPolicy, session = env.approvalSession)
        if (call.name == "skills_read") {
            val identifier = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }).optString("skillId") }.getOrDefault("")
            env.skillCoordination.blockFor(identifier)?.let { blocked ->
                return AgentModelClient.ToolResult(JSONObject().put("ok", false).put("code", blocked.code).put("message", blocked.message).toString())
            }
        }
        if (!env.memoryToolAvailable(call.name)) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "MEMORY_SCOPE_UNAVAILABLE").put("message", "当前运行没有可用的记忆权限").toString(),
            sensitive = true,
        )
        if (!currentRunToolPolicy(controller).isAllowed(call.name)) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY").put("message", "工具不在本次运行权限范围内").toString(),
        )
        if (!runHosts.isAvailable(call.name)) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "HOST_TOOL_UNAVAILABLE").put("message", "该外部工具已停用或连接配置已变化").toString(),
        )
        val arguments = if (call.invalidArgumentShape) null else runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
        if (arguments == null) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "INVALID_TOOL_ARGUMENT").put("argument_error", "not_object")
                .put("message", "工具参数必须是完整的 JSON object，请按该工具的定义重新生成参数。").toString(),
        )
        val recoveredInput = env.recoveredInput
        if ((recoveredInput?.uncertainTools?.isNotEmpty() == true ||
                (recoveredInput != null && !env.safeInputReplay && env.canonicalRun.mode !in setOf(RunMode.CHAT, RunMode.SIMPLE))) &&
            call.name != "request_user_input" &&
            runHosts.descriptor(call.name, arguments)?.effectClass != EffectClass.READ
        ) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "RECOVERY_EFFECT_VERIFICATION_REQUIRED")
                .put("message", "中断批次含执行状态未知的操作，本次恢复仅核对资料和整理答复；需用户检查后另行明确下达操作，未重放副作用").toString(),
        )
        val effect = runHosts.descriptor(call.name, arguments)?.effectClass ?: NexoToolEffectClassifier.classify(call.name)
        recoveredInput?.settledReplayDenial(call, effect)?.let { return it }
        if (controller.isSettledA2ACall(call.name, effect, A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson))) {
            return AgentModelClient.ToolResult(
                JSONObject().put("ok", false).put("code", "A2A_ALREADY_SETTLED").put("status", "already_settled")
                    .put("message", "该调用在本机审批前已经执行；为避免重复副作用，本次未再次执行。").toString(),
            )
        }
        if (!runHosts.isAvailable(call.name, arguments)) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "HOST_TOOL_UNAVAILABLE")
                .put("message", "所选 Linux 环境未就绪、权限已变化或连接不可用，本次未执行").toString(),
        )
        val authorization = NexoExecutionGate.authorize(
            context = appContext, request = request, toolName = call.name, arguments = arguments,
            controller = controller, grantExpiresAt = grantExpiresAt(),
            inputSchema = runHosts.schema(call.name) ?: additionalToolSchemas[call.name],
            toolDescriptor = runHosts.descriptor(call.name, arguments), toolHostId = runHosts.hostId(call.name, arguments),
            workflowScopeId = env.workflowScopeId, toolCallId = call.id,
            resolveRecipient = { runHosts.recipientDigest(call.name) },
            onSensitiveEgressApproved = { runHosts.approveSensitiveEgress(controller, call.id, it) },
        )
        if (authorization is CapabilityAuthorization.Denied) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", authorization.code).put("message", authorization.reason).toString(),
        )
        controller.throwIfCancelled()
        if (controller.instructionsPending) return deferredForSteering(call)
        if (selectedSkillPolicy?.isAllowed(call.name) == false) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "SKILL_POLICY_REVOKED").toString(),
        )
        if (!currentRunToolPolicy(controller).isAllowed(call.name)) return AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY").toString(),
        )
        authorizedModes[call.id] = AgentPermissionPolicy.effectiveMode(controller)
        return null
    }

    private fun recordSettledA2AToolCall(call: AgentModelClient.ToolCall) {
        if (!runController.isRemoteA2AInbound) return
        val args = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
        val effect = args?.let { runHosts.descriptor(call.name, it)?.effectClass } ?: NexoToolEffectClassifier.classify(call.name)
        runController.recordSettledA2AToolCall(call.name, effect, A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson))
    }

    private suspend fun executeRoutedToolCall(
        call: AgentModelClient.ToolCall,
        onDispatch: (AgentModelClient.ToolCall, String) -> Unit,
    ): AgentModelClient.ToolResult {
        authorizeToolCall(call)?.let { return it }
        if (call.name in AgentSubagentToolCatalog.names) {
            return if (!subagentAllowed()) {
                AgentModelClient.ToolResult(JSONObject().put("ok", false).put("code", "SUBAGENT_DISABLED").put("message", "Subagent 权限已关闭").toString())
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
            return AgentModelClient.ToolResult(JSONObject().put("ok", false).put("code", "LEARNING_DISABLED")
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
                    val declaredTools = withContext(Dispatchers.IO) { env.skillIndexService.findInstalledSkill(id) }?.declaration?.allowedTools.orEmpty()
                    val allowedTools = (recipe?.tools?.lines()?.filter(String::isNotBlank).orEmpty() + declaredTools).distinct()
                    skillEvidenceTools = allowedTools
                    if (allowedTools.isNotEmpty()) {
                        val skillPolicy = AgentToolPolicy(allowedTools + SkillCoordination.controlTools())
                        selectedSkillPolicy = selectedSkillPolicy?.union(skillPolicy) ?: skillPolicy
                    }
                }
        }
    }

    private val routedRunToolExecutor = AgentModelClient.ToolExecutor { requestedCall ->
        val normalized = normalizeWorkflowToolCall(requestedCall)
        val call = RunToolArguments.bindExplicitFile(normalized, env.promptScope.explicitFilePaths)
        executionAudit.executeSuspend(env.canonicalRun.runId.value, runController, call, ::recordSettledA2AToolCall) { onDispatch ->
            executeRoutedToolCall(call, onDispatch)
        }
    }

    val runToolExecutor = AgentModelClient.ToolExecutor { call ->
        RuntimeInvocationScope.withControllerSuspend(runController) {
            RuntimeInvocationScope.withNestedToolsSuspend(AgentModelClient.ToolExecutor { nested ->
                runBudgetGuard.beforeToolCall()
                routedRunToolExecutor.execute(nested)
            }) {
                routedRunToolExecutor.execute(call)
            }
        }
    }

    suspend fun resumeMcpContinuationIfNeeded(config: AgentModelClient.ModelConfig) =
        RunMcpContinuationResumer.resumeIfNeeded(
            appContext = appContext,
            config = config,
            env = env,
            runController = runController,
            runBudgetGuard = runBudgetGuard,
            authorizeToolCall = ::authorizeToolCall,
            onEvent = onEvent,
        )

    companion object {
        private val WORKFLOW_AND_INPUT_TOOLS = setOf(
            "plan_manage", "goal_manage", "notepad_manage", "request_user_input", "memory_search",
        )

        internal fun computeInitialToolIds(
            request: AgentRuntimeWire.RunRequest,
            mode: RunMode,
            hasWorkflowPolicy: Boolean,
            allowAutoEscalation: Boolean,
            hasWorkflowScope: Boolean,
            hasMeeting: Boolean,
            hasUiPayload: Boolean,
            hasRecoveredInput: Boolean,
            hasRoleplay: Boolean,
            hasProject: Boolean,
            hasInstalledSkills: Boolean,
            memoryEnabled: Boolean,
            hasMemoryScopes: Boolean,
            trustedMemoryTurn: Boolean,
            subagentAllowed: Boolean = false,
            cloudMediaReady: Boolean = false,
        ): Set<String> = buildSet {
            if (mode == RunMode.SIMPLE) return@buildSet
            if (subagentAllowed) { add("subagent"); add("subagent_profile") }
            if (cloudMediaReady) add("cloud_media")
            if (hasInstalledSkills) add("skills_read")
            if (hasWorkflowPolicy || hasMeeting) {
                add("request_user_input")
            }
            if (hasMeeting) {
                addAll(listOf("read_file", "list_directory", "grep_files", "glob_files", "stat_file",
                    "web_search", "fetch_url", "get_current_context", "knowledge_search"))
            }
            when (mode) {
                RunMode.PLAN -> {
                    add("plan_manage")
                    add("notepad_manage")
                    add("goal_manage")
                }
                RunMode.GOAL -> {
                    add("goal_manage")
                    add("plan_manage")
                    add("notepad_manage")
                }
                RunMode.CHAT -> if (allowAutoEscalation && hasWorkflowScope) {
                    add("plan_manage")
                    add("goal_manage")
                    add("notepad_manage")
                }
                else -> Unit
            }
            if (hasUiPayload &&
                request.operation in setOf(AgentRuntimeWire.OP_CHAT, AgentRuntimeWire.OP_RESUME_INPUT) &&
                !hasRoleplay && request.config.terminalTools
            ) {
                val input = if (request.operation == AgentRuntimeWire.OP_CHAT && !hasRecoveredInput) {
                    AgentFileReferencePromptCodec.parse(request.prompt)
                } else null
                if (input != null && AgentPromptBuilder.isMediaProcessingTask(input.request)) add("terminal")
                if (mode in setOf(RunMode.PLAN, RunMode.GOAL) || input?.references?.isNotEmpty() == true || hasProject) {
                    add("read_file")
                    add("list_directory")
                    add("grep_files")
                    add("glob_files")
                    add("stat_file")
                }
            }
            if (memoryEnabled && hasMemoryScopes) {
                add("memory_get")
                add("memory_search")
            }
            if (memoryEnabled && trustedMemoryTurn) add("memory_write")
            if (request.operation == AgentRuntimeWire.OP_CHAT && request.handoff == null &&
                request.modelSessionId == AgentRuntimeWire.SOFTWARE_BUTLER_SESSION_ID
            ) add("nexo_control")
        }

        private val REQUEST_USER_INPUT_ROOT_KEYS = setOf("question", "options", "allow_free_text", "questions")
        private val REQUEST_USER_INPUT_QUESTION_KEYS = setOf(
            "id", "question", "kind", "required", "allow_other",
            "min_selections", "max_selections", "max_length", "options",
        )
        private val REQUEST_USER_INPUT_OPTION_KEYS = setOf("id", "label", "description")
        private val PLAN_STEP_KEYS = setOf(
            "id", "title", "description", "depends_on", "required_capabilities",
            "effect", "estimated_cost", "verification", "reversible",
        )

        /**
         * Many structured-output models emit explicit JSON `null` for optional fields or common field aliases
         * on workflow/input tools. Normalize them cleanly before strict `additionalProperties=false` validation
         * without relaxing security or range invariants.
         */
        internal fun normalizeWorkflowToolCall(call: AgentModelClient.ToolCall): AgentModelClient.ToolCall {
            if (call.invalidArgumentShape || call.name !in WORKFLOW_AND_INPUT_TOOLS) return call
            val raw = call.argumentsJson.trim()
            if (raw.isEmpty()) return call
            val needsStructuredNormalization = call.name in setOf(
                "request_user_input", "plan_manage", "goal_manage", "notepad_manage",
            )
            if (!needsStructuredNormalization && !raw.contains("null")) return call
            val parsed = runCatching { JSONObject(raw) }.getOrNull() ?: return call
            var changed = stripNullFields(parsed)
            if (call.name == "request_user_input" && normalizeUserInputArguments(parsed)) {
                changed = true
            }
            if (call.name == "plan_manage" && normalizePlanManageArguments(parsed)) {
                changed = true
            }
            if (call.name in setOf("goal_manage", "notepad_manage") && normalizeLowercaseEnumFields(parsed, call.name)) {
                changed = true
            }
            if (!changed) return call
            return call.copy(argumentsJson = parsed.toString())
        }

        private fun normalizeLowercaseEnumFields(root: JSONObject, toolName: String): Boolean {
            var changed = false
            val fields = if (toolName == "goal_manage") listOf("action", "transition") else listOf("action")
            for (field in fields) {
                val rawValue = root.opt(field) as? String ?: continue
                val normalized = rawValue.trim().lowercase(java.util.Locale.ROOT)
                if (normalized != rawValue) {
                    root.put(field, normalized)
                    changed = true
                }
            }
            return changed
        }

        private fun normalizePlanManageArguments(root: JSONObject): Boolean {
            var changed = false
            for (field in listOf("action", "status")) {
                val rawValue = root.opt(field) as? String ?: continue
                val normalized = rawValue.trim().lowercase(java.util.Locale.ROOT)
                if (normalized != rawValue) {
                    root.put(field, normalized)
                    changed = true
                }
            }
            val steps = root.optJSONArray("steps") ?: return changed
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                if (step.optString("title").isBlank()) {
                    val altTitle = step.optString("name").trim()
                    if (altTitle.isNotEmpty()) {
                        step.put("title", altTitle)
                        changed = true
                    }
                }
                val rawEffect = step.opt("effect") as? String
                if (rawEffect != null) {
                    val normalizedEffect = rawEffect.trim().uppercase(java.util.Locale.ROOT)
                    if (normalizedEffect != rawEffect) {
                        step.put("effect", normalizedEffect)
                        changed = true
                    }
                }
                if (stripUnknownKeys(step, PLAN_STEP_KEYS)) changed = true
            }
            return changed
        }

        private fun normalizeUserInputArguments(root: JSONObject): Boolean {
            var changed = false
            if (root.optString("question").isBlank()) {
                val alt = listOf("title", "prompt").firstNotNullOfOrNull { key ->
                    (root.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                }
                if (alt != null) {
                    root.put("question", alt)
                    changed = true
                }
            }
            if (!root.has("allow_free_text") && root.opt("allow_other") is Boolean) {
                root.put("allow_free_text", root.getBoolean("allow_other"))
                changed = true
            }
            val topOptions = root.optJSONArray("options")
            if (topOptions != null) {
                val deduped = linkedSetOf<String>()
                var rebuilt = false
                for (i in 0 until topOptions.length()) {
                    val rawOpt = topOptions.opt(i)
                    val label = when (rawOpt) {
                        is String -> {
                            val trimmed = rawOpt.trim()
                            if (trimmed != rawOpt) rebuilt = true
                            trimmed
                        }
                        is JSONObject -> {
                            rebuilt = true
                            listOf("label", "title", "text", "value").firstNotNullOfOrNull { key ->
                                (rawOpt.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                            }.orEmpty()
                        }
                        else -> ""
                    }
                    if (label.isNotEmpty()) {
                        if (!deduped.add(label)) rebuilt = true
                    } else {
                        rebuilt = true
                    }
                }
                if (rebuilt) {
                    root.put("options", JSONArray(deduped.toList()))
                    changed = true
                }
            }
            if (normalizeUserInputQuestions(root)) changed = true
            if (stripUnknownKeys(root, REQUEST_USER_INPUT_ROOT_KEYS)) changed = true
            return changed
        }

        private fun normalizeUserInputQuestions(root: JSONObject): Boolean {
            val questions = root.optJSONArray("questions") ?: return false
            var changed = false
            val usedQuestionIds = hashSetOf<String>()
            var nextQuestionOrdinal = 1
            fun allocateQuestionId(rawId: String): String {
                val trimmed = rawId.trim()
                if (trimmed.isNotEmpty() && usedQuestionIds.add(trimmed)) return trimmed
                while (true) {
                    val candidate = "q${nextQuestionOrdinal++}"
                    if (usedQuestionIds.add(candidate)) return candidate
                }
            }
            for (i in 0 until questions.length()) {
                val q = questions.optJSONObject(i) ?: continue
                val rawQuestionId = q.opt("id") as? String
                val allocatedQuestionId = allocateQuestionId(rawQuestionId.orEmpty())
                if (allocatedQuestionId != rawQuestionId) {
                    q.put("id", allocatedQuestionId)
                    changed = true
                }
                if (q.optString("question").isBlank()) {
                    val alt = listOf("title", "label", "prompt", "text").firstNotNullOfOrNull { key ->
                        (q.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                    }
                    if (alt != null) {
                        q.put("question", alt)
                        changed = true
                    }
                }
                val options = q.optJSONArray("options")
                var cleanedOptionCount = 0
                if (options != null) {
                    val usedOptionIds = hashSetOf<String>()
                    // Reserve explicit non-blank IDs first so synthesized IDs never collide with later explicit IDs.
                    for (j in 0 until options.length()) {
                        val opt = options.optJSONObject(j) ?: continue
                        val explicit = opt.optString("id").trim()
                        if (explicit.isNotEmpty()) usedOptionIds.add(explicit)
                    }
                    val assignedOptionIds = hashSetOf<String>()
                    var nextOptOrdinal = 1
                    fun allocateOptionId(rawOptId: String): String {
                        val trimmed = rawOptId.trim()
                        if (trimmed.isNotEmpty() && assignedOptionIds.add(trimmed)) return trimmed
                        while (true) {
                            val candidate = "opt_${nextOptOrdinal++}"
                            if (candidate !in usedOptionIds && assignedOptionIds.add(candidate)) return candidate
                        }
                    }
                    val rebuiltOptions = JSONArray()
                    var optionsChanged = false
                    for (j in 0 until options.length()) {
                        when (val opt = options.opt(j)) {
                            is String -> {
                                optionsChanged = true
                                val label = opt.trim()
                                if (label.isNotEmpty()) {
                                    val optId = allocateOptionId("")
                                    rebuiltOptions.put(JSONObject().put("id", optId).put("label", label))
                                }
                            }
                            is JSONObject -> {
                                val rawOptId = opt.opt("id") as? String
                                val optId = allocateOptionId(rawOptId.orEmpty())
                                if (optId != rawOptId) {
                                    opt.put("id", optId)
                                    optionsChanged = true
                                }
                                val rawLabel = opt.opt("label") as? String
                                val label = rawLabel?.trim()?.takeIf(String::isNotEmpty)
                                    ?: listOf("title", "text", "name", "value").firstNotNullOfOrNull { key ->
                                        (opt.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                                    }.orEmpty()
                                if (label.isEmpty()) {
                                    optionsChanged = true
                                    continue
                                }
                                if (label != rawLabel) {
                                    opt.put("label", label)
                                    optionsChanged = true
                                }
                                val rawDesc = opt.opt("description") as? String
                                if (rawDesc.isNullOrBlank()) {
                                    val altDesc = listOf("hint", "detail", "subtitle").firstNotNullOfOrNull { key ->
                                        (opt.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
                                    }
                                    if (altDesc != null) {
                                        opt.put("description", altDesc)
                                        optionsChanged = true
                                    }
                                } else if (rawDesc.trim() != rawDesc) {
                                    opt.put("description", rawDesc.trim())
                                    optionsChanged = true
                                }
                                if (stripUnknownKeys(opt, REQUEST_USER_INPUT_OPTION_KEYS)) optionsChanged = true
                                rebuiltOptions.put(opt)
                            }
                            else -> optionsChanged = true
                        }
                    }
                    cleanedOptionCount = rebuiltOptions.length()
                    if (optionsChanged || rebuiltOptions.length() != options.length()) {
                        q.put("options", rebuiltOptions)
                        changed = true
                    }
                }
                val hasOptions = cleanedOptionCount > 0
                val rawKind = (q.opt("kind") as? String)?.trim().orEmpty()
                val rawType = (q.opt("type") as? String)?.trim().orEmpty()
                val multiFlag = (q.opt("multi_select") as? Boolean)
                    ?: (q.opt("multiSelect") as? Boolean)
                    ?: (q.opt("multiple") as? Boolean)
                val effectiveKind = when (val candidate = rawKind.ifBlank { rawType }.lowercase(java.util.Locale.ROOT)) {
                    "" -> when {
                        multiFlag == true -> "multiple"
                        hasOptions -> "single"
                        else -> "text"
                    }
                    "single", "single_select", "single_choice", "radio", "choice", "select" -> "single"
                    "multiple", "multi", "multi_select", "multi_choice", "checkbox", "checkboxes" -> "multiple"
                    "text", "free_text", "input", "string", "open" -> "text"
                    else -> rawKind.ifBlank { rawType }
                }
                if (effectiveKind != rawKind) {
                    q.put("kind", effectiveKind)
                    changed = true
                }
                if (effectiveKind in setOf("single", "multiple") && !hasOptions && !q.has("allow_other")) {
                    q.put("allow_other", true)
                    changed = true
                }
                if (q.has("min_selections")) {
                    val minSel = (q.opt("min_selections") as? Number)?.toInt()
                    if (minSel != null) {
                        when {
                            effectiveKind == "text" || minSel < 0 || !hasOptions -> {
                                q.remove("min_selections")
                                changed = true
                            }
                            minSel > cleanedOptionCount -> {
                                q.put("min_selections", cleanedOptionCount)
                                changed = true
                            }
                        }
                    }
                }
                if (q.has("max_selections")) {
                    val maxSel = (q.opt("max_selections") as? Number)?.toInt()
                    if (maxSel != null && (maxSel <= 0 || effectiveKind == "text")) {
                        q.remove("max_selections")
                        changed = true
                    }
                }
                if (q.has("max_length")) {
                    val maxLen = (q.opt("max_length") as? Number)?.toInt()
                    if (maxLen != null && maxLen <= 0) {
                        q.remove("max_length")
                        changed = true
                    }
                }
                if (stripUnknownKeys(q, REQUEST_USER_INPUT_QUESTION_KEYS)) changed = true
            }
            return changed
        }

        private fun stripUnknownKeys(obj: JSONObject, allowed: Set<String>): Boolean {
            val toRemove = mutableListOf<String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key !in allowed) toRemove += key
            }
            if (toRemove.isEmpty()) return false
            toRemove.forEach(obj::remove)
            return true
        }

        private fun stripNullFields(obj: JSONObject): Boolean {
            var changed = false
            val toRemove = mutableListOf<String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.opt(key)
                when {
                    value == null || value === JSONObject.NULL -> toRemove += key
                    value is JSONObject -> if (stripNullFields(value)) changed = true
                    value is JSONArray -> {
                        for (i in 0 until value.length()) {
                            val elem = value.opt(i)
                            if (elem is JSONObject && stripNullFields(elem)) changed = true
                        }
                    }
                }
            }
            if (toRemove.isNotEmpty()) {
                toRemove.forEach(obj::remove)
                changed = true
            }
            return changed
        }
    }
}
