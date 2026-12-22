package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.model.RuntimeModelPreferences
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.runtime.AgentRuntimeResultStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.ScheduledRuntimeDispatch
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.agent.skill.WorkflowSkillSelection
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.a2a.A2AAgentRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.meeting.MeetingRunCoordinator
import io.github.mangi.nexo.fork.meeting.MeetingTurnOutcome
import io.github.mangi.nexo.fork.meeting.MeetingParticipantRuntime
import io.github.mangi.nexo.fork.meeting.DefaultMeetingParticipantRuntime
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Executes durable task runs against the shared Runtime or a remote A2A peer. */
internal class DefaultAgentTaskRunner(
    context: Context,
    stateProvider: () -> AutomationState = { AutomationTriggers.state(context.applicationContext) },
    /** How many quick status reads happen before a non-terminal remote task becomes a durable wait. */
    private val a2aPollAttempts: Int = DEFAULT_A2A_POLL_ATTEMPTS,
    private val a2aPollIntervalMillis: Long = DEFAULT_A2A_POLL_INTERVAL_MILLIS,
    /** Delay before the same logical run queries its remote task again. */
    private val a2aRemoteWaitMillis: Long = DEFAULT_A2A_REMOTE_WAIT_MILLIS,
    private val meetingRuntime: MeetingParticipantRuntime = DefaultMeetingParticipantRuntime,
    deterministicStepExecutor: DeterministicStepExecutor = DeterministicStepExecutor(context.applicationContext),
) : ScheduledTaskRunner(
    appContext = context.applicationContext,
    tasks = { AgentTaskDatabase.get(context.applicationContext).agentTaskDao() },
    triggers = AutomationTriggers,
    stateProvider = stateProvider,
    deterministicStepExecutor = deterministicStepExecutor,
    logger = AndroidAgentLogger,
    showNotification = { id, title, text -> AutomationNotifications.show(context.applicationContext, id, title, text) },
    resultStore = { AgentTaskResultStore(context.applicationContext) },
    acknowledgeRuntime = { id ->
        runInterruptible(Dispatchers.IO) { AgentRuntimeClient(context.applicationContext, AndroidAgentLogger).ackResult(id) }
    },
) {
    init {
        require(a2aPollAttempts >= 0) { "a2aPollAttempts must not be negative" }
        require(a2aPollIntervalMillis >= 0) { "a2aPollIntervalMillis must not be negative" }
        require(a2aRemoteWaitMillis > 0) { "a2aRemoteWaitMillis must be positive" }
    }

    override suspend fun onApprovalWaiting(runId: String, approvalId: String) = reconcileTaskApproval(
        runId, approvalId,
        find = { PendingApprovalInboxRepository(appContext).find(it) },
        deliver = { AgentTaskBackgroundExecutor.deliverDecision(appContext, it, System.currentTimeMillis()) },
        warn = { AndroidAgentLogger.warn(it) },
    )

    private val runtime = ScheduledRuntimeDispatch(
        primary = { NexoModelCatalog.currentPrimaryRuntimeConfig() ?: RuntimeModelPreferences.loadConfig() },
        route = { config, profile, tokens ->
            RuntimeConfigRepository.automationRuntimeConfig(config, profile, estimatedInputTokens = tokens).config
        },
    )

    override suspend fun executeLocal(request: AgentTaskExecutionRequest) =
        executeRuntime(request, scheduledSelfRun = true)

    private suspend fun executeRuntime(
        request: AgentTaskExecutionRequest,
        preloadedSkill: AgentRuntimeWire.PreloadedWorkflowSkill? = null,
        scheduledSelfRun: Boolean = false,
    ): AgentTaskExecutionResult {
        val spec = AutomationSpec.parse(request.policyJson)
        val dispatch = runtime.prepare(
            request.runtimeRunId, request.definitionId, request.targetId, request.resumePrompt(),
            AgentToolPolicy(spec.allowedTools, spec.disallowedTools), spec.quietProgress, preloadedSkill,
        )
        return when (dispatch) {
            is ScheduledRuntimeDispatch.Unavailable ->
                AgentTaskExecutionResult.Failed("AUTOMATION_MODEL_UNAVAILABLE", dispatch.message)
            is ScheduledRuntimeDispatch.Ready -> {
                val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
                val prepared = if (scheduledSelfRun) {
                    dispatch.request.withScheduledArchive(request, spec)
                } else dispatch.request
                val delivered = runInterruptible(Dispatchers.IO) { client.run(prepared, onEvent = {}) }
                settleRuntime(request, delivered)
            }
        }
    }

    override suspend fun activeRuntimeIds(): Set<String>? = runInterruptible(Dispatchers.IO) {
        (AgentRuntimeClient(appContext, AndroidAgentLogger).queryActiveRuns() as? AgentRuntimeClient.ActiveRunsQuery.Known)?.runIds
    }

    override suspend fun readTerminalResult(runtimeRunId: String, definitionId: String): AgentRuntimeWire.RunResult? =
        AgentRuntimeResultStore.readScheduledResult(appContext, runtimeRunId, definitionId)

    private val skills = WorkflowSkillSelection(
        installed = { SkillRuntime.createIndexService(appContext).listInstalledSkills() },
        recipe = { SkillEvolution.runtimeRecipe(appContext, it) },
        load = { entry, reason -> SkillRuntime.createLoader(appContext).load(entry, reason) },
    )

    override suspend fun executeAgentStep(
        request: AgentTaskExecutionRequest, spec: AutomationSpec, step: WorkflowStep,
        stepRunId: String, context: String, dao: AgentTaskDao,
    ): AgentTaskExecutionResult {
        val selected = if (step.kind == WorkflowStepKind.SKILL) {
            when (val result = skills.resolve(
                step.skillId, request.definitionId, spec.memorySubject,
                AgentToolPolicy(spec.allowedTools, spec.disallowedTools),
            )) {
                is WorkflowSkillSelection.Denied -> return AgentTaskExecutionResult.Failed(result.code, result.message)
                is WorkflowSkillSelection.Ready -> result
            }
        } else null
        val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
        val canceller = AgentTaskRuntimeCanceller { id -> runInterruptible(Dispatchers.IO) { client.cancelRun(id) } }
        return runTrackedStep(dao, request.taskRunId, stepRunId, canceller) {
            executeRuntime(
                request.forAgentStep(stepRunId, step, context, spec, selected?.prompt.orEmpty(), selected?.policy),
                preloadedSkill = selected?.preloaded,
            )
        }
    }

    override fun remoteTasks(): RemoteTaskExecution {
        val dao = A2ADatabase.get(appContext).dao()
        return RemoteTaskExecution(
            dao, AgentTaskDatabase.get(appContext).agentTaskDao(),
            a2aPollAttempts, a2aPollIntervalMillis, a2aRemoteWaitMillis,
        ) { client, peer -> A2AAgentRepository(context = appContext, client = client, dao = dao, boundPeer = peer) }
    }

    override suspend fun executeMeeting(
        roomId: String, text: String, policy: AgentToolPolicy, quiet: Boolean, parentJobId: String,
    ): MeetingTurnOutcome = MeetingRunCoordinator.runScheduled(
        context = appContext, roomId = roomId, rawText = text, toolPolicy = policy,
        quietProgress = quiet, runtime = meetingRuntime, parentJobId = parentJobId,
    )

    private companion object {
        const val DEFAULT_A2A_POLL_ATTEMPTS = 6
        const val DEFAULT_A2A_POLL_INTERVAL_MILLIS = 5_000L
        const val DEFAULT_A2A_REMOTE_WAIT_MILLIS = 60_000L
    }
}

/**
 * Best-effort cancellation of the remote A2A task bound to a canceled logical run. The caller has
 * already committed the local cancel fence, so failures here never re-open the run.
 */
internal suspend fun cancelRemoteA2ATask(context: Context, agentId: String, remoteTaskId: String) {
    val dao = A2ADatabase.get(context.applicationContext).dao()
    dao.cancelBoundTask(agentId, remoteTaskId) { client, peer ->
        A2AAgentRepository(context = context.applicationContext, client = client, dao = dao, boundPeer = peer)
    }
}
