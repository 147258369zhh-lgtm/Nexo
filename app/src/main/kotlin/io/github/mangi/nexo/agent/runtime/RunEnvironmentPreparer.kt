package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.skill.SkillRunSelection
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.agent.capability.ApiConnectorService
import io.github.mangi.nexo.agent.capability.appSecretCustodian
import io.github.mangi.nexo.agent.mcp.mcpRuntime
import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PluginChatAudit
import io.github.mangi.nexo.agent.approval.RunApprovalSession
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.memory.MemoryCaptureEngine
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.agent.memory.MemoryExtractionApplier
import io.github.mangi.nexo.agent.memory.MemorySearchTool
import io.github.mangi.nexo.agent.memory.createMemorySearchTool
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.agent.memory.TaskMemoryContextLoader
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.roleplay.CharacterMemoryTools
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.roleplay.RoleplayRunResolver
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.skill.SkillCoordinationPlan
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillIndexService
import io.github.mangi.nexo.agent.skill.SkillLoader
import io.github.mangi.nexo.agent.skill.SkillPackageInstaller
import io.github.mangi.nexo.agent.skill.SkillResourceReader
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentSettingsRepository
import io.github.mangi.nexo.agent.terminal.LinuxExecutionSelection
import io.github.mangi.nexo.agent.tool.PendingSkillConflictCapability
import io.github.mangi.nexo.agent.tool.PendingSkillConflictCapabilityParser
import io.github.mangi.nexo.agent.workflow.AgentWorkflowAutoEscalationStore
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicy
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicyEngine
import io.github.mangi.nexo.application.diagnostics.WorkflowTrace
import io.github.mangi.nexo.application.model.BackgroundLightSubtask
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.ConversationBranchSetupCoordinator
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.SubjectMemory
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class PreparedRunEnvironment(
    val canonicalRun: RunRequest,
    val approvalStore: ApprovalLearningStore,
    val approvalPolicy: RunPolicySnapshot,
    val approvalSession: RunApprovalSession,
    val currentModel: AtomicReference<ModelConfig>,
    val skillIndexService: SkillIndexService,
    val skillLoader: SkillLoader,
    val skillResourceReader: SkillResourceReader,
    val skillPackageInstaller: SkillPackageInstaller,
    val githubSkillSource: PublicGitHubSkillSource,
    val skillContext: SkillContext,
    val skillCoordination: SkillCoordinationPlan,
    val memoryEnabled: Boolean,
    val uiPayload: AgentUiHandoffPayload?,
    val conversationId: String?,
    val meetingId: String?,
    val taskId: String?,
    val workflowScopeId: String?,
    var recoveredInput: RecoveredRunInputStore.Prepared?,
    val safeInputReplay: Boolean,
    val workflowPolicy: WorkflowRunPolicyEngine?,
    val simpleChatMode: Boolean,
    val workflowModeInstruction: String?,
    val roleplayContext: RoleplayRunContext?,
    val trustedMemoryTurn: Boolean,
    val projectReceipt: String?,
    val projectWorkspace: io.github.mangi.nexo.fork.projects.ProjectWorkspace?,
    val subjectMemory: SubjectMemory.Access,
    val runMemoryScope: AgentMemoryScope,
    val personaStyle: String,
    val skillDraftCommand: Boolean,
    val learningIsolation: AgentToolPolicy,
    val promptScope: PromptRunScope,
    val characterMemoryTools: CharacterMemoryTools?,
    val personalMemoryAllowed: Boolean,
    val memoryScopes: List<AgentMemoryScope>,
    val explicitMemoryCommand: Boolean,
    val explicitMemoryReceipt: MemoryCaptureEngine.ExplicitReceipt?,
    val memoryContext: AgentMemoryContext,
    val memorySearch: MemorySearchTool,
    val pendingSkillConflict: PendingSkillConflictCapability?,
    val toolSnapshots: RuntimeToolSnapshots,
    val executionSelection: LinuxExecutionSelection,
    val subagentParallelism: Int,
    val compactionConfig: ModelConfig?,
) {
    fun memoryToolAvailable(name: String): Boolean = name !in setOf("memory_get", "memory_search", "memory_write") ||
        memoryEnabled && memoryScopes.isNotEmpty() && (name != "memory_write" || trustedMemoryTurn)
}

/**
 * Coroutine-native run environment preparer extracted from [AgentRuntimeRunExecutor], zero `runBlocking`.
 * Removes legacy LLM `IndependentApprovalReviewer` wiring in favor of deterministic `PolicyEngine`.
 */
internal object RunEnvironmentPreparer {
    suspend fun prepare(
        appContext: Context,
        request: AgentRuntimeWire.RunRequest,
        canonicalRun: RunRequest,
        runController: AgentRunController,
        chatHandoff: AgentUiHandoffPayload?,
        onMemoryConversationResolved: (String?) -> Unit,
        onPeerUrls: (List<String>) -> Unit,
        onBeginExecution: suspend () -> Unit,
    ): PreparedRunEnvironment {
        val input = RuntimeInputAdmission(
            appContext = appContext,
            inputs = { RecoveredRunInputStore(appContext) },
            approvals = { ApprovalLearningStore(appContext) },
            linkRun = { id, requests, entry -> PluginChatAudit.linkRun(appContext, id, requests, entry) },
            boundary = AgentBoundaryStore::load,
            permissions = { SettingsDataStore.agentPermissionState() },
        ).bind(request, canonicalRun, runController, chatHandoff)
        val recoveredInput = input.recoveredInput
        MemoryAutomationSettingsStore.touch(appContext)
        runController.throwIfCancelled()
        onBeginExecution()

        val setupConversationId = AgentConversationIdentity.fromHandoff(request.handoff, request.runId)
        check(withContext(Dispatchers.IO) { ConversationBranchSetupCoordinator.ensure(appContext, setupConversationId) }) {
            appContext.getString(R.string.branch_setup_required)
        }
        runController.throwIfCancelled()
        val contextWindow = request.config.knownContextWindow

        val skillIndexService = SkillRuntime.createIndexService(appContext)
        val skillLoader = SkillRuntime.createLoader(appContext)
        val skillResourceReader = SkillRuntime.createResourceReader(appContext)
        val skillPackageInstaller = SkillRuntime.createPackageInstaller(appContext)
        val githubSkillSource = PublicGitHubSkillSource(cacheRoot = appContext.cacheDir, baseClient = AgentHttpClient.client)
        val skills = SkillRunSelection(skillIndexService.listInstalledSkills())

        val memoryEnabled = AgentMemoryRepository.isEnabled()
        val uiPayload = request.handoff?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload) }
        val conversationId = uiPayload?.conversationId?.takeIf { it.isNotBlank() }
        onMemoryConversationResolved(conversationId)
        val meetingId = request.handoff?.takeIf { it.source == AgentRuntimeWire.MEETING_HANDOFF_SOURCE }
            ?.payload?.trim()?.takeIf { it.isNotBlank() }
        val taskId = request.handoff?.takeIf { it.source == "scheduled_task" }
            ?.let { io.github.mangi.nexo.fork.tasks.scheduledTaskIdFromHandoffPayload(it.payload) }
            ?.trim()?.takeIf { it.isNotBlank() }
        val workflowScopeId = conversationId ?: meetingId ?: taskId

        val workflow = RuntimeWorkflowAdmission(
            appContext = appContext,
            workflow = { GoalPlanNotepadStore.get(appContext) },
            ledger = { NexoExecutionStore.get(appContext) },
            autoEscalation = { AgentWorkflowAutoEscalationStore.isEnabled(appContext) },
            policyFactory = ::WorkflowRunPolicy,
            recordTrace = WorkflowTrace::record,
        ).bind(request, canonicalRun, runController, uiPayload, meetingId, recoveredInput)
        val workflowPolicy = workflow.workflowPolicy

        val taskMemorySubject = taskId?.let { id ->
            withContext(Dispatchers.IO) {
                AgentTaskDatabase.get(appContext).agentTaskDao().definition(id)
                    ?.let { AutomationSpec.parse(it.policyJson).memorySubject }
                    ?.let(AutomationSpec::subjectTarget)
            }
        }
        val baseSubjectMemory = SubjectMemory.access(
            conversationId = conversationId ?: taskMemorySubject?.takeIf { it.type.path == "conversation" }?.id,
            meetingId = meetingId ?: taskMemorySubject?.takeIf { it.type.path == "meeting" }?.id,
            taskId = taskId,
        )
        val roleplayContext = conversationId?.let { id -> RoleplayRunResolver.resolve(appContext, id, contextWindow, memoryEnabled) }
        val trustedMemoryTurn = uiPayload != null && recoveredInput == null && roleplayContext == null &&
            baseSubjectMemory.subject != null && taskId == null && request.operation == AgentRuntimeWire.OP_CHAT &&
            (workflowPolicy == null || workflowPolicy.mode in setOf(RunMode.SIMPLE, RunMode.CHAT, RunMode.PLAN, RunMode.GOAL)) &&
            workflowPolicy?.reviewOnly != true
        val projectReceipt = request.prompt.takeIf { trustedMemoryTurn }?.let(NexoMemoryWorkspace::projectCommand)?.let {
            runController.throwIfCancelled()
            if (!memoryEnabled) "记忆已关闭，未修改项目归属。"
            else withContext(Dispatchers.IO) { NexoMemoryWorkspace.assignProject(appContext, checkNotNull(baseSubjectMemory.subject), it) }
        }
        val boundProjectId = baseSubjectMemory.subject?.takeIf { roleplayContext == null && recoveredInput == null && taskId == null }
            ?.let { subject ->
                val repoProjectId = withContext(Dispatchers.IO) {
                    MemoryExtractionApplier.resolveRepoProjectId(appContext, subject)
                }
                repoProjectId ?: NexoMemoryWorkspace.projectBinding(appContext, subject).projectId
            }
        val projectWorkspace = if (trustedMemoryTurn && conversationId != null && meetingId == null &&
            !workflow.simpleChatMode && request.config.terminalTools &&
            AgentRuntimePolicy.permissions(io.github.mangi.nexo.config.Prefs.localAgentPreferences()).terminalTools
        ) {
            io.github.mangi.nexo.fork.projects.ProjectWorkspaceRepository.forConversation(
                appContext, conversationId, io.github.mangi.nexo.storage.NexoCoreDatabase.get(appContext).projectDao(),
            )
        } else null
        val subjectMemory = baseSubjectMemory.copy(project = boundProjectId?.let { AgentMemoryScope.fromPath("project", it) })
        val runMemoryScope = if (taskId == null) subjectMemory.owner else AgentMemoryScope.task(taskId)
        val personaStyle = if (roleplayContext == null && uiPayload != null && taskId == null) NexoMemoryWorkspace.persona(appContext) else ""
        val skillDraftCommand = uiPayload != null && recoveredInput == null && roleplayContext == null && meetingId == null &&
            request.operation == AgentRuntimeWire.OP_CHAT && request.images.isEmpty() &&
            (workflowPolicy == null || workflowPolicy.mode == RunMode.CHAT) &&
            workflowPolicy?.reviewOnly != true && SkillEvolution.isDraftCommand(request.prompt)
        val learningIsolation = if (roleplayContext != null) AgentToolPolicy(disallowedTools = listOf("learning_*")) else AgentToolPolicy.UNRESTRICTED
        val promptScope = request.promptScope.withDefaults(
            conversationId = conversationId, characterId = roleplayContext?.characterId,
            meetingRoomId = meetingId, automationId = taskId, projectId = boundProjectId,
        )
        if (request.operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
            require(roleplayContext != null) { "只有角色会话可以改写角色回复" }
            val target = request.rewriteTargetMessageId?.takeIf { it.isNotBlank() && it.length <= 256 }
                ?: throw IllegalArgumentException("缺少有效的角色回复目标")
            require(NexoDatabase.get(appContext).conversationDao().hasAssistantMessage(checkNotNull(conversationId), target)) {
                "角色回复目标不存在或不属于当前会话"
            }
        }
        val characterMemoryTools = roleplayContext?.let { roleplay ->
            CharacterMemoryTools(appContext, roleplay.memoryKey) { AgentMemoryRepository.isEnabled() }
        }
        val trustedMemoryRun = uiPayload != null || request.handoff?.source in setOf(AgentRuntimeWire.MEETING_HANDOFF_SOURCE, "scheduled_task")
        val personalMemoryAllowed = uiPayload != null && meetingId == null && taskId == null
        val memoryScopes = if (trustedMemoryRun && roleplayContext == null) {
            subjectMemory.readable.filter { personalMemoryAllowed || it != AgentMemoryScope.GLOBAL }
        } else emptyList()
        val explicitMemoryCommand = trustedMemoryTurn && SubjectMemory.isCommand(request.prompt)
        var explicitMemoryReceipt: MemoryCaptureEngine.ExplicitReceipt? = null
        if (projectReceipt == null && !skillDraftCommand && trustedMemoryTurn) {
            try {
                runController.throwIfCancelled()
                explicitMemoryReceipt = withContext(Dispatchers.IO) {
                    val turn = checkNotNull(uiPayload)
                    val messageId = turn.promptMessageId(request.runId)
                    MemoryAutomationCapture.captureTurn(
                        appContext, if (turn.promptSupplement == null) request.runId else messageId,
                        "${runMemoryScope.key}/message:$messageId", request.prompt, memoryScopes,
                        history = request.history,
                    )
                }
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is AgentRunCancelledException || failure is AgentRunPauseException) throw failure
                AndroidAgentLogger.warn("Memory capture unavailable: type=${failure.safeLogType()}")
            }
        }

        val readableSkillScopes = memoryScopes.mapTo(mutableSetOf()) { it.key }
        val ownerWorkflowChat = personalMemoryAllowed && roleplayContext == null
        val selection = skills.resolve(
            request.prompt, uiPayload?.selectedSkillIds.orEmpty(),
            visibleRecipe = { id ->
                SkillEvolution.visibleForRun(appContext, id, readableSkillScopes, ownerWorkflowChat, runController.isOnDeviceOnly)
            },
        ) { failure ->
            appContext.getString(when (failure) {
                SkillRunSelection.Failure.INVALID_SELECTION -> R.string.chat_skill_selection_invalid
                SkillRunSelection.Failure.UNAVAILABLE -> R.string.chat_skill_unavailable
                SkillRunSelection.Failure.CONFLICT -> R.string.chat_skill_conflict
            })
        }

        val memoryContext = if (roleplayContext != null || memoryScopes.isEmpty()) AgentMemoryContext.DISABLED else {
            runCatching {
                TaskMemoryContextLoader.build(appContext, memoryScopes, request.prompt, request.config.contextWindow).let { context ->
                    if (!context.enabled || !io.github.mangi.nexo.fork.learning.LearningSettingsStore.isEnabled(appContext)) context
                    else {
                        val reminders = io.github.mangi.nexo.fork.learning.LearningRepository.get(appContext)
                            .recentFailureReminders(request.prompt)
                        if (reminders.isEmpty()) context else context.copy(
                            scopedContent = listOf(context.scopedContent, "近期工具失败观察（需重新核实）\n" + reminders.joinToString("\n"))
                                .filter { it.isNotBlank() }.joinToString("\n"),
                        )
                    }
                }
            }.getOrElse { throwable ->
                if (throwable is CancellationException || throwable is AgentRunCancelledException || throwable is AgentRunPauseException) throw throwable
                runController.throwIfStopped()
                AndroidAgentLogger.warnThrottled("agent_memory_context_failed") { "Agent memory context unavailable: type=${throwable.safeLogType()}" }
                AgentMemoryContextBuilder.empty(request.config.contextWindow)
            }
        }
        val memorySearch = createMemorySearchTool(appContext, memoryScopes)
        if (request.config.terminalTools) {
            val settled = withTimeoutOrNull(2_000L) {
                while (RootAccess.state.value.isChecking) {
                    runController.throwIfCancelled()
                    delay(100L)
                }
                true
            } != null
            if (!settled) AndroidAgentLogger.info("Root probe still running; continuing with current capabilities")
        }
        val pendingSkillConflict = PendingSkillConflictCapabilityParser.parse(request.history)
        val toolSnapshots = RuntimeToolCatalog(
            bindMcp = mcpRuntime::bindings,
            currentController = RuntimeInvocationScope::controller,
            recipientCurrent = RuntimeInvocationScope::isEgressRecipientCurrent,
            apiService = { ApiConnectorService(it) },
            dao = { A2ADatabase.get(it).dao() },
            custodian = ::appSecretCustodian,
            warn = { key, message -> AndroidAgentLogger.warnThrottled(key, message = message) },
        ).load(
            appContext, runController,
            loadConfiguredMcpUrls = mcpRuntime::configuredHttpUrls,
            onPeerUrls = onPeerUrls.takeIf {
                !runController.isOnDeviceOnly && trustedMemoryTurn && !workflow.simpleChatMode && request.config.supportsTools
            },
        ) {
            RuntimeInvocationScope.withControllerSuspend(runController) { mcpRuntime.load() }
        }
        val executionSelection = RuntimeInvocationScope.withControllerSuspend(runController) {
            withContext(Dispatchers.IO) {
                runController.throwIfCancelled()
                LinuxEnvironmentSettingsRepository.executionSelection(appContext).also { runController.throwIfCancelled() }
            }
        }
        val subagentParallelism = RuntimeConfigRepository.subagentSettings().resolvedMaxParallelAgents
        val compactionConfig = resolveCompactionConfig(appContext, request)

        return PreparedRunEnvironment(
            canonicalRun = canonicalRun, approvalStore = input.approvalStore, approvalPolicy = input.approvalPolicy,
            approvalSession = input.approvalSession, currentModel = input.currentModel,
            skillIndexService = skillIndexService, skillLoader = skillLoader,
            skillResourceReader = skillResourceReader, skillPackageInstaller = skillPackageInstaller,
            githubSkillSource = githubSkillSource, skillContext = selection.context, skillCoordination = selection.coordination,
            memoryEnabled = memoryEnabled, uiPayload = uiPayload, conversationId = conversationId,
            meetingId = meetingId, taskId = taskId, workflowScopeId = workflowScopeId,
            recoveredInput = recoveredInput, safeInputReplay = workflow.safeInputReplay, workflowPolicy = workflowPolicy,
            simpleChatMode = workflow.simpleChatMode, workflowModeInstruction = workflow.workflowModeInstruction,
            roleplayContext = roleplayContext, trustedMemoryTurn = trustedMemoryTurn,
            projectReceipt = projectReceipt, projectWorkspace = projectWorkspace, subjectMemory = subjectMemory, runMemoryScope = runMemoryScope,
            personaStyle = personaStyle, skillDraftCommand = skillDraftCommand, learningIsolation = learningIsolation,
            promptScope = promptScope, characterMemoryTools = characterMemoryTools,
            personalMemoryAllowed = personalMemoryAllowed, memoryScopes = memoryScopes,
            explicitMemoryCommand = explicitMemoryCommand, explicitMemoryReceipt = explicitMemoryReceipt,
            memoryContext = memoryContext, memorySearch = memorySearch, pendingSkillConflict = pendingSkillConflict,
            toolSnapshots = toolSnapshots, executionSelection = executionSelection,
            subagentParallelism = subagentParallelism, compactionConfig = compactionConfig,
        )
    }

    private suspend fun resolveCompactionConfig(
        appContext: Context,
        request: AgentRuntimeWire.RunRequest,
    ): ModelConfig? = withContext(Dispatchers.IO) {
        val meetingRoomId = request.promptScope.meetingRoomId.takeIf(String::isNotBlank)
        val conversationId = request.promptScope.conversationId.takeIf(String::isNotBlank)
            ?: request.handoff?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
                ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }?.takeIf(String::isNotBlank)
        val scopedBinding = meetingRoomId?.let { MeetingRepository.roomCompactionBinding(appContext, it) }
            ?: conversationId?.let { ConversationExtensionRepository.compactionBinding(appContext, it) }
        NexoModelCatalog.resolveBackgroundLightConfig(BackgroundLightSubtask.COMPACTION, null, scopedBinding)
            ?: RuntimeConfigRepository.compactionRuntimeConfig(request.config, scopedBinding)
    }
}
