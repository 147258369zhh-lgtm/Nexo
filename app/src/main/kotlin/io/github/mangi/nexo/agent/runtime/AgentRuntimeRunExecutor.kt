package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.data.model.ModelPool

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
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.AgentTraceFormatter
import io.github.mangi.nexo.agent.model.BudgetedAgentProvider
import io.github.mangi.nexo.agent.model.AgentRunBudgetGuard
import io.github.mangi.nexo.agent.model.AgentRunExtensions
import io.github.mangi.nexo.agent.model.AuxiliaryHistoryPrivacy
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.plugin2.Plugin2HookEvents
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillUsageStore
import io.github.mangi.nexo.agent.voice.NexoAssistantOverlayService
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.appBrowserSessions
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
            session.controller.onModelAttempt = { session.telemetry?.modelAttempt(it) }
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
            return RunBudgetPolicy.grantExpiry(grantStartedAt, runBudgetGuard.effectiveBudget().hardDurationMs)
        }

        val archivedEvents = AgentRunArchiveStore.createEventBuffer(request.handoff)
        val skillEvidence = SkillRunEvidence()
        var entrySurfaceGuard: EntrySurfaceGuard? = null
        val toolResources = RunToolResources()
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
        var cleanupStop: Exception? = null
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
                onPeerUrls = { urls ->
                    RunPeerPresence.open(appContext, request.runId, urls)?.let(toolResources::retain)
                },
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
                retainDuringSetup = toolResources::retain,
                onEvent = { ev -> publication.acceptEvent(session, ev, archivedEvents, entrySurfaceGuard, checkpointRecorder, canonicalRun.runId, originCanonical) },
            )
            toolResources.replaceLocalExecutor(activeRouter.routingExecutor)
            toolsBinding = runController.register(activeRouter.routingExecutor::close)
            timing.preparationFinished(prepared.skillContext.installedSkills.size)

            runController.modelPool = if (request.operation == AgentRuntimeWire.OP_CHAT &&
                request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE &&
                prepared.meetingId == null && prepared.taskId == null
            ) ModelPool.CHAT else ModelPool.BACKGROUND
            runController.onModelAttempt = { model ->
                prepared.currentModel.set(model)
                session.telemetry?.modelAttempt(model)
            }
            suspend fun completeWith(originalConfig: ModelConfig, prompt: String = request.prompt): io.github.mangi.nexo.agent.model.AgentModelResponse.Text {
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
                val config = DocumentExtractionSettings.apply(
                    appContext, baseConfig, prepared.conversationId, prepared.trustedMemoryTurn,
                ).copy(systemPrompt = if (scheduledGuidance.isNullOrBlank()) basePersonaPrompt else basePersonaPrompt + "\n\n" + scheduledGuidance)
                activeRouter.resumeMcpContinuationIfNeeded(config)
                prepared.currentModel.set(config)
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
                    }.onFailure {
                        if (it is kotlinx.coroutines.CancellationException || it is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw it
                    }
                }
                val resumeHistoryOnly = prepared.recoveredInput != null || request.resumeFromApproval
                val effectiveHistory = prepared.recoveredInput?.messages ?: request.history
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
                        checkpointRecorder?.saveTranscript(transcript)
                        session.updateTranscript(transcript)
                    },
                    capabilitiesProvider = { toolCapabilities.capture(appContext) },
                    workflowModeInstruction = prepared.workflowModeInstruction,
                    prompt = if (resumeHistoryOnly) "" else prompt,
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
                    executionContext = if (prepared.simpleChatMode) null else {
                        val terminal = activeRouter.localExecutor.terminalExecutionContext
                        val workspace = prepared.projectWorkspace
                        if (workspace == null || !currentPermissions().terminalTools) terminal else {
                            val guidance = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { workspace.rootGuidance() }
                            terminal.copy(projectGuidance = guidance)
                        }
                    },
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
                    timing.accept(event)
                    publication.acceptEvent(session, event, archivedEvents, entrySurfaceGuard, checkpointRecorder, canonicalRun.runId, originCanonical)
                }
                return responseFromModel
            }

            executionPhase = "execute"
            val uiPayload = prepared.uiPayload
            val macroName = if (request.operation == AgentRuntimeWire.OP_CHAT &&
                request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE &&
                canonicalRun.source == io.github.zhh_lgtm.nexo.kernel.api.RunSource.CHAT &&
                canonicalRun.mode == io.github.zhh_lgtm.nexo.kernel.api.RunMode.CHAT &&
                canonicalRun.parentRunId == null && canonicalRun.taskId == null && canonicalRun.goalId == null &&
                prepared.recoveredInput == null && !request.resumeFromApproval && request.resumedFromRunId == null &&
                !prepared.simpleChatMode && prepared.roleplayContext == null && prepared.meetingId == null &&
                prepared.taskId == null && prepared.trustedMemoryTurn && request.images.isEmpty() &&
                uiPayload != null && uiPayload.sourcePluginIds.isEmpty() && uiPayload.sourcePluginRequestIds.isEmpty() &&
                uiPayload.promptSupplement == null && uiPayload.supplements.isEmpty() &&
                uiPayload.workflowCommand == null && !uiPayload.reviewRequested
            ) PhoneMacroDirectCommand.parse(request.prompt) else null
            val completedResponse = if (prepared.projectReceipt != null ||
                prepared.explicitMemoryCommand && (prepared.explicitMemoryReceipt != null || !prepared.memoryEnabled)
            ) {
                val text = prepared.projectReceipt ?: prepared.explicitMemoryReceipt?.message ?: "未保存：没有取得记忆写入回执。"
                io.github.mangi.nexo.agent.model.AgentModelResponse.Text(text, transcript = listOf(ConversationMessage("assistant", text)))
            } else if (prepared.skillDraftCommand) {
                runController.throwIfCancelled()
                val text = SkillEvolution.requestDraft(appContext, request.runId, prepared.runMemoryScope.key, request.prompt)
                io.github.mangi.nexo.agent.model.AgentModelResponse.Text(text, transcript = listOf(ConversationMessage("assistant", text)))
            } else if (macroName != null) {
                val receipt = activeRouter.replayUserPhoneMacro(macroName)
                val outcome = PhoneMacroDirectCommand.outcome(receipt.content)
                if (outcome.fallbackPrompt != null) {
                    completeWith(request.config, "${request.prompt}\n\n${outcome.fallbackPrompt}")
                } else {
                    val text = outcome.text
                    io.github.mangi.nexo.agent.model.AgentModelResponse.Text(text, transcript = listOf(ConversationMessage("assistant", text)))
                }
            } else {
                completeWith(request.config)
            }

            executionPhase = "finalize"
            response = completedResponse
            val owner = prepared.meetingId ?: prepared.conversationId
            if (owner != null && request.operation == AgentRuntimeWire.OP_CHAT && !runController.isCancelled) {
                runCatching {
                    io.github.mangi.nexo.data.repository.ChatArtifactVersions.capture(
                        appContext, request.runId, if (prepared.meetingId != null) "meeting" else "conversation",
                        owner, completedResponse.content,
                    )
                }.onFailure { reportAuxiliaryFailure("Local canvas indexing", it) }
            }
            val auxiliaryLocalOnly = runController.isOnDeviceOnly ||
                (request.operation == AgentRuntimeWire.OP_CHAT && AuxiliaryHistoryPrivacy.requiresDevice(request.history))
            if (prepared.skillDraftCommand) runCatching {
                SkillEvolution.finishDraft(appContext, request.runId, auxiliaryLocalOnly)
            }.onFailure { reportAuxiliaryFailure("Skill draft privacy settlement", it) }
            if (macroName == null && prepared.projectReceipt == null && !prepared.explicitMemoryCommand && !prepared.skillDraftCommand &&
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
                }.onFailure { reportAuxiliaryFailure("Memory experience capture", it) }
                runCatching {
                    SkillEvolution.capture(
                        appContext, request.runId,
                        SkillEvolution.captureScope(prepared.subjectMemory.project?.key, prepared.runMemoryScope.key, prepared.trustedMemoryTurn && prepared.personalMemoryAllowed),
                        request.prompt, skillEvidence.events, skillEvidence.usedIds,
                        trustedUserTurn = prepared.trustedMemoryTurn, onDeviceOnly = auxiliaryLocalOnly,
                    )
                }.onFailure { reportAuxiliaryFailure("Skill experience capture", it) }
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
            runController.closeCredentials()
            toolResources.retainAll(toolsBinding, guiRun, browserBinding, executionDeadline)
            MemoryAutomationCapture.activeRuns.decrementAndGet()
            cleanupStop = toolResources.cleanup(
                { toolResources.close() },
                {
                    val activeRecovered = env?.recoveredInput
                    if (activeRecovered != null && !suspendedForApproval) {
                        RecoveredRunInputStore(appContext).use { it.finish(request.runId, response != null) }
                    }
                },
                {
                    if (!suspendedForApproval) {
                        skillEvidence.recordUsage(
                            request, response != null, interrupted = { cancelled || runController.isCancelled },
                            recordLocal = { ids, success ->
                                SkillUsageStore(appContext).recordRun(skillIds = ids, successful = success, runId = request.runId)
                            },
                            recordEvolution = { ids, success -> SkillEvolution.recordUse(appContext, request.runId, ids, success) },
                        )
                    }
                },
                { MemoryAutomationSettingsStore.touch(appContext) },
            )
            if (suspendedForApproval) cleanupStop?.let { throw it }
        }

        return withContext(kotlinx.coroutines.NonCancellable) {
            publication.settle(
                session, request, canonicalRun.runId, originCanonical, result, response, cancelled,
                archivedEvents, checkpointRecorder, entrySurfaceGuard,
            )
        }.also { cleanupStop?.let { failure -> throw failure } }
    }

    private fun reportAuxiliaryFailure(operation: String, failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException ||
            failure is io.github.zhh_lgtm.nexo.run.RunStopSignal || failure is Error
        ) throw failure
        AndroidAgentLogger.warn("$operation unavailable: type=${failure.safeLogType()}")
    }
}
