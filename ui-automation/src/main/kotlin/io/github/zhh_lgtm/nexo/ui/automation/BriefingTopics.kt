package io.github.zhh_lgtm.nexo.ui.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNumberColumn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun BriefingTopics(
    payload: String,
    onOpenLink: (String) -> Unit,
    onOpenAttachment: (String) -> Unit,
    image: @Composable (String, String) -> Unit,
) {
    val packageName = androidx.compose.ui.platform.LocalContext.current.packageName
    val topics = remember(payload) { parseBriefingTopics(payload) }
    val counts = remember(payload) { briefingCounts(payload) }
    val maxCount = counts.maxOfOrNull { it.second } ?: 1
    counts.forEach { (label, count) ->
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.width(72.dp), style = MiuixTheme.textStyles.body2)
            Box(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth(count.toFloat() / maxCount).height(6.dp)
                    .background(MiuixTheme.colorScheme.primary, CircleShape))
            }
            NexoNumberColumn(count.toString(), width = 52.dp)
        }
    }
    topics.forEach { topic ->
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(topic.title, style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.SemiBold)
            if (topic.fallback.isNotBlank()) Text(topic.fallback, style = MiuixTheme.textStyles.body2)
            topic.items.forEach { item ->
                Text(item.title, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
                if (item.snippet.isNotBlank()) Text(item.snippet, style = MiuixTheme.textStyles.body2)
                if (isSafeBriefingWebUrl(item.url) && item.media.none {
                        it.type.equals("ATTACHMENT", ignoreCase = true) && it.uri == item.url
                    }) {
                    Text(item.url, modifier = Modifier.clickable { onOpenLink(item.url) }.padding(vertical = 8.dp), color = MiuixTheme.colorScheme.primary)
                }
                item.media.distinctBy { it.type.uppercase() to it.uri }.forEach { media ->
                    when (media.type.uppercase()) {
                        "IMAGE", "CHART" -> if (isSafeBriefingWebUrl(media.uri) || isBriefingShare(media.uri, packageName)) image(media.uri, media.title)
                        "LINK" -> if (media.uri != item.url && isSafeBriefingWebUrl(media.uri)) {
                            Text(media.title.ifBlank { media.uri }, Modifier.clickable { onOpenLink(media.uri) }.padding(vertical = 8.dp), color = MiuixTheme.colorScheme.primary)
                        }
                        "ATTACHMENT" -> if (isSafeBriefingWebUrl(media.uri) || isBriefingShare(media.uri, packageName)) {
                            Text(media.title.ifBlank { "查看附件" }, Modifier.clickable { onOpenAttachment(media.uri) }.padding(vertical = 8.dp), color = MiuixTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }
}
