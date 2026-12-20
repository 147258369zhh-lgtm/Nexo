package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.capability.NexoCapabilityPolicyAdapter
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.run.AgentRunBudgets
import io.github.mangi.nexo.agent.model.AgentRunExtensions
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.AgentModelExecutionException
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoExecutionRecorder
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.intersect
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * 执行单次 `subagent` 工具调用：管理独立子上下文、过滤工具目录、实时镜像内部步骤，并向父 Agent 返回结构化摘要。
 */
internal class SubagentExecutor(
    private val conversationKey: String,
    private val sessionPersistence: SubagentSessionStore.Persistence? = null,
    private val parentController: AgentRunController,
    private val promptScope: PromptRunScope = PromptRunScope(),
    private val configProvider: suspend (
        profileName: String,
        explicitProviderId: String?,
        explicitModelId: String?,
        explicitReasoningEffort: ReasoningEffort?,
        estimatedInputTokens: Int,
    ) -> ResolvedSubagentConfig,
    private val capabilitiesProvider: () -> AgentToolCapabilities,
    private val baseToolExecutor: AgentToolProtocol.ToolExecutor,
    private val skillContext: SkillContext,
    private val memoryContext: AgentMemoryContext,
    private val memoryContextForTask: suspend (String, Int?) -> AgentMemoryContext = { _, _ -> memoryContext },
    private val mcpTools: JSONArray,
    private val executionContext: TerminalExecutionContext?,
    private val onProgress: (AgentEvent.SubagentProgress) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val metricsScope: io.github.mangi.nexo.agent.runtime.AgentMetricScope? = null,
    private val inheritedToolPolicy: io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy = io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy.UNRESTRICTED,
    private val currentToolPolicy: () -> io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy = { inheritedToolPolicy },
    private val capabilityDirectory: io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory? = null,
    private val toolAvailable: (String) -> Boolean = { true },
    private val authorizeChildTool: suspend (AgentToolProtocol.ToolCall, AgentRunController) -> AgentToolProtocol.ToolResult? = { _, _ -> null },
    private val recordRejectedChildTool: (AgentToolProtocol.ToolCall, AgentRunController) -> Unit = { _, _ -> },
    private val childExecutionFactory: (String,String,RunBudget,AgentRunController) -> NexoExecutionRecorder? = { _,_,_,_ -> null },
    private val allowHighRiskTools: Boolean = true,
    private val providerFactory: (ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
    private val extensionsFactory: (AgentRunController, AgentToolProtocol.ToolExecutor, String) -> AgentRunExtensions = { _, _, _ -> AgentRunExtensions.NONE },
    private val registeredSchema: (String) -> JSONObject? = { null },
    private val fallbackConfigsProvider: suspend (String, ModelConfig) -> List<ModelConfig> = { _, _ -> emptyList() },
    private val parentPrefix: () -> String = { "" },
) {
    private val latestSnapshots = ConcurrentHashMap<String, String>()

    fun latestSnapshotJson(toolCallId: String): String? = latestSnapshots[toolCallId]

    suspend fun execute(
        parentRound: Int,
        toolCall: AgentToolProtocol.ToolCall,
    ): AgentToolProtocol.ToolResult {
        parentController.throwIfCancelled()
        sessionPersistence?.let(SubagentSessionStore::configurePersistence)
        var controllerBinding: AutoCloseable? = null
        return try {
            SubagentSessionStore.withInvocation(
                conversationKey, toolCall,
                requiresReadOnly = { parentController.workflowPolicy?.requiresReadOnlySubagent() == true },
                catalog = { SubagentProfileCatalog.listAll() },
            ) { invocation ->
                val childController = AgentRunController(instructionParent = parentController)
                controllerBinding = parentController.bindChild(childController)
                try {
                    executeRegistered(invocation, childController, parentRound, toolCall)
                } finally {
                    childController.closeCredentials()
                }
            }
        } finally {
            controllerBinding?.close()
        }
    }

    private suspend fun executeRegistered(
        invocation: SubagentInvocation,
        childController: AgentRunController,
        parentRound: Int,
        toolCall: AgentToolProtocol.ToolCall,
    ): AgentToolProtocol.ToolResult {
        val prompt = invocation.prompt
        val readOnly = invocation.readOnly
        val subagentId = invocation.subagentId
        val replayHistory = invocation.replayHistory(parentController.isOnDeviceOnly)
        val resolved = runCatching {
            invocation.resolve(replayHistory, configProvider)
        }.getOrElse { throwable ->
            if (throwable is kotlinx.coroutines.CancellationException || throwable is AgentRunCancelledException) {
                throw throwable
            }
            if (parentController.isCancelled) {
                parentController.throwIfCancelled()
            }
            return invocation.configFailure(throwable)
        }
        val profile = invocation.profile(resolved, NexoToolEffectClassifier::readOnlyToolIds)
        val report = SubagentReport(invocation, profile, resolved) {
            AgentRuntimeLimitsStore.current().subagentDefaultContextTokens
        }
        val publisher = SubagentProgressPublisher(
            report.initial, parentRound, toolCall.id, nanoTime, latestSnapshots, onProgress,
        )
        val tracker = publisher.tracker
        publisher.publishSnapshot(force = true)

        var extensions: AgentRunExtensions = AgentRunExtensions.NONE
        fun childPolicy() = io.github.mangi.nexo.agent.runtime.OnDeviceToolBoundary.restrict(currentToolPolicy(), childController)
        fun workflowAllows(tool: String): Boolean {
            if (!readOnly && parentController.workflowPolicy?.requiresReadOnlySubagent() != true) return true
            return io.github.mangi.nexo.agent.capability.NexoToolDescriptors.effects.isVisibleInReadOnlyStage(
                toolId = tool,
                descriptor = capabilityDirectory?.describe(tool),
                allowWorkflowTools = false,
                allowSubagent = false,
            )
        }
        fun workflowAllowsCall(tool: String, argumentsJson: String): Boolean {
            if (!readOnly && parentController.workflowPolicy?.requiresReadOnlySubagent() != true) return true
            if (!workflowAllows(tool)) return false
            val parsed = runCatching { JSONObject(argumentsJson) }.getOrDefault(JSONObject())
            return io.github.mangi.nexo.agent.capability.NexoToolDescriptors.effects.isProvenReadOnlyCall(
                toolId = tool,
                arguments = parsed,
                descriptor = capabilityDirectory?.describe(tool),
                allowFixedTerminalRead = false,
            )
        }
        childController.delegatedToolAllowed = {
            childPolicy().isAllowed(it) && profile.isToolAllowed(it) && workflowAllows(it)
        }
        val gate = SubagentToolGate(
            profile, resolved.maxToolCalls,
            parentAllows = { childPolicy().isAllowed(it) },
            workflowAllows = ::workflowAllowsCall,
            authorize = { authorizeChildTool(it, childController) },
            checked = { call, allowed -> extensions.permissionChecked(call, allowed) },
            rejected = { recordRejectedChildTool(it, childController) },
            starting = { extensions.toolStarting(it) },
            executor = baseToolExecutor,
        )
        val childArtifacts = java.util.Collections.synchronizedList(
            mutableListOf<io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference>(),
        )
        fun artifactSnapshot() = synchronized(childArtifacts) { childArtifacts.distinctBy { it.id } }
        lateinit var childToolExecutor: AgentToolProtocol.ToolExecutor
        childToolExecutor = AgentToolProtocol.ToolExecutor { subCall ->
            RuntimeInvocationScope.withControllerSuspend(childController) {
                RuntimeInvocationScope.withNestedToolsSuspend(childToolExecutor) {
                    childController.awaitIfPaused()
                    gate.execute(subCall).also { childArtifacts.addAll(it.artifacts) }
                }
            }
        }

        val subagentConfig = report.modelConfig(promptScope, parentPrefix())

        val metric = metricsScope?.child("subagent", subagentConfig, parentRound, toolCall.id)
        val operationId="${toolCall.id}-$subagentId"
        var childExecution: NexoExecutionRecorder? = null
        var childTranscript=emptyList<ConversationMessage>()
        var childContext: AgentContextSnapshot? = null
        var childBudgetBinding: AutoCloseable? = null
        var childBudgetLimitBinding: AutoCloseable? = null
        return try {
            childExecution=childExecutionFactory(operationId,subagentId,AgentRunBudgets.forSubagent(resolved.maxToolCalls),childController)
            childExecution?.start()
            childExecution?.prepareInput(replayHistory,prompt,0)
            val childBudget = childExecution?.request?.budget ?: AgentRunBudgets.forSubagent(resolved.maxToolCalls)
            val childEffectiveBudget = java.util.concurrent.atomic.AtomicReference(childBudget)
            childBudgetBinding = childController.observeApprovedBudgetIncreases(childEffectiveBudget::set)
            childBudgetLimitBinding = childController.observeBudgetLimits { limit ->
                childEffectiveBudget.updateAndGet { current -> current.intersect(limit) }
            }
            val childStartedAt = System.currentTimeMillis()
            fun childGrantExpiresAt(): Long = io.github.mangi.nexo.agent.runtime.RunBudgetPolicy.grantExpiry(
                childStartedAt, childEffectiveBudget.get().hardDurationMs,
            )
            val additional = profile.filterTools(mcpTools)
            fun authorizeSchema(descriptor: io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor, capabilities: io.github.zhh_lgtm.nexo.toolpermissions.ToolCapabilityFacts) =
                NexoCapabilityPolicyAdapter.authorize(
                    descriptor, capabilities, childExecution?.request?.runId?.value
                        ?: NexoRunMapper.canonicalRunId(operationId).value,
                    highRiskApproved = allowHighRiskTools, validUntil = childGrantExpiresAt(),
                )
            val lazyToolCatalog = capabilityDirectory?.takeIf {
                subagentConfig.supportsTools
            }?.let { directory ->
                NexoLazyToolCatalog(
                    directory = directory,
                    toolAllowed = { name -> childPolicy().isAllowed(name) && profile.isToolAllowed(name) && toolAvailable(name) },
                    stageAllowed = ::workflowAllows,
                    discoveryAllowed = { childPolicy().allowsToolDiscovery(NexoToolDiscoveryCatalog.NAMES) },
                    additionalSchemas = additional,
                    registeredSchema = registeredSchema,
                    validUntil = childGrantExpiresAt(),
                    validUntilProvider = ::childGrantExpiresAt,
                    initialToolIdsProvider = { SubagentProfile.initialToolIds(profile, childPolicy(), toolAvailable) },
                    authorize = { descriptor -> authorizeSchema(descriptor, capabilitiesProvider()) },
                    modelAuthorization = ::authorizeSchema,
                    builtinSchema = { io.github.mangi.nexo.agent.capability.NexoToolDescriptors.schemas[it] },
                )
            }
            extensions = extensionsFactory(childController, childToolExecutor, subagentConfig.model)
            childController.preferredAlternates = fallbackConfigsProvider(profile.name, subagentConfig)
            val finalResponse = run {
                val attemptConfig = subagentConfig
                AgentModelClient.completeSuspend(
                    config = attemptConfig,
                    provider = providerFactory(attemptConfig),
                    prompt = prompt,
                    toolExecutor = AgentToolProtocol.ToolExecutor { call ->
                        extensions.executeToolSuspend(call) { childToolExecutor.execute(call) }
                    },
                    extensions = extensions,
                    history = replayHistory,
                    runController = childController,
                    skillContext = skillContext,
                    memoryContext = if (promptScope.characterId.isNotBlank()) AgentMemoryContext.DISABLED
                        else memoryContextForTask(prompt, attemptConfig.contextWindow),
                    additionalTools = additional,
                    executionContext = executionContext,
                    capabilitiesProvider = capabilitiesProvider,
                    lazyToolCatalog = lazyToolCatalog,
                    sessionId = "$conversationKey-$subagentId",
                    operationId = operationId,
                    toolFilter = { childPolicy().filterSchemas(profile.filterTools(it)) },
                    metricsScope = metric,
                    promptScope = promptScope.forSubagent(profile.name),
                    runBudget = childExecution?.request?.budget ?: AgentRunBudgets.forSubagent(resolved.maxToolCalls),
                    onTranscript = { transcript ->
                        childExecution?.saveCheckpoint(transcript, childContext)
                        childTranscript = transcript
                    },
                    onContextSnapshot = { snapshot ->
                        childExecution?.saveCheckpoint(childTranscript, snapshot)
                        childContext = snapshot
                    },
                    onEvent = { childEvent ->
                        if (childEvent is io.github.mangi.nexo.agent.runtime.AgentEvent.AssistantReceived) {
                            childArtifacts.addAll(childEvent.artifacts)
                        }
                        childExecution?.record(childEvent)
                        metric?.accept(childEvent)
                        val force = tracker.onChildEvent(childEvent)
                        publisher.publishSnapshot(force = force)
                    },
                )
            }
            invocation.complete(operationId, childController.isOnDeviceOnly, finalResponse.transcript)
            childExecution?.finish(AgentRuntimeWire.RunResult(operationId,true,finalResponse.content),cancelled=false)
            metric?.finish(true)
            tracker.markCompleted(finalResponse.content)
            publisher.publishSnapshot(force = true)

            report.success(finalResponse.content, tracker.toolCount(), latestSnapshots[toolCall.id], artifactSnapshot())
        } catch (suspended: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
            val childRunIdValue = childExecution?.request?.runId?.value ?: operationId
            val rootRunId = parentController.executionIdentity?.runId
                ?: childExecution?.request?.parentRunId
                ?: suspended.request.runId
            val linkedRequest = try {
                val appCtx = checkNotNull(io.github.mangi.nexo.agent.runtime.AgentAppContext.resolve())
                io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository(appCtx).linkAndSuspendChild(
                    suspended.request, childRunIdValue, rootRunId, subagentId, profile.name, toolCall.id,
                ) {
                    childExecution?.suspendForApproval(suspended.request, childTranscript, childContext)
                }
            } catch (failure: Exception) {
                val cancelled = failure is kotlinx.coroutines.CancellationException
                try {
                    childExecution?.finish(AgentRuntimeWire.RunResult(operationId, false, "", "CHILD_APPROVAL_FAILED"), cancelled)
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
                if (cancelled) tracker.markCancelled(tracker.partialOutput())
                else tracker.markFailed("CHILD_APPROVAL_FAILED", tracker.partialOutput())
                publisher.publishSnapshot(force = true)
                throw failure
            }
            tracker.markCancelled(tracker.partialOutput())
            publisher.publishSnapshot(force = true)
            throw io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException(linkedRequest)
        } catch (throwable: Throwable) {
            val partial = (throwable as? AgentModelExecutionException)?.let { ex ->
                invocation.complete(operationId, childController.isOnDeviceOnly, ex.transcript)
                tracker.partialOutput()
            } ?: tracker.partialOutput()

            val rootCause = (throwable as? AgentModelExecutionException)?.cause ?: throwable
            val cancelled = parentController.abortFailure == null && childController.abortFailure == null && (
                parentController.isCancelled ||
                    childController.isCancelled ||
                    rootCause is AgentRunCancelledException ||
                    rootCause is kotlinx.coroutines.CancellationException
                )
            val errorMessage = if (cancelled) {
                "已停止"
            } else {
                throwable.message ?: throwable.javaClass.simpleName
            }
            runCatching { childExecution?.finish(AgentRuntimeWire.RunResult(operationId,false,"",errorMessage),cancelled) }
                .onFailure {
                    io.github.mangi.nexo.core.AndroidAgentLogger.error("Subagent execution terminal was not committed")
                }
            if (cancelled) {
                tracker.markCancelled(partial)
            } else {
                tracker.markFailed(errorMessage, partial)
            }
            publisher.publishSnapshot(force = true)

            if (parentController.isCancelled) {
                parentController.throwIfCancelled()
            }
            if (rootCause is kotlinx.coroutines.CancellationException) {
                throw rootCause
            }

            report.failure(cancelled, errorMessage, partial, latestSnapshots[toolCall.id], artifactSnapshot())
        } finally {
            childBudgetBinding?.close()
            childBudgetLimitBinding?.close()
            runCatching { extensions.close() }
            metric?.finish(false, parentController.isUserCancelled || childController.isUserCancelled)
        }
    }

    fun executeProfileManagement(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        parentController.throwIfCancelled()
        return executeSubagentProfileManagement(toolCall)
    }
}
