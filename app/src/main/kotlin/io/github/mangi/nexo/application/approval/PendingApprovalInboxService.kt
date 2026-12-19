package io.github.mangi.nexo.application.approval

import android.content.Context
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.fork.tasks.AgentTaskBackgroundExecutor
import io.github.mangi.nexo.fork.tasks.ProactiveExecutionResult
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunCommand
import io.github.zhh_lgtm.nexo.kernel.api.RunCommandResult
import io.github.zhh_lgtm.nexo.kernel.api.RunGateway
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * UI-facing application port for the durable Pending Approval Inbox.
 * Enforces the `ui -> storage/db` architecture gate: UI composables ONLY talk to this service.
 */
internal object PendingApprovalInboxService {

    data class InboxActionResult(
        val accepted: Boolean,
        val code: String,
        val message: String,
        val item: PendingApprovalItem? = null,
        val gatewayResult: RunCommandResult? = null,
    )

    private val _sheetOpen = MutableStateFlow(false)
    val sheetOpen: StateFlow<Boolean> = _sheetOpen.asStateFlow()

    @Volatile
    private var gatewayProvider: ((Context) -> RunGateway?)? = null

    @Volatile
    private var clockProvider: () -> Long = System::currentTimeMillis

    @Volatile
    private var automationTaskResumer: (suspend (Context, String, Boolean, String, String?) -> Boolean)? = null

    @Volatile
    private var proactiveProposalResumer: (suspend (Context, String) -> ProactiveExecutionResult)? = null

    fun openSheet() {
        _sheetOpen.value = true
    }

    fun closeSheet() {
        _sheetOpen.value = false
    }

    fun bindRunGatewayProvider(provider: ((Context) -> RunGateway?)?) {
        gatewayProvider = provider
    }

    internal fun setAutomationTaskResumerForTests(
        resumer: (suspend (Context, String, Boolean, String, String?) -> Boolean)?,
    ) {
        automationTaskResumer = resumer
    }

    internal fun setProactiveProposalResumerForTests(
        resumer: (suspend (Context, String) -> ProactiveExecutionResult)?,
    ) {
        proactiveProposalResumer = resumer
    }

    internal fun setClockForTests(clock: () -> Long) {
        clockProvider = clock
    }

    internal fun resetForTests() {
        clockProvider = System::currentTimeMillis
        gatewayProvider = null
        automationTaskResumer = null
        proactiveProposalResumer = null
        _sheetOpen.value = false
    }

    fun learningScopeFor(item: PendingApprovalItem): ApprovalActionScope? {
        if (item.redLine != null || !item.learnable) return null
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
        return when (val outcome = repo.resolve(approvalId, approved, scope, reason)) {
            is PendingApprovalInboxRepository.ResolutionOutcome.NotFound -> InboxActionResult(
                accepted = false,
                code = "APPROVAL_NOT_FOUND",
                message = "未找到对应的待审批请求",
            )

            is PendingApprovalInboxRepository.ResolutionOutcome.Expired -> {
                PendingApprovalNotifier.cancel(appContext, approvalId)
                InboxActionResult(
                    accepted = false,
                    code = "APPROVAL_EXPIRED",
                    message = "该审批请求已超过 24 小时有效期，已自动过期",
                    item = outcome.item,
                )
            }

            is PendingApprovalInboxRepository.ResolutionOutcome.AlreadyResolved -> {
                PendingApprovalNotifier.cancel(appContext, approvalId)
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
                PendingApprovalNotifier.cancel(appContext, item.approvalId)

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
                            io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                                "Approval preference unavailable: " + failure.javaClass.simpleName,
                            )
                        },
                    )
                }

                fun grantForOriginalRun() {
                    if (!approved) return
                    if (effectiveScope == ApprovalGrantScope.FOR_THIS_RUN && item.redLine == null) {
                        RunSessionApprovalGrants.grantForRun(item.runId, item.toolName, item.scopeKey)
                    } else {
                        RunSessionApprovalGrants.grantOnce(item.runId, item.approvalId, item.toolName, item.argumentsDigest)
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
                    val execResult = runCatching {
                        val hook = proactiveProposalResumer
                        if (hook != null) {
                            hook(appContext, proposalId)
                        } else {
                            ProactiveProposalRepository.resumeApprovedProposal(appContext, proposalId, item.approvalId, clockProvider)
                        }
                    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
                    val msg = when (execResult) {
                        is ProactiveExecutionResult.Executed -> "已批准并执行：${execResult.message}"
                        is ProactiveExecutionResult.NotFound -> "已批准，但原建议已失效"
                        is ProactiveExecutionResult.Denied -> "执行受限：${execResult.message}"
                        else -> "已批准该主动建议"
                    }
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
                        val customResumer = automationTaskResumer
                        if (customResumer != null) {
                            customResumer(appContext, item.runId, approved, item.approvalId, reason)
                        } else {
                            AgentTaskBackgroundExecutor.deliverDecision(appContext, item, now)
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        io.github.mangi.nexo.core.AndroidAgentLogger.warn(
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
                    io.github.mangi.nexo.core.AndroidAgentLogger.warn("Approval dispatch failed: " + failure.javaClass.simpleName)
                    RunCommandResult(false, owner, reasonCode = "RESUME_UNAVAILABLE")
                }
                val accepted = gatewayResult == null || (gatewayResult.accepted && gatewayResult.runId == owner)
                InboxActionResult(
                    accepted = accepted,
                    code = if (!accepted) "RESUME_UNAVAILABLE" else if (approved) "APPROVED" else "REJECTED",
                    message = if (!accepted) gatewayResult?.message.orEmpty()
                        else if (approved) "已批准并触发任务恢复" else "已拒绝该操作",
                    item = item,
                    gatewayResult = gatewayResult,
                )
            }
        }
    }

    private const val PROACTIVE_RUN_PREFIX = "proactive:"
}
