package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject
import java.util.UUID

/**
 * Unifies inbound A2A tool calls under [PolicyEngine] (`origin = A2A_REMOTE`):
 * - Remote A2A NEVER inherits `FULL_ACCESS` (clamped to `SMART_APPROVAL` intersected with peer allowlist).
 * - Enforces all 4 Option B Hard Red Lines (RL3 social send always triggers for `A2A_REMOTE`).
 * - Maps [PolicyDecision.AskUser] to A2A `AUTH_REQUIRED` + durable Pending Approval Inbox entry.
 *
 * Lives in `agent/capability` (NOT `fork/a2a/`) so isolated `:a2a` architecture checks stay 100% green.
 */
object A2APolicyAdapter {

    fun evaluate(
        peerId: String?,
        toolName: String,
        effect: EffectClass,
        arguments: JSONObject,
        peerAllowedTools: Set<String>,
        hostMode: AgentPermissionMode,
        dataSensitivity: DataSensitivity = DataSensitivity.NORMAL,
        isProtectedRoot: Boolean = false,
        protectedPackages: Set<String> = emptySet(),
    ): PolicyDecision {
        val peerAllowed = toolName in peerAllowedTools
        val risk = PolicyRisk.fromEffectClass(effect)
        val request = PolicyRequest(
            origin = PolicyOrigin.A2A_REMOTE,
            actionName = toolName,
            risk = risk,
            effectClass = effect,
            dataSensitivity = dataSensitivity,
            actorLabel = peerId?.takeIf(String::isNotBlank)?.let { "远端 A2A 对等体（$it）" } ?: "远端 A2A 对等体",
            target = extractTarget(toolName, arguments),
            summary = "远端 A2A 请求执行 $toolName",
            argumentsSummary = arguments.toString(),
            targetPackage = extractPackage(arguments),
            buttonOrControlLabel = extractButtonLabel(arguments),
            urlOrRecipient = arguments.optString("url").takeIf(String::isNotBlank),
            protectedPackages = protectedPackages,
            explicitUserIntentText = "",
            isProtectedRoot = isProtectedRoot,
            a2aPeerAllowed = peerAllowed,
            a2aPeerId = peerId,
            learnableScope = false,
        )
        return PolicyEngine.evaluate(request, hostMode)
    }

    suspend fun enqueueInboxForAuthRequired(
        context: Context,
        runId: String,
        toolName: String,
        decision: PolicyDecision.AskUser,
        effect: EffectClass,
        argumentsDigest: String,
        toolCallId: String? = null,
        inbox: (Context) -> PendingApprovalInboxRepository,
        learningStore: (Context) -> ApprovalLearningStore,
        notifyPending: (Context, PendingApprovalItem) -> Unit,
    ): PendingApprovalItem {
        val now = System.currentTimeMillis()
        val item = PendingApprovalItem(
            approvalId = UUID.randomUUID().toString(),
            runId = runId,
            toolName = toolName,
            origin = PolicyOrigin.A2A_REMOTE,
            risk = PolicyRisk.fromEffectClass(effect),
            status = PendingApprovalStatus.PENDING,
            title = decision.title.ifBlank { "远端 A2A 操作确认" },
            who = decision.who,
            what = decision.what,
            target = decision.target,
            reason = decision.reason,
            redLine = decision.redLine,
            allowForThisRunOption = false,
            learnable = false,
            reasonCode = decision.reasonCode,
            toolCallId = toolCallId,
            argumentsDigest = argumentsDigest,
            createdAtMs = now,
            expiresAtMs = now + PendingApprovalInboxRepository.DEFAULT_TTL_MS,
        )
        inbox(context).enqueue(item)
        try {
            notifyPending(context, item)
            learningStore(context).auditUnifiedPolicy(
                origin = PolicyOrigin.A2A_REMOTE.wireValue,
                action = toolName,
                decision = "ask_user",
                reasonCode = decision.reasonCode,
                runId = runId,
                actor = decision.who,
                target = decision.target,
                redLine = decision.redLine,
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                "A2A approval notification or audit unavailable: " + failure.javaClass.simpleName,
            )
        }
        return item
    }

    private fun extractTarget(toolName: String, arguments: JSONObject): String =
        listOf("path", "url", "package", "packageName", "command", "target")
            .firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }
            ?: toolName

    private fun extractPackage(arguments: JSONObject): String? =
        listOf("package", "packageName", "package_name", "app_package")
            .firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }

    private fun extractButtonLabel(arguments: JSONObject): String? =
        listOf("button", "button_label", "label", "control_label")
            .firstNotNullOfOrNull { key -> arguments.optString(key).trim().takeIf(String::isNotEmpty) }
}
