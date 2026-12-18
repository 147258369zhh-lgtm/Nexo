package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.workflow.WorkflowStepRecovery
import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PluginChatAudit
import io.github.mangi.nexo.agent.approval.RunApprovalSession
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.agent.memory.MemoryExtractionApplier
import io.github.mangi.nexo.agent.memory.MemorySearchTool
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.agent.memory.TaskMemoryContextLoader
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.roleplay.CharacterMemoryTools
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import io.github.mangi.nexo.agent.skill.SelectedSkillResolver
import io.github.mangi.nexo.agent.skill.SkillCompatibilityChecker
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.skill.SkillCoordination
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
import io.github.mangi.nexo.agent.workflow.goalRevisionKey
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
import io.github.zhh_lgtm.nexo.approval.ActiveRunPolicies
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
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
    val workflowPolicy: WorkflowRunPolicy?,
    val simpleChatMode: Boolean,
    val workflowModeInstruction: String?,
    val roleplayContext: RoleplayRunContext?,
    val trustedMemoryTurn: Boolean,
    val projectReceipt: String?,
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
    val explicitMemoryReceipt: MemoryAutomationCapture.ExplicitReceipt?,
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
        onBeginExecution: suspend () -> Unit,
    ): PreparedRunEnvironment {
        val currentRequestIds = chatHandoff?.promptSourcePluginRequestIds.orEmpty()
        PluginChatAudit.linkRun(appContext, canonicalRun.runId.value, currentRequestIds, "prompt")
        PluginChatAudit.linkRun(
            appContext, canonicalRun.runId.value,
            request.history.flatMapTo(linkedSetOf()) { it.sourcePluginRequestIds } - currentRequestIds, "history",
        )
        var recoveredInput: RecoveredRunInputStore.Prepared? = null
        if (request.operation == AgentRuntimeWire.OP_RESUME_INPUT) {
            recoveredInput = RecoveredRunInputStore(appContext).use { it.claimExecution(appContext, request.prompt, request.runId) }
            runController.dataBoundary.recordTranscript(recoveredInput.messages)
            runController.recordSourcePlugins(recoveredInput.messages.flatMapTo(linkedSetOf()) { it.sourcePluginIds })
            PluginChatAudit.linkRun(
                appContext, canonicalRun.runId.value,
                recoveredInput.messages.flatMapTo(linkedSetOf()) { it.sourcePluginRequestIds }, "recovered_input",
            )
            if (recoveredInput.onDeviceOnly) runController.requireOnDeviceProcessing()
            recoveredInput.takeIf { it.exact }?.let { recovery ->
                require(recovery.providerId == request.config.providerId && recovery.model == request.config.model) {
                    "原工具结果恢复需要原模型绑定；当前模型已变化，本轮未启动模型请求或重放工具"
                }
            }
        }
        if (runController.isOnDeviceOnly) RecoveredRunInputStore(appContext).use {
            it.requireLocalProcessing(canonicalRun.runId.value)
        }

        val approvalStore = ApprovalLearningStore(appContext)
        val permissionState = SettingsDataStore.agentPermissionState()
        val savedPolicy = approvalStore.rememberedPolicy(canonicalRun.runId.value)
            ?: recoveredInput?.originalRunId?.let(approvalStore::rememberedPolicy)
        val savedTools = savedPolicy?.let { stored ->
            fun strings(name: String): List<String>? = stored.optJSONArray(name)?.let { list ->
                (0 until list.length()).map(list::getString)
            }
            AgentToolPolicy(strings("allowed_tools"), strings("denied_tools").orEmpty())
        } ?: request.toolPolicy
        val capturedMode = savedPolicy?.optString("mode")?.let(AgentPermissionMode::fromWireValue) ?: permissionState.mode
        val approvalPolicy = RunPolicySnapshot(
            canonicalRun.runId.value, savedPolicy?.optLong("captured_at") ?: System.currentTimeMillis(),
            savedPolicy?.optLong("captured_revision") ?: permissionState.revision,
            capturedMode, request.toolPolicy.intersect(savedTools).intersect(AgentBoundaryStore.load()),
            rememberedRestriction = savedPolicy?.optString("effective_mode")?.takeIf(String::isNotBlank)
                ?.let(AgentPermissionMode::fromWireValue) ?: capturedMode,
        )
        approvalPolicy.effectiveMode(permissionState)
        approvalPolicy.persistRestriction = { approvalStore.rememberPolicy(approvalPolicy) }
        approvalStore.rememberPolicy(approvalPolicy)
        ActiveRunPolicies.register(approvalPolicy)

        val approvalSession = RunApprovalSession(
            appContext,
            recoveredInput?.messages?.lastOrNull { it.role == "user" }?.content ?: request.prompt,
            canonicalRun.projectId ?: "conversation:${AgentConversationIdentity.fromHandoff(request.handoff, request.runId)}",
        )
        val currentModel = AtomicReference(request.config)
        // Deterministic PolicyEngine replaces retired LLM IndependentApprovalReviewer.
        runController.bindApprovalPolicy(approvalPolicy, session = approvalSession)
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
        var skillContext = SkillContext(
            installedSkills = skillIndexService.listInstalledSkills().filter { SkillCompatibilityChecker.evaluate(it).available },
        )

        val memoryEnabled = AgentMemoryRepository.isEnabled()
        val uiPayload = request.handoff?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload) }
        val conversationId = uiPayload?.conversationId?.takeIf { it.isNotBlank() }
        onMemoryConversationResolved(conversationId)
        val meetingId = request.handoff?.takeIf { it.source == AgentRuntimeWire.MEETING_HANDOFF_SOURCE }
            ?.payload?.trim()?.takeIf { it.isNotBlank() }
        val taskId = request.handoff?.takeIf { it.source == "scheduled_task" }?.payload?.trim()?.takeIf { it.isNotBlank() }
        val workflowScopeId = conversationId ?: meetingId ?: taskId

        val exactWorkflowInput = recoveredInput?.takeIf { it.exact && it.uncertainTools.isEmpty() && it.workflowMode != null }
        if (exactWorkflowInput != null) check(exactWorkflowInput.workflowMode == canonicalRun.mode.name) {
            "WORKFLOW_MODE_CHANGED_DURING_INPUT_RECOVERY"
        }
        val safeInputReplay = exactWorkflowInput != null && if (canonicalRun.mode == RunMode.GOAL) {
            val scope = checkNotNull(conversationId) { "GOAL_SCOPE_MISMATCH" }
            val saved = GoalPlanNotepadStore.get(appContext).executionSnapshot(scope)
            exactWorkflowInput.workflowGoalRevision?.let {
                check(it == goalRevisionKey(saved.goal)) { "GOAL_CHANGED_DURING_INPUT_RECOVERY" }
                true
            } ?: false
        } else true
        val command = uiPayload?.workflowCommand
        val approvalResume = request.resumeFromApproval || !request.resumedFromRunId.isNullOrBlank()
        val explicitWorkflowResume = command != null || (WorkflowContinuationCheck.isExplicit(request.prompt) &&
            conversationId != null && WorkflowContinuationCheck.continuationMode(request.prompt,
                GoalPlanNotepadStore.get(appContext).executionSnapshot(conversationId)) == canonicalRun.mode &&
            canonicalRun.mode in setOf(RunMode.PLAN, RunMode.GOAL))
        val workflowReviewOnly = recoveredInput?.workflowReviewOnly == true ||
            uiPayload?.reviewRequested == true || WorkflowRunPolicy.reviewOnly(request.prompt)
        val workflowPolicy = conversationId?.takeIf { request.operation == AgentRuntimeWire.OP_CHAT || safeInputReplay }
            ?.let { scope ->
                val store = GoalPlanNotepadStore.get(appContext)
                if (command != null && !approvalResume && !safeInputReplay &&
                    (canonicalRun.mode != command.mode || !command.matches(store.executionSnapshot(scope)))) {
                    throw io.github.mangi.nexo.agent.model.AgentModelFailure("WORKFLOW_VERSION_CHANGED", false,
                        "任务已经更新，请确认当前版本后再继续。")
                }
                if (WorkflowContinuationCheck.requiresLedger(canonicalRun.mode, explicitWorkflowResume, workflowReviewOnly, recoveredInput != null || approvalResume) {
                        store.executionSnapshot(scope)
                    }) {
                    WorkflowContinuationCheck.verify {
                        val state = store.executionSnapshot(scope)
                        val plan = if (canonicalRun.mode == RunMode.GOAL) state.plan else state.checklist
                        val receipts = WorkflowStepRecovery.requiredReceipts(plan)
                        val ledger = NexoExecutionStore.get(appContext)
                        val sessionId = NexoRunMapper.canonicalSessionId(scope)
                        plan?.executionRunId?.let(NexoRunMapper::canonicalRunId)?.takeUnless { it == canonicalRun.runId }
                            ?.let { ledger.closeSettledWorkflowOrphan(sessionId, it, canonicalRun.runId, System.currentTimeMillis()) }
                        ledger.requireGoalEditSettled(sessionId, emptyList(), excludingRoot = canonicalRun.runId, requiredToolReceipts = receipts)
                    }
                }
                val autoEscalate = canonicalRun.mode == RunMode.CHAT && AgentWorkflowAutoEscalationStore.isEnabled(appContext)
                WorkflowRunPolicy(
                    mode = canonicalRun.mode, runId = canonicalRun.runId.value, scope = scope,
                    reviewOnly = workflowReviewOnly,
                    resumeAllowed = recoveredInput != null || explicitWorkflowResume || approvalResume,
                    requirePlanReview = workflowReviewOnly || (canonicalRun.mode == RunMode.PLAN &&
                        !explicitWorkflowResume && !approvalResume && !safeInputReplay),
                    allowAutoEscalation = autoEscalate,
                ) { store.executionSnapshot(scope) }.also { policy ->
                    if (policy.mode in setOf(RunMode.PLAN, RunMode.GOAL) && safeInputReplay) {
                        store.resumeChecklistInput(policy, NexoRunMapper.canonicalRunId(requireNotNull(recoveredInput).originalRunId).value)
                    } else if (policy.mode in setOf(RunMode.PLAN, RunMode.GOAL) && approvalResume) {
                        val previousRunIds = buildSet {
                            request.resumedFromRunId?.takeIf(String::isNotBlank)?.let {
                                add(it)
                                add(NexoRunMapper.canonicalRunId(it).value)
                            }
                            if (request.runId.contains("-resume-")) {
                                val immediateParent = request.runId.substringBeforeLast("-resume-")
                                if (immediateParent.isNotBlank()) {
                                    add(immediateParent)
                                    add(NexoRunMapper.canonicalRunId(immediateParent).value)
                                }
                            }
                        }
                        if (previousRunIds.isNotEmpty()) {
                            store.resumeApprovalCheckpoint(policy, previousRunIds)
                        }
                    }
                }
            }
        runController.workflowPolicy = workflowPolicy
        if (workflowPolicy != null && workflowPolicy.mode in setOf(RunMode.CHAT, RunMode.PLAN, RunMode.GOAL)) {
            io.github.mangi.nexo.agent.workflow.WorkflowCoordinator(appContext, runController, workflowPolicy,
                request.prompt, request.config.supportsTools).prepare(command, safeInputReplay || approvalResume)
        }
        val simpleChatMode = canonicalRun.mode == RunMode.SIMPLE
        val workflowModeInstruction = buildWorkflowInstruction(simpleChatMode, uiPayload, meetingId, recoveredInput, safeInputReplay, workflowPolicy)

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
        val roleplayContext = conversationId?.let { id -> RoleplayRunContext.resolve(appContext, id, contextWindow, memoryEnabled) }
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
        var explicitMemoryReceipt: MemoryAutomationCapture.ExplicitReceipt? = null
        if (projectReceipt == null && !skillDraftCommand && trustedMemoryTurn) {
            try {
                runController.throwIfCancelled()
                explicitMemoryReceipt = withContext(Dispatchers.IO) {
                    val turn = checkNotNull(uiPayload)
                    val messageId = turn.promptMessageId(request.runId)
                    val recentContext = buildRecentMemoryContext(request.history)
                    MemoryAutomationCapture.capture(
                        appContext, if (turn.promptSupplement == null) request.runId else messageId,
                        "${runMemoryScope.key}/message:$messageId", request.prompt, memoryScopes,
                        humanTurn = request.prompt,
                        confirmedConclusion = request.history.lastOrNull()?.takeIf {
                            it.role == "assistant" && !it.contextSummary && it.toolCallsJson.isBlank() && it.contentJson.isBlank()
                        }?.content,
                        recentContext = recentContext,
                    )
                }
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is AgentRunCancelledException || failure is AgentRunPauseException) throw failure
                AndroidAgentLogger.warn("Memory capture unavailable: type=${failure.safeLogType()}")
            }
        }

        val readableSkillScopes = memoryScopes.mapTo(mutableSetOf()) { it.key }
        val ownerWorkflowChat = personalMemoryAllowed && roleplayContext == null
        skillContext = skillContext.copy(
            installedSkills = skillContext.installedSkills.filter { skill ->
                !skill.id.startsWith("auto-") || SkillEvolution.visibleForRun(
                    appContext, skill.id, readableSkillScopes, ownerWorkflowChat, runController.isOnDeviceOnly,
                )
            },
        )
        val requestedSkillIds = uiPayload?.selectedSkillIds.orEmpty()
        val selectedSkills = SelectedSkillResolver.resolve(skillContext.installedSkills, requestedSkillIds)
        require(selectedSkills.error == null) {
            when (selectedSkills.error) {
                "SELECTED_SKILL_SELECTION_INVALID" -> appContext.getString(R.string.chat_skill_selection_invalid)
                else -> appContext.getString(R.string.chat_skill_unavailable)
            }
        }
        if (requestedSkillIds.isNotEmpty()) {
            skillContext = skillContext.copy(installedSkills = selectedSkills.skills, selectedSkillIds = selectedSkills.skills.map { it.id })
        }
        val skillCoordination = SkillCoordination.plan(skillContext.installedSkills, request.prompt, explicitlySelectedIds = skillContext.selectedSkillIds)
        require(!skillContext.selectedSkillIds.isNotEmpty() || !skillCoordination.requiresConfirmation) {
            appContext.getString(R.string.chat_skill_conflict)
        }

        val memoryContext = if (roleplayContext != null || memoryScopes.isEmpty()) AgentMemoryContext.DISABLED else {
            runCatching {
                TaskMemoryContextLoader.build(appContext, memoryScopes, request.prompt, request.config.contextWindow)
            }.getOrElse { throwable ->
                if (throwable is CancellationException || throwable is AgentRunCancelledException || throwable is AgentRunPauseException) throw throwable
                runController.throwIfStopped()
                AndroidAgentLogger.warnThrottled("agent_memory_context_failed") { "Agent memory context unavailable: type=${throwable.safeLogType()}" }
                AgentMemoryContextBuilder.empty(request.config.contextWindow)
            }
        }
        val memorySearch = MemorySearchTool(appContext, memoryScopes)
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
        val toolSnapshots = RuntimeToolSnapshots.load(appContext, runController)
        val executionSelection = RuntimeInvocationScope.withControllerSuspend(runController) {
            withContext(Dispatchers.IO) {
                runController.throwIfCancelled()
                LinuxEnvironmentSettingsRepository.executionSelection(appContext).also { runController.throwIfCancelled() }
            }
        }
        val subagentParallelism = RuntimeConfigRepository.subagentSettings().resolvedMaxParallelAgents
        val compactionConfig = resolveCompactionConfig(appContext, request)

        return PreparedRunEnvironment(
            canonicalRun = canonicalRun, approvalStore = approvalStore, approvalPolicy = approvalPolicy,
            approvalSession = approvalSession, currentModel = currentModel,
            skillIndexService = skillIndexService, skillLoader = skillLoader,
            skillResourceReader = skillResourceReader, skillPackageInstaller = skillPackageInstaller,
            githubSkillSource = githubSkillSource, skillContext = skillContext, skillCoordination = skillCoordination,
            memoryEnabled = memoryEnabled, uiPayload = uiPayload, conversationId = conversationId,
            meetingId = meetingId, taskId = taskId, workflowScopeId = workflowScopeId,
            recoveredInput = recoveredInput, safeInputReplay = safeInputReplay, workflowPolicy = workflowPolicy,
            simpleChatMode = simpleChatMode, workflowModeInstruction = workflowModeInstruction,
            roleplayContext = roleplayContext, trustedMemoryTurn = trustedMemoryTurn,
            projectReceipt = projectReceipt, subjectMemory = subjectMemory, runMemoryScope = runMemoryScope,
            personaStyle = personaStyle, skillDraftCommand = skillDraftCommand, learningIsolation = learningIsolation,
            promptScope = promptScope, characterMemoryTools = characterMemoryTools,
            personalMemoryAllowed = personalMemoryAllowed, memoryScopes = memoryScopes,
            explicitMemoryCommand = explicitMemoryCommand, explicitMemoryReceipt = explicitMemoryReceipt,
            memoryContext = memoryContext, memorySearch = memorySearch, pendingSkillConflict = pendingSkillConflict,
            toolSnapshots = toolSnapshots, executionSelection = executionSelection,
            subagentParallelism = subagentParallelism, compactionConfig = compactionConfig,
        )
    }

    private fun buildRecentMemoryContext(history: List<ConversationMessage>): String? {
        if (history.isEmpty()) return null
        val recent = history.asReversed()
            .asSequence()
            .filter { !it.contextSummary && it.role in setOf("user", "assistant") && it.toolCallsJson.isBlank() && it.contentJson.isBlank() }
            .mapNotNull { msg ->
                val clean = msg.content.trim()
                if (clean.isEmpty()) return@mapNotNull null
                val label = if (msg.role == "user") "用户" else "助手"
                "$label：${clean.take(280)}"
            }
            .take(2)
            .toList()
            .asReversed()
        return recent.takeIf { it.isNotEmpty() }?.joinToString("\n")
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

    private fun buildWorkflowInstruction(
        simpleChatMode: Boolean,
        uiPayload: AgentUiHandoffPayload?,
        meetingId: String?,
        recoveredInput: RecoveredRunInputStore.Prepared?,
        safeInputReplay: Boolean,
        workflowPolicy: WorkflowRunPolicy?,
    ): String? {
        if (simpleChatMode) return null
        if (recoveredInput != null && !safeInputReplay) return "旧记录无法可靠恢复，仅核对现有结果，不重做之前的操作。"
        return workflowPolicy?.coordinator?.instruction()
            ?: "缺少必要的用户决定时单独调用 request_user_input，普通回答不能作为权限审批。"
                .takeIf { uiPayload != null || meetingId != null }
    }
}
