package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal class CliApprovalPolicy(
    private val sessions: CliTokenSessions,
    private val permissionModeProvider: suspend () -> AgentPermissionMode,
    private val loadProtectedPackages: suspend () -> Set<String>?,
    private val protectedPackagesUnavailable: PolicyDecision.Deny,
    private val canonicalDigest: (JSONObject) -> String,
    private val learnedPreference: (ApprovalActionScope) -> Boolean,
    private val approvalRecorder: ((CliBridgeRequest, PolicyDecision.AskUser) -> String)?,
    private val approvalTtlMs: Long,
    private val persist: suspend (PendingApprovalItem) -> Unit,
    private val globalAllows: (Set<String>) -> Boolean,
) {
    suspend fun authorize(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
        proxy: Boolean,
        execute: suspend () -> OpenAiProxyReply,
    ): OpenAiProxyReply {
        val boundary = binding.boundary
        val tools = CliCommandBoundary.tools(request)
        fun allowed() = sessions.active(binding) && globalAllows(tools) &&
            (boundary == null || tools.all(boundary.allows))
        fun deny() = if (proxy) NexoCliOpenAiProxy.openAiError(
            403, "policy_denied", "CLI_BOUNDARY_DENIED", "CLI call outside active Run boundary",
            exitCode = CliBridgeResponse.EXIT_POLICY_DENIED,
        ) else CliProtocol.error(403, "CLI_BOUNDARY_DENIED", "CLI call outside active Run boundary",
            CliBridgeResponse.EXIT_POLICY_DENIED)
        if (!allowed()) return deny()
        val activeMode = stricter(permissionModeProvider(), boundary?.mode?.invoke())
        val protectedPackages = loadProtectedPackages()
        if (protectedPackages == null) {
            val denied = protectedPackagesUnavailable
            if (proxy) {
                return NexoCliOpenAiProxy.openAiError(403, "policy_denied", denied.reasonCode,
                    denied.message, exitCode = CliBridgeResponse.EXIT_POLICY_DENIED)
            }
            return CliProtocol.error(403, denied.reasonCode, denied.message, CliBridgeResponse.EXIT_POLICY_DENIED)
        }
        val wasSensitive = sessions.sensitive(binding)
        val policyRequest = sessions.buildPolicyRequest(binding, request, command, protectedPackages)
        val rawDecision = PolicyEngine.evaluate(policyRequest, activeMode)
        val effectiveRunId = resolveEffectiveRunId(binding, request)
        val argsDigest = computeArgsDigest(request)
        val decision = if (rawDecision is PolicyDecision.AskUser) {
            val scope = buildActionScope(binding, request, command, policyRequest, rawDecision, argsDigest)
            if (isPreApproved(activeMode, effectiveRunId, policyRequest.actionName, argsDigest, scope, rawDecision)) {
                PolicyDecision.Allow(reasonCode = "CLI_APPROVAL_GRANT", auditTag = "cli_pre_approved")
            } else {
                rawDecision
            }
        } else {
            rawDecision
        }
        return when (decision) {
            is PolicyDecision.Allow -> {
                // A suspended lookup must never outlive a cancellation, restriction or new private read.
                val peerAllowed = sessions.isA2aPeerAllowed(binding, request, command)
                val currentMode = permissionModeProvider()
                if (!peerAllowed || !allowed() || !wasSensitive && sessions.sensitive(binding) ||
                    stricter(currentMode, boundary?.mode?.invoke()) != activeMode
                ) deny() else execute()
            }
            is PolicyDecision.AskUser -> {
                val approvalId = recordPendingApproval(binding, request, command, policyRequest, decision, argsDigest)
                if (proxy) {
                    NexoCliOpenAiProxy.openAiError(
                        202, "approval_required", "WAITING_FOR_APPROVAL",
                        "${decision.reason} (approval_id=$approvalId)", exitCode = CliBridgeResponse.EXIT_APPROVAL_REQUIRED,
                    )
                } else CliProtocol.approval(decision, approvalId)
            }
            is PolicyDecision.Deny -> if (proxy) {
                NexoCliOpenAiProxy.openAiError(
                    403, "policy_denied", decision.reasonCode.ifBlank { "POLICY_DENIED" },
                    decision.message, exitCode = CliBridgeResponse.EXIT_POLICY_DENIED,
                )
            } else CliProtocol.denied(decision)
        }
    }

    private fun stricter(a: AgentPermissionMode, b: AgentPermissionMode?): AgentPermissionMode = when {
        a == AgentPermissionMode.MANUAL_APPROVAL || b == AgentPermissionMode.MANUAL_APPROVAL -> AgentPermissionMode.MANUAL_APPROVAL
        a == AgentPermissionMode.SMART_APPROVAL || b == AgentPermissionMode.SMART_APPROVAL -> AgentPermissionMode.SMART_APPROVAL
        else -> a
    }

    private fun resolveEffectiveRunId(binding: CliTokenBinding, request: CliBridgeRequest): String =
        request.runId?.takeIf(String::isNotBlank)
            ?: binding.runId?.takeIf(String::isNotBlank)
            ?: request.sessionKey?.takeIf(String::isNotBlank)
            ?: binding.sessionKey?.takeIf(String::isNotBlank)
            ?: "cli-session:${shortTokenDigest(binding.token)}"

    private fun shortTokenDigest(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun computeArgsDigest(request: CliBridgeRequest): String =
        canonicalDigest(
            JSONObject(request.args).put("_positional", JSONArray(request.positional)),
        )

    private fun buildActionScope(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
        policyRequest: PolicyRequest,
        decision: PolicyDecision.AskUser,
        argsDigest: String,
    ): ApprovalActionScope? {
        if (decision.redLine != null) return null
        return ApprovalActionScope(
            tool = policyRequest.actionName,
            hostIdentity = "nexo-cli",
            schemaDigest = "${request.namespace}:${request.action}:${command.effectClass.name}",
            effect = command.effectClass,
            project = binding.sessionKey?.takeIf(String::isNotBlank) ?: "nexo-cli:${request.origin.wireValue}",
            argumentsDigest = argsDigest,
            learnable = decision.learnable,
            targetLabel = decision.target.take(120),
        )
    }

    private fun isPreApproved(
        activeMode: AgentPermissionMode,
        effectiveRunId: String,
        actionName: String,
        argsDigest: String,
        actionScope: ApprovalActionScope?,
        decision: PolicyDecision.AskUser,
    ): Boolean {
        if (decision.redLine == null && decision.allowForThisRunOption &&
            RunSessionApprovalGrants.isGrantedForRun(effectiveRunId, actionName, actionScope?.key)
        ) {
            return true
        }
        if (RunSessionApprovalGrants.consumeOnce(effectiveRunId, actionName, argsDigest)) {
            return true
        }
        if (activeMode == AgentPermissionMode.SMART_APPROVAL &&
            decision.redLine == null &&
            decision.learnable &&
            actionScope != null
        ) {
            return learnedPreference(actionScope)
        }
        return false
    }

    private suspend fun recordPendingApproval(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
        policyRequest: PolicyRequest,
        decision: PolicyDecision.AskUser,
        argsDigest: String,
    ): String {
        approvalRecorder?.let { return it(request, decision) }
        val approvalId = "cli-apr-${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val effectiveRunId = resolveEffectiveRunId(binding, request)
        val actionScope = buildActionScope(binding, request, command, policyRequest, decision, argsDigest)
        val item = PendingApprovalItem(
            approvalId = approvalId,
            runId = effectiveRunId,
            toolName = policyRequest.actionName,
            origin = request.origin,
            risk = command.policyRisk,
            status = PendingApprovalStatus.PENDING,
            title = decision.title,
            who = decision.who,
            what = decision.what,
            target = decision.target,
            reason = decision.reason,
            redLine = decision.redLine,
            allowForThisRunOption = decision.allowForThisRunOption,
            learnable = decision.learnable,
            reasonCode = decision.reasonCode,
            scopeKey = actionScope?.key,
            argumentsDigest = argsDigest,
            learningScopeJson = if (decision.learnable) actionScope?.json()?.toString() else null,
            createdAtMs = now,
            expiresAtMs = now + approvalTtlMs,
        )
        persist(item)
        return approvalId
    }
}
