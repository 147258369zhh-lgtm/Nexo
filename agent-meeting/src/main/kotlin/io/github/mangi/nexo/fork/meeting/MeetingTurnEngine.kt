package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelTitleGeneration
import io.github.mangi.nexo.core.AgentLogger
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.mangi.nexo.agent.runtime.AgentEvent

/**
 * 会议室运行器：主持人可独立执行或分派，参与者通过独立模型上下文执行任务。
 * 所有真实任务先写入 meeting_tasks，再进入运行状态，便于进程重启后识别未完成项。
 */

abstract class MeetingTurnEngine(
    private val store: MeetingStore<*>,
    private val jobs: MeetingJobs,
    private val creation: MeetingRoomCreation,
    private val defaultRuntime: MeetingParticipantRuntime,
    transcript: MeetingTranscriptWriter,
    isModelFallback: (AgentEvent) -> Boolean,
    titleGenerator: ModelTitleGeneration<*>,
    private val logger: AgentLogger,
) {
    private val activeRooms = ConcurrentHashMap.newKeySet<String>()
    private val calls = MeetingParticipantCalls(store, jobs, transcript, defaultRuntime, ::completeAsRemoteA2AParticipant, isModelFallback)
    private val planner = MeetingHostPlanner(store, creation, calls)
    private val execution = MeetingTaskExecution(store, calls, ::committedUserAnswers)
    private val titles = MeetingTitles(store, titleGenerator, logger)

    protected abstract fun prepareMemory(context: Context)
    protected abstract suspend fun captureMemory(
        context: Context, roomId: String, userMessageId: String, text: String, confirmedConclusion: String?,
    )
    protected abstract fun committedUserAnswers(context: Context, runId: String): String?
    protected abstract suspend fun completeAsRemoteA2AParticipant(
        context: Context, participant: MeetingParticipantEntity, remoteAgentId: String, prompt: String,
    ): String

    suspend fun resumeInput(
        context: Context,
        participant: MeetingParticipantEntity,
        continuation: io.github.mangi.nexo.agent.runtime.RecoveredRunInputStore.Prepared,
    ): Boolean = execution.resumeInput(context, participant, continuation)

    suspend fun runTurn(
        context: Context,
        roomId: String,
        rawText: String,
        attachments: ConversationAttachments = ConversationAttachments(),
        toolPolicy: AgentToolPolicy = AgentToolPolicy.UNRESTRICTED,
        runtime: MeetingParticipantRuntime = defaultRuntime,
        userMessageId: String = UUID.randomUUID().toString(),
        forceNewWorkflowRound: Boolean = false,
    ): Boolean = runTurnOutcome(
        context, roomId, rawText, attachments, toolPolicy, runtime, userMessageId,
        forceNewWorkflowRound = forceNewWorkflowRound,
    ) != MeetingTurnOutcome.REJECTED

    suspend fun runTurnOutcome(
        context: Context,
        roomId: String,
        rawText: String,
        attachments: ConversationAttachments = ConversationAttachments(),
        toolPolicy: AgentToolPolicy = AgentToolPolicy.UNRESTRICTED,
        runtime: MeetingParticipantRuntime = defaultRuntime,
        userMessageId: String = UUID.randomUUID().toString(),
        quietProgress: Boolean = false,
        onDeviceOnly: Boolean = io.github.mangi.nexo.agent.runtime.RunProcessingConstraint.fromUserText(rawText),
        forceNewWorkflowRound: Boolean = false,
    ): MeetingTurnOutcome = withContext(MeetingToolBoundary(toolPolicy, runtime, quietProgress, onDeviceOnly, userMessageId)) {
        val outcome = runTurnInternal(context, roomId, rawText, attachments, userMessageId, forceNewWorkflowRound)
        val boundary = requireNotNull(coroutineContext[MeetingToolBoundary])
        if (!boundary.restrictedOutput.get() && !boundary.unknownOutput.get() &&
            outcome == MeetingTurnOutcome.SUCCEEDED && rawText.isNotBlank() && runtime === defaultRuntime) {
            if (boundary.titleReplyConfigs.isNotEmpty()) {
                titles.generate(context.applicationContext, roomId, userMessageId, rawText, boundary.titleReplyConfigs.toMap())
            }
        }
        outcome
    }

    private suspend fun runTurnInternal(
        context: Context,
        roomId: String,
        rawText: String,
        attachments: ConversationAttachments,
        userMessageId: String,
        forceNewWorkflowRound: Boolean = false,
    ): MeetingTurnOutcome {
        val text = rawText.trim()
        if ((text.isEmpty() && attachments.isEmpty) || !activeRooms.add(roomId)) return MeetingTurnOutcome.REJECTED
        val queuedTasks = mutableListOf<MeetingTaskEntity>()
        val startedTaskIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        try {
            prepareMemory(context)
            val snapshot = store.runtimeSnapshot(context, roomId) ?: return MeetingTurnOutcome.REJECTED
            val includePrivate = kotlin.coroutines.coroutineContext[MeetingToolBoundary]?.restrictedOutput?.get() == true
            val visibleMessages = if (includePrivate) snapshot.messages
                else store.shareableMeetingMessages(context, roomId, snapshot.messages)
            val globalSettings = MeetingSettingsStore.get(context).current
            val meetingSettings = globalSettings.copy(
                blindComparisonEnabled = store.blindComparison(context, roomId) ?: globalSettings.blindComparisonEnabled,
            )
            // Capture history before appending the current user message. The current request is sent
            // as the new prompt, while this snapshot supplies only established room memory.
            val participantHistory = mutableMapOf<String, List<ConversationMessage>>()
            val historyImageCache = mutableMapOf<Pair<String, String>, String?>()
            snapshot.participants.forEach { participant ->
                participantHistory[participant.profileName] = store.participantHistory(
                    context = context,
                    roomId = roomId,
                    profileName = participant.profileName,
                    messages = snapshot.messages,
                    isHost = participant.isHost,
                    includeOnDeviceHistory = includePrivate,
                    imageCache = historyImageCache,
                )
            }
            val routing = MeetingMentionRouter.route(
                text = text,
                availableProfiles = snapshot.participants.filter { it.enabled }.map { it.profileName },
                maxParticipants = meetingSettings.maxParallelParticipants,
                hostProfile = snapshot.participants.firstOrNull { it.isHost }?.profileName ?: snapshot.room.hostProfile,
            )
            store.beginTurn(context, roomId, userMessageId, text, attachments, includePrivate, routing)

            try {
                captureMemory(context, roomId, userMessageId, text, snapshot.messages.lastOrNull()?.takeIf {
                    it.authorType == MeetingAuthorType.HOST && it in visibleMessages
                }?.content)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure.rethrowMeetingControl()
                logger.warn("Meeting memory capture unavailable: type=${failure.javaClass.simpleName}")
            }
            val host = snapshot.participants.firstOrNull { it.isHost }
                ?: snapshot.participants.firstOrNull { it.profileName == snapshot.room.hostProfile }
            if (host == null || !host.enabled) {
                store.appendMessage(
                    context = context,
                    roomId = roomId,
                    authorType = MeetingAuthorType.SYSTEM,
                    authorProfile = null,
                    authorName = "Meeting",
                    content = "主持人不可用、已停用或已被移除，本轮没有启动参与者。请在会议室设置中重新启用或选择主持人。",
                )
                store.setRoomStatus(context, roomId, MeetingRoomStatus.WAITING_FOR_USER)
                return MeetingTurnOutcome.HANDLED
            }

            if (routing is MeetingRoutingDecision.UnknownMentions) {
                store.appendMessage(
                    context = context,
                    roomId = roomId,
                    authorType = MeetingAuthorType.SYSTEM,
                    authorProfile = null,
                    authorName = host.displayName,
                    content = "未找到被提及的参与者：${routing.mentions.joinToString(", ", transform = MeetingMentionRouter::describeUnknown)}",
                )
                store.setRoomStatus(context, roomId, MeetingRoomStatus.WAITING_FOR_USER)
                return MeetingTurnOutcome.HANDLED
            }

            // Workflow rooms execute Stage 1..N on the initial round (or when explicitly triggered via
            // forceNewWorkflowRound). Once a workflow delivery has completed, subsequent user messages
            // default to contextual follow-up (@member mentions or Host-assisted follow-up).
            var workflowFollowUp = false
            snapshot.room.workflowSnapshotJson?.takeUnless { meetingSettings.blindComparisonEnabled }?.let { encoded ->
                val template = MeetingWorkflowTemplate.decode(encoded)
                val deliveredBefore = !forceNewWorkflowRound &&
                    store.hasCompletedWorkflowDelivery(context, roomId, template.id)
                if (deliveredBefore) {
                    workflowFollowUp = true
                } else {
                    val workflowSnapshot = if (snapshot.participants.count { it.enabled && !it.isHost } < template.minParticipants) {
                        try {
                            val recruitment = planner.askHostToPlan(context, roomId, host, snapshot.participants,
                                "会议用途：${template.title}。本次只招募并编排阶段角色，不启动工作；须凑齐至少${template.minParticipants}位非主持成员，后续由既定阶段调度器执行。\n" +
                                    "用途说明：${template.description}\n用户任务：$text",
                                maxOf(meetingSettings.maxParallelParticipants, template.minParticipants),
                                participantHistory.getValue(host.profileName), minimumParticipants = template.minParticipants)
                            try { store.createPlannedParticipants(context, roomId, recruitment.recruits) }
                            catch (error: Throwable) {
                                error.rethrowMeetingControl()
                                throw MeetingHostPlanningFailure("agent_creation_failed", "临时参与者创建失败，没有启动执行。", true, error)
                            }
                            (store.runtimeSnapshot(context, roomId) ?: snapshot).copy(messages = visibleMessages)
                        } catch (failure: MeetingHostPlanningFailure) {
                            store.appendMessage(context, roomId, MeetingAuthorType.SYSTEM,
                                host.profileName, host.displayName, failure.message.orEmpty())
                            store.setRoomStatus(context, roomId,
                                if (failure.requestFailed) MeetingRoomStatus.FAILED else MeetingRoomStatus.WAITING_FOR_USER)
                            return if (failure.requestFailed) MeetingTurnOutcome.REJECTED else MeetingTurnOutcome.HANDLED
                        }
                    } else snapshot.copy(messages = visibleMessages)
                    return MeetingWorkflowRunner.run(
                        MeetingWorkflowSession(store, jobs, creation, context, workflowSnapshot.room.id),
                        workflowSnapshot, template, text, userMessageId, meetingSettings,
                    ) { stage, actor, prompt, limit ->
                        execution.executeWorkflowStage(context, stage, actor, "$prompt\n本次交付最多 $limit 个字符。", attachments, limit)
                    }
                }
            }

            if (!meetingSettings.blindComparisonEnabled && routing is MeetingRoutingDecision.HostDispatch &&
                !meetingSettings.autoDispatchWithoutMention
            ) {
                if (workflowFollowUp) {
                    return execution.runHostSolo(context, roomId, host, text, participantHistory.getValue(host.profileName), attachments, queuedTasks, startedTaskIds)
                }
                store.appendMessage(
                    context = context,
                    roomId = roomId,
                    authorType = MeetingAuthorType.SYSTEM,
                    authorProfile = host.profileName,
                    authorName = host.displayName,
                    content = "本轮未启动：当前设置要求明确指定执行者。请直接 @ 一位或多位 Agent。",
                )
                store.setRoomStatus(context, roomId, MeetingRoomStatus.WAITING_FOR_USER)
                return MeetingTurnOutcome.HANDLED
            }

            val effectiveRouting = MeetingMentionRouter.throughHost(routing, host.profileName, text)
            val dispatch = try {
                if (meetingSettings.blindComparisonEnabled) blindComparisonDispatch(
                    text, routing, snapshot.participants, meetingSettings.maxParallelParticipants,
                ) else planner.resolveTargets(
                    context = context,
                    roomId = roomId,
                    text = text,
                    routing = effectiveRouting,
                    host = host,
                    participants = snapshot.participants,
                    maxParticipants = meetingSettings.maxParallelParticipants,
                    history = participantHistory.getValue(host.profileName),
                )
            } catch (failure: MeetingHostPlanningFailure) {
                store.appendMessage(context, roomId, MeetingAuthorType.SYSTEM,
                    host.profileName, host.displayName, failure.message.orEmpty())
                store.setRoomStatus(context, roomId,
                    if (failure.requestFailed) MeetingRoomStatus.FAILED else MeetingRoomStatus.WAITING_FOR_USER)
                return if (failure.requestFailed) MeetingTurnOutcome.REJECTED else MeetingTurnOutcome.HANDLED
            }
            if (dispatch.solo) {
                return execution.runHostSolo(context, roomId, host, text, participantHistory.getValue(host.profileName), attachments, queuedTasks, startedTaskIds)
            }
            if (dispatch.targets.isEmpty()) {
                store.appendMessage(
                    context = context,
                    roomId = roomId,
                    authorType = MeetingAuthorType.SYSTEM,
                    authorProfile = host.profileName,
                    authorName = host.displayName,
                    content = "本轮未生成有效分工，没有启动执行。请重试，或直接 @ 已启用的参与者。",
                )
                store.setRoomStatus(context, roomId, MeetingRoomStatus.WAITING_FOR_USER)
                return MeetingTurnOutcome.HANDLED
            }

            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val committed = withContext(NonCancellable) {
                store.commitPlannedDispatch(context, roomId, dispatch.recruits, dispatch.targets.map {
                    PlannedMeetingTask(it.participant.profileName, it.instruction, it.dependsOn)
                }).also { queuedTasks.addAll(it.tasks) }
            }
            val actualMembers = (snapshot.participants + committed.participants).associateBy { it.profileName }
            val targets = dispatch.targets.map { it.copy(participant = requireNotNull(actualMembers[it.participant.profileName])) }
            val tasks = committed.tasks.zip(targets).associateBy { it.second.participant.profileName }
            val results = MeetingPlanScheduler.execute<MeetingTaskExecution.WorkResult>(
                plan = tasks.mapValues { (_, entry) -> entry.second.dependsOn },
                maxParallel = MeetingLoadLimit.current(context, meetingSettings.maxParallelParticipants),
            ) { name, completed ->
                val (task, target) = tasks.getValue(name)
                val completedSteps = completed.mapValues { (_, result) -> PlanStepResult(result.content, result.error) }
                val dependencies = MeetingPlanScheduler.inputs(target.dependsOn, completedSteps)
                if (dependencies == null) {
                    val reason = "前置任务未成功，未执行此任务。"
                    store.updateTask(context, task, MeetingTaskStatus.CANCELLED, errorMessage = reason)
                    MeetingTaskExecution.WorkResult(target.participant, "", reason)
                } else {
                    val handoff = dependencies.entries.joinToString("\n\n") { "${it.key}:\n${it.value.take(12_000)}" }
                    withContext(Dispatchers.IO) {
                        execution.executeTask(context, task, target.copy(instruction = target.instruction +
                            if (handoff.isBlank()) "" else "\n\n<dependency_results>\n$handoff\n</dependency_results>"),
                            if (meetingSettings.blindComparisonEnabled) emptyList() else participantHistory[target.participant.profileName].orEmpty(),
                            attachments, blindComparison = meetingSettings.blindComparisonEnabled) { startedTaskIds.add(task.id) }
                    }
                }
            }
            val successful = results.filter { it.content.isNotBlank() }
            if (successful.isEmpty() && !meetingSettings.blindComparisonEnabled) {
                store.setRoomStatus(context, roomId, MeetingRoomStatus.FAILED)
                return MeetingTurnOutcome.HANDLED
            }

            var summarySucceeded = true
            if (meetingSettings.autoSummarizeResults || meetingSettings.blindComparisonEnabled) {
                val summary = execution.summarize(
                    context = context,
                    host = host,
                    userText = text,
                    results = results,
                    history = participantHistory.getValue(host.profileName),
                )
                summarySucceeded = summary.succeeded && summary.content.isNotBlank()
                val message = store.commitParticipantReply(
                    context, host, summary.content.ifBlank {
                        results.joinToString("\n\n") { result ->
                            "${result.participant.displayName}\n${result.content.ifBlank { "本轮缺席" }}"
                        }
                    }, summary.streamRunId, calls.notebookRestriction(summary),
                    snapshot = summary.snapshot, includeOnDeviceHistory = includePrivate,
                )
                calls.rememberTitleReply(message, summary)
                calls.acknowledgeSavedCompletion(context, summary)
            }
            store.setRoomStatus(context, roomId, MeetingRoomStatus.WAITING_FOR_USER)
            return MeetingPlanScheduler.outcome(results.map { PlanStepResult(it.content, it.error) }, summarySucceeded)
        } catch (cancellation: CancellationException) {
            withContext(NonCancellable) {
                queuedTasks.filterNot { it.id in startedTaskIds }.forEach {
                    runCatching { store.updateTask(context, it, MeetingTaskStatus.CANCELLED, errorMessage = "本轮已停止，任务未启动") }
                        .onFailure { failure -> cancellation.addSuppressed(failure) }
                }
                runCatching { store.appendMessage(
                    context = context,
                    roomId = roomId,
                    authorType = MeetingAuthorType.SYSTEM,
                    authorProfile = null,
                    authorName = "Meeting",
                    content = "本轮已停止。已完成的任务和结果会保留，可检查后重新发送。",
                ) }.onFailure { cancellation.addSuppressed(it) }
                runCatching { store.setRoomStatus(context, roomId, MeetingRoomStatus.FAILED) }
                    .onFailure { cancellation.addSuppressed(it) }
            }
            throw cancellation
        } catch (throwable: Throwable) {
            withContext(NonCancellable) {
                queuedTasks.filterNot { it.id in startedTaskIds }.forEach {
                    runCatching { store.updateTask(context, it, MeetingTaskStatus.CANCELLED, errorMessage = "本轮失败，任务未启动") }
                        .onFailure { failure -> throwable.addSuppressed(failure) }
                }
                runCatching { store.appendMessage(
                    context = context,
                    roomId = roomId,
                    authorType = MeetingAuthorType.SYSTEM,
                    authorProfile = null,
                    authorName = "Meeting",
                    content = "本轮运行失败：${throwable.message ?: throwable.javaClass.simpleName}",
                ) }.onFailure { throwable.addSuppressed(it) }
                runCatching { store.setRoomStatus(context, roomId, MeetingRoomStatus.FAILED) }
                    .onFailure { throwable.addSuppressed(it) }
            }
            throwable.rethrowMeetingControl()
            return MeetingTurnOutcome.REJECTED
        } finally {
            activeRooms.remove(roomId)
        }
    }
}
