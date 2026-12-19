package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.matchesDecision
import io.github.mangi.nexo.agent.model.AgentVoiceToolCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.zhh_lgtm.nexo.application.api.ExecutionRunSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Only initial in-app recovery may redeliver an already recorded decision. No tool is invoked here. */
object RuntimeApprovalRecovery {
    suspend fun restoreBound(
        context: Context,
        dispatch: suspend (android.os.IBinder, AgentRuntimeWire.ApprovalDecisionPayload) -> Boolean,
    ) {
        val client = AgentRuntimeClient(context, AndroidAgentLogger)
        restore(context) { payload -> client.withBoundRuntime { binder -> dispatch(binder, payload) } }
    }

    suspend fun restore(
        context: Context,
        dispatch: suspend (AgentRuntimeWire.ApprovalDecisionPayload) -> Boolean,
    ) {
        val journal = RunJournal.get(context)
        val inbox = PendingApprovalInboxRepository(context)
        val waiting = try {
            journal.listWaitingForApproval()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AndroidAgentLogger.warn("Approval recovery unavailable: " + error.safeLogType())
            return
        }
        for (run in waiting) {
            currentCoroutineContext().ensureActive()
            try {
                val payload = decision(journal, inbox, run) ?: continue
                if (!dispatch(payload)) AndroidAgentLogger.warn("Approval recovery deferred or already settled")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AndroidAgentLogger.warn("Approval recovery deferred: " + error.safeLogType())
            }
        }
    }

    private suspend fun decision(
        journal: RunJournal,
        inbox: PendingApprovalInboxRepository,
        run: ExecutionRunSnapshot,
    ): AgentRuntimeWire.ApprovalDecisionPayload? {
        if (run.admittedRequest.source !in setOf(RunSource.CHAT, RunSource.GOAL)) return null
        val owner = run.admittedRequest.runId
        val fact = journal.timeline(owner, run.lastSequence - 1, 1).singleOrNull()?.fact ?: return null
        if (fact.type != RunEventType.APPROVAL_SUSPENDED || fact.state != RunState.WAITING_FOR_APPROVAL) return null
        val id = fact.key.removePrefix("approval:suspended:")
        if (id.isBlank() || id == fact.key || fact.payloadRef != "nexo-approval://$id" ||
            id.startsWith("cli-apr-") || id.startsWith("auto-appr-")
        ) return null
        val item = inbox.find(id) ?: return null
        if (item.origin != PolicyOrigin.LOCAL_USER || item.runId.startsWith("proactive:") ||
            item.toolName != fact.toolName || item.approvalId != id
        ) return null
        val now = System.currentTimeMillis()
        val approved = when (item.status) {
            PendingApprovalStatus.REJECTED -> false
            PendingApprovalStatus.APPROVED_ONCE -> {
                if (item.toolName != AgentVoiceToolCatalog.SYNTHESIZE || item.learnable || item.redLine != null ||
                    now >= item.expiresAtMs || run.admittedRequest.source != RunSource.CHAT
                ) return null
                true
            }
            else -> return null
        }
        // An ancestor may mirror a newer ticket. Only its actual owner can claim it.
        if (!item.matchesDecision(owner, approved, ApprovalGrantScope.ONCE) || (item.decidedAtMs ?: return null) > now) return null
        return AgentRuntimeWire.ApprovalDecisionPayload(item.runId, id, approved)
    }

    /** The stored OAuth and remote-media identities do not prove the current service account. */
    internal suspend fun permitsLocalSpeech(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        item: PendingApprovalItem,
        root: JSONObject,
    ): Boolean {
        if (item.origin != PolicyOrigin.LOCAL_USER || item.status != PendingApprovalStatus.APPROVED_ONCE ||
            item.redLine != null || item.learnable || request.operation != AgentRuntimeWire.OP_DIRECT_MEDIA ||
            request.resumedFromRunId != null || request.resumeFromApproval || request.runId != item.runId ||
            request.config.authMode != ProviderAuthModes.API_KEY || request.config.apiKey.isNotEmpty() ||
            request.config.baseUrl.isNotEmpty() || request.config.model.isNotEmpty()
        ) return false
        if (root.opt("format") != "nexo-runtime-checkpoint" || root.opt("schema_version") != 1 ||
            root.opt("on_device_only") !is Boolean || root.optJSONArray("transcript")?.length() != 0 ||
            root.has("workflow_resume")
        ) return false
        val pending = root.optJSONObject("pending_approval") ?: return false
        if (pending.opt("origin") != item.origin.wireValue || pending.opt("risk_class") != item.risk.wireValue ||
            pending.opt("created_at_ms") != item.createdAtMs ||
            pending.opt("expires_at_ms") != item.expiresAtMs ||
            pending.opt("direct_media_fingerprint") !is String
        ) return false
        // DirectMediaCheckpoint.matchesCheckpoint has already bound the subject, call, digest and provider.
        if (RuntimeDirectMediaActions.command(request).speechProvider != TtsProvider.LOCAL) return false
        val mapped = NexoRunMapper.fromLegacy(request).request
        val run = RunJournal.get(context).findRun(mapped.runId) ?: return false
        val admitted = run.admittedRequest
        return run.state == RunState.WAITING_FOR_APPROVAL && mapped.runId == admitted.runId &&
            mapped.source == admitted.source && mapped.mode == admitted.mode && mapped.sessionId == admitted.sessionId &&
            mapped.hostId == admitted.hostId && ApprovalLearningStore(context).rememberedPolicy(mapped.runId.value) != null
    }
}

