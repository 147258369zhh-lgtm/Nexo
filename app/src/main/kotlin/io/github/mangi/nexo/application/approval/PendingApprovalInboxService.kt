package io.github.mangi.nexo.application.approval

import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.fork.tasks.AgentTaskBackgroundExecutor
import io.github.mangi.nexo.fork.tasks.ProactiveExecutionResult
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Bind runtime decisions to the task scheduler, proactive proposals and the local approval sheet. */
internal object PendingApprovalInboxService : PendingApprovalInbox(
    cancelNotification = { context, id -> PendingApprovalNotifier.cancel(context, id) },
    grantForRun = RunSessionApprovalGrants::grantForRun,
    grantOnce = RunSessionApprovalGrants::grantOnce,
    logger = io.github.mangi.nexo.core.AndroidAgentLogger,
) {
    private val _sheetOpen = MutableStateFlow(false)
    val sheetOpen: StateFlow<Boolean> = _sheetOpen.asStateFlow()
    private val _sheetConversationId = MutableStateFlow<String?>(null)
    val sheetConversationId: StateFlow<String?> = _sheetConversationId.asStateFlow()

    @Volatile
    private var automationTaskResumer: (suspend (Context, String, Boolean, String, String?) -> Boolean)? = null

    @Volatile
    private var proactiveProposalResumer: (suspend (Context, String) -> ProactiveExecutionResult)? = null

    private val _sheetApprovalId = MutableStateFlow<String?>(null)
    val sheetApprovalId: StateFlow<String?> = _sheetApprovalId.asStateFlow()

    fun openSheet(conversationId: String? = null, approvalId: String? = null) {
        _sheetApprovalId.value = approvalId
        _sheetConversationId.value = conversationId
        _sheetOpen.value = true
    }

    fun closeSheet() {
        _sheetOpen.value = false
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
        bindRunGatewayProvider(null)
        automationTaskResumer = null
        proactiveProposalResumer = null
        _sheetOpen.value = false
        _sheetConversationId.value = null
        _sheetApprovalId.value = null
    }

    override suspend fun resumeAutomation(
        context: Context, item: PendingApprovalItem, approved: Boolean, reason: String?, now: Long,
    ): Boolean {
        val customResumer = automationTaskResumer
        return if (customResumer != null) {
            customResumer(context, item.runId, approved, item.approvalId, reason)
        } else {
            AgentTaskBackgroundExecutor.deliverDecision(context, item, now)
        }
    }

    override suspend fun resumeProposal(context: Context, proposalId: String, approvalId: String): String {
        val hook = proactiveProposalResumer
        val execResult = if (hook != null) {
            hook(context, proposalId)
        } else {
            ProactiveProposalRepository.resumeApprovedProposal(context, proposalId, approvalId, clockProvider)
        }
        return when (execResult) {
            is ProactiveExecutionResult.Executed -> "已批准并执行：${execResult.message}"
            is ProactiveExecutionResult.NotFound -> "已批准，但原建议已失效"
            is ProactiveExecutionResult.Denied -> "执行受限：${execResult.message}"
            else -> "已批准该主动建议"
        }
    }
}
