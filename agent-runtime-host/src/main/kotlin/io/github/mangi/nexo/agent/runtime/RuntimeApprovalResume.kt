package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Messenger
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.matchesDecision
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

suspend fun RuntimeApprovalSuspensions.handleApprovalDecision(
    context: Context,
    payload: AgentRuntimeWire.ApprovalDecisionPayload,
    recovering: Boolean = false,
    canAdmit: () -> Boolean = { true },
    onClaimed: (AgentRuntimeWire.RunRequest?) -> Unit = {},
    startResumedRun: suspend (AgentRuntimeWire.RunRequest) -> Boolean,
): Boolean {
    val canonical = NexoRunMapper.canonicalRunId(payload.runId)
    val item = PendingApprovalInboxRepository(context).find(payload.approvalId) ?: return false
    if (!item.matchesDecision(canonical, payload.approved, payload.scope)) return false
    val decidedAt = item.decidedAtMs ?: return false
    fun stillValid(): Boolean {
        val now = System.currentTimeMillis()
        return decidedAt <= now && (!payload.approved || now < item.expiresAtMs)
    }
    if (!stillValid()) return false
    val journal = RunJournal.get(context)
    val cached = requests[payload.runId] ?: requests[canonical.value]
    if (cached != null && NexoRunMapper.canonicalRunId(cached.runId) != canonical) return false
    suspend fun commitDecision(resumedRunId: String? = null): Boolean = journal.commitApprovalDecision(
        runId = canonical,
        approvalId = payload.approvalId,
        toolName = item.toolName,
        approved = payload.approved,
        scope = payload.scope,
        reason = payload.reason,
        resumedRunId = resumedRunId,
    ) != null
    fun releaseClaim(request: AgentRuntimeWire.RunRequest?) {
        if (cached != null) {
            requests.remove(payload.runId, cached)
            requests.remove(canonical.value, cached)
            requests.remove(cached.runId, cached)
        }
        onClaimed(request)
    }
    fun discardFile() {
        for (id in setOf(canonical.value, payload.runId)) {
            try {
                SuspendedRunRequestStore.delete(context, id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AndroidAgentLogger.warn("Suspension cleanup failed: " + error.safeLogType())
            }
        }
    }
    if (!payload.approved) {
        if (!canAdmit() || !commitDecision()) return false
        releaseClaim(cached)
        discardFile()
        try {
            val ledger = NexoExecutionStore.get(context)
            RecoveredRunInputStore.finish(ledger.writableDatabase, payload.runId, false)
            cached?.runId?.takeIf { it != payload.runId }?.let {
                RecoveredRunInputStore.finish(ledger.writableDatabase, it, false)
            }
        } catch (error: Exception) {
            AndroidAgentLogger.error("Rejected input finalization failed: " + error.safeLogType())
            if (error is kotlinx.coroutines.CancellationException) throw error
        }
        OtpPlaceholderVault.Default.clearRun(payload.runId)
        OtpPlaceholderVault.Default.clearRun(canonical.value)
        RunSessionApprovalGrants.clearRun(payload.runId)
        RunSessionApprovalGrants.clearRun(canonical.value)
        return true
    }

    val loaded = cached
        ?: SuspendedRunRequestStore.load(context, canonical.value)
        ?: SuspendedRunRequestStore.load(context, payload.runId)
        ?: return false
    if (NexoRunMapper.canonicalRunId(loaded.runId) != canonical) return false

    if (recovering && (loaded.operation != AgentRuntimeWire.OP_DIRECT_MEDIA ||
            loaded.config.authMode != ProviderAuthModes.API_KEY)
    ) return false
    val baseRequest = if (loaded.config.authMode != ProviderAuthModes.API_KEY && loaded.config.apiKey.isBlank()) {
        val refreshed = try {
            oauthRuntimeConfigFor(loaded.config.providerId, loaded.config.authMode, loaded.config.model)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AndroidAgentLogger.warn("Approval configuration refresh failed: " + error.safeLogType())
            null
        }
        if (refreshed != null) AgentRuntimeRequestConfigResolver.applyRuntimeConfig(loaded, refreshed, isNexoProcess = true)
        else loaded
    } else loaded

    val checkpoint = journal.loadCheckpoint(canonical) ?: return false
    val checkpointRoot = checkpoint.payload.let { raw ->
        try {
            JSONObject(raw)
        } catch (_: org.json.JSONException) {
            return false
        }
    }
    if (loaded.operation == AgentRuntimeWire.OP_DIRECT_MEDIA &&
        !DirectMediaCheckpoint.matchesCheckpoint(loaded, item, checkpointRoot)
    ) return false
    if (checkpointRoot.has("run_id") && checkpointRoot.opt("run_id") != canonical.value) return false
    if (checkpointRoot.has("pending_approval")) {
        val pending = checkpointRoot.optJSONObject("pending_approval") ?: return false
        if (pending.optString("approval_id") != item.approvalId || pending.optString("tool_name") != item.toolName ||
            pending.optString("arguments_digest") != item.argumentsDigest.orEmpty() ||
            (pending.opt("tool_call_id") as? String) != item.toolCallId ||
            !checkpointRoot.has("on_device_only")
        ) return false
    }
    if (recovering && !RuntimeApprovalRecovery.permitsLocalSpeech(context, loaded, item, checkpointRoot)) return false
    val savedTranscript = (checkpointRoot.optJSONArray("transcript") ?: return false).let {
        try {
            AgentConversationCodec.decodeTranscript(it.toString())
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
    }
    val savedWorkflowMode = checkpointRoot.optJSONObject("workflow_resume")
        ?.optString("mode")
        ?.takeIf { it in setOf("PLAN", "GOAL") }
    val savedOnDeviceOnly = when (checkpointRoot.opt("on_device_only")) {
        null, false -> false
        true -> true
        else -> return false
    }
    val sanitizedTranscript = sanitizeTranscriptForApprovalResume(savedTranscript, item)
    val resumedRunId = "${baseRequest.runId}-resume-${payload.approvalId}"
    val resumedCanonical = NexoRunMapper.canonicalRunId(resumedRunId).value
    val wasResumeInput = baseRequest.operation == AgentRuntimeWire.OP_RESUME_INPUT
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
            AgentConversationCodec.durableUserMessage(baseRequest.prompt, baseRequest.images)
        } else null
        ResumedInputs(
            history = baseRequest.history + listOfNotNull(originalUserTurn) + sanitizedTranscript,
            prompt = "",
            images = emptyList(),
            resumeFromApproval = true,
        )
    }
    val originCanonical = baseRequest.resumedFromRunId?.takeIf(String::isNotBlank) ?: canonical.value
    val handoff = baseRequest.handoff
    val resumedHandoff = if (savedWorkflowMode != null &&
        handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
    ) {
        val uiPayload = AgentUiHandoffPayload.from(handoff.payload)
        if (uiPayload.workflowMode.equals("CHAT", ignoreCase = true)) {
            handoff.copy(payload = uiPayload.copy(workflowMode = savedWorkflowMode).toJson())
        } else handoff
    } else handoff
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
    // A committed decision is single-use. Complete its handoff or record a terminal
    // failure even if the caller disconnects while the ingress queue is draining.
    kotlinx.coroutines.currentCoroutineContext().ensureActive()
    return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        if (!canAdmit() || !stillValid() || !commitDecision(resumedCanonical)) return@withContext false
        // The claim is single-use even when admission fails. The failed handoff keeps only disk evidence.
        releaseClaim(loaded)
        var admitted = false
        try {
            io.github.mangi.nexo.agent.approval.ApprovalLearningStore(context).inheritPolicy(canonical.value, resumedCanonical)
            if (payload.scope == ApprovalGrantScope.FOR_THIS_RUN && item.redLine == null) {
                RunSessionApprovalGrants.grantForRun(resumedCanonical, item.toolName, item.scopeKey)
            } else {
                RunSessionApprovalGrants.grantOnce(resumedCanonical, item.approvalId, item.toolName, item.argumentsDigest)
            }
            admitted = canAdmit() && stillValid() && startResumedRun(resumedRequest)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.error("Approval admission failed: " + failure.safeLogType())
        } finally {
            if (wasResumeInput) {
                try {
                    RecoveredRunInputStore.finish(NexoExecutionStore.get(context).writableDatabase, baseRequest.runId, admitted)
                } catch (failure: Exception) {
                    AndroidAgentLogger.error("Approval input finalization failed: " + failure.safeLogType())
                }
            }
            if (!admitted) {
                RunSessionApprovalGrants.clearRun(resumedCanonical)
                journal.commitLinkedTerminal(canonical, RunState.FAILED, resumedCanonical, "APPROVAL_ADMISSION_FAILED")
            }
        }
        if (admitted) discardFile()
        admitted
    }
}

private data class ResumedInputs(
    val history: List<ConversationMessage>,
    val prompt: String,
    val images: List<AgentToolProtocol.ModelImage>,
    val resumeFromApproval: Boolean,
)

private fun sanitizeTranscriptForApprovalResume(
    transcript: List<ConversationMessage>,
    pendingItem: PendingApprovalItem?,
): List<ConversationMessage> {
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
        mutable += ConversationMessage(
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

suspend fun RuntimeApprovalSuspensions.dispatchDecision(
    context: Context,
    payload: AgentRuntimeWire.ApprovalDecisionPayload,
    ingress: io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue,
    start: (AgentRuntimeWire.RunRequest, Messenger?) -> Boolean,
    recovering: Boolean = false,
): Boolean {
    val canonical = NexoRunMapper.canonicalRunId(payload.runId).value
    if (ingress.isStopped) return false
    var reply: Messenger? = null
    return handleApprovalDecision(
        context, payload, recovering,
        canAdmit = { !ingress.isStopped },
        onClaimed = { request ->
            // Detach the old route before admission can publish a new suspension for the same origin.
            for (id in listOfNotNull(payload.runId, canonical, request?.runId, request?.resumedFromRunId)) {
                val removed = replies.remove(id)
                if (reply == null) reply = removed
            }
        },
    ) { resumed ->
        ingress.awaitAdmission {
            start(resumed, reply?.takeIf { it.binder.isBinderAlive })
        }
    }
}
