package io.github.mangi.nexo.ui.screens.control

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.fork.a2a.A2AInboundApprovalRepository
import io.github.mangi.nexo.fork.a2a.A2AInboundTaskEntity
import io.github.mangi.nexo.fork.a2a.approvalPeerId
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFloatingDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoDialogKind
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Bottom sheet listing durable `WAITING_FOR_APPROVAL` items and pending A2A inbound authorizations
 * with unified Approve / Reject actions.
 * Talks exclusively to [PendingApprovalInboxService] and [A2AInboundApprovalRepository] (zero direct DB/DAO access).
 */
@Composable
internal fun PendingApprovalInboxSheet() {
    val open by PendingApprovalInboxService.sheetOpen.collectAsStateWithLifecycle()
    if (!open) return

    val context = LocalContext.current.applicationContext
    val conversationId by PendingApprovalInboxService.sheetConversationId.collectAsStateWithLifecycle()
    val approvalId by PendingApprovalInboxService.sheetApprovalId.collectAsStateWithLifecycle()
    val pendingFlow = remember(context, conversationId) {
        if (conversationId == null) PendingApprovalInboxService.observePending(context)
        else io.github.mangi.nexo.application.approval.observeConversationPendingDecisions(context, conversationId!!)
            .map { it.approvals }
    }
    val items = androidx.compose.runtime.key(conversationId, approvalId) {
        pendingFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
            .filter { approvalId == null || it.approvalId == approvalId }
    }
    val a2aApprovalRepository = remember(context) { A2AInboundApprovalRepository(context) }
    val a2aItems by remember(a2aApprovalRepository) {
        a2aApprovalRepository.observe().catch { emit(emptyList()) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val visibleA2aItems = if (conversationId == null && approvalId == null) a2aItems else emptyList()
    val scope = rememberCoroutineScope()
    var busyId by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }

    NexoFloatingDialog(
        onDismissRequest = { if (busyId == null) PendingApprovalInboxService.closeSheet() },
        kind = NexoDialogKind.Approval,
    ) {
        val colors = MiuixTheme.colorScheme
        val tokens = LocalNexoThemeTokens.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "待审批收件箱",
                style = MiuixTheme.textStyles.title4,
                color = colors.onSurface,
            )
            Text(
                text = if (conversationId == null) "已挂起的本地与 A2A 操作，批准后从检查点恢复。" else "本会话挂起的操作，批准后从检查点恢复。",
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
            )
            feedback?.let { msg ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(smoothShape(tokens.radius.sm))
                        .background(tokens.surface.nestedWell)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = msg,
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (items.isEmpty() && visibleA2aItems.isEmpty()) {
                NexoSettingsCard(
                    modifier = Modifier.fillMaxWidth(),
                    insideMargin = PaddingValues(16.dp),
                ) {
                    Text(
                        text = "暂无待审批项",
                        style = MiuixTheme.textStyles.body2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                items.forEach { item ->
                    PendingApprovalInboxCard(
                        item = item,
                        busy = busyId == item.approvalId,
                        onApprove = { grantScope ->
                            busyId = item.approvalId
                            scope.launch {
                                val res = PendingApprovalInboxService.approve(
                                    context = context,
                                    approvalId = item.approvalId,
                                    scope = grantScope,
                                    learningScope = PendingApprovalInboxService.learningScopeFor(item),
                                )
                                feedback = res.message
                                busyId = null
                            }
                        },
                        onReject = {
                            busyId = item.approvalId
                            scope.launch {
                                val res = PendingApprovalInboxService.reject(
                                    context = context,
                                    approvalId = item.approvalId,
                                    reason = "用户在待审批收件箱中拒绝",
                                    learningScope = PendingApprovalInboxService.learningScopeFor(item),
                                )
                                feedback = res.message
                                busyId = null
                            }
                        },
                    )
                }
                visibleA2aItems.forEach { task ->
                    val a2aKey = "a2a:${task.taskId}"
                    A2AInboundApprovalInboxCard(
                        task = task,
                        busy = busyId == a2aKey,
                        onApprove = {
                            busyId = a2aKey
                            scope.launch {
                                val ok = runCatching { a2aApprovalRepository.decide(task.taskId, true) }
                                    .getOrDefault(false)
                                feedback = if (ok) "已批准 A2A 入站任务" else "A2A 审批请求已失效"
                                busyId = null
                            }
                        },
                        onReject = {
                            busyId = a2aKey
                            scope.launch {
                                val ok = runCatching { a2aApprovalRepository.decide(task.taskId, false) }
                                    .getOrDefault(false)
                                feedback = if (ok) "已拒绝 A2A 入站任务" else "A2A 审批请求已失效"
                                busyId = null
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun A2AInboundApprovalInboxCard(
    task: A2AInboundTaskEntity,
    busy: Boolean,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val buttonRadius = tokens.radius.sm
    val peerLabel = remember(task.accessJson) {
        task.approvalPeerId()?.takeIf(String::isNotBlank) ?: "A2A 对端"
    }

    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth(),
        insideMargin = PaddingValues(14.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(
                    icon = NexoIcons.GppMaybe,
                    tone = NexoIconTone.AUTOMATION,
                    accentColor = colors.primary,
                    size = 34.dp,
                    glyphSize = 18.dp,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    NexoSingleLineText(
                        text = "$peerLabel · ${task.taskId.take(10)}",
                        style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                    )
                    NexoStatusPill(text = "A2A 入站", tone = NexoStatusTone.Warning)
                }
            }
            val dark = colors.surface.luminance() < 0.42f
            val detailShape = remember { smoothShape(12.dp) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(detailShape)
                    .background(colors.onSurface.copy(alpha = if (dark) 0.055f else 0.038f), detailShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                InboxDetailRow("发起方", peerLabel)
                NexoHairlineDivider()
                InboxDetailRow("操作", "远端 A2A 入站授权")
                NexoHairlineDivider()
                InboxDetailRow("摘要", task.prompt.take(120))
                task.statusMessage?.takeIf(String::isNotBlank)?.let { status ->
                    NexoHairlineDivider()
                    InboxDetailRow("说明", status)
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoTextButton(
                    text = "批准本次",
                    enabled = !busy,
                    cornerRadius = buttonRadius,
                    minHeight = 44.dp,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = onApprove,
                    modifier = Modifier.weight(1f),
                )
                InboxRejectActionButton(
                    text = "拒绝",
                    enabled = !busy,
                    cornerRadius = buttonRadius,
                    onClick = onReject,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun PendingApprovalInboxCard(
    item: PendingApprovalItem,
    busy: Boolean,
    onApprove: (ApprovalGrantScope) -> Unit,
    onReject: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val isRedLine = item.redLine != null
    val remainingLabel = formatRemainingTtl(item.expiresAtMs - System.currentTimeMillis())
    val buttonRadius = tokens.radius.sm

    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth(),
        insideMargin = PaddingValues(14.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val dark = colors.surface.luminance() < 0.42f
            val detailShape = remember { smoothShape(12.dp) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(
                    icon = if (isRedLine) NexoIcons.WarningAmber else NexoIcons.GppMaybe,
                    tone = if (isRedLine) NexoIconTone.RISK else NexoIconTone.AUTOMATION,
                    accentColor = if (isRedLine) colors.error else colors.primary,
                    size = 34.dp,
                    glyphSize = 18.dp,
                )
                NexoSingleLineText(
                    text = item.title,
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                )
                NexoStatusPill(
                    text = remainingLabel,
                    tone = NexoStatusTone.Neutral,
                )
            }
            item.redLine?.let { redLine ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(smoothShape(tokens.radius.xs))
                        .background(colors.error.copy(alpha = if (dark) 0.16f else 0.10f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = "安全红线 · ${redLine.displayLabel}（仅允许单次确认，不可学习）",
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(detailShape)
                    .background(colors.onSurface.copy(alpha = if (dark) 0.055f else 0.038f), detailShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                InboxDetailRow("发起方", item.who)
                NexoHairlineDivider()
                InboxDetailRow("操作", item.what)
                NexoHairlineDivider()
                InboxDetailRow("目标", item.target)
                NexoHairlineDivider()
                InboxDetailRow("原因", item.reason)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Tier 1: Primary accent CTA for Approve Once
                NexoTextButton(
                    text = "批准本次",
                    enabled = !busy,
                    cornerRadius = buttonRadius,
                    minHeight = 44.dp,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = { onApprove(ApprovalGrantScope.ONCE) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Tier 2: Secondary neutral CTA for Approve For Run
                    if (item.allowForThisRunOption && !isRedLine) {
                        NexoTextButton(
                            text = "本次任务允许",
                            enabled = !busy,
                            cornerRadius = buttonRadius,
                            minHeight = 44.dp,
                            colors = ButtonDefaults.textButtonColors(),
                            onClick = { onApprove(ApprovalGrantScope.FOR_THIS_RUN) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    // Tier 3: Crisp red-tinted destructive button (tint sits behind text, zero washout)
                    InboxRejectActionButton(
                        text = "拒绝",
                        enabled = !busy,
                        cornerRadius = buttonRadius,
                        onClick = onReject,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun InboxRejectActionButton(
    text: String,
    enabled: Boolean,
    cornerRadius: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val shape = remember(cornerRadius) { smoothShape(cornerRadius) }
    val interaction = remember { MutableInteractionSource() }
    val bgAlpha = if (enabled) (if (dark) 0.18f else 0.10f) else 0.06f
    val borderAlpha = if (enabled) (if (dark) 0.34f else 0.24f) else 0.12f
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = 44.dp)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.96f, label = "inbox-reject")
            .clip(shape)
            .background(colors.error.copy(alpha = bgAlpha), shape)
            .border(0.6.dp, colors.error.copy(alpha = borderAlpha), shape)
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        NexoSingleLineText(
            text = text,
            style = MiuixTheme.textStyles.button.copy(fontWeight = FontWeight.SemiBold),
            color = colors.error.copy(alpha = if (enabled) 1f else 0.45f),
        )
    }
}

@Composable
private fun InboxDetailRow(label: String, value: String) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        NexoSingleLineText(
            text = label,
            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
            color = colors.onSurfaceVariantSummary,
            modifier = Modifier.weight(0.26f),
        )
        Text(
            text = value.ifBlank { "-" },
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
            color = colors.onSurface,
            modifier = Modifier.weight(0.74f),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatRemainingTtl(remainingMs: Long): String {
    if (remainingMs <= 0L) return "即将过期"
    val hours = remainingMs / (60L * 60L * 1000L)
    val minutes = (remainingMs % (60L * 60L * 1000L)) / (60L * 1000L)
    return if (hours > 0L) "剩余 ${hours}h ${minutes}m" else "剩余 ${minutes.coerceAtLeast(1L)}m"
}
