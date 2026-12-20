package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class ChatReference(val title: String, val url: String)

@Composable
fun ChatReferences(references: List<ChatReference>, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    if (references.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    Text("参考来源 · ${references.size}", modifier.clip(RoundedCornerShape(12.dp))
        .clickable { expanded = true }.background(colors.surfaceContainerHigh).padding(horizontal = 12.dp, vertical = 8.dp),
        style = MiuixTheme.textStyles.footnote1, color = colors.primary)
    if (expanded) {
        Dialog(onDismissRequest = { expanded = false }) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surface)
                .heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(14.dp)) {
                Text("参考来源", style = MiuixTheme.textStyles.body2, color = colors.onSurface)
                references.forEach { reference ->
                    Column(Modifier.fillMaxWidth().clickable { onOpen(reference.url) }.padding(vertical = 10.dp)) {
                        Text(reference.title, style = MiuixTheme.textStyles.footnote1, color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(reference.url, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
fun ChatArtworkCard(type: String, title: String, version: String, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.surfaceContainerHigh)
        .clickable(onClick = onOpen).padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MiuixTheme.textStyles.footnote1, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("$type · $version", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
        }
        Text("打开", style = MiuixTheme.textStyles.footnote1, color = colors.primary)
    }
}
