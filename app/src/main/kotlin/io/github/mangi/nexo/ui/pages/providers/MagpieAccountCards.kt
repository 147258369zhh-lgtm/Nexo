package io.github.mangi.nexo.ui.pages.providers

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.MagpieAccountEntry
import io.github.mangi.nexo.agent.model.MagpieCheckinRecord
import io.github.mangi.nexo.agent.model.MagpieQuotaCard
import io.github.mangi.nexo.agent.model.MagpieRoutingConfig
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.magpieBrandLogoRes
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun MagpieHeroGatewayCard(
    online: Boolean,
    statusText: String,
    oauthCount: Int,
    presetCount: Int,
    modelCount: Int,
    syncing: Boolean,
    gatewayProviderName: String?,
    pageHorizontal: Dp,
    onSyncModels: () -> Unit,
    onRestartGateway: () -> Unit,
    onOpenGatewayDetail: (() -> Unit)?,
) {
    val colors = MiuixTheme.colorScheme
    val dotAlphaState = if (online && io.github.mangi.nexo.ui.components.rememberIsForegroundAnimationActive()) {
        val pulseTransition = rememberInfiniteTransition(label = "magpie-dot")
        pulseTransition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
            label = "dot-alpha",
        )
    } else null
    val dotColor by animateColorAsState(
        targetValue = if (online) Color(0xFF10B981) else Color(0xFFF59E0B),
        label = "dot-color",
    )

    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(
                            colors.primary.copy(alpha = 0.11f),
                            colors.surfaceContainer,
                        ),
                    ),
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                UnifiedBrandAvatar(
                    logoRes = R.drawable.brand_logo_magpie,
                    size = 40.dp,
                    cornerRadius = 11.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("多账号反代网关", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Bold)
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(dotColor.copy(alpha = 0.15f))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .graphicsLayer { alpha = if (online) dotAlphaState?.value ?: 1f else 1f }
                                    .background(dotColor, CircleShape),
                            )
                            Text(
                                text = if (online) "在线" else "启动中",
                                style = MiuixTheme.textStyles.footnote2,
                                fontWeight = FontWeight.SemiBold,
                                color = dotColor,
                            )
                        }
                    }
                    Text(
                        text = statusText,
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 2,
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HeroKpiPill("OAuth 账号", oauthCount.toString(), Modifier.weight(1f))
                HeroKpiPill("国内/Key 池", presetCount.toString(), Modifier.weight(1f))
                HeroKpiPill("已同步模型", modelCount.toString(), Modifier.weight(1f))
            }

            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(if (syncing) "同步中…" else "同步可用模型", enabled = !syncing, primary = true, onClick = onSyncModels),
                    NexoDialogActionSpec("重启网关", enabled = !syncing, onClick = onRestartGateway),
                ),
                buttonHeight = 42.dp,
            )

            if (gatewayProviderName != null && onOpenGatewayDetail != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceContainerHigh.copy(alpha = 0.65f))
                        .clickable(onClick = onOpenGatewayDetail)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Dns, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.primary)
                        Text(gatewayProviderName, style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("管理已同步模型", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                        Icon(Icons.Rounded.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroKpiPill(label: String, value: String, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerHigh.copy(alpha = 0.72f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(value, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Bold, color = colors.onSurface)
        Text(label, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary, maxLines = 1)
    }
}

@Composable
internal fun MagpieBrandRow(
    @DrawableRes logoRes: Int?,
    fallbackIcon: ImageVector = Icons.Rounded.Hub,
    accent: Color,
    title: String,
    subtitle: String,
    tagText: String,
    connectedCount: Int,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        if (showDivider) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.5.dp)
                    .background(colors.dividerLine.copy(alpha = 0.24f)),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            UnifiedBrandAvatar(
                logoRes = logoRes,
                fallbackIcon = fallbackIcon,
                tint = accent,
                size = 38.dp,
                cornerRadius = 10.dp,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (connectedCount > 0) {
                    StatusBadge("已接 $connectedCount · +添号", Color(0xFF10B981))
                } else {
                    StatusBadge(tagText, accent)
                }
                Icon(
                    Icons.Rounded.Add,
                    contentDescription = "接入",
                    tint = colors.onSurfaceVariantSummary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun StatusBadge(text: String, accent: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(accent.copy(alpha = 0.12f))
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = accent,
            maxLines = 1,
        )
    }
}

@Composable
internal fun SelectablePillChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val bg = if (selected) colors.primary.copy(alpha = 0.16f) else colors.surfaceContainerHigh
    val fg = if (selected) colors.primary else colors.onSurface
    val borderColor = if (selected) colors.primary.copy(alpha = 0.55f) else Color.Transparent
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(label, style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium, color = fg)
    }
}

internal fun agentDisplayName(agent: String): String = when (agent.lowercase()) {
    "codex" -> "Codex · ChatGPT"
    "chatgpt-api" -> "ChatGPT API"
    "copilot" -> "GitHub Copilot"
    "gemini" -> "Google Gemini"
    "antigravity" -> "Antigravity"
    "claude" -> "Claude"
    "workbuddy" -> "WorkBuddy 国内版"
    "workbuddy-ai" -> "WorkBuddy 国际版"
    "trae-cn" -> "TRAE CN"
    "qoder-cn" -> "Qoder 国内版"
    "qoder" -> "Qoder 国际版"
    "qwenwork" -> "千问办公"
    "mimo-app" -> "小米 MiMo"
    "zcode" -> "智谱 ZCode"
    else -> agent
}

internal fun copyTextToClipboard(context: Context, label: String, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MagpieRoutingAndCheckinCard(
    routingConfig: MagpieRoutingConfig,
    checkingInAll: Boolean,
    refreshingQuotas: Boolean,
    autoCheckinEnabled: Boolean,
    includeGrowthTasks: Boolean,
    lastCheckinSummary: String?,
    checkinDay: String?,
    pageHorizontal: Dp,
    onAddAccount: () -> Unit,
    onRunAllCheckins: () -> Unit,
    onRefreshQuotas: () -> Unit,
    onUpdateRouting: (MagpieRoutingConfig) -> Unit,
    onToggleAutoCheckin: (Boolean) -> Unit,
    onToggleGrowthTasks: (Boolean) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = "多号并行路由与签到",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = lastCheckinSummary
                            ?: checkinDay?.takeIf { it.isNotBlank() }?.let { "北京时间 $it · 同平台多号并行调度" }
                            ?: "支持同平台多号并发与每日签到",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                NexoCompactAction(
                    text = "+ 添号",
                    onClick = onAddAccount,
                )
            }

            NexoEqualButtonRow(
                actions = listOf(
                    NexoDialogActionSpec(
                        text = if (checkingInAll) "签到中…" else "一键全号签到",
                        enabled = !checkingInAll,
                        primary = true,
                        onClick = onRunAllCheckins,
                    ),
                    NexoDialogActionSpec(
                        text = if (refreshingQuotas) "刷新中…" else "刷新额度积分",
                        enabled = !refreshingQuotas,
                        onClick = onRefreshQuotas,
                    ),
                ),
                buttonHeight = 38.dp,
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "同平台多号调度策略",
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurfaceVariantSummary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val strategies = listOf(
                        MagpieRoutingConfig.STRATEGY_LEAST_INFLIGHT to "最少并发并行",
                        MagpieRoutingConfig.STRATEGY_ROUND_ROBIN to "轮询均衡",
                        MagpieRoutingConfig.STRATEGY_FILL_FIRST to "优先填满主号",
                    )
                    strategies.forEach { (id, label) ->
                        SelectablePillChip(
                            label = label,
                            selected = routingConfig.strategy == id,
                            onClick = {
                                if (routingConfig.strategy != id) {
                                    onUpdateRouting(routingConfig.copy(strategy = id))
                                }
                            },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("会话粘性路由", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                    Text(
                        "同对话优先复号 · 限流自动切换",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = routingConfig.stickySession,
                    onCheckedChange = { onUpdateRouting(routingConfig.copy(stickySession = it)) },
                )
            }

            Box(Modifier.fillMaxWidth().height(0.6.dp).background(colors.dividerLine.copy(alpha = 0.22f)))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("每日 09:05 自动签到", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                    Text(
                        "北京时间每日一次，自动防重",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = autoCheckinEnabled,
                    onCheckedChange = onToggleAutoCheckin,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("WorkBuddy 成长任务", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                    Text(
                        "签到时顺带领取每日任务积分（默认关）",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = includeGrowthTasks,
                    onCheckedChange = onToggleGrowthTasks,
                )
            }
        }
    }
}

@Composable
internal fun MagpiePoolAccountRow(
    account: MagpieAccountEntry,
    isCooldown: Boolean,
    quotaCard: MagpieQuotaCard?,
    checkinRecord: MagpieCheckinRecord?,
    checkinBusy: Boolean,
    onEditAlias: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRemove: () -> Unit,
    onCheckin: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val routeStatus: Pair<String, Color>? = when {
        account.lapsed.isNotBlank() -> "需重连" to colors.error
        isCooldown -> "冷却中" to Color(0xFFF59E0B)
        account.inFlight > 0 -> "并发 ${account.inFlight}" to colors.primary
        account.active -> "当前路由" to Color(0xFF10B981)
        else -> null
    }
    val hasCheckin = account.supportsCheckin || checkinRecord != null
    val platformTitle = remember(account.agent, account.alias, account.user) {
        val base = agentDisplayName(account.agent)
        val suffix = account.alias.trim().ifBlank {
            account.user.trim().takeUnless {
                it.isBlank() || it.equals(base, ignoreCase = true) || it.equals(account.agent, ignoreCase = true)
            }.orEmpty()
        }
        val cleanSuffix = if (suffix.length > 10) "${suffix.take(8)}…" else suffix
        if (cleanSuffix.isNotBlank()) "$base · $cleanSuffix" else base
    }
    val checkinDone = checkinRecord?.outcome == "claimed" || checkinRecord?.outcome == "done"
    val checkinButtonLabel = when {
        checkinBusy -> "签到中"
        checkinDone -> {
            val bonus = if ((checkinRecord?.credit ?: 0.0) > 0.0) " +${checkinRecord!!.credit.toInt()}" else ""
            "已签$bonus"
        }
        checkinRecord?.outcome == "own-app" -> "官方端"
        checkinRecord?.outcome == "ineligible" -> "不可签"
        checkinRecord?.outcome == "failed" -> "重试"
        else -> "签到"
    }
    val checkinTint = when {
        checkinDone -> Color(0xFF10B981)
        checkinRecord?.outcome == "failed" -> colors.error
        checkinRecord?.outcome == "own-app" -> Color(0xFF6366F1)
        checkinRecord?.outcome == "ineligible" || !account.enabled -> colors.onSurfaceVariantSummary
        else -> colors.primary
    }

    val firstWin = quotaCard?.windows?.firstOrNull()
    val usedRatio = remember(firstWin) {
        when {
            firstWin == null || firstWin.unlimited -> null
            firstWin.limit > 0.0 -> (firstWin.amount / firstWin.limit).toFloat().coerceIn(0f, 1f)
            firstWin.used > 0.0 -> (firstWin.used / 100.0).toFloat().coerceIn(0f, 1f)
            else -> null
        }
    }
    val quotaText = remember(quotaCard, checkinRecord, account.plan, account.user) {
        when {
            quotaCard != null && (quotaCard.primaryLabel.isNotBlank() || quotaCard.balance.isNotBlank()) ->
                quotaCard.primaryLabel.ifBlank { quotaCard.balance }
            quotaCard != null && quotaCard.error.isNotBlank() -> "额度暂不可读"
            checkinRecord?.message?.isNotBlank() == true -> checkinRecord.message
            account.plan.isNotBlank() -> account.plan
            else -> if (account.enabled) "已接入可用" else "已停用"
        }
    }
    val quotaColor = when {
        quotaCard != null && quotaCard.error.isNotBlank() && quotaCard.primaryLabel.isBlank() -> colors.error
        quotaCard?.lowWarning == true -> Color(0xFFF59E0B)
        quotaCard != null && (quotaCard.primaryLabel.isNotBlank() || quotaCard.balance.isNotBlank()) -> colors.primary
        checkinDone -> Color(0xFF10B981)
        checkinRecord?.outcome == "failed" -> colors.error
        else -> colors.onSurfaceVariantSummary
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // Row 1: [Icon] [Platform · ShortName (truncated)] [Edit] [Left Status Badge: 当前路由]  <--->  [Top-Right Check-in Button]
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            UnifiedBrandAvatar(
                logoRes = magpieBrandLogoRes(account.agent),
                size = 30.dp,
                cornerRadius = 8.dp,
            )
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = platformTitle,
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    imageVector = Icons.Rounded.Edit,
                    contentDescription = "编辑别名",
                    tint = colors.onSurfaceVariantSummary.copy(alpha = 0.72f),
                    modifier = Modifier
                        .size(13.dp)
                        .clickable(onClick = onEditAlias),
                )
                if (routeStatus != null) {
                    StatusBadge(routeStatus.first, routeStatus.second)
                }
            }
            if (hasCheckin) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(checkinTint.copy(alpha = if (account.enabled && !checkinBusy) 0.13f else 0.08f))
                        .clickable(enabled = account.enabled && !checkinBusy, onClick = onCheckin)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = checkinButtonLabel,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, lineHeight = 14.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = checkinTint.copy(alpha = if (account.enabled) 1f else 0.58f),
                        maxLines = 1,
                    )
                }
            }
        }

        // Row 2: [Left: Quota text + sleek progress bar]  <--->  [Right: Switch + Delete aligned on the same baseline]
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 38.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = quotaText,
                    style = MiuixTheme.textStyles.footnote2.copy(fontFeatureSettings = "tnum"),
                    fontWeight = if (quotaCard?.primaryLabel?.isNotBlank() == true) FontWeight.Medium else FontWeight.Normal,
                    color = quotaColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (usedRatio != null) {
                    val barColor = when {
                        usedRatio >= 0.9f -> colors.error
                        usedRatio >= 0.75f -> Color(0xFFF59E0B)
                        else -> Color(0xFF10B981)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.5.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(colors.dividerLine.copy(alpha = 0.24f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(usedRatio.coerceAtLeast(0.03f))
                                .height(3.5.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(barColor),
                        )
                    }
                }
            }
            Switch(
                checked = account.enabled,
                onCheckedChange = onToggleEnabled,
            )
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = "移除账号",
                tint = colors.error.copy(alpha = 0.88f),
                modifier = Modifier
                    .size(20.dp)
                    .clickable(onClick = onRemove),
            )
        }
    }
}
