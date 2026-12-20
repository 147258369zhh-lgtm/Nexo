package io.github.mangi.nexo.ui.screens.memory

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.MemoryPromptUsage
import io.github.mangi.nexo.agent.memory.MemoryUsageReceipt
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.smoothShape
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

internal data class MemoryActivity(val key: String, val date: Long, val title: String, val row: MemoryEntry, val kind: Kind) {
    enum class Kind { Write, Use, Archive }
}

internal data class MemoryActivityMonth(
    val month: YearMonth,
    val events: Map<LocalDate, List<MemoryActivity>>,
    val loading: Boolean,
    val entryFailed: Boolean,
    val usageFailed: Boolean,
)

internal fun memoryActivityDateInMonth(date: LocalDate, month: YearMonth): LocalDate =
    month.atDay(date.dayOfMonth.coerceAtMost(month.lengthOfMonth()))

@Composable
internal fun rememberMemoryActivity(context: Context, entries: Result<List<MemoryEntry>>?, monthText: String): MemoryActivityMonth {
    val month = YearMonth.parse(monthText)
    val zone = ZoneId.systemDefault()
    val start = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val usage by key(start, end) {
        produceState<Result<List<MemoryUsageReceipt>>?>(null, context, entries) {
            value = readMemoryWorkspace { MemoryPromptUsage.between(context, start, end) }
        }
    }
    val events = remember(entries, usage, zone, start, end) {
        val visible = entries?.getOrNull().orEmpty().filter { it.status == "active" || it.status == "superseded" || it.status == "archived" }
        val byId = visible.associateBy { it.id }
        buildList {
            visible.forEach { entry ->
                add(MemoryActivity("write:${entry.id}", entry.createdAt, if (entry.supersedes.isBlank()) "写入" else "更新", entry, MemoryActivity.Kind.Write))
                if (entry.status == "archived") add(MemoryActivity("archive:${entry.id}", entry.updatedAt, "归档", entry, MemoryActivity.Kind.Archive))
                entry.supersedes.split(',').distinct().mapNotNull(byId::get).forEach { previous ->
                    add(MemoryActivity("replace:${entry.id}:${previous.id}", entry.createdAt, "已替换", previous, MemoryActivity.Kind.Archive))
                }
            }
            usage?.getOrNull().orEmpty().forEach { receipt -> byId[receipt.entryId]?.let {
                add(MemoryActivity("use:${receipt.entryId}:${receipt.version}:${receipt.operationId}", receipt.submittedAt, "已使用", it, MemoryActivity.Kind.Use))
            } }
        }.filter { it.date >= start && it.date < end }.groupBy { Instant.ofEpochMilli(it.date).atZone(zone).toLocalDate() }
    }
    return MemoryActivityMonth(month, events, entries == null || usage == null, entries?.isFailure == true, usage?.isFailure == true)
}

internal fun LazyListScope.memoryActivityContent(activity: MemoryActivityMonth, names: Map<String, String>,
    date: LocalDate, onDay: (LocalDate) -> Unit, onMonth: (YearMonth) -> Unit, onOpen: (String) -> Unit) {
    val shown = memoryActivityDateInMonth(date, activity.month)
    val events = activity.events[shown].orEmpty().sortedByDescending { it.date }
    item("activity_calendar") { MemoryActivityCalendar(activity, shown, onDay, onMonth) }
    item("activity_header") { NexoSettingsSmallTitle("${shown.format(ActivityDayFormat)} · ${events.size} 条活动") }
    if (events.isEmpty() && (activity.loading || !activity.entryFailed && !activity.usageFailed)) item("activity_empty") {
        MemoryWorkspaceCaption(if (activity.loading) "正在读取活动…" else "当天没有记忆活动")
    }
    items(events, key = { it.key }) { event ->
        val icon = when (event.kind) {
            MemoryActivity.Kind.Write -> NexoIcons.Edit
            MemoryActivity.Kind.Use -> NexoIcons.Visibility
            MemoryActivity.Kind.Archive -> NexoIcons.Archive
        }
        val tone = when (event.kind) {
            MemoryActivity.Kind.Write -> NexoIconTone.MODEL
            MemoryActivity.Kind.Use -> NexoIconTone.SYSTEM
            MemoryActivity.Kind.Archive -> NexoIconTone.DATA
        }
        MemoryWorkspaceChromeCard {
            DetailListRow(event.row.topic, subtitle = "${memoryActivityTime(event.date)} · ${memoryScopeName(event.row.scope, names)}",
                icon = icon, value = event.title, tone = tone) { onOpen(event.row.id) }
        }
    }
    if (activity.entryFailed || activity.usageFailed) item("activity_partial") {
        MemoryWorkspaceCaption(if (activity.entryFailed) "记忆活动读取失败" else "使用记录读取失败")
    }
}

private val ActivityDayFormat = DateTimeFormatter.ofPattern("uuuu年M月d日")
private fun memoryActivityTime(value: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(value))

@Composable
private fun MemoryActivityCalendar(activity: MemoryActivityMonth, selected: LocalDate, onDay: (LocalDate) -> Unit, onMonth: (YearMonth) -> Unit) {
    val month = activity.month
    val colors = MiuixTheme.colorScheme
    val today = LocalDate.now()
    val lead = month.atDay(1).dayOfWeek.value - 1
    val length = month.lengthOfMonth()
    val cellShape = smoothShape(12.dp)
    MemoryWorkspaceChromeCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                NexoIconButton(onClick = { onMonth(month.minusMonths(1)) }, minWidth = 42.dp, minHeight = 42.dp) {
                    Icon(NexoIcons.ChevronLeft, "上个月")
                }
                Text(
                    text = "${month.year}年${month.monthValue}月",
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    style = MiuixTheme.textStyles.title3,
                    fontWeight = FontWeight.SemiBold,
                )
                NexoIconButton(onClick = { onMonth(month.plusMonths(1)) }, minWidth = 42.dp, minHeight = 42.dp) {
                    Icon(NexoIcons.ChevronRight, "下个月")
                }
            }
            Row(Modifier.fillMaxWidth()) {
                listOf("一", "二", "三", "四", "五", "六", "日").forEach { day ->
                    Box(Modifier.weight(1f).heightIn(min = 24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = day,
                            color = colors.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
            repeat((lead + length + 6) / 7) { week ->
                Row(Modifier.fillMaxWidth()) {
                    repeat(7) { weekday ->
                        val day = week * 7 + weekday - lead + 1
                        if (day !in 1..length) Spacer(Modifier.weight(1f)) else {
                            val date = month.atDay(day)
                            val isSelected = date == selected
                            val isToday = date == today
                            val count = activity.events[date].orEmpty().size
                            val fill = when {
                                isSelected -> colors.primary
                                count > 0 -> colors.primary.copy(alpha = 0.09f)
                                else -> Color.Transparent
                            }
                            val textColor = when {
                                isSelected -> colors.onPrimary
                                isToday -> colors.primary
                                else -> colors.onSurface
                            }
                            val dotColor = when {
                                count <= 0 -> Color.Transparent
                                isSelected -> colors.onPrimary
                                else -> colors.primary
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 44.dp)
                                    .semantics {
                                        contentDescription = "${date.format(ActivityDayFormat)}，$count 条活动${if (isToday) "，今天" else ""}"
                                        this.selected = isSelected
                                    }
                                    .clickable(role = Role.Button) { onDay(date) }
                                    .padding(2.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .size(width = 38.dp, height = 40.dp)
                                        .clip(cellShape)
                                        .background(fill, cellShape)
                                        .then(
                                            if (isToday && !isSelected) {
                                                Modifier.border(1.dp, colors.primary.copy(alpha = 0.45f), cellShape)
                                            } else {
                                                Modifier
                                            },
                                        ),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Text(
                                        text = day.toString(),
                                        style = MiuixTheme.textStyles.body2,
                                        fontWeight = if (isSelected || isToday || count > 0) FontWeight.SemiBold else FontWeight.Normal,
                                        color = textColor,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(4.dp)
                                            .clip(smoothShape(2.dp))
                                            .background(dotColor),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
