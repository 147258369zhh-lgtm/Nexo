package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Messenger
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * Request preparation (image transfer + runtime model config resolution) and
 * approval-decision checkpoint resume for [AgentRuntimeService].
 */
internal object RuntimeServiceApprovalAndPrep {

    internal class RuntimeConfigUnavailableException : IllegalStateException()

    suspend fun prepareIncomingRequest(
        incoming: AgentRuntimeWire.IncomingRunRequest,
        run: RuntimeRunRegistry.Run,
        isNexoProcess: Boolean,
    ): AgentRuntimeWire.RunRequest {
        run.session.controller.throwIfCancelled()
        run.awaitPredecessorsSuspend()
        val request = AgentRuntimeRequestConfigResolver.constrainPresentation(
            AgentRuntimeImageTransfer.materialize(incoming),
            isNexoProcess,
        )
        if (!AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request, isNexoProcess)) {
            return request
        }
        val runtimeConfig = when {
            !isNexoProcess -> RuntimeConfigRepository.oemRuntimeConfigFor(
                providerId = request.config.providerId,
                authMode = request.config.authMode,
                modelName = request.config.model,
            )
            request.handoff?.source == AgentRuntimeWire.A2A_HANDOFF_SOURCE ->
                NexoModelCatalog.currentPrimaryRuntimeConfig()
            AgentRuntimeRequestConfigResolver.usesDefaultRuntimeConfig(request) ->
                RuntimeConfigRepository.floatingAssistantRuntimeConfig()
            else -> RuntimeConfigRepository.oauthRuntimeConfigFor(
                providerId = request.config.providerId,
                authMode = request.config.authMode,
                modelName = request.config.model,
            )
        } ?: throw RuntimeConfigUnavailableException()
        return AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, runtimeConfig, isNexoProcess)
    }

    suspend fun handleApprovalDecision(
        context: Context,
        payload: AgentRuntimeWire.ApprovalDecisionPayload,
        suspendedRequests: ConcurrentHashMap<String, AgentRuntimeWire.RunRequest>,
        startResumedRun: (AgentRuntimeWire.RunRequest) -> Unit,
    ): Boolean {
        val canonical = if (payload.runId.startsWith("run-")) RunId(payload.runId) else NexoRunMapper.canonicalRunId(payload.runId)
        val journal = RunJournal.get(context)
        val cached = suspendedRequests.remove(payload.runId) ?: suspendedRequests.remove(canonical.value)
        cached?.let {
            suspendedRequests.remove(it.runId)
            suspendedRequests.remove(NexoRunMapper.canonicalRunId(it.runId).value)
        }
        val persistedOnDisk = cached == null &&
            (SuspendedRunRequestStore.exists(context, canonical.value) || SuspendedRunRequestStore.exists(context, payload.runId))
        val persisted = journal.findRun(canonical)
        val item = PendingApprovalInboxRepository(context).find(payload.approvalId)
        if (!payload.approved) {
            if (persisted?.state == RunState.WAITING_FOR_APPROVAL) {
                runCatching {
                    journal.commitApprovalDecision(
                        runId = canonical,
                        approvalId = payload.approvalId,
                        toolName = item?.toolName,
                        approved = false,
                        scope = payload.scope,
                        reason = payload.reason,
                    )
                }
            }
            runCatching {
                RecoveredRunInputStore(context).use { store ->
                    store.finish(payload.runId, false)
                    cached?.let { store.finish(it.runId, false) }
                }
            }
            SuspendedRunRequestStore.delete(context, canonical.value)
            SuspendedRunRequestStore.delete(context, payload.runId)
            OtpPlaceholderVault.Default.clearRun(payload.runId)
            OtpPlaceholderVault.Default.clearRun(canonical.value)
            RunSessionApprovalGrants.clearRun(payload.runId)
            RunSessionApprovalGrants.clearRun(canonical.value)
            return persisted != null || cached != null || persistedOnDisk
        }

        val loaded = cached
            ?: SuspendedRunRequestStore.load(context, canonical.value)
            ?: SuspendedRunRequestStore.load(context, payload.runId)
            ?: return false
        SuspendedRunRequestStore.delete(context, canonical.value)
        SuspendedRunRequestStore.delete(context, loaded.runId)

        val baseRequest = if (loaded.config.authMode != ProviderAuthModes.API_KEY && loaded.config.apiKey.isBlank()) {
            val refreshed = runCatching {
                RuntimeConfigRepository.oauthRuntimeConfigFor(
                    providerId = loaded.config.providerId,
                    authMode = loaded.config.authMode,
                    modelName = loaded.config.model,
                )
            }.getOrNull()
            if (refreshed != null) AgentRuntimeRequestConfigResolver.applyRuntimeConfig(loaded, refreshed, isNexoProcess = true)
            else loaded
        } else loaded

        if (persisted?.state == RunState.WAITING_FOR_APPROVAL) {
            runCatching {
                journal.commitApprovalDecision(
                    runId = canonical,
                    approvalId = payload.approvalId,
                    toolName = item?.toolName,
                    approved = true,
                    scope = payload.scope,
                    reason = payload.reason,
                )
            }
        }
        val checkpoint = journal.loadCheckpoint(canonical)
        val checkpointRoot = checkpoint?.payload?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
        val savedTranscript = checkpointRoot?.optJSONArray("transcript")?.let {
            runCatching { AgentConversationCodec.decodeTranscript(it.toString()) }.getOrNull()
        }.orEmpty()
        val savedWorkflowMode = checkpointRoot?.optJSONObject("workflow_resume")
            ?.optString("mode")
            ?.takeIf { it in setOf("PLAN", "GOAL") }
        val savedOnDeviceOnly = checkpointRoot?.optBoolean("on_device_only", false) == true
        val sanitizedTranscript = sanitizeTranscriptForApprovalResume(savedTranscript, item)
        val resumedRunId = "${baseRequest.runId}-resume-${payload.approvalId.take(8)}"
        val resumedCanonical = NexoRunMapper.canonicalRunId(resumedRunId).value
        if (item != null) {
            if (payload.scope == ApprovalGrantScope.FOR_THIS_RUN && item.redLine == null) {
                RunSessionApprovalGrants.grantForRun(resumedRunId, item.toolName, item.scopeKey)
                RunSessionApprovalGrants.grantForRun(resumedCanonical, item.toolName, item.scopeKey)
            } else {
                RunSessionApprovalGrants.grantOnce(resumedRunId, item.approvalId, item.toolName, item.argumentsDigest)
                RunSessionApprovalGrants.grantOnce(resumedCanonical, item.approvalId, item.toolName, item.argumentsDigest)
            }
        }
        val wasResumeInput = baseRequest.operation == AgentRuntimeWire.OP_RESUME_INPUT
        if (wasResumeInput) {
            // The original OP_RESUME_INPUT run already claimed input_outbox; finalize it before
            // handing off to an approval-resumed OP_CHAT continuation so prepare() never re-claims.
            runCatching { RecoveredRunInputStore(context).use { it.finish(baseRequest.runId, true) } }
        }
        val (resumedHistory, resumedPrompt, resumedImages, resumeFromApproval) = if (wasResumeInput) {
            // For OP_RESUME_INPUT, baseRequest.prompt is the input requestId (not user text) and
            // baseRequest.history already contains the claimed continuation messages.
            ResumedInputs(
                history = baseRequest.history + sanitizedTranscript,
                prompt = "",
                images = emptyList(),
                resumeFromApproval = true,
            )
        } else if (sanitizedTranscript.isEmpty()) {
            ResumedInputs(
                history = baseRequest.history,
                prompt = baseRequest.prompt,
                images = baseRequest.images,
                resumeFromApproval = baseRequest.resumeFromApproval,
            )
        } else {
            val originalUserTurn = if (!baseRequest.resumeFromApproval &&
                (baseRequest.prompt.isNotBlank() || baseRequest.images.isNotEmpty())
            ) {
                AgentModelClient.buildUserHistoryMessage(baseRequest.prompt, baseRequest.images)
            } else null
            ResumedInputs(
                history = baseRequest.history + listOfNotNull(originalUserTurn) + sanitizedTranscript,
                prompt = "",
                images = emptyList(),
                resumeFromApproval = true,
            )
        }
        val originCanonical = baseRequest.resumedFromRunId?.takeIf(String::isNotBlank) ?: canonical.value
        val resumedHandoff = if (savedWorkflowMode != null &&
            baseRequest.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
        ) {
            val uiPayload = AgentUiHandoffPayload.from(baseRequest.handoff.payload)
            if (uiPayload.workflowMode.equals("CHAT", ignoreCase = true)) {
                baseRequest.handoff.copy(payload = uiPayload.copy(workflowMode = savedWorkflowMode).toJson())
            } else baseRequest.handoff
        } else baseRequest.handoff
        val resumedRequest = baseRequest.copy(
            runId = resumedRunId,
            prompt = resumedPrompt,
            images = resumedImages,
            history = resumedHistory,
            operation = if (wasResumeInput) AgentRuntimeWire.OP_CHAT else baseRequest.operation,
            // Keep the original handoff.id intact so chat UI / archive / pending receipt correlate seamlessly;
            // restore auto-escalated workflow mode and on-device privacy lock when resuming from approval.
            handoff = resumedHandoff,
            onDeviceOnly = baseRequest.onDeviceOnly || savedOnDeviceOnly,
            resumeFromApproval = resumeFromApproval,
            resumedFromRunId = originCanonical,
        )
        startResumedRun(resumedRequest)
        return true
    }

    private data class ResumedInputs(
        val history: List<AgentModelClient.ConversationMessage>,
        val prompt: String,
        val images: List<AgentModelClient.ModelImage>,
        val resumeFromApproval: Boolean,
    )

    internal fun sanitizeTranscriptForApprovalResume(
        transcript: List<AgentModelClient.ConversationMessage>,
        pendingItem: PendingApprovalItem?,
    ): List<AgentModelClient.ConversationMessage> {
        if (transcript.isEmpty()) return emptyList()
        val mutable = transcript.toMutableList()
        var lastAssistantWithCalls = -1
        for (i in mutable.indices.reversed()) {
            if (mutable[i].role == "assistant" && mutable[i].toolCallsJson.isNotBlank()) {
                lastAssistantWithCalls = i
                break
            }
            if (mutable[i].role != "tool") break
        }
        if (lastAssistantWithCalls < 0) return mutable
        val callArray = runCatching { JSONArray(mutable[lastAssistantWithCalls].toolCallsJson) }.getOrNull()
            ?: return mutable
        val requestedCalls = buildList {
            for (i in 0 until callArray.length()) {
                val obj = callArray.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val name = obj.optJSONObject("function")?.optString("name").orEmpty()
                if (id.isNotBlank()) add(id to name)
            }
        }
        if (requestedCalls.isEmpty()) return mutable
        val answeredIds = mutable.subList(lastAssistantWithCalls + 1, mutable.size)
            .filter { it.role == "tool" }
            .mapTo(mutableSetOf()) { it.toolCallId }
        val missingCalls = requestedCalls.filterNot { (id, _) -> id in answeredIds }
        if (missingCalls.isEmpty()) return mutable
        if (answeredIds.isEmpty() && lastAssistantWithCalls == mutable.lastIndex) {
            mutable.removeAt(lastAssistantWithCalls)
            return mutable
        }
        val approvedCallId = pendingItem?.toolCallId
        val approvedToolName = pendingItem?.toolName
        missingCalls.forEach { (id, name) ->
            val isApprovedCall = (approvedCallId != null && id == approvedCallId) ||
                (approvedCallId == null && approvedToolName != null && name == approvedToolName)
            val code = if (isApprovedCall) "APPROVAL_GRANTED_RETRY_CALL" else "APPROVAL_BATCH_PAUSED"
            val message = if (isApprovedCall) {
                "用户已批准本次 $name 调用，此前挂起时未执行，请立即重新调用该工具继续执行。"
            } else {
                "因同批次前序调用挂起等待审批，本次 $name 调用尚未执行；现已恢复，请按需继续。"
            }
            mutable += AgentModelClient.ConversationMessage(
                role = "tool",
                toolCallId = id,
                content = JSONObject()
                    .put("ok", false)
                    .put("code", code)
                    .put("tool", name)
                    .put("message", message)
                    .toString(),
            )
        }
        return mutable
    }

    fun buildAdmittedRun(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger?,
        incoming: AgentRuntimeWire.IncomingRunRequest?,
        durableExecution: NexoExecutionRecorder,
        runApplicationApi: NexoRunApplicationApi,
        runs: RuntimeRunRegistry,
        ipc: RuntimeServiceIpcSupport,
        onSlotReleased: () -> Unit,
    ): RuntimeRunRegistry.Run {
        lateinit var session: AgentRuntimeSession
        val controller = AgentRunController()
        controller.bindLocalA2AApproval(request.a2aLocalApproval, request.runId, request.a2aContinuationCount)
        controller.bindA2ASettledCalls(request.a2aSettledCalls)
        val parentConversationId = AgentConversationIdentity.fromHandoff(request.handoff, request.runId)
        val scheduledHandoff = request.handoff?.takeIf { it.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE }
        val parentTargetId = if (scheduledHandoff != null) {
            io.github.mangi.nexo.fork.tasks.scheduledTaskIdFromHandoffPayload(scheduledHandoff.payload)
        } else {
            request.handoff?.payload
        }
        controller.bindConversationId(parentConversationId)
        controller.bindExecutionTargetId(parentTargetId)
        controller.bindRecoverySurface(durableExecution.request.source)
        durableExecution.bindController(controller)
        session = AgentRuntimeSession(
            runId = request.runId,
            controller = controller,
            executionRequest = durableExecution.request,
            operation = request.operation,
            executionStartRecorder = durableExecution::start,
            checkpointRecorder = durableExecution::saveCheckpoint,
            approvalSuspensionRecorder = durableExecution::suspendForApproval,
            inputRecorder = durableExecution::prepareInput,
            childExecutionFactory = { operation, childSession, budget, childController ->
                childController.bindConversationId(parentConversationId)
                childController.bindExecutionTargetId(parentTargetId)
                childController.bindRecoverySurface(durableExecution.request.source)
                childController.bindRecoveryActorId(childSession)
                runApplicationApi.openChild(
                    durableExecution.request.runId,
                    operation,
                    childSession,
                    AgentRunResourceSettings.childBudget(budget),
                    childController,
                )
            },
            eventSink = { event -> ipc.sendEventTo(replyTo, event) },
            resultSink = { result -> ipc.sendResultTo(replyTo, result) },
            eventRecorder = { event ->
                if (event is AgentEvent.UserSupplementReceived && controller.isOnDeviceOnly) {
                    RecoveredRunInputStore(context).use { it.requireLocalProcessing(durableExecution.request.runId.value) }
                }
                durableExecution.record(event)
            },
            terminalRecorder = { result ->
                try {
                    val receipt = request.handoff?.let { AgentPendingTerminalReceipt.stage(context, it, result) }
                    durableExecution.finish(result, session.controller.isUserCancelled, receipt?.reference)
                } catch (failure: Exception) {
                    AndroidAgentLogger.error("Execution terminal commit failed: type=${failure.safeLogType()}")
                    throw failure
                }
            },
            telemetry = AgentRunTelemetry(
                request,
                projectId = durableExecution.request.projectId.orEmpty(),
                onSnapshot = RunMetricsActions.ingest(context)::record,
                priceResolver = { provider, model -> AgentTokenPriceStore.resolve(context, provider, model) },
            ),
            beforeTerminalPublish = {
                runs.finish(request.runId, session)?.releaseIncoming()
                AgentExecutionService.release("run:${request.runId}")
                onSlotReleased()
            },
        )
        AndroidRunGateway.get(context).onLiveEvent(durableExecution.request.runId, RunState.ADMITTED, RunEventType.RUN_ADMITTED)
        return RuntimeRunRegistry.Run(request, session, incoming) { ipc.sendRequestIngestedTo(replyTo, request.runId) }
    }

    fun takeSuspendedReply(
        replies: ConcurrentHashMap<String, Messenger>,
        rawRunId: String,
        originRunId: String?,
    ): Messenger? {
        val canonicalId = if (rawRunId.startsWith("run-")) rawRunId else NexoRunMapper.canonicalRunId(rawRunId).value
        val candidate = replies.remove(rawRunId) ?: replies.remove(canonicalId) ?: originRunId?.let(replies::remove)
        replies.remove(canonicalId)
        originRunId?.let(replies::remove)
        return candidate?.takeIf { runCatching { it.binder.isBinderAlive }.getOrDefault(false) }
    }

    fun clearSuspendedReply(replies: ConcurrentHashMap<String, Messenger>, rawRunId: String) {
        replies.remove(rawRunId)
        val canonicalId = if (rawRunId.startsWith("run-")) rawRunId else NexoRunMapper.canonicalRunId(rawRunId).value
        replies.remove(canonicalId)
    }
}
