package io.github.mangi.nexo.ui.screens.control

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.ui.components.NexoGlassPopupSurface
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Compact banner shown whenever durable `WAITING_FOR_APPROVAL` items exist in the Pending Approval Inbox.
 * Talks exclusively to [PendingApprovalInboxService] (zero direct DB/DAO access).
 */
@Composable
internal fun PendingApprovalInboxBanner(
    modifier: Modifier = Modifier,
    subjectId: String? = null,
) {
    // Do not bleed stale pending approvals from previous chats into a brand-new blank conversation.
    if (subjectId.isNullOrBlank()) return
    val context = LocalContext.current.applicationContext
    val pendingFlow = remember(context, subjectId) {
        io.github.mangi.nexo.application.approval.observeConversationPendingDecisions(context, subjectId)
    }
    val pendingItems = androidx.compose.runtime.key(subjectId) {
        pendingFlow.collectAsStateWithLifecycle(initialValue = null).value?.approvals.orEmpty()
    }
    LaunchedEffect(context) {
        runCatching { PendingApprovalInboxService.expireStale(context) }
    }
    if (pendingItems.isEmpty()) return

    val first = pendingItems.first()
    val hasRedLine = pendingItems.any { it.redLine != null }
    val colors = MiuixTheme.colorScheme
    val accent = if (hasRedLine) colors.error else colors.primary

    NexoGlassPopupSurface(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clickable(onClick = { PendingApprovalInboxService.openSheet() }),
        cornerRadius = 18.dp,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (hasRedLine) Icons.Rounded.WarningAmber else Icons.Rounded.GppMaybe,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(22.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = if (pendingItems.size == 1) "有 1 项挂起操作待你确认" else "有 ${pendingItems.size} 项挂起操作待你确认",
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                    color = accent,
                    maxLines = 1,
                )
                Text(
                    text = "${first.who} · ${first.what}",
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.14f))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "去处理",
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = accent,
                    )
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}
