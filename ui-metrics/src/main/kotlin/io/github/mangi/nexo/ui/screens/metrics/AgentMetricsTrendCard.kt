package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.metrics.AgentMetricDay
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AgentAdaptiveTrendCard(
    components: MetricChartComponents,
    timeline: MetricTimeline,
    tokenMode: Boolean,
    onSelect: ((LocalDate, LocalDate) -> Unit)? = null,
    onSelectWindow: ((Long, Long) -> Unit)? = null,
    focusLabel: String? = null,
    onClearFocus: (() -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    // 0 = stacked total tokens (input+output), 1 = output only, 2 = run counts
    var chartMode by rememberSaveable(tokenMode) { mutableIntStateOf(if (tokenMode) 0 else 2) }
    val effectiveMode = if (tokenMode) chartMode else 2
    val displayTimeline = remember(timeline) { padShortDisplayTimeline(compactActiveTimeline(timeline)) }
    val buckets = displayTimeline.buckets
    val plottedValues = remember(buckets, effectiveMode) {
        buckets.map { bucket ->
            when (effectiveMode) {
                0 -> bucketPlottedTokenTotal(bucket)
                1 -> bucket.output ?: 0L
                else -> bucket.runs.toLong()
            }
        }
    }
    val yScale = remember(plottedValues) { computeAdaptiveYAxisScale(plottedValues) }
    val spanBadge = remember(buckets) { dynamicAxisSpanLabel(buckets) }
    val rangeCaption = remember(buckets) {
        if (buckets.isEmpty()) ""
        else {
            val first = buckets.first().start
            val last = buckets.last().endExclusive.minusNanos(1)
            if (first.toLocalDate() == last.toLocalDate()) {
                val tFmt = DateTimeFormatter.ofPattern("HH:mm")
                "${first.toLocalDate()}  ${first.format(tFmt)} – ${buckets.last().endExclusive.format(tFmt)}"
            } else {
                "${first.toLocalDate()} – ${last.toLocalDate()}"
            }
        }
    }
    val chartHeightDp = 132.dp
    val gridColor = colors.onSurface.copy(alpha = 0.08f)
    val scrollState = rememberScrollState()
    LaunchedEffect(buckets.size, displayTimeline.granularity, focusLabel) {
        if (buckets.size > 10) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    components.Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = when (effectiveMode) {
                            0 -> "Token 使用趋势"
                            1 -> "输出 Token 趋势"
                            else -> "运行频次趋势"
                        },
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (rangeCaption.isNotBlank()) {
                        Text(
                            text = rangeCaption,
                            style = MiuixTheme.textStyles.footnote2.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .background(colors.primary.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "${displayTimeline.granularity} · $spanBadge",
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"),
                        color = colors.primary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }

            if (!focusLabel.isNullOrBlank() && onClearFocus != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.primary.copy(alpha = 0.08f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "已聚焦：$focusLabel",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.primary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    components.Action("返回全周期", onClick = onClearFocus)
                }
            }

            if (tokenMode) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("总 Token", "仅输出", "次数").forEachIndexed { idx, label ->
                            val active = effectiveMode == idx
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (active) colors.primary.copy(alpha = 0.16f)
                                        else colors.surfaceContainerHigh.copy(alpha = 0.7f),
                                    )
                                    .clickable { chartMode = idx }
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
                    Text(
                        text = if (yScale.nonLinearSqrt) {
                            "自适应刻度 · 顶 ${compactMetric(yScale.ceiling)}"
                        } else {
                            "Y 轴顶 ${compactMetric(yScale.ceiling)}"
                        },
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                }
            }

            if (buckets.isEmpty()) {
                Text("暂无可定位到时间的记录", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
            } else {
                if (effectiveMode == 0) {
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        MetricTrendLegend("输入", Color(0xFF4C7CF3))
                        MetricTrendLegend("输出", Color(0xFF2AA978))
                    }
                }

                // Dynamic Y-axis scale + horizontal dashed reference grid + stacked/adaptive bars
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .width(40.dp)
                            .padding(top = 18.dp)
                            .height(chartHeightDp),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.End,
                    ) {
                        Text(
                            text = compactMetric(yScale.ceiling),
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp, fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                        Text(
                            text = compactMetric(yScale.midValue),
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp, fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                        Text(
                            text = "0",
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp, fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                        )
                    }

                    Box(modifier = Modifier.weight(1f)) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 18.dp)
                                .height(chartHeightDp),
                        ) {
                            val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
                            drawLine(gridColor, Offset(0f, 1f), Offset(size.width, 1f), strokeWidth = 1f, pathEffect = dash)
                            drawLine(gridColor, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = 1f, pathEffect = dash)
                            drawLine(gridColor.copy(alpha = 0.16f), Offset(0f, size.height - 1f), Offset(size.width, size.height - 1f), strokeWidth = 1.2f)
                        }

                        val fitWidth = buckets.size <= 10
                        val barRowModifier = if (fitWidth) {
                            Modifier.fillMaxWidth()
                        } else {
                            Modifier.fillMaxWidth().horizontalScroll(scrollState)
                        }
                        Row(
                            modifier = barRowModifier,
                            horizontalArrangement = Arrangement.spacedBy(if (fitWidth) 4.dp else 8.dp),
                        ) {
                            buckets.forEachIndexed { idx, bucket ->
                                val colModifier = if (fitWidth) Modifier.weight(1f) else Modifier.width(44.dp)
                                val value = plottedValues[idx]
                                val topValue = when {
                                    value > 0L -> compactMetric(value)
                                    bucket.activeWithoutSample -> "·"
                                    else -> ""
                                }
                                val description = if (effectiveMode != 2) {
                                    "${bucket.start} 至 ${bucket.endExclusive}，Token 汇总 ${bucket.tokens ?: "未报告"}，输入 ${bucket.input ?: "未报告"}，输出 ${bucket.output ?: "未报告"}"
                                } else {
                                    "${bucket.start} 至 ${bucket.endExclusive}，${bucket.runs} 次运行"
                                }
                                val showTickLabel = !fitWidth || buckets.size <= 6 || idx == 0 || idx == buckets.lastIndex || idx % 2 == 0
                                val barWidth = when {
                                    fitWidth && buckets.size >= 8 -> 14.dp
                                    else -> 20.dp
                                }
                                Column(
                                    modifier = colModifier
                                        .semantics { contentDescription = description }
                                        .then(
                                            if ((onSelect == null && onSelectWindow == null) || (bucket.runs == 0 && !bucket.activeWithoutSample)) {
                                                Modifier
                                            } else {
                                                Modifier.clickable {
                                                    if (onSelectWindow != null) {
                                                        val zone = java.time.ZoneId.systemDefault()
                                                        onSelectWindow(
                                                            bucket.start.atZone(zone).toInstant().toEpochMilli(),
                                                            bucket.endExclusive.atZone(zone).toInstant().toEpochMilli(),
                                                        )
                                                    } else {
                                                        onSelect?.invoke(bucket.start.toLocalDate(), bucket.endExclusive.minusNanos(1).toLocalDate())
                                                    }
                                                }
                                            },
                                        ),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Box(Modifier.height(14.dp), contentAlignment = Alignment.Center) {
                                        if (topValue.isNotEmpty()) {
                                            Text(
                                                text = topValue,
                                                style = MiuixTheme.textStyles.footnote2.copy(
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    fontFeatureSettings = "tnum",
                                                ),
                                                color = colors.onSurface,
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        }
                                    }
                                    Box(
                                        modifier = Modifier.height(chartHeightDp).fillMaxWidth(),
                                        contentAlignment = Alignment.BottomCenter,
                                    ) {
                                        when {
                                            value <= 0L && bucket.runs > 0 -> Box(
                                                Modifier
                                                    .width(barWidth)
                                                    .height(4.dp)
                                                    .background(colors.primary.copy(alpha = 0.25f), RoundedCornerShape(2.dp)),
                                            )
                                            value <= 0L -> Spacer(Modifier.width(barWidth))
                                            effectiveMode == 0 -> {
                                                val totalH = (chartHeightDp.value * yScale.fraction(value)).coerceAtLeast(8f)
                                                val inVal = bucket.input ?: 0L
                                                val outVal = bucket.output ?: 0L
                                                val knownParts = inVal + outVal
                                                val shape = RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp, bottomStart = 2.dp, bottomEnd = 2.dp)
                                                if (knownParts > 0L && inVal > 0L && outVal > 0L) {
                                                    val outRatio = (outVal.toFloat() / knownParts.toFloat()).coerceIn(0f, 1f)
                                                    val outH = (totalH * outRatio).coerceIn(3f, (totalH - 3f).coerceAtLeast(3f))
                                                    val inH = (totalH - outH).coerceAtLeast(3f)
                                                    Column(
                                                        modifier = Modifier.width(barWidth).clip(shape),
                                                        verticalArrangement = Arrangement.Bottom,
                                                    ) {
                                                        Box(Modifier.fillMaxWidth().height(outH.dp).background(Color(0xFF2AA978)))
                                                        Box(Modifier.fillMaxWidth().height(inH.dp).background(Color(0xFF4C7CF3)))
                                                    }
                                                } else {
                                                    val singleColor = if (outVal > 0L && inVal <= 0L) Color(0xFF2AA978) else Color(0xFF4C7CF3)
                                                    Box(Modifier.width(barWidth).height(totalH.dp).background(singleColor, shape))
                                                }
                                            }
                                            else -> {
                                                val barH = (chartHeightDp.value * yScale.fraction(value)).coerceAtLeast(8f).dp
                                                val barColor = if (effectiveMode == 1) Color(0xFF2AA978) else colors.primary
                                                val shape = RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp, bottomStart = 2.dp, bottomEnd = 2.dp)
                                                Box(Modifier.width(barWidth).height(barH).background(barColor, shape))
                                            }
                                        }
                                    }
                                    Box(Modifier.height(15.dp), contentAlignment = Alignment.Center) {
                                        if (showTickLabel) {
                                            Text(
                                                text = bucket.label,
                                                style = MiuixTheme.textStyles.footnote2.copy(
                                                    fontSize = 10.sp,
                                                    fontFeatureSettings = "tnum",
                                                ),
                                                color = colors.onSurfaceVariantSummary,
                                                textAlign = TextAlign.Center,
                                                maxLines = 1,
                                                softWrap = false,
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
    }
}

private fun dailyTimeline(days: List<AgentMetricDay>) = MetricTimeline("按天", days.map { day ->
    MetricTimelineBucket(
        day.date.atStartOfDay(),
        day.date.plusDays(1).atStartOfDay(),
        day.runs,
        if (day.runs == 0) 0L else day.inputTokens,
        if (day.runs == 0) 0L else day.outputTokens,
        if (day.runs == 0) 0L else listOfNotNull(day.inputTokens, day.outputTokens).takeIf { it.isNotEmpty() }?.sum(),
        day.incompleteUsage > 0,
    )
})

@Composable internal fun AgentMetricsTrendCard(components: MetricChartComponents, days: List<AgentMetricDay>) = AgentAdaptiveTrendCard(components, dailyTimeline(days), false)
@Composable internal fun AgentTokenUsageTrendCard(components: MetricChartComponents, days: List<AgentMetricDay>) = AgentAdaptiveTrendCard(components, dailyTimeline(days), true)

@Composable private fun MetricTrendLegend(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(7.dp).background(color, RoundedCornerShape(4.dp)))
        Text(label, style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
}



