package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Activity heatmap（「运行活动」色块小方块）.
 * Supports toggling between Run Count / Token / Cost coloring, shows active streak, and
 * allows tapping any square to inspect daily breakdown and jump directly to that day's runs.
 */
@Composable
fun AgentMetricsHeatmap(
    components: MetricChartComponents,
    timeline: MetricTimeline,
    tokenMode: Boolean = false,
    bucketCostCny: Map<Int, Double> = emptyMap(),
    onFocusBucket: ((Long, Long, String) -> Unit)? = null,
    onClearFocus: (() -> Unit)? = null,
    onSelect: (Long, Long) -> Unit,
) {
    var mode by rememberSaveable(tokenMode) { mutableIntStateOf(if (tokenMode) 1 else 0) } // 0=runs, 1=tokens, 2=cost
    var selected by remember(timeline) { mutableStateOf<Int?>(null) }
    val zone = ZoneId.systemDefault()
    val colors = MiuixTheme.colorScheme
    val palette = when (mode) {
        1 -> listOf(
            lerp(colors.surfaceContainerHigh, Color(0xFF4C7CF3), .08f),
            Color(0xFFC5D8FF),
            Color(0xFF83AAFF),
            Color(0xFF4C7CF3),
            Color(0xFF1F53D1),
        )
        2 -> listOf(
            lerp(colors.surfaceContainerHigh, Color(0xFFF0A23A), .08f),
            Color(0xFFFFE0B2),
            Color(0xFFFFBE6B),
            Color(0xFFF09226),
            Color(0xFFC46409),
        )
        else -> listOf(
            lerp(colors.surfaceContainerHigh, Color(0xFF50C77C), .08f),
            Color(0xFFB2EFC3),
            Color(0xFF68D88B),
            Color(0xFF2DBE62),
            Color(0xFF138B46),
        )
    }
    val maxVal: Double = remember(timeline, mode, bucketCostCny) {
        timeline.buckets.indices.maxOfOrNull { idx ->
            when (mode) {
                1 -> (timeline.buckets[idx].tokens ?: 0L).toDouble()
                2 -> bucketCostCny[idx] ?: 0.0
                else -> timeline.buckets[idx].runs.toDouble()
            }
        } ?: 0.0
    }
    val activeBuckets = remember(timeline) { timeline.buckets.count { it.runs > 0 } }
    val streak = remember(timeline) {
        var count = 0
        for (i in timeline.buckets.indices.reversed()) {
            if (timeline.buckets[i].runs > 0) count++ else if (count > 0) break
        }
        count
    }
    val daily = timeline.granularity.contains("按天")
    val intraday = timeline.granularity.contains("分钟") || timeline.granularity.contains("小时")
    val rows = if (daily) 7 else 6
    val grid = remember(timeline, rows, daily) {
        val padding = if (daily) (timeline.buckets.firstOrNull()?.start?.dayOfWeek?.value ?: 1) - 1 else 0
        (List<Int?>(padding) { null } + timeline.buckets.indices.map { it }).chunked(rows)
    }

    components.Card(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("运行活动", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${timeline.granularity} · 活跃 $activeBuckets 格" + if (daily && streak > 1) " · 连续 $streak 天" else "",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("次数", "Token", "费用").forEachIndexed { idx, label ->
                        val active = mode == idx
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (active) colors.primary.copy(alpha = 0.16f)
                                    else colors.surfaceContainerHigh.copy(alpha = 0.7f),
                                )
                                .clickable { mode = idx }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                label,
                                style = MiuixTheme.textStyles.footnote2,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) colors.primary else colors.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
            if (timeline.buckets.isEmpty()) {
                Text("暂无活动记录", style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
            } else {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (daily) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Spacer(Modifier.height(17.dp))
                        listOf("一", "二", "三", "四", "五", "六", "日").forEach {
                            Box(Modifier.height(21.dp).width(18.dp), contentAlignment = Alignment.Center) {
                                Text(it, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                            }
                        }
                    }
                    grid.forEach { cells ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val first = cells.firstNotNullOfOrNull { it?.let(timeline.buckets::get) }
                            Text(
                                first?.start?.format(
                                    DateTimeFormatter.ofPattern(
                                        if (intraday) "HH:mm"
                                        else if (timeline.granularity.contains("月") && !daily) "yy/M"
                                        else "M/d",
                                    ),
                                ).orEmpty(),
                                modifier = Modifier.height(17.dp),
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceVariantSummary,
                            )
                            cells.forEach { index ->
                                if (index == null) {
                                    Spacer(Modifier.size(21.dp))
                                    return@forEach
                                }
                                val cell = timeline.buckets[index]
                                val rawValue = when (mode) {
                                    1 -> (cell.tokens ?: 0L).toDouble()
                                    2 -> bucketCostCny[index] ?: 0.0
                                    else -> cell.runs.toDouble()
                                }
                                val strength = if (rawValue <= 0.0 || maxVal <= 0.0) 0
                                else (1 + ((rawValue / maxVal) * 3.0).toInt()).coerceIn(1, 4)
                                val label = "${cell.start.toLocalDate()} ${cell.label} · ${cell.runs} 次运行"
                                Box(
                                    Modifier
                                        .size(21.dp)
                                        .background(if (selected == index) Color(0xFF287BE8) else palette[strength], RoundedCornerShape(5.dp))
                                        .semantics { contentDescription = label }
                                        .clickable {
                                            if (selected == index) {
                                                selected = null
                                                onClearFocus?.invoke()
                                            } else {
                                                selected = index
                                                onFocusBucket?.invoke(
                                                    cell.start.atZone(zone).toInstant().toEpochMilli(),
                                                    cell.endExclusive.atZone(zone).toInstant().toEpochMilli(),
                                                    "${cell.start.toLocalDate()} ${cell.label}",
                                                )
                                            }
                                        },
                                )
                            }
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("少", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                palette.forEach { Box(Modifier.size(10.dp).background(it, RoundedCornerShape(3.dp))) }
                Text("多", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                Spacer(Modifier.weight(1f))
                Text("点选方块看当日详情", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
            }
            selected?.let { idx -> timeline.buckets.getOrNull(idx)?.let { idx to it } }?.let { (idx, cell) ->
                val cost = bucketCostCny[idx]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.surfaceContainerHigh.copy(alpha = 0.55f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${cell.start.toLocalDate()} · ${cell.label}", style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.SemiBold)
                        val tokenText = cell.tokens?.let(::compactMetric) ?: if (cell.runs == 0) "0" else "未报告"
                        val costText = cost?.takeIf { it > 0.0 }?.let { " · ${cnyAmountText(BigDecimal.valueOf(it))}" }.orEmpty()
                        Text(
                            "${cell.runs} 次运行 · $tokenText Token$costText",
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    components.Action("查看轨迹", onClick = {
                        onSelect(
                            cell.start.atZone(zone).toInstant().toEpochMilli(),
                            cell.endExclusive.atZone(zone).toInstant().toEpochMilli(),
                        )
                    })
                }
            }
        }
    }
}
