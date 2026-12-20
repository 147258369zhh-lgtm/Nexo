package io.github.zhh_lgtm.nexo.ui.capabilities

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class SystemHealthRow(val id: String, val title: String, val status: String, val detail: String = "")

@Composable
fun SystemHealthPanel(channels: String, rows: List<SystemHealthRow>, onOpen: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Text(channels, Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            style = MiuixTheme.textStyles.body2, color = colors.onSurface)
        rows.forEach { row ->
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = "打开设置") { onOpen(row.id) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    NexoSingleLineText(row.title, style = MiuixTheme.textStyles.body1, color = colors.onSurface)
                    if (row.detail.isNotBlank()) Text(row.detail, style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary)
                }
                Text(row.status, style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantActions)
                Icon(NexoIcons.ChevronRight, null, Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary)
            }
        }
    }
}
