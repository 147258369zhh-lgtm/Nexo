package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.skill.SkillRunEvidence
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.device.toolCapabilities
import android.content.Context
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.memory.ConversationMemoryPins
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.agent.memory.consumeRunFeedback
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentModelExecutionException
import io.github.mangi.nexo.agent.model.AgentModelFallbackPolicy
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.AgentTraceFormatter
import io.github.mangi.nexo.agent.model.BudgetedAgentProvider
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
import io.github.mangi.nexo.agent.skill.SkillUsageStore
import io.github.mangi.nexo.agent.voice.NexoAssistantOverlayService
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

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
    onAcceptedEvent: (AgentEvent, EntrySurfaceGuard?) -> Unit,
    private val persistArtifacts: suspend (
        AgentRuntimeWire.RunRequest,
        AgentRuntimeWire.RunResult,
        List<AgentEvent>,
    ) -> Unit,
    private val modelTaskProvider: (ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
) {
    private val appContext = context.applicationContext ?: context
    private val publication = RuntimeRunPublication<EntrySurfaceGuard>(
        gateway = { runtimeGateway(appContext) },
        journal = { RunJournal.get(appContext) },
        workflow = { GoalPlanNotepadStore.get(appContext) },
        archive = AgentRunArchiveStore,
        logger = AndroidAgentLogger,
        warnThrottled = { key, message -> AndroidAgentLogger.warnThrottled(key, message = message) },
        onAcceptedEvent = onAcceptedEvent,
        snapshotRequest = snapshotRequest,
        persistArtifacts = persistArtifacts,
        clearOtp = { OtpPlaceholderVault.Default.clearRun(it) },
        clearGrants = RunSessionApprovalGrants::clearRun,
    )

    suspend fun execute(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
    ): RuntimeExecutionOutcome<EntrySurfaceGuard> {
        if (RunProcessingConstraint.fromRequest(request)) session.controller.requireOnDeviceProcessing()
        if (request.operation == AgentRuntimeWire.OP_DIRECT_MEDIA) {
            return DirectMediaRunExecutor(
                appContext = appContext,
                snapshotRequest = snapshotRequest,
                acceptEvent = { s, e, cp -> publication.acceptEvent(s, e, null, null, cp) },
                persistArtifacts = persistArtifacts,
            ).execute(session, request)
        }
        if (request.operation == AgentRuntimeWire.OP_MODEL_TASK) {
            val task = ModelTaskRunExecutor<AgentRunController>(
                modelTaskProvider = { BudgetedAgentProvider.wrap(modelTaskProvider(it)) },
                traceFormatter = ::AgentTraceFormatter,
                acceptEvent = { event -> publication.acceptEvent(session, event, null, null, null) },
                persistArtifacts = persistArtifacts,
            ).execute(session, request)
            return RuntimeExecutionOutcome(task.result, null, task.completedRequest, task.response, task.shouldUpdateHost)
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
        val originCanonical = publication.originId(request.resumedFromRunId, canonicalRun.runId)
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
        val skillEvidence = SkillRunEvidence()
        var entrySurfaceGuard: EntrySurfaceGuard? = null
        var toolExecutor: AutoCloseable? = null
        var toolsBinding: AutoCloseable? = null
        var guiRun: GuiControlCoordinator.RunControl? = null
        var browserBinding: AutoCloseable? = null
        var response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text? = null
        var cancelled = false
        var suspendedForApproval = false
        var checkpointRecorder: AgentRunCheckpointRecorder? = null
        var executionDeadline: AutoCloseable? = null
        var env: PreparedRunEnvironment? = null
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
            checkpointRecorder = AgentRunCheckpointRecorder.create(appContext, request, io.github.mangi.nexo.NexoApp.scopeFor(appContext))
            entrySurfaceGuard = EntrySurfaceGuard.from(
                handoff = request.handoff,
                logger = AndroidAgentLogger,
                applicationId = BuildConfig.APPLICATION_ID,
                client = { AgentAccessibilityBridge.client() },
                nexoVoiceSurfaceDismissal = { NexoAssistantOverlayService.dismissForForegroundOperation(appContext) },
            )
            val browserKey = AgentConversationIdentity.fromHandoff(request.handoff, request.runId)
            browserBinding = appBrowserSessions.acquireRun(browserKey, request.runId)
            val activeGuiRun = guiControl.openRun(request.runId, runController) { status ->
                publication.acceptEvent(session, AgentEvent.GuiControlChanged(status), archivedEvents, entrySurfaceGuard, checkpointRecorder)
            }
            guiRun = activeGuiRun

            val activeRouter = RunToolRouter(
                appContext = appContext, request = request, session = session, runController = runController,
                env = prepared, runBudgetGuard = runBudgetGuard, grantExpiresAt = ::grantExpiresAt,
                currentPermissions = currentPermissions, entrySurfaceGuard = entrySurfaceGuard,
                guiRun = activeGuiRun, browserKey = browserKey,
                skillEvidence = skillEvidence,
                onEvent = { ev -> publication.acceptEvent(session, ev, archivedEvents, entrySurfaceGuard, checkpointRecorder, canonicalRun.runId, originCanonical) },
            )
            toolExecutor = activeRouter.routingExecutor
            toolsBinding = runController.register(activeRouter.routingExecutor::close)
            timing.preparationFinished(prepared.skillContext.installedSkills.size)

            val fallbackProgress = ModelFallbackProgress()
            var committedMidTaskTranscript: List<ConversationMessage> = emptyList()
            suspend fun completeWith(originalConfig: ModelConfig, retryInOrder: Boolean = false): io.github.mangi.nexo.agent.model.AgentModelResponse.Text {
                val baseConfig = if (prepared.simpleChatMode) {
                    originalConfig.copy(
                        supportsTools = false, terminalTools = false, browserTools = false,
                        deviceDirectTools = false, deviceSensitiveReadTools = false, deviceSensitiveActionTools = false,
                        subagentTools = false, hostedWebSearchEnabled = false, supportsSearchSuggestions = false,
                    )
                } else originalConfig
                val config = baseConfig.copy(systemPrompt = NexoMemoryWorkspace.applyPersona(baseConfig.systemPrompt, prepared.personaStyle))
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
                            ConversationMessage(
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
                        val committed = publication.linkContext(snapshot, request, prepared.conversationId, prepared.workflowScopeId)
                        checkpointRecorder?.saveContext(committed)
                        session.updateContext(committed)
                    },
                    onTranscript = { transcript ->
                        val merged = if (priorCommitted.isNotEmpty()) priorCommitted + transcript else transcript
                        committedMidTaskTranscript = merged
                        checkpointRecorder?.saveTranscript(merged)
                        session.updateTranscript(merged)
                    },
                    capabilitiesProvider = { toolCapabilities.capture(appContext) },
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
                    lazyToolCatalog = if (prepared.simpleChatMode) null else activeRouter.lazyToolCatalog,
                    toolFilter = activeRouter.access::filterSchemas,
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
                        io.github.mangi.nexo.agent.model.HistoricalImageLoader.hydrateReference(appContext, ref)
                    },
                ) { event ->
                    skillEvidence.accept(event)
                    fallbackProgress.accept(event)
                    timing.accept(event)
                    publication.acceptEvent(session, event, archivedEvents, entrySurfaceGuard, checkpointRecorder, canonicalRun.runId, originCanonical)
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
                io.github.mangi.nexo.agent.model.AgentModelResponse.Text(text, transcript = listOf(ConversationMessage("assistant", text)))
            } else if (prepared.skillDraftCommand) {
                runController.throwIfCancelled()
                val text = SkillEvolution.requestDraft(appContext, request.runId, prepared.runMemoryScope.key, request.prompt)
                io.github.mangi.nexo.agent.model.AgentModelResponse.Text(text, transcript = listOf(ConversationMessage("assistant", text)))
            } else {
                // Prose proposals and text goals are valid on models without function calling.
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
                            requiredTools = request.config.supportsTools,
                            requiredVision = request.images.isNotEmpty() || request.config.supportsImageInput &&
                                fallbackHistory.any { it.contentJson.contains("image", ignoreCase = true) },
                        )
                    },
                    loadCandidates = { requirements ->
                        withContext(Dispatchers.IO) { NexoModelCatalog.resolveFallbackChain(request.config, requirements) }
                    },
                    onLookupFailure = { failure -> AndroidAgentLogger.warn("Ordered fallback unavailable: type=${failure.safeLogType()}") },
                    onFallback = { attempt ->
                        publication.acceptEvent(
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
                !skillEvidence.truncated && !runController.isCancelled && prepared.roleplayContext == null &&
                request.operation == AgentRuntimeWire.OP_CHAT
            ) {
                if (prepared.trustedMemoryTurn) runCatching {
                    withContext(Dispatchers.IO) {
                        NexoMemoryWorkspace.consumeRunFeedback(
                            appContext, canonicalRun.runId.value,
                            LayeredMemoryRouting.experienceScope(prepared.subjectMemory), request.prompt, skillEvidence.events, completed = true,
                        )
                    }
                }.onFailure { AndroidAgentLogger.warn("Memory experience capture unavailable: type=${it.safeLogType()}") }
                runCatching {
                    SkillEvolution.capture(
                        appContext, request.runId,
                        SkillEvolution.captureScope(prepared.subjectMemory.project?.key, prepared.runMemoryScope.key, prepared.trustedMemoryTurn && prepared.personalMemoryAllowed),
                        request.prompt, skillEvidence.events, skillEvidence.usedIds,
                        trustedUserTurn = prepared.trustedMemoryTurn, onDeviceOnly = auxiliaryLocalOnly,
                    )
                }.onFailure { AndroidAgentLogger.warn("Skill experience capture unavailable: type=${it.safeLogType()}") }
            }
            AgentRuntimeWire.RunResult(
                runId = request.runId, ok = true, content = completedResponse.content,
                onDeviceOnly = runController.isOnDeviceOnly, reasoningContent = completedResponse.reasoningContent,
                transcript = completedResponse.transcript,
                contextSnapshot = completedResponse.contextSnapshot?.let { publication.linkContext(it, request, prepared.conversationId, prepared.workflowScopeId) },
                operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
            )
        } catch (suspended: RunSuspendedForApprovalException) {
            val suspendedResult = session.suspendForApproval(suspended.request) { checkpointRecorder?.seal() }
            suspendedForApproval = true
            return publication.suspended(
                canonicalRun.runId, originCanonical, suspended.request, suspendedResult, entrySurfaceGuard,
            )
        } catch (throwable: Throwable) {
            ConversationMemoryPins.forget(memoryConversationId)
            cancelled = runController.abortFailure == null && (runController.isCancelled || throwable is AgentRunCancelledException)
            publication.failed(
                session, request, throwable, cancelled, executionPhase, memoryConversationId,
                archivedEvents, entrySurfaceGuard, checkpointRecorder,
            )
        } finally {
            val activeRecovered = env?.recoveredInput
            if (activeRecovered != null && !suspendedForApproval) {
                runCatching { RecoveredRunInputStore(appContext).use { it.finish(request.runId, response != null) } }
            }
            if (!suspendedForApproval) {
                skillEvidence.recordUsage(
                    request, response != null, interrupted = { cancelled || runController.isCancelled },
                    recordLocal = { ids, success ->
                        SkillUsageStore(appContext).recordRun(skillIds = ids, successful = success, runId = request.runId)
                    },
                    recordEvolution = { ids, success -> SkillEvolution.recordUse(appContext, request.runId, ids, success) },
                )
            }
            MemoryAutomationCapture.activeRuns.decrementAndGet()
            runCatching { MemoryAutomationSettingsStore.touch(appContext) }
            runCatching { toolsBinding?.close() }
            runCatching { toolExecutor?.close() }
            runCatching { guiRun?.close() }
            runCatching { browserBinding?.close() }
            runCatching { executionDeadline?.close() }
        }

        return withContext(kotlinx.coroutines.NonCancellable) {
            publication.settle(
                session, request, canonicalRun.runId, originCanonical, result, response, cancelled,
                archivedEvents, checkpointRecorder, entrySurfaceGuard,
            )
        }
    }
}
