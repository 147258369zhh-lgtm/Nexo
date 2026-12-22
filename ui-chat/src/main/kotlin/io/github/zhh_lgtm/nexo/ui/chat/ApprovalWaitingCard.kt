package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Older receipts have only a run ID. Never point a stale card at another approval. */
fun List<ConversationPendingActionItem>.approvalForNotice(
    approvalId: String?,
    messageId: String,
): ConversationPendingActionItem? = singleOrNull {
    when {
        it.kind != PendingActionKind.Approval -> false
        approvalId != null -> it.id == approvalId
        else -> !it.runId.isNullOrBlank() && messageId == "assistant-${it.runId}-approval"
    }
}

@Composable
fun ApprovalWaitingCard(
    title: String,
    action: String,
    inactive: String,
    modifier: Modifier = Modifier,
    onReview: (() -> Unit)?,
) {
    Box(modifier) {
        if (onReview != null) {
            PendingActionBar(title, onReview, action)
        } else {
            Text(inactive, modifier = Modifier.padding(vertical = 8.dp),
                style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}
