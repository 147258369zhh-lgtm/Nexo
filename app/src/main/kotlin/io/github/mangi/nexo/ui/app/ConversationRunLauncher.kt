package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AutomaticTitleGenerator
import io.github.mangi.nexo.agent.model.AuxiliaryHistoryPrivacy
import io.github.mangi.nexo.agent.model.ChatHistoryPrivacy
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ConversationContextWindowPolicy
import io.github.mangi.nexo.agent.model.LongMessagePromptOptimization
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.PromptTemplateStore
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.roleplay.CharacterCardCodec
import io.github.mangi.nexo.agent.runtime.AgentExecutionPort
import io.github.mangi.nexo.agent.runtime.AgentExecutionService
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.AgentUiHandoffPayload
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.agent.runtime.RuntimeModelTaskKind
import io.github.mangi.nexo.agent.runtime.RuntimeModelTasks
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.ModelCandidatePurpose
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.ToolBoundaryPreferencesStore
import io.github.mangi.nexo.data.repository.CharacterRepository
import io.github.mangi.nexo.data.repository.ConversationBranchSetupCoordinator
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.ui.model.PendingImageUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.kernel.api.FileReferenceKind
import io.github.zhh_lgtm.nexo.run.ChatRunStartupPolicy
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * Narrow run-launch collaborator extracted from AgentAppState: handles foreground/background run
 * submission, direct media actions, long-message prompt optimization, model candidate routing,
 * and local fallback invocation.
 */
internal class ConversationRunLauncher(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val prepareRuntimeConfig: suspend (String?) -> ModelConfig?,
    private val sessionStore: SessionBranchStore,
    private val streamStore: ConversationStreamStore,
    private val modelStore: ModelToolSelectionStore,
    private val composerStore: ComposerDraftStore,
    private val searchArchiveStore: ConversationSearchArchiveStore,
) {
    /** One-shot media command; the chat model and workflow binding are not changed. */
    fun sendDirectMedia(submittedText: String, action: RuntimeDirectMediaActions.Action): Boolean {
        val state = sessionStore.homeState
        val prompt = submittedText.trim()
        val originalId = sessionStore.selectedConversationId
        val firstDraft = isFirstOrdinaryDraft(originalId, state)
        val query = action is RuntimeDirectMediaActions.Action.Status
        if (!state.isConversationLoaded || state.isStreaming || state.isCompacting || state.messageEdit != null ||
            originalId in streamStore.pendingConversationDeletes || originalId?.isReadOnlyExternalArchiveConversation() == true
        ) return false
        if (query && originalId == null || !query && (state.pendingImages.isNotEmpty() ||
                state.pendingFileReferences.isNotEmpty() || prompt.isBlank())
        ) return false
        if (action is RuntimeDirectMediaActions.Action.Image &&
            OnlineImageGeneration.boundCandidate(modelStore.currentProviders(), edit = action.artifactId != null, binding = action.selection) == null
        ) {
            NexoNotice.show(appContext, "所选图片模型已不可用，请重新选择。", NexoNotice.SHORT)
            return false
        }
        if (originalId == null && (action is RuntimeDirectMediaActions.Action.Image && action.artifactId != null ||
                action is RuntimeDirectMediaActions.Action.Video && action.artifactId != null)
        ) return false
        val conversationId = originalId ?: newConversationId()
        val request = try {
            RuntimeDirectMediaActions.request(action, prompt, ConversationSubject.chat(conversationId)).copy(
                onDeviceOnly = ToolBoundaryPreferencesStore.processingScope(appContext) ==
                    ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY ||
                    LongMessagePromptOptimization.requiresLocalProcessing(prompt),
            )
        } catch (_: IllegalArgumentException) {
            NexoNotice.show(appContext, "媒体请求超出可提交范围。", NexoNotice.SHORT)
            return false
        }
        var defaultBinding: PromptTemplateStore.SubmissionBinding? = null
        if (!query && (originalId == null || firstDraft)) {
            val target = PromptTarget.conversation(conversationId)
            val previous = PromptInjectionStore.binding(target)
            if (!PromptInjectionStore.bindNewConversationDefault(conversationId)) {
                NexoNotice.show(appContext, "无法保存新会话的默认提示词。", NexoNotice.SHORT)
                return false
            }
            val current = PromptInjectionStore.binding(target)
            if (previous == null && current != null) {
                defaultBinding = PromptTemplateStore.SubmissionBinding(current, null)
            }
        }
        if (originalId == null) {
            sessionStore.setSelectedConversationId(conversationId)
            composerStore.markDraftLoaded(ConversationSubject.chat(conversationId))
        }
        val previousTitle = sessionStore.conversationTitles[conversationId]
        if (previousTitle.isNullOrBlank()) {
            sessionStore.putConversationTitle(
                conversationId,
                sessionStore.uniqueConversationTitle(sessionStore.defaultConversationTitle(prompt, emptyList()), conversationId),
            )
        }
        searchArchiveStore.setSelectedConversationId(conversationId)
        val userMessage = UserMessageUi(
            id = "user-${request.runId}",
            content = if (query) action.label else "${action.label}：$prompt",
        )
        val accepted = launchConversationRun(
            RunLaunchParams(
                conversationId = conversationId,
                runId = request.runId,
                prompt = request.prompt,
                images = emptyList(),
                history = state.history,
                userHistoryMessage = if (query) null else AgentConversationCodec.durableUserMessage(
                    text = userMessage.content,
                    images = emptyList(),
                ).copy(messageId = userMessage.id),
                messages = state.messages + userMessage,
                state = if (query) state else state.copy(input = ""),
                reasoningEffort = ReasoningEffort.OFF,
                operation = request.operation,
                directMediaRequest = request,
            ),
        )
        if (accepted) {
            if (originalId == null) {
                composerStore.clearDraft(ConversationSubject.chat(null))
            }
        } else if (originalId == null || firstDraft) {
            if (originalId == null) {
                sessionStore.setSelectedConversationId(null)
                searchArchiveStore.setSelectedConversationId(null)
                composerStore.forgetDraftLoaded(ConversationSubject.chat(conversationId))
            }
            if (previousTitle == null) sessionStore.removeConversationTitle(conversationId)
            else sessionStore.putConversationTitle(conversationId, previousTitle)
            if (defaultBinding != null && !PromptInjectionStore.rollbackSubmission(defaultBinding)) {
                AndroidAgentLogger.warn("Direct media prompt binding rollback failed")
            }
        }
        return accepted
    }

    fun continueWorkflow(command: io.github.mangi.nexo.agent.runtime.WorkflowCommand): Boolean {
        val state = sessionStore.homeState
        if (sessionStore.selectedConversationId != command.conversation || !state.isConversationLoaded ||
            state.isStreaming || state.isCompacting || state.messageEdit != null ||
            state.workflowMode == WorkflowMode.SIMPLE || command.conversation.isReadOnlyExternalArchiveConversation()
        ) return false
        // The button targets a snapshot, never the draft, attachments or an inferred recent task.
        return launchConversationRun(RunLaunchParams(
            conversationId = command.conversation,
            runId = "run-${java.util.UUID.randomUUID()}",
            prompt = if (command.mode == io.github.zhh_lgtm.nexo.kernel.api.RunMode.PLAN)
                "按此计划执行" else "继续目标",
            workflowCommand = command,
            history = state.history,
            userHistoryMessage = null,
            messages = state.messages,
            state = state,
            images = emptyList(),
            reasoningEffort = state.reasoningEffort,
            inheritedOnDeviceOnly = state.history.any { it.onDeviceOnly == true },
        ))
    }

    fun launchConversationRun(params: RunLaunchParams): Boolean {
        val conversationId = params.conversationId
        val runId = params.runId
        val prompt = params.prompt
        val images = params.images
        val history = params.history
        val userHistoryMessage = params.userHistoryMessage
        val messages = params.messages
        val state = params.state
        val reasoningEffort = params.reasoningEffort
        val operation = params.operation
        val rewriteTargetMessageId = params.rewriteTargetMessageId
        val directMediaRequest = params.directMediaRequest

        require((operation == AgentRuntimeWire.OP_DIRECT_MEDIA) == (directMediaRequest != null))
        if (conversationId in streamStore.pendingConversationDeletes || conversationId in streamStore.pendingGoalEdits ||
            !streamStore.runStore.register(runId, conversationId)
        ) return false
        val submissionController = AgentRunController()
        val originalText = params.promptOptimizationSource ?: userHistoryMessage
            ?.takeIf { operation == AgentRuntimeWire.OP_CHAT }
            ?.let { AgentFileReferencePromptCodec.parse(prompt).request }
        val localBoundaryApplies = operation != AgentRuntimeWire.OP_COMPACT &&
            ToolBoundaryPreferencesStore.processingScope(appContext) == ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY
        if (localBoundaryApplies ||
            params.inheritedOnDeviceOnly || directMediaRequest?.onDeviceOnly == true ||
            originalText?.let(LongMessagePromptOptimization::requiresLocalProcessing) == true
        ) {
            submissionController.requireOnDeviceProcessing()
        }
        val persistedUser = userHistoryMessage?.copy(
            historyRunId = runId,
            onDeviceOnly = submissionController.isOnDeviceOnly,
            sourcePluginIds = params.sourcePluginIds,
            sourcePluginRequestIds = params.sourcePluginRequestIds,
        )
        streamStore.runStore.registerLocalCancellation(runId, submissionController::cancel)
        val runModelId = modelStore.effectiveModelId(state)
        val titleFallback = streamStore.autoTitleFallbacks[conversationId]?.takeIf {
            operation == AgentRuntimeWire.OP_CHAT && userHistoryMessage != null && state.roleplay == null &&
                state.workflowMode in setOf(WorkflowMode.CHAT, WorkflowMode.SIMPLE) &&
                !conversationId.isReadOnlyExternalArchiveConversation()
        }

        sessionStore.updateConversation(
            conversationId,
            state.copy(
                isStreaming = true,
                history = if (operation == AgentRuntimeWire.OP_REWRITE_REPLY) state.history else history + listOfNotNull(persistedUser),
                journal = state.journal.ifEmpty { state.history } + listOfNotNull(persistedUser),
                isCompacting = operation == AgentRuntimeWire.OP_COMPACT,
                messages = messages,
                messageEdit = null,
            ),
        )
        streamStore.publishStreamState()
        searchArchiveStore.refreshConversationSummaries()
        val initialPersistence = sessionStore.persistConversations()

        val leaseId = "prepare:$runId"
        var leased = false
        ChatRunStartupPolicy.start(
            scope = scope,
            worker = Dispatchers.IO,
            observe = { job -> streamStore.runStore.observe(runId, job) },
            acquireLease = {
                if (RootAccess.isGranted) true else {
                    leased = AgentExecutionService.acquire(appContext, leaseId) {
                        scope.launch(Dispatchers.Main.immediate) {
                            if (runId in streamStore.runStore.observedRunIds) streamStore.stopRun(runId)
                        }
                    }
                    leased
                }
            },
            releaseLease = { if (leased) AgentExecutionService.release(leaseId) },
            leaseDenied = {
                streamStore.applyRunResult(
                    runId,
                    AgentRuntimeWire.RunResult(
                        runId = runId, ok = false, content = "",
                        error = appContext.getString(R.string.capability_background_failed),
                    ),
                    failedBeforeDispatch = operation == AgentRuntimeWire.OP_CHAT,
                )
            },
            awaitSave = { initialPersistence.await() },
            saveFailed = {
                withContext(Dispatchers.Main) {
                    streamStore.applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId = runId, ok = false, content = "",
                            error = appContext.getString(R.string.conversation_persistence_failed),
                        ),
                        failedBeforeDispatch = operation == AgentRuntimeWire.OP_CHAT,
                    )
                }
            },
            onFailure = { failure, runtimeRequested ->
                AndroidAgentLogger.warn("Conversation submission failed: type=${failure.safeLogType()}")
                withContext(Dispatchers.Main) {
                    streamStore.applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId = runId, ok = false, content = "",
                            error = if (submissionController.isUserCancelled) "已停止" else if (runtimeRequested)
                                "任务连接或结果处理异常，请重新打开会话核对已保存的结果，勿直接重复执行。"
                            else "任务准备失败，请检查模型和会话配置后重试。",
                            contextSnapshotRef = if (runtimeRequested) runId else "",
                            operation = operation, rewriteTargetMessageId = rewriteTargetMessageId,
                        ),
                        failedBeforeDispatch = !runtimeRequested && operation == AgentRuntimeWire.OP_CHAT,
                    )
                }
            },
        ) prepare@{
            if (directMediaRequest != null) {
                if (!ConversationBranchSetupCoordinator.ensure(appContext, conversationId)) {
                    withContext(Dispatchers.Main) {
                        streamStore.applyRunResult(
                            runId,
                            AgentRuntimeWire.RunResult(
                                runId, false, "",
                                appContext.getString(R.string.branch_setup_required),
                                operation = operation,
                            ),
                        )
                    }
                    return@prepare
                }
                val result = runInterruptible {
                    toRuntime(submissionController::throwIfStopped) {
                        AgentExecutionPort.run(
                            appContext, directMediaRequest,
                            onEvent = { event -> streamStore.enqueueRunEvent(runId, event) },
                            controller = submissionController,
                        )
                    }
                }
                withContext(Dispatchers.Main) {
                    streamStore.applyRunResult(runId, result, acknowledgeRuntimeResult = true)
                }
                return@prepare
            }
            state.roleplay?.let { binding ->
                try {
                    CharacterRepository.initialize(appContext)
                    CharacterRepository.get(binding.characterId)?.let { profile ->
                        val updatedBinding = binding.copy(
                            cardSnapshotJson = CharacterCardCodec.encodeJson(profile.card),
                            characterName = profile.card.name,
                            avatarPath = profile.avatarPath,
                        )
                        val saved = withContext(Dispatchers.Main) {
                            sessionStore.refreshCharacterForRun(conversationId, runId, binding, updatedBinding)
                        }?.await()
                        check(saved == true) { "无法保存角色会话设定" }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("character_run_prepare_failed") {
                        "Character preparation failed: type=${failure.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        streamStore.applyRunResult(
                            runId,
                            AgentRuntimeWire.RunResult(
                                runId, false, "", "无法读取或保存角色设定，请重试。",
                                operation = operation, rewriteTargetMessageId = rewriteTargetMessageId,
                            ),
                            failedBeforeDispatch = operation == AgentRuntimeWire.OP_CHAT,
                        )
                    }
                    return@prepare
                }
            }
            val permittedReasoningEffort = modelStore.resolveRunReasoningEffort(runModelId, reasoningEffort)
            val toggles = modelStore.readToolTogglesForRun()
            submissionController.throwIfStopped()
            val pinnedModel = !state.modelId.isNullOrBlank() && state.modelId == runModelId
            val selectedConfig = if (pinnedModel) prepareRuntimeConfig(runModelId) else null
            val config = (selectedConfig ?: NexoModelCatalog.currentPrimaryRuntimeConfig())?.copy(
                terminalTools = toggles.terminalTools,
                browserTools = toggles.browserTools,
                deviceDirectTools = toggles.deviceDirectTools,
                deviceSensitiveReadTools = toggles.deviceSensitiveReadTools,
                deviceSensitiveActionTools = toggles.deviceSensitiveActionTools,
                subagentTools = toggles.subagentTools,
                thinkingEnabled = permittedReasoningEffort.enablesReasoning,
                reasoningEffort = permittedReasoningEffort,
            )
            submissionController.throwIfStopped()
            if (config == null) {
                withContext(Dispatchers.Main) {
                    streamStore.applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId = runId, ok = false, content = "",
                            error = appContext.getString(R.string.state_ui_please_configure_the_model_provider_and_model_fi_a36e15),
                        ),
                        failedBeforeDispatch = operation == AgentRuntimeWire.OP_CHAT,
                    )
                }
                return@prepare
            }
            if (!ConversationBranchSetupCoordinator.ensure(appContext, conversationId)) {
                withContext(Dispatchers.Main) {
                    streamStore.applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId, false, "", appContext.getString(R.string.branch_setup_required),
                            operation = operation, rewriteTargetMessageId = rewriteTargetMessageId,
                        ),
                        failedBeforeDispatch = operation == AgentRuntimeWire.OP_CHAT,
                    )
                }
                return@prepare
            }
            val conversationContextOverride = ConversationExtensionRepository.contextWindowOverride(appContext, conversationId)
            val effectiveConfig = config.copy(
                contextWindow = ConversationContextWindowPolicy.effective(config.knownContextWindow, conversationContextOverride),
            )
            var optimizedPrompt = if (operation == AgentRuntimeWire.OP_CHAT &&
                state.workflowMode in setOf(WorkflowMode.CHAT, WorkflowMode.SIMPLE) && state.roleplay == null
            ) {
                val userMessage = messages.lastOrNull { it.id == userHistoryMessage?.messageId } as? UserMessageUi
                userMessage?.let {
                    prepareChatPrompt(
                        conversationId, it, prompt, params.promptOptimizationSource,
                        params.promptOptimizationFileReferences, submissionController, params.previousOptimizedPrompt,
                    )
                }
            } else null
            val modelImages = images.map { p ->
                AgentToolProtocol.ModelImage(reference = p.uri, mimeType = p.mimeType, bytes = 0, source = "user_attach")
            }
            val routingHistory = if (effectiveConfig.isEmbeddedLocalTextModel() || operation != AgentRuntimeWire.OP_CHAT) history
            else ChatHistoryPrivacy.cloudHistory(history)
            suspend fun routeChatPrompt(text: String) = NexoModelCatalog.resolveChatRoute(
                primary = effectiveConfig,
                primaryModelId = runModelId.orEmpty(),
                pinned = selectedConfig != null,
                contextWindowLimit = conversationContextOverride,
                requirements = ModelCandidateRouteRequest(
                    purpose = ModelCandidatePurpose.CHAT,
                    estimatedInputTokens = ContextBudgetPolicy.estimateTextTokens(text) +
                        ContextBudgetPolicy.estimateTextTokens(effectiveConfig.systemPrompt) +
                        ContextBudgetPolicy.estimateMessages(routingHistory) +
                        ContextBudgetPolicy.estimateImages(modelImages.size),
                    requiredTools = effectiveConfig.supportsTools && operation == AgentRuntimeWire.OP_CHAT &&
                        state.workflowMode in setOf(WorkflowMode.PLAN, WorkflowMode.GOAL),
                    requiredVision = modelImages.isNotEmpty(),
                ),
            )
            submissionController.throwIfStopped()
            var routedPrompt = optimizedPrompt ?: prompt
            var routeDecision = routeChatPrompt(routedPrompt)
            if (optimizedPrompt != null && routeDecision.selected == null) {
                optimizedPrompt = null
                routedPrompt = prompt
                routeDecision = routeChatPrompt(prompt)
            }
            val messageId = userHistoryMessage?.messageId
            if (optimizedPrompt != null && messageId != null && !persistOptimizedChatPrompt(conversationId, messageId, optimizedPrompt, runId)) {
                routedPrompt = prompt
                routeDecision = routeChatPrompt(prompt)
            }
            val routedConfig = routeDecision.selected?.config?.let { routed ->
                val effort = if (modelStore.readToolTogglesForRun().thinkingEnabled) {
                    routed.reasoningCapabilities?.normalize(reasoningEffort) ?: ReasoningEffort.OFF
                } else ReasoningEffort.OFF
                routed.copy(reasoningEffort = effort, thinkingEnabled = effort.enablesReasoning)
            }
            if (routedConfig == null) {
                withContext(Dispatchers.Main) {
                    streamStore.applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId = runId, ok = false, content = "",
                            error = "没有符合本次会话工具、视觉或上下文约束的候选模型。请调整候选模型集合。",
                            operation = operation, rewriteTargetMessageId = rewriteTargetMessageId,
                        ),
                        failedBeforeDispatch = operation == AgentRuntimeWire.OP_CHAT,
                    )
                }
                return@prepare
            }
            if (withContext(Dispatchers.Main) { streamStore.runStore.isStopRequested(runId) }) {
                withContext(Dispatchers.Main) {
                    streamStore.applyRunResult(runId, AgentRuntimeWire.RunResult(runId, false, "", "已停止", operation = operation),
                        failedBeforeDispatch = operation == AgentRuntimeWire.OP_CHAT)
                }
                return@prepare
            }
            if (operation == AgentRuntimeWire.OP_CHAT && state.workflowMode != WorkflowMode.CHAT) {
                runCatching { modelStore.persistConversationWorkflowMode(conversationId, state.workflowMode) }
            }
            val request = AgentRuntimeWire.RunRequest(
                onDeviceOnly = submissionController.isOnDeviceOnly,
                operation = operation,
                rewriteTargetMessageId = rewriteTargetMessageId,
                runId = runId,
                prompt = routedPrompt,
                config = routedConfig.copy(supportsSearchSuggestions = true),
                images = modelImages,
                history = history,
                promptScope = PromptRunScope(
                    explicitFilePaths = params.promptOptimizationFileReferences
                        .filter { it.kind == FileReferenceKind.File }
                        .map { it.absolutePath },
                ),
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = runId,
                    source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                    payload = AgentUiHandoffPayload(
                        conversationId = conversationId,
                        onDeviceOnly = submissionController.isOnDeviceOnly,
                        workflowCommand = params.workflowCommand,
                        reviewRequested = params.workflowCommand == null &&
                            io.github.mangi.nexo.agent.workflow.WorkflowIntent.reviewOnly(originalText ?: routedPrompt),
                        workflowMode = params.workflowCommand?.mode?.name ?: if (operation == AgentRuntimeWire.OP_CHAT &&
                            state.workflowMode != WorkflowMode.SIMPLE && state.roleplay == null
                        ) {
                            io.github.mangi.nexo.agent.workflow.WorkflowIntent.route(
                                state.workflowMode, originalText ?: routedPrompt,
                            ) {
                                io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore.get(appContext)
                                    .executionSnapshot(conversationId)
                            }.name
                        } else state.workflowMode.name,
                        selectedSkillIds = params.selectedSkillIds,
                        sourcePluginIds = params.sourcePluginIds,
                        sourcePluginRequestIds = params.sourcePluginRequestIds,
                    ).toJson(),
                ),
                compactionSelection = params.compactionSelection,
                compactionSelections = params.compactionSelections,
            )
            val providerFallback = AtomicBoolean(false)
            val runtimeResult = toRuntime(submissionController::throwIfStopped) {
                AgentExecutionPort.runSuspend(
                    context = appContext,
                    request = request,
                    onEvent = { event ->
                        if (AutomaticTitleGenerator.isModelFallback(event)) providerFallback.set(true)
                        streamStore.enqueueRunEvent(runId, event)
                    },
                    controller = submissionController,
                )
            }
            val result = if (state.roleplay == null && AgentRuntimeLocalFallback.shouldUse(request, runtimeResult)) {
                val mainPoster = Handler(Looper.getMainLooper())
                AgentRuntimeLocalFallback.run(
                    request, submissionController,
                    executionStore = NexoExecutionStore.get(appContext),
                    onTelemetry = RunMetricsActions.ingest(appContext)::record,
                    priceResolver = { provider, model -> RunMetricsActions.prices(appContext).resolve(provider, model) },
                ) { event ->
                    mainPoster.post { streamStore.enqueueRunEvent(runId, event) }
                }
            } else {
                runtimeResult
            }
            withContext(Dispatchers.Main) {
                streamStore.applyRunResult(
                    runId, result, acknowledgeRuntimeResult = true,
                    autoTitle = titleFallback?.let {
                        AgentAppState.ChatTitleInput(
                            it,
                            originalText ?: AgentFileReferencePromptCodec.parse(prompt).request,
                            routedConfig.takeUnless { providerFallback.get() },
                            submissionController.isOnDeviceOnly || result.onDeviceOnly != false ||
                                AuxiliaryHistoryPrivacy.requiresDevice(history),
                        )
                    },
                )
            }
        }
        return true
    }

    private suspend fun prepareChatPrompt(
        conversationId: String,
        message: UserMessageUi,
        originalPrompt: String,
        source: String?,
        fileReferences: List<AgentFileReference>,
        submissionController: AgentRunController,
        previousOptimizedPrompt: String?,
    ): String? {
        if (LongMessagePromptOptimization.requiresLocalProcessing(source ?: AgentFileReferencePromptCodec.parse(message.content).request)) return null
        if (message.promptOptimizationAttempted) return previousOptimizedPrompt ?: message.promptOptimizedContent
        if (source == null || source.length < ModelRoleSettings.MIN_LONG_MESSAGE_THRESHOLD) return null
        val settings = try {
            RuntimeConfigRepository.modelRoleSettings()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Prompt optimization settings unavailable: type=${failure.safeLogType()}")
            return null
        }
        if (!settings.longMessageOptimizationEnabled ||
            LongMessagePromptOptimization.characterCount(source) < settings.longMessageOptimizationThreshold
        ) return null
        submissionController.throwIfStopped()
        if (!persistPromptMessage(conversationId, message.id) { it.copy(promptOptimizationAttempted = true) }) return null

        val outcome = LongMessagePromptOptimization.prepare(
            originalText = source,
            enabled = true,
            threshold = settings.longMessageOptimizationThreshold,
            previousAttempted = false,
            previousOptimizedPrompt = null,
            composePrompt = { AgentFileReferencePromptCodec.format(it, fileReferences) },
            optimize = { text ->
                val config = RuntimeConfigRepository.promptOptimizationRuntimeConfig(settings)
                    ?: error("PROMPT_OPTIMIZATION_MODEL_UNAVAILABLE")
                val controller = AgentRunController()
                val binding = submissionController.register(controller::cancel)
                try {
                    runInterruptible {
                        RuntimeModelTasks.run(
                            appContext, RuntimeModelTaskKind.PROMPT_OPTIMIZATION,
                            config.copy(thinkingEnabled = false, reasoningEffort = ReasoningEffort.OFF),
                            LongMessagePromptOptimization.INSTRUCTION, text, message.id, controller,
                        )
                    }
                } finally {
                    controller.cancel()
                    binding.close()
                }
            },
            ensureActive = submissionController::throwIfStopped,
        )
        return outcome.optimizedPrompt?.takeUnless { it == originalPrompt }
    }

    private suspend fun persistOptimizedChatPrompt(
        conversationId: String,
        messageId: String,
        prompt: String,
        runId: String,
    ): Boolean = persistPromptMessage(conversationId, messageId) { message ->
        message.copy(promptOptimizedContent = prompt, promptOptimizationPendingRunId = runId)
    }

    private suspend fun persistPromptMessage(
        conversationId: String,
        messageId: String,
        transform: (UserMessageUi) -> UserMessageUi,
    ): Boolean {
        val pendingSave = withContext(Dispatchers.Main.immediate) {
            val previous = findPromptMessage(conversationId, messageId) ?: return@withContext null
            val updated = transform(previous)
            if (updated == previous) return@withContext null
            replacePromptMessage(conversationId, previous, updated)
            Triple(previous, updated, sessionStore.persistConversations())
        }
        if (pendingSave == null) {
            return withContext(Dispatchers.Main.immediate) { findPromptMessage(conversationId, messageId) != null }
        }
        val (previous, updated, committed) = pendingSave
        if (committed.await()) return true
        withContext(Dispatchers.Main.immediate) { replacePromptMessage(conversationId, updated, previous) }
        return false
    }

    private fun findPromptMessage(conversationId: String, messageId: String): UserMessageUi? =
        sessionStore.conversationsById[conversationId]?.messages?.lastOrNull { it.id == messageId } as? UserMessageUi

    private fun replacePromptMessage(conversationId: String, expected: UserMessageUi, replacement: UserMessageUi) {
        val current = sessionStore.conversationsById[conversationId] ?: return
        val index = current.messages.indexOfLast { it.id == expected.id }
        if (index < 0 || current.messages[index] != expected) return
        val messages = current.messages.toMutableList().apply { this[index] = replacement }
        sessionStore.updateConversation(conversationId, current.copy(messages = messages), updateTimestamp = false)
    }

    fun confirmOptimizedChatPrompt(conversationId: String, runId: String): Boolean {
        val current = sessionStore.conversationsById[conversationId] ?: return false
        val confirmed = ChatPromptDispatch.confirm(current, runId)
        if (confirmed === current) return false
        sessionStore.updateConversation(conversationId, confirmed, updateTimestamp = false)
        return true
    }
}

internal fun List<PendingImageUi>.toHistoryImages(): List<AgentToolProtocol.ModelImage> =
    map { image ->
        AgentToolProtocol.ModelImage(
            reference = image.uri,
            mimeType = image.mimeType,
            bytes = 0,
            source = image.uri,
        )
    }

internal fun String.imageMimeType(): String =
    takeIf { startsWith("data:") }
        ?.substringAfter("data:")
        ?.substringBefore(';')
        ?.takeIf { it.startsWith("image/") }
        ?: "image/jpeg"
