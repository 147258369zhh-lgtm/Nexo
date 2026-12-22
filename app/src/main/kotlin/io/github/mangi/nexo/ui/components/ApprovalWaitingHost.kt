package io.github.mangi.nexo.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.ui.model.SystemNoticeMessageUi
import io.github.zhh_lgtm.nexo.ui.chat.ApprovalWaitingCard
import io.github.zhh_lgtm.nexo.ui.chat.ConversationPendingActionItem
import io.github.zhh_lgtm.nexo.ui.chat.PendingActionKind
import io.github.zhh_lgtm.nexo.ui.chat.approvalForNotice

internal val LocalVoiceApproval = compositionLocalOf<((String) -> Unit)?> { null }

@Composable
internal fun ApprovalWaitingHost(message: SystemNoticeMessageUi, modifier: Modifier) {
    val conversation = LocalConversationDecisions.current
    val voice = LocalVoiceApproval.current
    val items = if (voice != null) {
        val context = LocalContext.current.applicationContext
        val pending by remember(context) { PendingApprovalInboxService.observePending(context) }
            .collectAsStateWithLifecycle(initialValue = emptyList())
        pending.map { ConversationPendingActionItem(PendingActionKind.Approval, it.approvalId, it.title, it.runId) }
    } else conversation?.items.orEmpty()
    val target = items.approvalForNotice(message.approvalId, message.id)
    ApprovalWaitingCard(
        title = stringResource(R.string.system_notice_approval_waiting),
        action = stringResource(R.string.system_notice_approval_review),
        inactive = stringResource(R.string.system_notice_approval_inactive),
        modifier = modifier,
        onReview = target?.let { item ->
            {
                if (voice != null) voice(item.id)
                else if (conversation != null && item in conversation.items) {
                    PendingApprovalInboxService.openSheet(conversation.id, item.id)
                }
            }
        },
    )
}
