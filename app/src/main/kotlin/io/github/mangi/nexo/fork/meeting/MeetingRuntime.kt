package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AutomaticTitleGenerator
import io.github.mangi.nexo.fork.a2a.A2AAgentRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.a2a.A2AHttpClient
import io.github.mangi.nexo.fork.a2a.A2AMessage
import io.github.mangi.nexo.fork.a2a.A2APart
import io.github.mangi.nexo.fork.a2a.A2ARole
import io.github.mangi.nexo.fork.a2a.A2ATask
import io.github.mangi.nexo.fork.a2a.A2ATaskState
import io.github.mangi.nexo.fork.a2a.a2aPeerPolicyForManualEndpoint
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONArray
import io.github.mangi.nexo.core.AndroidAgentLogger

/** Bind the meeting engine to application-owned persistence, title provider and peer transport. */
internal object MeetingRuntime : MeetingTurnEngine(
    MeetingRepository, MeetingJobBridge, MeetingRoomCreationBridge, DefaultMeetingParticipantRuntime,
    MeetingExecutionTranscript, { AutomaticTitleGenerator.isModelFallback(it) },
) {
    private val titleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val titleGenerator = AutomaticTitleGenerator()

    override fun prepareMemory(context: Context) {
        io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore.touch(context)
    }

    override suspend fun captureMemory(
        context: Context, roomId: String, userMessageId: String, text: String, confirmedConclusion: String?,
    ) {
        val memory = io.github.zhh_lgtm.nexo.memory.SubjectMemory.access(meetingId = roomId)
        io.github.mangi.nexo.agent.memory.MemoryAutomationCapture.capture(context, "meeting-$roomId-$userMessageId",
            "${memory.owner.key}/message:$userMessageId", text, memory.readable,
            confirmedConclusion = confirmedConclusion)
    }

    override fun generateTitle(
        app: Context, roomId: String, userMessageId: String, rawText: String, configs: Map<String, ModelConfig>,
    ) {
        titleScope.launch {
            try {
                val candidate = MeetingRepository.claimAutomaticTitle(app, roomId, userMessageId, configs.keys)
                    ?: return@launch
                val config = configs[candidate.reply.id] ?: return@launch
                val title = titleGenerator.generate(config, rawText, candidate.reply.content) ?: return@launch
                MeetingRepository.applyAutomaticTitle(app, roomId, candidate, title)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure.rethrowMeetingControl()
                AndroidAgentLogger.warn("Meeting title generation failed: type=${failure.javaClass.simpleName}")
            }
        }
    }

    override fun committedUserAnswers(context: Context, runId: String): String? = runCatching {
        val answers = mutableListOf<JSONObject>()
        io.github.mangi.nexo.data.repository.NexoExecutionStore(context).use { store ->
            val id = io.github.zhh_lgtm.nexo.kernel.api.RunId(runId)
            var sequence = 0L
            var pending = 0
            var failed = false
            while (true) {
                val page = store.timeline(id, sequence, 200)
                if (page.isEmpty()) break
                page.forEach { commit ->
                    if (commit.fact.type == io.github.zhh_lgtm.nexo.kernel.api.RunEventType.USER_INPUT_REQUIRED) pending++
                    if (commit.fact.type == io.github.zhh_lgtm.nexo.kernel.api.RunEventType.USER_INPUT_RESOLVED) {
                        if (pending == 0) failed = true else pending--
                        if (commit.fact.success != true) failed = true
                        else commit.fact.payloadRef?.let { ref ->
                            val body = io.github.mangi.nexo.agent.workflow.WorkflowRevisionStore(context).readCommitted("input", ref)
                            if (body.optString("run_id") == runId && body.optJSONObject("result")?.optString("status") == "answered")
                                answers.add(JSONObject().put("question", body.optString("question")).put("result", body.getJSONObject("result")))
                            else failed = true
                        } ?: run { failed = true }
                    }
                }
                val next = page.last().event.sequence
                if (next <= sequence) return@use null
                sequence = next
            }
            if (pending != 0 || failed || answers.isEmpty()) null else JSONArray(answers).toString().takeIf { it.length <= 12_000 }
        }
    }.onFailure {
        it.rethrowMeetingControl()
        AndroidAgentLogger.warn("Meeting input evidence unavailable: type=${it.javaClass.simpleName}")
    }.getOrNull()

    override suspend fun completeAsRemoteA2AParticipant(
        context: Context,
        participant: MeetingParticipantEntity,
        remoteAgentId: String,
        prompt: String,
    ): String {
        val dao = A2ADatabase.get(context).dao()
        val agent = dao.agent(remoteAgentId)
            ?.takeIf { it.enabled }
            ?: error("A2A 参与者不存在或已停用")
        return A2AHttpClient(a2aPeerPolicyForManualEndpoint(agent.endpointUrl)).use { client ->
            val repository = A2AAgentRepository(
                context = context,
                client = client,
                dao = dao,
            )
            val localTaskId = "meeting-${participant.roomId}-${participant.profileName}-${UUID.randomUUID()}"
            MeetingJobBridge.withAttachedRemoteBinding(context, participant.roomId, agent.id, localTaskId) {
                try {
                    val response = repository.sendMessage(
                        agentId = agent.id,
                        message = A2AMessage(messageId = localTaskId, role = A2ARole.USER, parts = listOf(A2APart(text = prompt))),
                        clientTaskId = localTaskId,
                        returnImmediately = true,
                        preventReplay = true,
                    )
                    response.message?.let { message ->
                        return@withAttachedRemoteBinding message.parts.mapNotNull(A2APart::text).joinToString("\n").trim()
                            .ifBlank { error("A2A 参与者返回空消息") }
                    }
                    var task = response.task ?: error("A2A 参与者未返回任务或消息")
                    while (!task.status.state.isTerminal && !task.status.state.isInterrupted) {
                        delay(2_000L)
                        task = repository.getTask(agent.id, localTaskId)
                    }
                    if (!task.status.state.isTerminal) {
                        error("A2A 任务在等待窗口内未完成：${task.status.state.name}")
                    }
                    if (task.status.state != A2ATaskState.COMPLETED) {
                        error("A2A 任务未成功：${task.status.state.name}")
                    }
                    task.outputText().ifBlank { error("A2A 任务完成但没有文本结果") }
                } finally {
                    withContext(NonCancellable) {
                        // Cleanup is best effort. The persisted state is authoritative even after cancellation.
                        try {
                            withTimeout(5_000L) {
                                val persisted = dao.task(localTaskId)
                                val state = persisted?.state?.let { A2ATaskState.valueOf(it) }
                                if (persisted?.remoteTaskId != null && state != null && !state.isTerminal && !state.isInterrupted) {
                                    repository.cancelTask(agent.id, localTaskId)
                                }
                            }
                        } catch (failure: Exception) {
                            AndroidAgentLogger.warn("Meeting peer cancellation unconfirmed: type=${failure.javaClass.simpleName}")
                        }
                    }
                }
            }
        }
    }

    private fun A2ATask.outputText(): String = buildList {
        status.message?.parts?.mapNotNull(A2APart::text)?.let(::addAll)
        history.asReversed().firstOrNull { it.role == A2ARole.AGENT }
            ?.parts?.mapNotNull(A2APart::text)?.let(::addAll)
        artifacts.forEach { artifact ->
            artifact.parts.mapNotNull(A2APart::text).let(::addAll)
        }
    }.distinct().joinToString("\n").trim()
}
