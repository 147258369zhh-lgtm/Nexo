package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun ProjectConversationGroupHeader(
    name: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    onCreate: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(name, Modifier.weight(1f).clickable(onClick = onToggle)
            .semantics { contentDescription = if (expanded) "折叠项目 $name" else "展开项目 $name" },
            maxLines = 1, style = MiuixTheme.textStyles.body2)
        Box(Modifier.size(48.dp).clickable(onClick = onCreate), contentAlignment = Alignment.Center) {
            Icon(NexoIcons.OutlineAdd, contentDescription = "新建项目会话", modifier = Modifier.size(18.dp))
        }
        Box(Modifier.size(48.dp).clickable(onClick = onRemove), contentAlignment = Alignment.Center) {
            Icon(NexoIcons.Close, contentDescription = "移除项目组并解除会话绑定", modifier = Modifier.size(18.dp))
        }
    }
}
