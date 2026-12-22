package io.github.zhh_lgtm.nexo.ui.capabilities

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class SystemHealthRow(
    val id: String,
    val title: String,
    val status: String,
    val detail: String = "",
    val healthy: Boolean = true,
)

/**
 * Adaptive permission health panel:
 * - When all items are healthy, collapses into a single compact summary row ("7/7 项核心权限全部就绪")
 *   with an optional expand chevron so healthy setups never waste screen height.
 * - When any item needs attention, surfaces abnormal rows immediately with 1-tap fix navigation
 *   and offers an optional toggle for the remaining healthy rows.
 */
@Composable
fun SystemHealthPanel(
    @Suppress("UNUSED_PARAMETER") channels: String,
    rows: List<SystemHealthRow>,
    onOpen: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    if (rows.isEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(NexoIcons.Shield, contentDescription = null, tint = colors.onSurfaceVariantSummary, modifier = Modifier.size(16.dp))
            Text("正在检查系统权限…", style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary)
        }
        return
    }

    val issues = rows.filterNot { it.healthy }
    val allHealthy = issues.isEmpty()
    var expanded by rememberSaveable(allHealthy) { mutableStateOf(false) }

    val healthyTint = Color(0xFF1F9D55)
    val issueTint = Color(0xFFD97706)

    Column(Modifier.fillMaxWidth()) {
        // Compact Summary Header Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background((if (allHealthy) healthyTint else issueTint).copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (allHealthy) NexoIcons.CheckCircle else NexoIcons.WarningAmber,
                    contentDescription = null,
                    tint = if (allHealthy) healthyTint else issueTint,
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                NexoSingleLineText(
                    text = if (allHealthy) {
                        "${rows.size}/${rows.size} 项核心权限全部就绪"
                    } else {
                        "${issues.size} 项权限待处理（共 ${rows.size} 项）"
                    },
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                if (allHealthy && !expanded) {
                    NexoSingleLineText(
                        text = "点击展开单项检查与快捷跳转",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            NexoSingleLineText(
                text = if (expanded) "收起" else if (allHealthy) "详情" else "全部",
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
            )
            Icon(
                imageVector = if (expanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                contentDescription = if (expanded) "收起" else "展开",
                modifier = Modifier.size(16.dp),
                tint = colors.onSurfaceVariantSummary,
            )
        }

        // Always surface abnormal items immediately so user can fix with 1 tap
        if (!allHealthy && !expanded) {
            issues.forEach { row ->
                HealthItemRow(row = row, issueTint = issueTint, healthyTint = healthyTint, onOpen = onOpen)
            }
        }

        // Full list when explicitly expanded
        AnimatedVisibility(visible = expanded) {
            Column(Modifier.fillMaxWidth()) {
                val ordered = if (allHealthy) rows else issues + rows.filter { it.healthy }
                ordered.forEach { row ->
                    HealthItemRow(row = row, issueTint = issueTint, healthyTint = healthyTint, onOpen = onOpen)
                }
            }
        }
    }
}

@Composable
private fun HealthItemRow(
    row: SystemHealthRow,
    issueTint: Color,
    healthyTint: Color,
    onOpen: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = "打开设置") { onOpen(row.id) }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            NexoSingleLineText(row.title, style = MiuixTheme.textStyles.body2, color = colors.onSurface)
            if (row.detail.isNotBlank() && !row.healthy) {
                Text(row.detail, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
            }
        }
        Text(
            text = row.status,
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = if (row.healthy) FontWeight.Normal else FontWeight.SemiBold,
            color = if (row.healthy) healthyTint else issueTint,
        )
        Icon(NexoIcons.ChevronRight, null, Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary)
    }
}
