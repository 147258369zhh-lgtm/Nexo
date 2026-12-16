package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.memory.ConversationMemoryPins
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.agent.model.AgentContextLink
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.AgentModelExecutionException
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.AgentModelFallbackPolicy
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.AgentRunBudgetGuard
import io.github.mangi.nexo.agent.model.AgentRunExtensions
import io.github.mangi.nexo.agent.model.AuxiliaryHistoryPrivacy
import io.github.mangi.nexo.agent.model.ChatHistoryPrivacy
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelFallbackProgress
import io.github.mangi.nexo.agent.model.OrderedModelFallback
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.plugin2.Plugin2HookEvents
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillRunQuality
import io.github.mangi.nexo.agent.skill.SkillUsageStore
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.voice.NexoAssistantOverlayService
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.run.RunSettlement
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal fun plugin2EffectiveCall(call: AgentModelClient.ToolCall, arguments: JSONObject): AgentModelClient.ToolCall {
    val json = arguments.toString()
    if (call.argumentsJson == json) return call
    val digest = A2AToolCallIdentity.canonicalArgumentsDigest(arguments)
    if (digest.isNotEmpty() && digest == A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)) return call
    return call.copy(argumentsJson = json)
}

/**
 * 单次 Runtime run 的全 suspend 执行器（零 `runBlocking`）。
 *
 * 直接媒体与辅助模型任务分别委托给 [DirectMediaRunExecutor] / [ModelTaskRunExecutor]，
 * 环境准备与工具路由分别委托给 [RunEnvironmentPreparer] / [RunToolRouter]；
 * 捕获 [RunSuspendedForApprovalException] 实现 0 线程 `WAITING_FOR_APPROVAL` 挂起。
 */
internal class AgentRuntimeRunExecutor(
    context: Context,
    private val currentPermissions: () -> AgentRuntimePolicy.Permissions,
    private val snapshotRequest: (AgentRuntimeWire.RunRequest) -> AgentRuntimeWire.RunRequest,
    private val guiControl: GuiControlCoordinator,
    private val onAcceptedEvent: (AgentEvent, EntrySurfaceGuard?) -> Unit,
    private val persistArtifacts: suspend (
        AgentRuntimeWire.RunRequest,
        AgentRuntimeWire.RunResult,
        List<AgentEvent>,
    ) -> Unit,
    private val modelTaskProvider: (AgentModelClient.ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
) {
    data class Outcome(
        val result: AgentRuntimeWire.RunResult,
        val entrySurfaceGuard: EntrySurfaceGuard?,
        val completedRequest: AgentRuntimeWire.RunRequest? = null,
        val response: AgentModelClient.ModelResponse.Text? = null,
        val shouldUpdateHost: Boolean,
        val suspendedForApproval: Boolean = false,
    )

    private val appContext = context.applicationContext ?: context

    suspend fun execute(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
    ): Outcome {
        if (RunProcessingConstraint.fromRequest(request)) session.controller.requireOnDeviceProcessing()
        if (request.operation == AgentRuntimeWire.OP_DIRECT_MEDIA) {
            return DirectMediaRunExecutor(
                appContext = appContext,
                snapshotRequest = snapshotRequest,
                acceptEvent = { s, e, cp -> acceptEvent(s, e, null, null, cp) },
                persistArtifacts = persistArtifacts,
            ).execute(session, request)
        }
        if (request.operation == AgentRuntimeWire.OP_MODEL_TASK) {
            return ModelTaskRunExecutor(
                modelTaskProvider = modelTaskProvider,
                acceptEvent = { s, e -> acceptEvent(s, e, null, null, null) },
                persistArtifacts = persistArtifacts,
            ).execute(session, request)
        }

        val runController = session.controller
        runController.recordSourcePlugins(request.history.flatMapTo(linkedSetOf()) { it.sourcePluginIds })
        val chatHandoff = request.handoff?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload) }
        chatHandoff?.let { handoff ->
            runController.recordSourcePlugins(
                handoff.sourcePluginIds + handoff.promptSupplement?.sourcePluginIds.orEmpty() +
                    handoff.supplements.flatMap { supplement -> supplement.sourcePluginIds },
            )
        }
        val canonicalRun = session.executionRequest ?: NexoRunMapper.fromLegacy(request).request
        val originCanonical = request.resumedFromRunId?.takeIf(String::isNotBlank)?.let { originId ->
            if (originId.startsWith("run-")) io.github.zhh_lgtm.nexo.kernel.api.RunId(originId)
            else NexoRunMapper.canonicalRunId(originId)
        }?.takeIf { it != canonicalRun.runId }
        val runBudgetGuard = AgentRunBudgetGuard(
            canonicalRun.budget,
            approveSoftLimit = { RunBudgetConfirmation.awaitSoft(runController, it) },
            approveHardLimit = { RunBudgetConfirmation.await(runController, it) },
        )
        val grantStartedAt = System.currentTimeMillis()
        fun grantExpiresAt(): Long {
            val duration = runBudgetGuard.effectiveBudget().hardDurationMs ?: 60L * 60_000L
            return if (duration >= Long.MAX_VALUE - grantStartedAt) Long.MAX_VALUE else grantStartedAt + duration
        }

        val archivedEvents = AgentRunArchiveStore.createEventBuffer(request.handoff)
        val experienceEvents = mutableListOf<AgentEvent>()
        var experienceTruncated = false
        var entrySurfaceGuard: EntrySurfaceGuard? = null
        var toolExecutor: AutoCloseable? = null
        var toolsBinding: AgentRunController.ResourceBinding? = null
        var guiRun: GuiControlCoordinator.RunControl? = null
        var browserBinding: AutoCloseable? = null
        var response: AgentModelClient.ModelResponse.Text? = null
        var cancelled = false
        var suspendedForApproval = false
        var checkpointRecorder: AgentRunCheckpointRecorder? = null
        var executionDeadline: AutoCloseable? = null
        var env: PreparedRunEnvironment? = null
        var router: RunToolRouter? = null
        var memoryConversationId: String? = null
        var executionPhase = "prepare"
        val timing = AgentRunTiming(AndroidAgentLogger)

        MemoryAutomationCapture.activeRuns.incrementAndGet()
        val result = try {
            val prepared = RunEnvironmentPreparer.prepare(
                appContext = appContext,
                request = request,
                canonicalRun = canonicalRun,
                runController = runController,
                chatHandoff = chatHandoff,
                onMemoryConversationResolved = { memoryConversationId = it },
                onBeginExecution = {
                    executionDeadline = runBudgetGuard.watch(runController)
                    session.beginExecution()
                    session.prepareInput(request)
                },
            )
            env = prepared
            checkpointRecorder = AgentRunCheckpointRecorder.create(appContext, request)
            entrySurfaceGuard = EntrySurfaceGuard.from(
                handoff = request.handoff,
                logger = AndroidAgentLogger,
                nexoVoiceSurfaceDismissal = { NexoAssistantOverlayService.dismissForForegroundOperation(appContext) },
            )
            val browserKey = AgentConversationIdentity.fromHandoff(request.handoff, request.runId)
            browserBinding = appBrowserSessions.acquireRun(browserKey, request.runId)
            val activeGuiRun = guiControl.openRun(request.runId, runController) { status ->
                acceptEvent(session, AgentEvent.GuiControlChanged(status), archivedEvents, entrySurfaceGuard, checkpointRecorder)
            }
            guiRun = activeGuiRun

            val activeRouter = RunToolRouter(
                appContext = appContext, request = request, session = session, runController = runController,
                env = prepared, runBudgetGuard = runBudgetGuard, grantExpiresAt = ::grantExpiresAt,
                currentPermissions = currentPermissions, entrySurfaceGuard = entrySurfaceGuard,
                guiRun = activeGuiRun, browserKey = browserKey,
                onEvent = { ev -> acceptEvent(session, ev, archivedEvents, entrySurfaceGuard, checkpointRecorder, canonicalRun.runId, originCanonical) },
            )
            router = activeRouter
            toolExecutor = activeRouter.routingExecutor
            toolsBinding = runController.register(activeRouter.routingExecutor::close)
            timing.preparationFinished(prepared.skillContext.installedSkills.size)

            val fallbackProgress = ModelFallbackProgress()
            var committedMidTaskTranscript: List<AgentModelClient.ConversationMessage> = emptyList()
            suspend fun completeWith(originalConfig: AgentModelClient.ModelConfig, retryInOrder: Boolean = false): AgentModelClient.ModelResponse.Text {
                val baseConfig = if (prepared.simpleChatMode) {
                    originalConfig.copy(
                        supportsTools = false, terminalTools = false, browserTools = false,
                        deviceDirectTools = false, deviceSensitiveReadTools = false, deviceSensitiveActionTools = false,
                        subagentTools = false, hostedWebSearchEnabled = false, supportsSearchSuggestions = false,
                    )
                } else originalConfig
                val scheduledGuidance = request.handoff
                    ?.takeIf { it.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE }
                    ?.let { AgentExternalArchivePayload.from(it.payload) }
                    ?.adapterPayload
                    ?.let(io.github.mangi.nexo.fork.tasks.ScheduledTaskRunContext::fromAdapterPayload)
                    ?.buildSystemGuidance(System.currentTimeMillis())
                val basePersonaPrompt = NexoMemoryWorkspace.applyPersona(baseConfig.systemPrompt, prepared.personaStyle)
                val config = baseConfig.copy(
                    systemPrompt = if (scheduledGuidance.isNullOrBlank()) basePersonaPrompt else basePersonaPrompt + "\n\n" + scheduledGuidance,
                )
                activeRouter.resumeMcpContinuationIfNeeded(config)
                prepared.currentModel.set(config)
                session.telemetry?.modelAttempt(config)
                if (!runController.isOnDeviceOnly && activeRouter.plugin2Runtime.store.listOperational().any { rec ->
                        rec.manifest.contributes.hooks.any { it.event == Plugin2HookEvents.AGENT_RUN_STARTED && it.mode == "observe" }
                    }) {
                    runCatching {
                        RuntimeInvocationScope.withControllerSuspend(runController) {
                            withTimeoutOrNull(1_500L) {
                                activeRouter.plugin2Runtime.dispatchObserveHook(
                                    Plugin2HookEvents.AGENT_RUN_STARTED,
                                    JSONObject().put("runId", request.runId).put("model", config.model),
                                )
                            }
                        }
                    }
                }
                val priorCommitted = if (retryInOrder) committedMidTaskTranscript else emptyList()
                val resumeMidTask = priorCommitted.isNotEmpty()
                val resumeHistoryOnly = prepared.recoveredInput != null || request.resumeFromApproval || resumeMidTask
                val baseHistory = prepared.recoveredInput?.messages ?: request.history
                val effectiveHistory = if (resumeMidTask) {
                    val userTurn = if (prepared.recoveredInput == null && !request.resumeFromApproval && request.prompt.isNotBlank()) {
                        listOf(
                            AgentModelClient.ConversationMessage(
                                role = "user",
                                content = request.prompt,
                                messageId = prepared.uiPayload?.promptMessageId(request.runId) ?: "user-${request.runId}",
                                historyRunId = request.runId,
                                onDeviceOnly = runController.isOnDeviceOnly,
                            ),
                        )
                    } else emptyList()
                    baseHistory + userTurn + priorCommitted
                } else baseHistory
                val responseFromModel = AgentModelClient.completeSuspend(
                    config = config,
                    compactionConfig = prepared.compactionConfig,
                    metricsScope = session.telemetry?.scope,
                    sessionId = request.effectiveModelSessionId,
                    operationId = request.runId,
                    initialUserMessageId = prepared.uiPayload?.promptMessageId(request.runId) ?: "user-${request.runId}",
                    initialSourcePluginIds = prepared.uiPayload?.let {
                        it.sourcePluginIds + it.promptSupplement?.sourcePluginIds.orEmpty()
                    }.orEmpty(),
                    initialSourcePluginRequestIds = prepared.uiPayload?.promptSourcePluginRequestIds.orEmpty(),
                    initialSupplementIndex = prepared.uiPayload?.lastSupplementIndex ?: request.handoff?.payload
                        ?.let { AgentExternalArchivePayload.from(it)?.supplements?.maxOfOrNull { s -> s.index } } ?: 0,
                    roleplayContext = prepared.roleplayContext,
                    rewriteReply = request.operation == AgentRuntimeWire.OP_REWRITE_REPLY,
                    compactOnly = request.operation == AgentRuntimeWire.OP_COMPACT,
                    compactionSelection = request.compactionSelection,
                    compactionSelections = request.compactionSelections,
                    onContextSnapshot = { snapshot ->
                        ConversationMemoryPins.forget(prepared.conversationId)
                        val committed = linkContext(snapshot, request, prepared.conversationId, prepared.workflowScopeId)
                        checkpointRecorder?.saveContext(committed)
                        session.updateContext(committed)
                    },
                    onTranscript = { transcript ->
                        val merged = if (priorCommitted.isNotEmpty()) priorCommitted + transcript else transcript
                        committedMidTaskTranscript = merged
                        checkpointRecorder?.saveTranscript(merged)
                        session.updateTranscript(merged)
                    },
                    capabilitiesProvider = { AgentToolCapabilities.capture(appContext) },
                    workflowModeInstruction = prepared.workflowModeInstruction,
                    prompt = if (resumeHistoryOnly) "" else request.prompt,
                    assistantScreenContext = request.assistantScreenContext,
                    toolExecutor = activeRouter.runToolExecutor,
                    images = if (resumeHistoryOnly) emptyList() else request.images,
                    history = effectiveHistory,
                    runController = runController,
                    skillContext = if (prepared.simpleChatMode) SkillContext.EMPTY else prepared.skillContext,
                    memoryContext = prepared.memoryContext,
                    additionalTools = activeRouter.runTools,
                    lazyToolCatalog = if (prepared.simpleChatMode) null else activeRouter.lazyToolCatalog.takeUnless { config.isEmbeddedLocalTextModel() },
                    toolFilter = if (prepared.simpleChatMode) { _ -> JSONArray() } else { schemas ->
                        activeRouter.currentRunToolPolicy().filterSchemas(schemas).let { parentFiltered ->
                            val selected = (activeRouter.selectedSkillPolicy ?: AgentToolPolicy.UNRESTRICTED).filterSchemas(parentFiltered)
                            JSONArray().also { visible ->
                                for (i in 0 until selected.length()) {
                                    val schema = selected.getJSONObject(i)
                                    val name = schema.getJSONObject("function").getString("name")
                                    if (activeRouter.modelToolAvailable(name)) visible.put(schema)
                                }
                            }
                        }
                    },
                    executionContext = if (prepared.simpleChatMode) null else activeRouter.localExecutor.terminalExecutionContext,
                    initialRound = if (retryInOrder) fallbackProgress.lastRound + 1 else 1,
                    resumeToolResult = resumeHistoryOnly,
                    simpleChat = prepared.simpleChatMode,
                    promptScope = prepared.promptScope,
                    runBudget = canonicalRun.budget,
                    budgetGuard = runBudgetGuard,
                    extensions = AgentRunExtensions.NONE,
                    maxParallelAgents = prepared.subagentParallelism,
                    captureModelMedia = { round, files ->
                        RuntimeInvocationScope.withController(runController) {
                            RunArtifactCapture.modelResult(
                                appContext, request.runId, round, files,
                                when {
                                    prepared.meetingId != null -> "meeting"
                                    prepared.conversationId != null -> "conversation"
                                    prepared.taskId != null -> "task"
                                    else -> null
                                },
                                prepared.meetingId ?: prepared.conversationId ?: prepared.taskId,
                            )
                        }
                    },
                    hydrateHistoricalImage = { ref ->
                        io.github.mangi.nexo.agent.model.CrossModelHistoryAdapter.hydrateReference(appContext, ref)
                    },
                ) { event ->
                    if (event is AgentEvent.ToolStarted || event is AgentEvent.ToolFinished) {
                        if (experienceEvents.size >= 100) {
                            experienceTruncated = true
                            experienceEvents.removeAt(0)
                        }
                        experienceEvents.add(event)
                    }
                    fallbackProgress.accept(event)
                    timing.accept(event)
                    acceptEvent(session, event, archivedEvents, entrySurfaceGuard, checkpointRecorder, canonicalRun.runId, originCanonical)
                }
                return if (priorCommitted.isNotEmpty()) {
                    responseFromModel.copy(transcript = priorCommitted + responseFromModel.transcript)
                } else responseFromModel
            }

            executionPhase = "execute"
            val completedResponse = if (prepared.projectReceipt != null ||
                prepared.explicitMemoryCommand && (prepared.explicitMemoryReceipt != null || !prepared.memoryEnabled)
            ) {
                val text = prepared.projectReceipt ?: prepared.explicitMemoryReceipt?.message ?: "未保存：没有取得记忆写入回执。"
                AgentModelClient.ModelResponse.Text(text, transcript = listOf(AgentModelClient.ConversationMessage("assistant", text)))
            } else if (prepared.skillDraftCommand) {
                runController.throwIfCancelled()
                val text = SkillEvolution.requestDraft(appContext, request.runId, prepared.runMemoryScope.key, request.prompt)
                AgentModelClient.ModelResponse.Text(text, transcript = listOf(AgentModelClient.ConversationMessage("assistant", text)))
            } else {
                fun requiresWorkflowTools(): Boolean = prepared.workflowPolicy?.mode in setOf(RunMode.PLAN, RunMode.GOAL)
                if (requiresWorkflowTools() && !request.config.supportsTools) {
                    throw AgentModelFailure("WORKFLOW_TOOLS_REQUIRED", false, "计划和持久目标需要支持工具调用的模型，请切换模型后重试。")
                }
                OrderedModelFallback.run(
                    primary = request.config,
                    trackedFailureType = AgentModelExecutionException::class.java,
                    progress = fallbackProgress.state,
                    eligibleRun = {
                        request.operation == AgentRuntimeWire.OP_CHAT && prepared.recoveredInput == null &&
                            request.handoff?.source in setOf(
                                AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, AgentRuntimeWire.MEETING_HANDOFF_SOURCE, "scheduled_task",
                            ) && !runController.isCancelled &&
                            AgentModelFallbackPolicy.allowsAutomaticAlternate(
                                runController.dataBoundary,
                                request.history,
                                onDeviceOnly = runController.isOnDeviceOnly,
                            )
                    },
                    hasTranscript = { it.transcript.isNotEmpty() },
                    routeRequirements = {
                        val fallbackHistory = if (runController.isOnDeviceOnly) request.history
                        else ChatHistoryPrivacy.cloudHistory(request.history)
                        ModelCandidateRouteRequest(
                            estimatedInputTokens = ContextBudgetPolicy.estimateTextTokens(request.prompt) +
                                ContextBudgetPolicy.estimateTextTokens(request.config.systemPrompt) +
                                ContextBudgetPolicy.estimateMessages(fallbackHistory) +
                                ContextBudgetPolicy.estimateImages(request.images.size),
                            requiredTools = requiresWorkflowTools() || request.config.supportsTools,
                            requiredVision = request.images.isNotEmpty() || request.config.supportsImageInput &&
                                fallbackHistory.any { it.contentJson.contains("image", ignoreCase = true) },
                        )
                    },
                    loadCandidates = { requirements ->
                        withContext(Dispatchers.IO) { NexoModelCatalog.resolveFallbackChain(request.config, requirements) }
                    },
                    onLookupFailure = { failure -> AndroidAgentLogger.warn("Ordered fallback unavailable: type=${failure.safeLogType()}") },
                    onFallback = { attempt ->
                        acceptEvent(
                            session,
                            AgentEvent.ModelRetryScheduled(attempt.previousRound, attempt.index, attempt.count, 0, "fallback_${attempt.failureKind.name.lowercase()}"),
                            archivedEvents, entrySurfaceGuard, checkpointRecorder,
                        )
                    },
                    constrainAlternate = { alternate ->
                        alternate.copy(
                            contextWindow = listOfNotNull(alternate.knownContextWindow, request.config.knownContextWindow).minOrNull(),
                            systemPrompt = request.config.systemPrompt,
                            hostedWebSearchEnabled = alternate.hostedWebSearchEnabled && request.config.hostedWebSearchEnabled,
                        )
                    },
                    allowMidTaskContinuation = true,
                    complete = { cfg, retry -> completeWith(cfg, retry) },
                )
            }

            executionPhase = "finalize"
            response = completedResponse
            val auxiliaryLocalOnly = runController.isOnDeviceOnly ||
                (request.operation == AgentRuntimeWire.OP_CHAT && AuxiliaryHistoryPrivacy.requiresDevice(request.history))
            if (prepared.skillDraftCommand) runCatching {
                SkillEvolution.finishDraft(appContext, request.runId, auxiliaryLocalOnly)
            }.onFailure { AndroidAgentLogger.warn("Skill draft privacy settlement unavailable: type=${it.safeLogType()}") }
            if (prepared.projectReceipt == null && !prepared.explicitMemoryCommand && !prepared.skillDraftCommand &&
                !experienceTruncated && !runController.isCancelled && prepared.roleplayContext == null &&
                request.operation == AgentRuntimeWire.OP_CHAT
            ) {
                if (prepared.trustedMemoryTurn) runCatching {
                    withContext(Dispatchers.IO) {
                        NexoMemoryWorkspace.consumeRunFeedback(
                            appContext, canonicalRun.runId.value,
                            LayeredMemoryRouting.experienceScope(prepared.subjectMemory), request.prompt, experienceEvents, completed = true,
                        )
                    }
                }.onFailure { AndroidAgentLogger.warn("Memory experience capture unavailable: type=${it.safeLogType()}") }
                runCatching {
                    SkillEvolution.capture(
                        appContext, request.runId,
                        SkillEvolution.captureScope(prepared.subjectMemory.project?.key, prepared.runMemoryScope.key, prepared.trustedMemoryTurn && prepared.personalMemoryAllowed),
                        request.prompt, experienceEvents, activeRouter.usedSkillIds.toList(),
                        trustedUserTurn = prepared.trustedMemoryTurn, onDeviceOnly = auxiliaryLocalOnly,
                    )
                }.onFailure { AndroidAgentLogger.warn("Skill experience capture unavailable: type=${it.safeLogType()}") }
            }
            AgentRuntimeWire.RunResult(
                runId = request.runId, ok = true, content = completedResponse.content,
                onDeviceOnly = runController.isOnDeviceOnly, reasoningContent = completedResponse.reasoningContent,
                transcript = completedResponse.transcript,
                contextSnapshot = completedResponse.contextSnapshot?.let { linkContext(it, request, prepared.conversationId, prepared.workflowScopeId) },
                operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
            )
        } catch (suspended: RunSuspendedForApprovalException) {
            suspendedForApproval = true
            val suspendedResult = session.suspendForApproval(suspended.request) { checkpointRecorder?.seal() }
            val gateway = AndroidRunGateway.get(appContext)
            gateway.onApprovalSuspended(canonicalRun.runId, suspended.request)
            originCanonical?.let { origin ->
                gateway.onApprovalSuspended(origin, suspended.request)
                runCatching { RunJournal.get(appContext).commitApprovalSuspended(origin, suspended.request) }
            }
            return Outcome(
                result = suspendedResult, entrySurfaceGuard = entrySurfaceGuard,
                shouldUpdateHost = false, suspendedForApproval = true,
            )
        } catch (throwable: Throwable) {
            ConversationMemoryPins.forget(memoryConversationId)
            cancelled = runController.abortFailure == null && (runController.isCancelled || throwable is AgentRunCancelledException)
            if (!cancelled) {
                AndroidAgentLogger.warnThrottled("runtime_${executionPhase}_${throwable.safeLogType()}") {
                    "Agent runtime failed: phase=$executionPhase type=${throwable.safeLogType()}"
                }
            }
            val modelFailure = throwable as? AgentModelExecutionException
            val failureScopeId = memoryConversationId ?: request.handoff
                ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
                ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }?.takeIf { it.isNotBlank() }
            val pause = (runController.abortFailure as? AgentRunPauseException)?.pause ?: (throwable as? AgentRunPauseException)?.pause
            val failedPolicy = runController.workflowPolicy
            if (failedPolicy != null && failedPolicy.mode !in setOf(RunMode.CHAT, RunMode.SIMPLE)) {
                val code = (throwable as? AgentModelFailure)?.code ?: (modelFailure?.cause as? AgentModelFailure)?.code
                    ?: (runController.abortFailure as? AgentModelFailure)?.code.orEmpty()
                runCatching {
                    GoalPlanNotepadStore.get(appContext).interrupt(
                        failedPolicy, if (cancelled) "用户停止了本次运行" else throwable.message.orEmpty(),
                        budget = "BUDGET" in code, input = code == "WORKFLOW_INPUT_UNANSWERED",
                    )
                }.onFailure { AndroidAgentLogger.warnThrottled("workflow_interruption_save_failed") { "Unable to save workflow interruption" } }
            }
            val message = if (cancelled) "已停止" else pause?.let { (runController.abortFailure as? AgentRunPauseException)?.message }
                ?: throwable.message ?: throwable.javaClass.simpleName
            if (cancelled) {
                AndroidAgentLogger.info("Agent runtime stopped")
            } else {
                val requestFailure = modelFailure?.cause as? AgentModelFailure
                AndroidAgentLogger.error(
                    "Agent runtime failed: type=${throwable.safeLogType()}, model_code=${requestFailure?.code.orEmpty()}, cause_type=${requestFailure?.cause?.safeLogType().orEmpty()}",
                    throwable,
                )
                val event = AgentEvent.RunFailed(message)
                runCatching { acceptEvent(session, event, archivedEvents, entrySurfaceGuard, checkpointRecorder) }
                    .onFailure { checkpointFailure ->
                        AndroidAgentLogger.error("Agent runtime failure checkpoint failed: type=${checkpointFailure.safeLogType()}")
                        session.emit(event)
                    }
            }
            AgentRuntimeWire.RunResult(
                runId = request.runId, ok = false, content = "", error = message,
                failureCode = pause?.let { "A2A_${it.kind}" } ?: (runController.abortFailure as? AgentModelFailure)?.code
                    ?: (modelFailure?.cause as? AgentModelFailure)?.code ?: (throwable as? AgentModelFailure)?.code,
                reasoningContent = modelFailure?.reasoningContent.orEmpty(),
                transcript = modelFailure?.transcript?.takeIf { it.isNotEmpty() } ?: session.transcript,
                contextSnapshot = modelFailure?.contextSnapshot?.let { linkContext(it, request, failureScopeId, failureScopeId) }
                    ?: session.contextSnapshot,
                operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId, pause = pause,
            )
        } finally {
            val activeRecovered = env?.recoveredInput
            if (activeRecovered != null && !suspendedForApproval) {
                runCatching { RecoveredRunInputStore(appContext).use { it.finish(request.runId, response != null) } }
            }
            if (!suspendedForApproval) {
                val preloadedSkill = request.preloadedWorkflowSkill?.takeIf {
                    request.handoff?.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE
                }
                val usageIds = (router?.usedSkillIds.orEmpty() + listOfNotNull(preloadedSkill?.id)).toList()
                val usedSkillsSucceeded = if (usageIds.size == 1 && !experienceTruncated) {
                    SkillRunQuality.outcome(
                        response != null, cancelled || runController.isCancelled, experienceEvents,
                        preloadedSkill != null, preloadedSkill?.tools ?: router?.skillEvidenceTools.orEmpty(),
                    )
                } else null
                runCatching { SkillUsageStore(appContext).recordRun(skillIds = usageIds, successful = usedSkillsSucceeded, runId = request.runId) }
                runCatching { SkillEvolution.recordUse(appContext, request.runId, usageIds, usedSkillsSucceeded) }
            }
            MemoryAutomationCapture.activeRuns.decrementAndGet()
            runCatching { MemoryAutomationSettingsStore.touch(appContext) }
            runCatching { toolsBinding?.close() }
            runCatching { toolExecutor?.close() }
            runCatching { guiRun?.close() }
            runCatching { browserBinding?.close() }
            runCatching { executionDeadline?.close() }
        }

        val settlement = RunSettlement.settleSuspend(
            surface = RunSettlement.Surface.CONVERSATION,
            result = result,
            response = response,
            isTerminal = { session.isTerminal },
            terminalResult = { session.terminalResult },
            succeeded = AgentRuntimeWire.RunResult::ok,
            snapshotRequest = {
                runCatching { snapshotRequest(request) }.getOrElse { failure ->
                    AndroidAgentLogger.error("Agent runtime request snapshot failed: type=${failure.safeLogType()}")
                    request
                }
            },
            complete = { attempted, persist -> session.completeSuspend(attempted, persist) },
            persist = { completed, published -> persistArtifacts(completed, published, AgentRunArchiveStore.snapshot(archivedEvents)) },
            onPersistFailure = { AndroidAgentLogger.error("Agent runtime artifact persistence failed: type=${it.safeLogType()}") },
            sealCheckpoint = { checkpointRecorder?.seal() },
            onSealFailure = { AndroidAgentLogger.error("Agent runtime checkpoint seal failed: type=${it.safeLogType()}") },
            cancelled = cancelled,
            archiveCancelled = { attempted -> persistArtifacts(snapshotRequest(request), attempted, AgentRunArchiveStore.snapshot(archivedEvents)) },
            onCancelArchiveFailure = { AndroidAgentLogger.error("Agent runtime cancelled result persistence failed: type=${it.safeLogType()}") },
        )
        // Terminal cleanup: wipe in-memory OTP vault and per-run approval grants.
        OtpPlaceholderVault.Default.clearRun(request.runId)
        OtpPlaceholderVault.Default.clearRun(canonicalRun.runId.value)
        RunSessionApprovalGrants.clearRun(request.runId)
        RunSessionApprovalGrants.clearRun(canonicalRun.runId.value)
        val finalState = when {
            cancelled -> RunState.CANCELLED
            settlement.result.ok -> RunState.SUCCEEDED
            else -> RunState.FAILED
        }
        val finalType = when (finalState) {
            RunState.CANCELLED -> RunEventType.RUN_CANCELLED
            RunState.SUCCEEDED -> RunEventType.RUN_SUCCEEDED
            else -> RunEventType.RUN_FAILED
        }
        val gateway = AndroidRunGateway.get(appContext)
        gateway.onLiveEvent(canonicalRun.runId, finalState, finalType)
        originCanonical?.let { origin ->
            runCatching {
                RunJournal.get(appContext).commitLinkedTerminal(
                    runId = origin,
                    finalState = finalState,
                    resumedRunId = canonicalRun.runId.value,
                    errorCode = settlement.result.failureCode,
                )
            }
            gateway.onLiveEvent(
                origin,
                finalState,
                finalType,
                JSONObject().put("resumed_run_id", canonicalRun.runId.value).toString(),
            )
        }
        return Outcome(settlement.result, entrySurfaceGuard, settlement.completedRequest, settlement.response, settlement.shouldUpdateHost)
    }

    private fun acceptEvent(
        session: AgentRuntimeSession,
        event: AgentEvent,
        archivedEvents: MutableList<AgentEvent>?,
        entrySurfaceGuard: EntrySurfaceGuard?,
        checkpointRecorder: AgentRunCheckpointRecorder?,
        canonicalRunId: io.github.zhh_lgtm.nexo.kernel.api.RunId? = null,
        originCanonicalRunId: io.github.zhh_lgtm.nexo.kernel.api.RunId? = null,
    ) {
        checkpointRecorder?.accept(event)
        if (!session.emit(event)) return
        AgentRunArchiveStore.record(archivedEvents, event)
        if (canonicalRunId != null || originCanonicalRunId != null) {
            runCatching {
                val gateway = AndroidRunGateway.get(appContext)
                canonicalRunId?.let { gateway.onAgentEvent(it, event) }
                originCanonicalRunId?.let { gateway.onAgentEvent(it, event) }
            }
        }
        if (event is AgentEvent.ModelRetryScheduled) {
            AndroidAgentLogger.warn("Agent runtime event: ${event.toLogLine()}")
        } else if (event !is AgentEvent.AssistantBlockDelta) {
            AndroidAgentLogger.debug { "Agent runtime event: ${event.toLogLine()}" }
        }
        runCatching { onAcceptedEvent(event, entrySurfaceGuard) }
            .onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_event_projection_failed") {
                    "Agent runtime event projection failed: type=${throwable.safeLogType()}"
                }
            }
    }

    private fun linkContext(
        snapshot: AgentContextSnapshot,
        request: AgentRuntimeWire.RunRequest,
        conversationId: String?,
        workflowScopeId: String?,
    ): AgentContextSnapshot {
        val linked = snapshot.copy(operationId = request.runId)
        val scope = workflowScopeId?.takeIf { it.isNotBlank() } ?: return linked
        val workflow = runCatching { GoalPlanNotepadStore.get(appContext).snapshot(scope) }.getOrNull() ?: return linked
        return linked.copy(
            link = AgentContextLink.create(
                runId = request.runId,
                ledgerRunId = NexoRunMapper.canonicalRunId(request.runId).value,
                conversationId = conversationId?.takeIf { it.isNotBlank() } ?: scope,
                scopeId = scope,
                compactedThrough = snapshot.coveredUserTurns,
                messages = snapshot.messages,
                checkpointRef = AgentContextLink.runtimeCheckpointRef(request.runId),
                mode = workflow.mode.name,
                goalId = workflow.goal?.goalId?.value,
                goalRevision = workflow.goal?.revision ?: 0,
                planRevision = workflow.plan?.revision ?: 0,
            ),
        )
    }
}
