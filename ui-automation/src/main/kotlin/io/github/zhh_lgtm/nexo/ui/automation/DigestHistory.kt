package io.github.zhh_lgtm.nexo.ui.automation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class BriefingHistoryItem(val id: String, val title: String, val summary: String, val evening: Boolean)

fun briefingHistoryItem(id: String, key: String, title: String, summary: String, createdAt: Long): BriefingHistoryItem {
    val local = Instant.ofEpochMilli(createdAt).atZone(ZoneId.systemDefault())
    val parts = key.split(':')
    val date = try { LocalDate.parse(parts.getOrNull(2).orEmpty()) }
    catch (_: DateTimeParseException) { local.toLocalDate() }
    val evening = when (parts.getOrNull(1)) {
        "evening" -> true
        "morning" -> false
        else -> "晚" in title || ("晨" !in title && "早" !in title && local.hour >= 15)
    }
    val label = date.monthValue.toString() + "月" + date.dayOfMonth + "日 · " + if (evening) "晚报" else "早报"
    return BriefingHistoryItem(id, label, summary.replace(Regex("\\s+"), " ").trim().ifBlank { title }, evening)
}

data class BriefingPage(val expanded: Boolean = false, val offset: Int = 0) {
    val limit get() = if (expanded) 30 else 3
    fun toggle() = BriefingPage(!expanded)
    fun move(delta: Int, total: Int) = copy(offset = (offset + delta * limit)
        .coerceIn(0, (total - 1).coerceAtLeast(0) / limit * limit))
}

@Composable
fun DigestHistory(
    items: List<BriefingHistoryItem>, count: Int, page: BriefingPage,
    onPage: (BriefingPage) -> Unit, onOpen: (String) -> Unit,
) {
    val theme = MiuixTheme.colorScheme
    items.forEachIndexed { index, item ->
        if (index > 0) NexoHairlineDivider(thickness = 0.5.dp)
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(item.id) }
            .padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(if (item.evening) NexoIcons.DarkMode else NexoIcons.LightMode, null, Modifier.size(17.dp), tint = theme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(item.title, style = MiuixTheme.textStyles.body2)
                Text(item.summary, style = MiuixTheme.textStyles.footnote1, color = theme.onSurfaceVariantSummary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(NexoIcons.ChevronRight, null, Modifier.size(16.dp), tint = theme.onSurfaceVariantSummary)
        }
    }
    if (count > 3) {
        NexoHairlineDivider(thickness = 0.5.dp)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (page.offset > 0) HistoryPageButton("上一页") { onPage(page.move(-1, count)) }
            Row(Modifier.weight(1f).clickable(role = Role.Button) { onPage(page.toggle()) }
                .heightIn(min = 48.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text(if (page.expanded) "收起" else "查看全部历史 ($count)", color = theme.primary, style = MiuixTheme.textStyles.body2)
                Icon(if (page.expanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore, null, Modifier.size(16.dp), tint = theme.primary)
            }
            if (page.expanded && page.offset + page.limit < count) HistoryPageButton("下一页") { onPage(page.move(1, count)) }
        }
    }
}

@Composable
private fun HistoryPageButton(label: String, click: () -> Unit) {
    Box(Modifier.clickable(role = Role.Button, onClick = click).heightIn(min = 48.dp)
        .padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        Text(label, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.primary)
    }
}
