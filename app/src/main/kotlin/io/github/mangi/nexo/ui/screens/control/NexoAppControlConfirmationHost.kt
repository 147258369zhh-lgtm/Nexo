package io.github.mangi.nexo.ui.screens.control

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmationRequest
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoDialogActionStack
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoPetAvatarBadge
import io.github.mangi.nexo.ui.components.NexoPetMood
import io.github.mangi.nexo.ui.components.NexoPetPreferencesBridge
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val INTERNAL_DEBUG_PARAM_KEYS: Set<String> = setOf(
    "host_id",
    "approval_mode",
    "run_id",
    "expires_at",
    "effect",
    "tool",
    "parameters",
    "call_id",
    "arguments_digest",
    "scope_key",
    "request_id",
    "session_id",
    "trace_id",
    "timestamp",
    "created_at",
    "updated_at",
    "origin",
    "risk",
    "reason_code",
)

private val PREFERRED_TARGET_KEYS: List<String> = listOf(
    "path",
    "rootDisplayName",
    "url",
    "uri",
    "command",
    "package",
    "app",
    "target",
    "name",
)

private val UUID_REGEX = Regex("""^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$""")
private val EPOCH_MILLIS_REGEX = Regex("""^\d{13}$""")

@Composable
internal fun NexoAppControlConfirmationHost() {
    // Mount durable Pending Approval Inbox sheet alongside live confirmation host (0 edits to AgentAppRoot).
    PendingApprovalInboxSheet()

    val pending by NexoAppControlConfirmation.pending.collectAsStateWithLifecycle()
    val pendingCount by NexoAppControlConfirmation.pendingCount.collectAsStateWithLifecycle()
    val request = pending ?: return
    val redLine = request.redLine
    val isRedLine = redLine != null
    val isHighRisk = isRedLine || request.parameters.any {
        it.first == "effect" && it.second in setOf("HIGH_RISK", "DESTRUCTIVE")
    }

    WindowDialog(
        show = true,
        title = if (isRedLine) "安全红线确认" else "审批确认",
        cornerRadius = DialogDefaults.CornerRadius,
        onDismissRequest = { NexoAppControlConfirmation.dismiss(request.id) },
    ) {
        val scheme = MiuixTheme.colorScheme
        val dark = scheme.surface.luminance() < 0.42f
        val detailsScroll = remember(request.id) { ScrollState(0) }
        val cardContent = remember(request.id) { buildConfirmationSummary(request) }
        val bannerAccent = when {
            isRedLine -> scheme.error
            isHighRisk -> NexoIconTone.RISK.accent
            else -> scheme.primary
        }
        val bannerShape = remember { smoothShape(15.dp) }
        val detailShape = remember { smoothShape(15.dp) }

        Column(Modifier.heightIn(max = 540.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(detailsScroll),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Semantic risk header banner: single tonal surface with icon tile, badges & concise title
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(bannerShape)
                        .background(bannerAccent.copy(alpha = if (dark) 0.14f else 0.085f), bannerShape)
                        .border(0.6.dp, bannerAccent.copy(alpha = if (dark) 0.28f else 0.18f), bannerShape)
                        .padding(horizontal = 13.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (NexoPetPreferencesBridge.current().showInDialogs) {
                        NexoPetAvatarBadge(
                            mood = if (isRedLine) NexoPetMood.ERROR else NexoPetMood.APPROVAL,
                            size = 46.dp,
                            contentDescription = null,
                            accentOverride = bannerAccent,
                        )
                    } else {
                        NexoIconTile(
                            icon = if (isHighRisk) Icons.Rounded.WarningAmber else Icons.Rounded.GppMaybe,
                            tone = if (isHighRisk) NexoIconTone.RISK else NexoIconTone.AUTOMATION,
                            accentColor = bannerAccent,
                            size = 40.dp,
                            glyphSize = 21.dp,
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = request.title,
                            style = MiuixTheme.textStyles.body1.copy(
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            when {
                                redLine != null -> NexoStatusPill(
                                    text = "红线 · ${redLine.displayLabel}",
                                    tone = NexoStatusTone.Danger,
                                )
                                isHighRisk -> NexoStatusPill(
                                    text = "高风险操作",
                                    tone = NexoStatusTone.Warning,
                                )
                                else -> NexoStatusPill(
                                    text = "需要确认",
                                    tone = NexoStatusTone.Neutral,
                                )
                            }
                            if (pendingCount > 1) {
                                NexoStatusPill(
                                    text = "1/$pendingCount 待审批",
                                    tone = NexoStatusTone.Neutral,
                                )
                            }
                        }
                    }
                }

                // Clean grouped detail surface with aligned key/value rows
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(detailShape)
                        .background(scheme.onSurface.copy(alpha = if (dark) 0.06f else 0.042f), detailShape)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    ConfirmationDetailRow("发起方", cardContent.who)
                    NexoHairlineDivider()
                    ConfirmationDetailRow("操作说明", cardContent.what)
                    NexoHairlineDivider()
                    ConfirmationDetailRow("目标对象", cardContent.target)
                    if (cardContent.extraDetails.isNotEmpty()) {
                        cardContent.extraDetails.forEach { (label, value) ->
                            NexoHairlineDivider()
                            ConfirmationDetailRow(label = label, value = value)
                        }
                    }
                }

                if (isRedLine) {
                    val noticeShape = remember { smoothShape(11.dp) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(noticeShape)
                            .background(scheme.error.copy(alpha = if (dark) 0.12f else 0.075f), noticeShape)
                            .padding(horizontal = 11.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            tint = scheme.error,
                            modifier = Modifier.padding(top = 1.dp),
                        )
                        Text(
                            text = "红线操作仅本次生效，不提供“本次任务允许”或自动学习。",
                            style = MiuixTheme.textStyles.footnote2,
                            color = scheme.error,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            val approveAction = NexoDialogActionSpec(
                text = "批准本次",
                onClick = { NexoAppControlConfirmation.approve(request.id) },
                primary = !isRedLine,
                destructive = isRedLine,
            )
            val secondaryActions = buildList {
                if (request.allowForThisRunOption && !isRedLine) {
                    add(
                        NexoDialogActionSpec(
                            text = "本次任务允许",
                            onClick = { NexoAppControlConfirmation.approveForRun(request.id) },
                        ),
                    )
                }
                if (request.runId.isNotBlank()) {
                    add(
                        NexoDialogActionSpec(
                            text = "稍后处理",
                            onClick = { NexoAppControlConfirmation.deferToInbox(request.id) },
                        ),
                    )
                }
            }
            if (secondaryActions.isNotEmpty()) {
                NexoDialogActionStack(
                    primary = approveAction,
                    secondaryPair = secondaryActions,
                    dismissText = "拒绝",
                    onDismiss = { NexoAppControlConfirmation.reject(request.id) },
                )
            } else {
                NexoEqualButtonRow(
                    actions = listOf(
                        NexoDialogActionSpec(
                            text = "拒绝",
                            onClick = { NexoAppControlConfirmation.reject(request.id) },
                        ),
                        approveAction,
                    ),
                )
            }
        }
    }
}

private data class ConfirmationCardContent(
    val who: String,
    val what: String,
    val target: String,
    val extraDetails: List<Pair<String, String>>,
)

private fun buildConfirmationSummary(request: NexoAppControlConfirmationRequest): ConfirmationCardContent {
    val cleanParams = request.parameters
        .filter { (key, value) -> isUserFacingParameter(key, value) }
    val preferredTarget = PREFERRED_TARGET_KEYS.firstNotNullOfOrNull { key ->
        cleanParams.firstOrNull { it.first == key }?.second
    }
    val rawTarget = request.target.removePrefix("runtime_tool:").trim()
    val resolvedTarget = when {
        preferredTarget != null && (rawTarget.isBlank() || rawTarget == request.capabilityId || !rawTarget.any { it.code > 127 }) ->
            preferredTarget
        rawTarget.isNotBlank() -> rawTarget
        preferredTarget != null -> preferredTarget
        else -> request.title
    }
    val operationText = listOf(request.what.trim(), request.reason.trim())
        .filter { it.isNotEmpty() && !isDebugNoiseValue(it) }
        .distinct()
        .joinToString(" · ")
        .ifBlank { request.title }

    val extraDetails = cleanParams
        .filterNot { (_, value) -> value == resolvedTarget }
        .take(3)
        .map { (key, value) -> key.confirmationFieldLabel() to value }

    return ConfirmationCardContent(
        who = request.who.trim().ifBlank { "本地对话任务" },
        what = operationText,
        target = resolvedTarget,
        extraDetails = extraDetails,
    )
}

private fun isUserFacingParameter(key: String, rawValue: String): Boolean {
    val normalizedKey = key.trim().lowercase()
    if (normalizedKey.isEmpty() || normalizedKey in INTERNAL_DEBUG_PARAM_KEYS) return false
    if (normalizedKey.endsWith("_id") || normalizedKey.endsWith("_ms") || normalizedKey.endsWith("_at")) return false
    val value = rawValue.trim()
    if (value.isEmpty() || isDebugNoiseValue(value)) return false
    return true
}

private fun isDebugNoiseValue(value: String): Boolean {
    if (value.startsWith("{") || value.startsWith("[")) return true
    if (UUID_REGEX.matches(value)) return true
    if (EPOCH_MILLIS_REGEX.matches(value)) return true
    return false
}

@Composable
private fun ConfirmationDetailRow(label: String, value: String) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
            color = scheme.onSurfaceVariantSummary,
            modifier = Modifier.weight(0.30f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
            color = scheme.onSurface,
            modifier = Modifier.weight(0.70f),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun String.confirmationFieldLabel(): String = when (this) {
    "command" -> "命令"
    "path" -> "文件路径"
    "url" -> "网址"
    "uri" -> "目标地址"
    "package", "app" -> "应用"
    "action" -> "动作"
    "target" -> "目标"
    "environment" -> "环境"
    "identity" -> "执行身份"
    "amount" -> "金额"
    "currency" -> "币种"
    "enabled" -> "状态"
    "providerId" -> "提供商"
    "modelId" -> "模型"
    "name" -> "名称"
    "rootDisplayName" -> "文件夹"
    "source" -> "来源"
    else -> this
}
