package io.github.mangi.nexo.ui.screens.capability

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun InventoryDetailDialog(entry: InventoryEntry, action: Pair<String, () -> Unit>, onDismiss: () -> Unit) {
    NexoWindowDialog(show = true, title = entry.title, onDismissRequest = onDismiss) {
        SelectionContainer {
            Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState())
                .padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${entry.origin} · ${entry.status.label}", style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary)
                Text(entry.summary, style = MiuixTheme.textStyles.body2)
                entry.detail?.let { Text(it, style = MiuixTheme.textStyles.footnote1) }
            }
        }
        MiuixDialogActions(confirmText = action.first, cancelText = "关闭", onCancel = onDismiss, onConfirm = action.second)
    }
}

internal fun LazyListScope.deviceInventoryContent(
    entries: List<InventoryEntry>, group: InventoryGroup, loading: Boolean, available: Boolean,
    onEntry: (InventoryEntry) -> Unit, onOpenSettings: () -> Unit, onRetry: () -> Unit,
) {
    val builtin = group == InventoryGroup.BUILTIN
    val icon = if (builtin) NexoIcons.Computer else NexoIcons.Terminal
    item("device_settings") {
        CapabilityGroup {
            DetailListRow(if (builtin) "前往内置工具设置" else "前往 Linux 环境设置",
                icon = icon, tone = NexoIconTone.TOOL, onClick = onOpenSettings)
        }
    }
    if (entries.isEmpty()) {
        item("device_empty") {
            CapabilityGroup {
                when {
                    loading -> DetailListRow("正在读取", icon = icon)
                    !available -> DetailListRow("读取失败", icon = NexoIcons.WarningAmber, onClick = onRetry)
                    else -> DetailListRow(if (builtin) "暂无内置工具" else "尚未安装 Linux 能力包", icon = icon)
                }
            }
        }
    } else {
        items(entries, key = InventoryEntry::key) { entry ->
            CapabilityGroup {
                DetailListRow(entry.title, icon = if (builtin) icon else NexoIcons.Inventory2,
                    value = entry.status.label, tone = NexoIconTone.TOOL, onClick = { onEntry(entry) })
            }
        }
    }
}
