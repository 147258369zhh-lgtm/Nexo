package io.github.mangi.nexo.ui.screens.enhance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Accessibility
import androidx.compose.material.icons.rounded.Assistant
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.ScreenshotMonitor
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.core.AuxiliaryHookSubsystemId
import io.github.mangi.nexo.hook.AuxiliaryHookBreakerUiItem
import io.github.mangi.nexo.hook.HookModuleBarState
import io.github.mangi.nexo.hook.HookModuleUiItem
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.nexoGlassSwitchColors
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleHealthStatus
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Live Official 6-Module Hook Bar + Collapsible 11-Subsystem Auxiliary Breaker Monitor
 * for [SystemEnhanceScreen] Tab 1.
 *
 * Security red line: displays only the closed official 6-module registry + closed 11 auxiliary
 * subsystems with independent hot toggles, live health pills, and 2-strike auto circuit breaker recovery.
 */
@Composable
internal fun HookModuleBarSection(
    state: HookModuleBarState,
    onToggle: (HookModuleId, Boolean) -> Unit,
    onResetBreaker: (HookModuleId) -> Unit,
    onResetAuxiliaryBreaker: (AuxiliaryHookSubsystemId) -> Unit,
    onResetAllAuxiliaryBreakers: () -> Unit,
    onRequestScope: (HookModuleId) -> Unit,
    onRefresh: () -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = pageHorizontal),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        NexoSettingsSectionTitle("官方 Hook 模块")
        NexoCompactAction(
            text = if (state.refreshing) "检测中…" else "刷新状态",
            enabled = !state.refreshing,
            onClick = onRefresh,
        )
    }

    if (!state.frameworkConnected) {
        Text(
            text = "未检测到 LSPosed 框架，Hook 模块不可用；Root 基础能力不受影响",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pageHorizontal + 4.dp, vertical = 4.dp),
        )
    }

    state.feedbackMessage?.takeIf { it.isNotBlank() }?.let { message ->
        Text(
            text = message,
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.primary,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pageHorizontal + 4.dp, vertical = 4.dp),
        )
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = pageHorizontal)
            .padding(bottom = 14.dp),
        colors = CardDefaults.defaultColors(
            MiuixTheme.colorScheme.surfaceContainer,
            MiuixTheme.colorScheme.onSurface,
        ),
    ) {
        state.items.forEachIndexed { index, item ->
            if (index > 0) {
                NexoHairlineDivider(startInset = 62.dp, endInset = 16.dp)
            }
            HookModuleRow(
                item = item,
                frameworkConnected = state.frameworkConnected,
                remoteWritable = state.remoteWritable,
                onToggle = { checked -> onToggle(item.descriptor.id, checked) },
                onResetBreaker = { onResetBreaker(item.descriptor.id) },
                onRequestScope = { onRequestScope(item.descriptor.id) },
            )
        }
    }

    if (state.auxiliaryItems.isNotEmpty()) {
        AuxiliaryHookBreakersCard(
            items = state.auxiliaryItems,
            trippedCount = state.trippedAuxiliaryCount,
            remoteWritable = state.remoteWritable,
            onResetSubsystem = onResetAuxiliaryBreaker,
            onResetAll = onResetAllAuxiliaryBreakers,
        )
    }
}

@Composable
private fun AuxiliaryHookBreakersCard(
    items: List<AuxiliaryHookBreakerUiItem>,
    trippedCount: Int,
    remoteWritable: Boolean,
    onResetSubsystem: (AuxiliaryHookSubsystemId) -> Unit,
    onResetAll: () -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val colors = MiuixTheme.colorScheme
    var expanded by rememberSaveable { mutableStateOf(trippedCount > 0) }
    LaunchedEffect(trippedCount) {
        if (trippedCount > 0) expanded = true
    }

    NexoSettingsSectionTitle("辅助与手势 Hook 熔断监控")
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = pageHorizontal)
            .padding(bottom = 14.dp),
        colors = CardDefaults.defaultColors(
            colors.surfaceContainer,
            colors.onSurface,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NexoIconTile(
                icon = Icons.Rounded.MonitorHeart,
                tone = if (trippedCount > 0) NexoIconTone.RISK else NexoIconTone.SYSTEM,
                size = 34.dp,
                glyphSize = 18.dp,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "11 项隔离熔断守卫",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    NexoStatusPill(
                        text = if (trippedCount > 0) "$trippedCount 项已熔断" else "全部正常",
                        tone = if (trippedCount > 0) NexoStatusTone.Danger else NexoStatusTone.Positive,
                    )
                }
                    Text(
                        text = if (trippedCount > 0) "展开可一键重置恢复" else "点击查看各子系统状态",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "收起" else "展开",
                modifier = Modifier.size(20.dp),
                tint = colors.onSurfaceVariantActions,
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(Modifier.fillMaxWidth()) {
                if (trippedCount > 1) {
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        NexoCompactAction(
                            text = "重置全部熔断 ($trippedCount)",
                            enabled = remoteWritable,
                            onClick = onResetAll,
                        )
                    }
                }
                items.forEach { item ->
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = item.subsystem.titleZh,
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                NexoStatusPill(
                                    text = if (item.tripped) "已熔断" else "正常",
                                    tone = if (item.tripped) NexoStatusTone.Danger else NexoStatusTone.Positive,
                                )
                            }
                            val detailText = if (item.tripped) {
                                val err = item.lastErrorType.ifBlank { "HookError" }
                                "${item.subsystem.scopeLabel} · $err"
                            } else {
                                item.subsystem.scopeLabel
                            }
                            Text(
                                text = detailText,
                                style = MiuixTheme.textStyles.footnote2,
                                color = if (item.tripped) colors.error else colors.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (item.tripped) {
                            NexoCompactAction(
                                text = "重置熔断",
                                enabled = remoteWritable,
                                onClick = { onResetSubsystem(item.subsystem) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HookModuleRow(
    item: HookModuleUiItem,
    frameworkConnected: Boolean,
    remoteWritable: Boolean,
    onToggle: (Boolean) -> Unit,
    onResetBreaker: () -> Unit,
    onRequestScope: () -> Unit,
) {
    val descriptor = item.descriptor
    val status = item.health.status
    val tone = statusTone(status)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NexoIconTile(
                icon = moduleIcon(descriptor.id),
                tone = moduleIconTone(descriptor.id),
                size = 34.dp,
                glyphSize = 18.dp,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = descriptor.titleZh,
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    NexoStatusPill(text = status.badgeLabelZh, tone = tone)
                }
                Text(
                    text = descriptor.summaryZh,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(
                checked = item.enabled,
                onCheckedChange = onToggle,
                enabled = remoteWritable && item.canToggle,
                colors = nexoGlassSwitchColors(),
            )
        }

        val showActionRow = status == HookModuleHealthStatus.CIRCUIT_OPEN ||
            (status == HookModuleHealthStatus.SCOPE_NOT_ENABLED && frameworkConnected)
        if (showActionRow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val detail = item.health.detail.ifBlank { descriptor.scopeHintZh }
                Text(
                    text = detail,
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (status == HookModuleHealthStatus.CIRCUIT_OPEN) {
                        MiuixTheme.colorScheme.error
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (status == HookModuleHealthStatus.CIRCUIT_OPEN) {
                    TextButton(
                        text = "重置熔断",
                        enabled = remoteWritable,
                        minWidth = 0.dp,
                        minHeight = 32.dp,
                        insideMargin = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        onClick = onResetBreaker,
                    )
                } else {
                    TextButton(
                        text = "申请作用域",
                        minWidth = 0.dp,
                        minHeight = 32.dp,
                        insideMargin = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        onClick = onRequestScope,
                    )
                }
            }
        }
    }
}

private fun statusTone(status: HookModuleHealthStatus): NexoStatusTone = when (status) {
    HookModuleHealthStatus.ACTIVE_INJECTED -> NexoStatusTone.Positive
    HookModuleHealthStatus.NEEDS_TARGET_RESTART -> NexoStatusTone.Warning
    HookModuleHealthStatus.FRAMEWORK_NOT_CONNECTED -> NexoStatusTone.Neutral
    HookModuleHealthStatus.SCOPE_NOT_ENABLED -> NexoStatusTone.Neutral
    HookModuleHealthStatus.SYSTEM_INCOMPATIBLE -> NexoStatusTone.Neutral
    HookModuleHealthStatus.CIRCUIT_OPEN -> NexoStatusTone.Danger
}

private fun moduleIcon(id: HookModuleId): ImageVector = when (id) {
    HookModuleId.BREENO_TAKEOVER -> Icons.Rounded.Assistant
    HookModuleId.XIAOAI_TAKEOVER -> Icons.Rounded.SmartToy
    HookModuleId.ACCESSIBILITY_KEEP_ALIVE -> Icons.Rounded.Accessibility
    HookModuleId.VIRTUAL_DISPLAY_UNLOCK -> Icons.Rounded.Layers
    HookModuleId.COLOROS_BREENO_MEMORY_SYNC -> Icons.Rounded.Memory
    HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE -> Icons.Rounded.ScreenshotMonitor
}

private fun moduleIconTone(id: HookModuleId): NexoIconTone = when (id) {
    HookModuleId.BREENO_TAKEOVER, HookModuleId.XIAOAI_TAKEOVER -> NexoIconTone.AUTOMATION
    HookModuleId.ACCESSIBILITY_KEEP_ALIVE, HookModuleId.VIRTUAL_DISPLAY_UNLOCK -> NexoIconTone.SYSTEM
    HookModuleId.COLOROS_BREENO_MEMORY_SYNC -> NexoIconTone.MEMORY
    HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE -> NexoIconTone.RISK
}
