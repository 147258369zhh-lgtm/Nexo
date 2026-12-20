package io.github.mangi.nexo.application.approval

import android.content.Context
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.mangi.nexo.agent.control.DirectPluginApprovalWaiters
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunCommand
import io.github.zhh_lgtm.nexo.kernel.api.RunCommandResult
import io.github.zhh_lgtm.nexo.kernel.api.RunGateway
import kotlinx.coroutines.flow.Flow

/** Resolves a durable approval before dispatching it to the original owner. */
abstract class PendingApprovalInbox(
    private val cancelNotification: (Context, String) -> Unit,
    private val grantForRun: (String, String, String?) -> Unit,
    private val grantOnce: (String, String, String, String?) -> Unit,
    private val logger: AgentLogger,
) {
    data class InboxActionResult(
        val accepted: Boolean,
        val code: String,
        val message: String,
        val item: PendingApprovalItem? = null,
        val gatewayResult: RunCommandResult? = null,
    )

    @Volatile
    private var gatewayProvider: ((Context) -> RunGateway?)? = null

    @Volatile
    protected var clockProvider: () -> Long = System::currentTimeMillis

    fun bindRunGatewayProvider(provider: ((Context) -> RunGateway?)?) {
        gatewayProvider = provider
    }

    protected abstract suspend fun resumeAutomation(
        context: Context, item: PendingApprovalItem, approved: Boolean, reason: String?, now: Long,
    ): Boolean

    protected abstract suspend fun resumeProposal(context: Context, proposalId: String, approvalId: String): String

    fun learningScopeFor(item: PendingApprovalItem): ApprovalActionScope? {
        if (item.origin == PolicyOrigin.A2A_REMOTE || item.redLine != null || !item.learnable) return null
        item.learningScopeJson?.let { raw ->
            ApprovalActionScope.fromJson(raw)?.let { return it }
        }
        val scopeKey = item.scopeKey?.takeIf(String::isNotBlank) ?: return null
        val effect = when (item.risk) {
            PolicyRisk.READ_ONLY -> EffectClass.READ
            PolicyRisk.STANDARD_WRITE -> EffectClass.REVERSIBLE_WRITE
            PolicyRisk.EXTERNAL_EGRESS -> EffectClass.EXTERNAL_SIDE_EFFECT
            PolicyRisk.HIGH_RISK_IRREVERSIBLE -> EffectClass.HIGH_RISK
        }
        return ApprovalActionScope(
            tool = item.toolName,
            hostIdentity = "native-android",
            schemaDigest = scopeKey,
            effect = effect,
            project = "inbox:${item.runId}",
            argumentsDigest = item.argumentsDigest.orEmpty(),
            learnable = true,
            targetLabel = item.target,
        )
    }

    fun observePending(context: Context): Flow<List<PendingApprovalItem>> =
        PendingApprovalInboxRepository(context, clockProvider).observePending()

    suspend fun listPending(context: Context): List<PendingApprovalItem> =
        PendingApprovalInboxRepository(context, clockProvider).listPending()

    suspend fun expireStale(context: Context): Int =
        PendingApprovalInboxRepository(context, clockProvider).expireStale()

    suspend fun approve(
        context: Context,
        approvalId: String,
        scope: ApprovalGrantScope = ApprovalGrantScope.ONCE,
        learningScope: ApprovalActionScope? = null,
    ): InboxActionResult = resolveAndDispatch(
        context = context,
        approvalId = approvalId,
        approved = true,
        scope = scope,
        reason = null,
        learningScope = learningScope,
    )

    suspend fun reject(
        context: Context,
        approvalId: String,
        reason: String? = null,
        learningScope: ApprovalActionScope? = null,
    ): InboxActionResult = resolveAndDispatch(
        context = context,
        approvalId = approvalId,
        approved = false,
        scope = ApprovalGrantScope.ONCE,
        reason = reason,
        learningScope = learningScope,
    )

    private suspend fun resolveAndDispatch(
        context: Context,
        approvalId: String,
        approved: Boolean,
        scope: ApprovalGrantScope,
        reason: String?,
        learningScope: ApprovalActionScope?,
    ): InboxActionResult {
        val appContext = context.applicationContext ?: context
        val repo = PendingApprovalInboxRepository(appContext, clockProvider)
        // Old remote items lack the inbound task ledger. They must never authorize a local run.
        val remote = repo.find(approvalId)?.origin == PolicyOrigin.A2A_REMOTE
        return when (val outcome = repo.resolve(approvalId, approved && !remote, scope, reason)) {
            is PendingApprovalInboxRepository.ResolutionOutcome.NotFound -> InboxActionResult(
                accepted = false,
                code = "APPROVAL_NOT_FOUND",
                message = "未找到对应的待审批请求",
            )

            is PendingApprovalInboxRepository.ResolutionOutcome.Expired -> {
                cancelNotification(appContext, approvalId)
                InboxActionResult(
                    accepted = false,
                    code = "APPROVAL_EXPIRED",
                    message = "该审批请求已超过 24 小时有效期，已自动过期",
                    item = outcome.item,
                )
            }

            is PendingApprovalInboxRepository.ResolutionOutcome.AlreadyResolved -> {
                cancelNotification(appContext, approvalId)
                InboxActionResult(
                    accepted = false,
                    code = "APPROVAL_ALREADY_RESOLVED",
                    message = "该审批请求已处理（${outcome.item.status.wireValue}），不可重复提交",
                    item = outcome.item,
                )
            }

            is PendingApprovalInboxRepository.ResolutionOutcome.Resolved -> {
                val item = outcome.item
                val effectiveScope = item.grantScope ?: ApprovalGrantScope.ONCE
                cancelNotification(appContext, item.approvalId)

                if (item.origin == PolicyOrigin.A2A_REMOTE) {
                    return InboxActionResult(
                        accepted = !approved,
                        code = if (approved) "A2A_REAUTH_REQUIRED" else "REJECTED",
                        message = if (approved) "旧版远端请求缺少任务凭据，请让对方重新发起请求" else "已拒绝远端请求",
                        item = item,
                    )
                }
                if (item.runId.startsWith(DirectPluginApprovalWaiters.RUN_PREFIX) ||
                    item.toolName.startsWith("run_budget:") || item.reasonCode == DirectPluginApprovalWaiters.INLINE_REASON
                ) {
                    val delivered = DirectPluginApprovalWaiters.resolve(item.approvalId, approved)
                    return InboxActionResult(
                        accepted = delivered,
                        code = if (!delivered) "RESUME_UNAVAILABLE" else if (approved) "APPROVED" else "REJECTED",
                        message = if (!delivered) "原请求已结束，请重新发起" else if (approved) "已批准该请求" else "已拒绝该请求",
                        item = item,
                    )
                }
                // Record real-user click evidence ONLY when not a hard red line and scope is learnable.
                val effectiveLearningScope = learningScope ?: learningScopeFor(item)
                if (item.redLine == null && item.learnable && effectiveLearningScope != null) {
                    ApprovalLearningStore(appContext).recordLocalUserDecision(
                        scope = effectiveLearningScope,
                        approved = approved,
                        runId = item.runId,
                        requestId = item.approvalId,
                        callId = item.toolCallId,
                        redLine = item.redLine,
                        onApprovalPreferenceFailure = { failure ->
                            logger.warn(
                                "Approval preference unavailable: " + failure.javaClass.simpleName,
                            )
                        },
                    )
                }

                dispatchResolved(appContext, item, approved, effectiveScope, reason)
            }
        }
    }

    private suspend fun dispatchResolved(
        appContext: Context,
        item: PendingApprovalItem,
        approved: Boolean,
        effectiveScope: ApprovalGrantScope,
        reason: String?,
    ): InboxActionResult {
        fun grantForOriginalRun() {
            if (!approved) return
            if (effectiveScope == ApprovalGrantScope.FOR_THIS_RUN && item.redLine == null) {
                grantForRun(item.runId, item.toolName, item.scopeKey)
            } else {
                grantOnce(item.runId, item.approvalId, item.toolName, item.argumentsDigest)
            }
        }

        val now = item.decidedAtMs ?: clockProvider()
        val command: RunCommand = if (approved) {
            RunCommand.Approve(
                approvalId = item.approvalId,
                scope = effectiveScope,
                decidedAtMs = now,
            )
        } else {
            RunCommand.Reject(
                approvalId = item.approvalId,
                reason = reason,
                decidedAtMs = now,
            )
        }
        if (item.runId.startsWith(PROACTIVE_RUN_PREFIX)) {
            val proposalId = item.runId.removePrefix(PROACTIVE_RUN_PREFIX).trim()
            if (!approved || proposalId.isEmpty()) {
                return InboxActionResult(
                    accepted = true,
                    code = if (approved) "APPROVED" else "REJECTED",
                    message = if (approved) "已批准该主动建议" else "已拒绝该主动建议执行",
                    item = item,
                    gatewayResult = null,
                )
            }
            val msg = runCatching {
                resumeProposal(appContext, proposalId, item.approvalId)
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull() ?: "已批准该主动建议"
            return InboxActionResult(
                accepted = true,
                code = "APPROVED",
                message = msg,
                item = item,
                gatewayResult = null,
            )
        }
        if (item.origin == PolicyOrigin.AUTOMATION_TASK && !item.approvalId.startsWith("cli-apr-")) {
            val resumed = try {
                resumeAutomation(appContext, item, approved, reason, now)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn(
                    "Task approval dispatch failed: " + error.javaClass.simpleName,
                )
                false
            }
            return InboxActionResult(
                accepted = true,
                code = if (approved) "APPROVED" else "REJECTED",
                message = when {
                    approved && resumed -> "已批准并唤醒后台自动化任务恢复执行"
                    approved -> "已批准该自动化任务审批（待调度器恢复）"
                    else -> "已拒绝该自动化任务操作"
                },
                item = item,
                gatewayResult = null,
            )
        }
        val owner = NexoRunMapper.canonicalRunId(item.runId)
        val gatewayResult = try {
            val gateway = gatewayProvider?.invoke(appContext)
            // CLI retries the original request inline and has no suspended service run.
            if (item.approvalId.startsWith("cli-apr-")) {
                grantForOriginalRun()
                null
            } else if (gateway == null) {
                RunCommandResult(false, owner, reasonCode = "RESUME_UNAVAILABLE")
            } else {
                gateway.command(owner, command).also { result ->
                    if (result.accepted && result.runId == owner && result.reasonCode != "APPROVED_RESUMED") {
                        grantForOriginalRun()
                    }
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn("Approval dispatch failed: " + failure.javaClass.simpleName)
            RunCommandResult(false, owner, reasonCode = "RESUME_UNAVAILABLE")
        }
        val accepted = gatewayResult == null || (gatewayResult.accepted && gatewayResult.runId == owner)
        return InboxActionResult(
            accepted = accepted,
            code = if (!accepted) "RESUME_UNAVAILABLE" else if (approved) "APPROVED" else "REJECTED",
            message = if (!accepted) gatewayResult?.message.orEmpty()
                else if (approved) "已批准并触发任务恢复" else "已拒绝该操作",
            item = item,
            gatewayResult = gatewayResult,
        )
    }

    private companion object {
        const val PROACTIVE_RUN_PREFIX = "proactive:"
    }
}
