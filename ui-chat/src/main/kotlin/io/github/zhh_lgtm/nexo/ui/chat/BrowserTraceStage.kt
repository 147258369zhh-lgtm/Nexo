package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** A screenshot-based browser stage, kept outside the scrolling message list. */
@Composable
fun BrowserTraceStage(
    image: ImageBitmap?,
    title: String,
    steps: List<String>,
    onTakeControl: () -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
) {
    val container = modifier.fillMaxWidth().clickable(onClick = onTakeControl).padding(8.dp)
    val preview: @Composable (Modifier) -> Unit = { size ->
        Box(size, contentAlignment = Alignment.Center) {
            if (image != null) {
                Image(image, contentDescription = "浏览器实时画面", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            } else {
                Text("浏览器", color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
    }
    val trace: @Composable (Modifier) -> Unit = { size ->
        Column(size) {
            Text(title.ifBlank { "浏览器" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
            steps.takeLast(if (wide) 6 else 2).forEach { step ->
                Text(step, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text("点击接管", style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.primary)
        }
    }
    if (wide) {
        Column(container.fillMaxHeight().safeDrawingPadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            preview(Modifier.fillMaxWidth().weight(1f))
            trace(Modifier.fillMaxWidth())
        }
    } else {
        Row(container, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            preview(Modifier.width(120.dp).aspectRatio(1.4f))
            trace(Modifier.weight(1f))
        }
    }
}
