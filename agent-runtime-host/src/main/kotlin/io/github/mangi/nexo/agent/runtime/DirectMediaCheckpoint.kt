package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import org.json.JSONObject

object DirectMediaCheckpoint {
    /** Validate the stored request before the one-shot handoff is committed. */
    internal fun matchesCheckpoint(
        loaded: AgentRuntimeWire.RunRequest,
        item: PendingApprovalItem,
        checkpointRoot: JSONObject,
    ): Boolean = try {
        check(NexoRunMapper.canonicalRunId(loaded.runId) == NexoRunMapper.canonicalRunId(item.runId))
        validatedCommand(loaded, item, checkpointRoot)
        true
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: IllegalStateException) {
        false
    } catch (_: org.json.JSONException) {
        false
    }

    fun validatedCommand(
        request: AgentRuntimeWire.RunRequest,
        ticket: PendingApprovalItem,
        checkpoint: JSONObject,
    ): RuntimeDirectMediaActions.Command {
        val originalId = request.resumedFromRunId ?: request.runId
        check(request.handoff?.id == originalId)
        val command = RuntimeDirectMediaActions.command(request.copy(runId = originalId))
        val call = command.call
        check(call.name == ticket.toolName && call.id == ticket.toolCallId)
        val digest = A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)
        check(digest.isNotEmpty() && ticket.argumentsDigest == digest)
        val owner = NexoRunMapper.canonicalRunId(ticket.runId)
        check(checkpoint.opt("run_id") == owner.value)
        val pending = checkpoint.getJSONObject("pending_approval")
        check(pending.opt("approval_id") == ticket.approvalId && pending.opt("tool_name") == call.name &&
            pending.opt("tool_call_id") == call.id && pending.opt("arguments_digest") == digest)
        if (pending.has("direct_media_fingerprint")) {
            check(pending.opt("direct_media_fingerprint") == RunCheckpointCodec.directMediaFingerprint(request))
        } else {
            // Legacy speech arguments only contained text. The provider cannot be recovered safely.
            check(command.speechProvider == null && owner.value == originalId)
        }
        return command
    }
}
