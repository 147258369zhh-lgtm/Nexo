package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.data.repository.WorkspaceArtifact
import io.github.mangi.nexo.data.repository.WorkspaceArtifactStore
import java.io.File
import java.util.UUID
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val MAX_WORK_RESULT_CHARS = 12_000
private const val MAX_SUMMARY_INPUT_CHARS = 48_000

internal fun Throwable.isMeetingControl(): Boolean =
    this is CancellationException || this is InterruptedException ||
        this is io.github.zhh_lgtm.nexo.run.RunStopSignal ||
        this is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException

fun Throwable.rethrowMeetingControl() {
    if (isMeetingControl() || this !is Exception) throw this
}

internal class MeetingTaskExecution(
    private val store: MeetingStore<*>,
    private val calls: MeetingParticipantCalls,
    private val committedUserAnswers: (Context, String) -> String?,
) {
    suspend fun executeWorkflowStage(
        context: Context,
        stage: MeetingWorkflowStage,
        participant: MeetingParticipantEntity,
        prompt: String,
        attachments: ConversationAttachments,
        outputLimit: Int,
    ): MeetingWorkflowArtifact {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val task = withContext(NonCancellable) { store.startStageTask(context, participant, prompt, stage) }
        try {
            val completion = calls.completeAsParticipant(context, participant,
                AgentFileReferencePromptCodec.format(prompt, attachments.files.map { it.reference }),
                history = emptyList(), taskId = task.id, attachments = attachments,
                phase = when {
                    stage.userClarification && participant.isHost -> MeetingExecutionPhase.INTERVIEW
                    participant.isHost -> MeetingExecutionPhase.FACILITATION
                    else -> MeetingExecutionPhase.WORK
                },
                isolatedContext = true)
            require(completion.content.isNotBlank() && completion.succeeded) { "EMPTY_STAGE_OUTPUT" }
            val content = meetingStageOutput(context, participant.roomId, task.id, completion.content.trim(), outputLimit)
            val message = store.commitParticipantReply(
                context, participant, content, completion.streamRunId, calls.notebookRestriction(completion), task,
            )
            val answerEvidence = if (stage.userClarification) completion.runtimeRunId?.let { committedUserAnswers(context, it) } else null
            calls.acknowledgeSavedCompletion(context, completion)
            calls.rememberTitleReply(message, completion)
            return MeetingWorkflowArtifact(stage.id, participant, content, message.id, userAnswerEvidence = answerEvidence)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { store.updateTask(context, task, MeetingTaskStatus.CANCELLED, errorMessage = "阶段中断；未自动重放") }
                    .onFailure { cancelled.addSuppressed(it) }
            }
            throw cancelled
        } catch (error: Throwable) {
            if (error.isMeetingControl()) {
                cancelTask(context, task, error)
                throw error
            }
            val detail = MeetingEnginePolicy.formatStageError(stage.title, error)
            val message = store.failParticipantTask(context, task, participant, detail, detail)
            return MeetingWorkflowArtifact(stage.id, participant, detail, message.id, succeeded = false)
        }
    }

    suspend fun resumeInput(context: Context, participant: MeetingParticipantEntity,
        continuation: io.github.mangi.nexo.agent.runtime.RecoveredRunInputStore.Prepared): Boolean {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val task = withContext(NonCancellable) { store.startResumeTask(context, participant) }
        val saved = try {
            val completion = calls.completeAsParticipant(context, participant, continuation.requestId,
                history = continuation.messages, taskId = task.id, isolatedContext = true,
                resumeOnDeviceOnly = continuation.onDeviceOnly,
                operation = AgentRuntimeWire.OP_RESUME_INPUT, runIdOverride = continuation.runId,
                phase = if (participant.isHost) MeetingExecutionPhase.INTERVIEW else MeetingExecutionPhase.WORK)
            require(completion.succeeded && completion.content.isNotBlank()) { "续答未成功完成" }
            store.commitParticipantReply(
                context, participant, completion.content, completion.streamRunId,
                if (continuation.onDeviceOnly) true else calls.notebookRestriction(completion),
                task, resumed = true,
            )
            completion
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try {
                    store.failResumeTask(context, task)
                } catch (cleanup: Throwable) {
                    error.addSuppressed(cleanup)
                    throw error
                }
            }
            error.rethrowMeetingControl()
            if (error !is Exception) throw error
            return false
        }
        calls.acknowledgeSavedCompletion(context, saved)
        return true
    }

    suspend fun runHostSolo(context: Context, roomId: String, host: MeetingParticipantEntity,
        text: String, history: List<ConversationMessage>, attachments: ConversationAttachments,
        queuedTasks: MutableList<MeetingTaskEntity>, startedTaskIds: MutableSet<String>): MeetingTurnOutcome {
        val task = withContext(NonCancellable) {
            store.createHostTask(context, roomId, host.profileName, text).also { queuedTasks.add(it) }
        }
        val result = executeTask(context, task, MeetingTarget(host,
            "请作为主持人独立处理用户的请求。不要声称其他参与者已经工作或讨论。\n\n$text"),
            history, attachments) { startedTaskIds.add(task.id) }
        store.setRoomStatus(context, roomId,
            if (result.error == null && result.content.isNotBlank()) MeetingRoomStatus.WAITING_FOR_USER else MeetingRoomStatus.FAILED)
        return if (result.error == null && result.content.isNotBlank()) MeetingTurnOutcome.SUCCEEDED else MeetingTurnOutcome.PARTIAL
    }

    suspend fun executeTask(
        context: Context,
        task: MeetingTaskEntity,
        target: MeetingTarget,
        history: List<ConversationMessage>,
        attachments: ConversationAttachments = ConversationAttachments(),
        blindComparison: Boolean = false,
        onStarted: () -> Unit = {},
    ): WorkResult = withContext(Dispatchers.IO) {
        try {
            store.updateTask(context, task, MeetingTaskStatus.RUNNING)
            onStarted()
            val taskWithFiles = io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec.format(
                request = target.instruction,
                references = attachments.files.map { it.reference },
            )
            val prompt = """
                你正在受控会议室中担任 ${target.participant.displayName}。
                独立完成下面这一项任务，不假设其他参与者的发言。
                如果需要读取用户明确附加的文件，只能通过任务中列出的文件引用访问。
                ${if (target.participant.isHost) "直接向用户输出独立完成的结果，不要虚构其他参与者的工作。" else "直接输出可汇总的工作结果；缺少关键信息时明确列出，不要向用户反问。"}

                <task>
                ${taskWithFiles.take(24_000)}
                </task>
            """.trimIndent()
            val completion = calls.completeAsParticipant(
                context = context,
                participant = target.participant,
                prompt = prompt,
                history = history,
                taskId = task.id,
                attachments = attachments,
                requireWorkTools = !blindComparison,
                isolatedContext = blindComparison,
            )
            val normalized = completion.content.trim()
            require(completion.succeeded && normalized.isNotBlank()) { "成员执行未成功完成或没有返回文本结果" }
            val onDeviceOnly = calls.notebookRestriction(completion)
            val includeOnDeviceHistory = kotlin.coroutines.coroutineContext[MeetingToolBoundary]?.onDeviceOnly == true
            val message = store.commitParticipantReply(
                context, target.participant, normalized, completion.streamRunId, onDeviceOnly, task,
                snapshot = completion.snapshot, includeOnDeviceHistory = includeOnDeviceHistory,
            )
            calls.acknowledgeSavedCompletion(context, completion)
            calls.rememberTitleReply(message, completion)
            WorkResult(target.participant, normalized)
        } catch (timeout: TimeoutCancellationException) {
            if (!kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.isActive) {
                cancelTask(context, task, timeout)
                throw timeout
            }
            val error = "请求超过会议室设置的等待时间"
            store.failParticipantTask(context, task, target.participant, error, error)
            WorkResult(target.participant, "", error)
        } catch (cancellation: CancellationException) {
            cancelTask(context, task, cancellation)
            throw cancellation
        } catch (throwable: Throwable) {
            if (throwable.isMeetingControl()) {
                cancelTask(context, task, throwable)
                throw throwable
            }
            val error = throwable.message ?: throwable.javaClass.simpleName
            store.failParticipantTask(context, task, target.participant, "本轮任务未完成：${error.take(2_000)}", error.take(1_000))
            WorkResult(target.participant, "", error)
        }
    }

    private suspend fun cancelTask(context: Context, task: MeetingTaskEntity, error: Throwable) {
        withContext(NonCancellable) {
            runCatching { store.updateTask(context, task, MeetingTaskStatus.CANCELLED, errorMessage = "本轮已停止") }
                .onFailure { error.addSuppressed(it) }
        }
    }

    suspend fun summarize(
        context: Context,
        host: MeetingParticipantEntity,
        userText: String,
        results: List<WorkResult>,
        history: List<ConversationMessage>,
    ): ParticipantCompletion {
        val material = results.joinToString("\n\n") { result ->
            if (result.content.isBlank()) {
                "### ${result.participant.displayName} (${result.participant.profileName}) — 本轮缺席\n" +
                    "失败原因：${result.error?.take(MAX_WORK_RESULT_CHARS) ?: "没有返回结果"}"
            } else {
                "### ${result.participant.displayName} (${result.participant.profileName})\n" +
                    result.content.take(MAX_WORK_RESULT_CHARS)
            }
        }.take(MAX_SUMMARY_INPUT_CHARS)
        val prompt = """
            你是会议室主持人。请把各参与者的独立工作结果汇总成一份可执行答复。
            保留关键分歧和证据，不虚构未出现的结论；最后列出仍需用户决定的事项。

            <user_request>
            ${userText.take(16_000)}
            </user_request>

            <participant_results>
            $material
            </participant_results>
        """.trimIndent()
        return runCatching {
            calls.completeAsParticipant(context, host, prompt, history, phase = MeetingExecutionPhase.SUMMARY).let { completion ->
                completion.copy(content = completion.content.trim())
            }
        }.getOrElse { error ->
            error.rethrowMeetingControl()
            ParticipantCompletion("主持人汇总失败：${error.message ?: "未知错误"}\n\n$material", null, succeeded = false)
        }
    }

    internal data class WorkResult(
        val participant: MeetingParticipantEntity,
        val content: String,
        val error: String? = null,
    )
}

fun meetingStageOutput(
    context: Context, roomId: String, taskId: String, content: String, outputLimit: Int,
): String {
    if (content.length <= outputLimit) return content
    val directory = File(context.applicationContext.filesDir, "meeting-deliverables")
    check(directory.isDirectory || directory.mkdirs()) { "无法创建会议交付目录" }
    val file = File(directory, "${UUID.randomUUID()}.txt")
    try {
        file.writeText(content, Charsets.UTF_8)
        val artifact = WorkspaceArtifactStore(context).record(
            runId = taskId, path = file.absolutePath, label = "会议阶段完整交付.txt",
            status = WorkspaceArtifact.STATUS_VERIFIED, subjectType = "meeting", subjectId = roomId,
            location = "device", mediaType = "text/plain", sizeBytes = file.length(),
        )
        val reference = "[完整交付已保存，文件引用：${artifact.id}]"
        val previewLimit = (outputLimit - reference.length - 2).coerceAtLeast(0)
        return if (previewLimit == 0) reference else "${content.take(previewLimit)}\n\n$reference"
    } catch (failure: Throwable) {
        if (file.exists() && !file.delete()) failure.addSuppressed(IllegalStateException("无法清理未登记的会议交付"))
        throw failure
    }
}
