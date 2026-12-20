package io.github.mangi.nexo.ui.metrics

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import io.github.zhh_lgtm.nexo.metrics.ModelRequestStatistics
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.nexoTokenCardSurface
import io.github.zhh_lgtm.nexo.ui.foundation.nexoTokenWellSurface
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNumberColumn
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import java.text.NumberFormat
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class UnifiedKpiSummary(
    val totalRuns: Int,
    val succeededRuns: Int,
    val failedRuns: Int,
    val activeRuns: Int,
    val totalTokens: Long,
    val cacheHitPercent: Float?,
    val avgDurationMs: Long?,
    val totalToolCalls: Int,
    val failedTools: Int,
) {
    val successRatePercent: Float?
        get() {
            val finished = succeededRuns + failedRuns
            return if (finished > 0) succeededRuns * 100f / finished else null
        }
}

data class FailureAttributionItem(
    val reason: String,
    val count: Int,
    val sharePercent: Float,
)

data class ModelEfficiencyRow(
    val modelName: String,
    val requests: Int,
    val failed: Int,
    val totalTokens: Long?,
    val avgFirstTextMs: Long?,
    val avgTotalMs: Long?,
)

fun buildUnifiedKpiSummary(
    runs: List<MetricRun>,
    metrics: List<AgentRunMetrics>,
): UnifiedKpiSummary {
    val active = runs.count { it.status == AgentMetricStatus.RUNNING }
    val succeeded = runs.count { it.status == AgentMetricStatus.SUCCEEDED }
    val failed = runs.count { it.status == AgentMetricStatus.FAILED }
    val tokens = metrics.sumOf { it.reportedTotalTokens() ?: 0L }
    val inputSum = metrics.sumOf {
        val cache = it.cacheReadTokens ?: it.cachedTokens ?: 0L
        val direct = it.uncachedInputTokens ?: it.inputTokens ?: 0L
        if (it.uncachedInputTokens != null && it.cacheReadTokens != null) direct + cache else direct
    }
    val cacheReadSum = metrics.sumOf { it.cacheReadTokens ?: it.cachedTokens ?: 0L }
    val cacheHitPercent = if (inputSum > 0L) (cacheReadSum * 100f / inputSum).coerceIn(0f, 100f) else null
    val finishedDurations = runs.mapNotNull { it.durationMs.takeIf { d -> d > 0L } }
    val avgDurationMs = if (finishedDurations.isNotEmpty()) finishedDurations.sum() / finishedDurations.size else null
    return UnifiedKpiSummary(
        totalRuns = runs.size,
        succeededRuns = succeeded,
        failedRuns = failed,
        activeRuns = active,
        totalTokens = tokens,
        cacheHitPercent = cacheHitPercent,
        avgDurationMs = avgDurationMs,
        totalToolCalls = metrics.sumOf { it.toolCalls },
        failedTools = metrics.sumOf { it.failedTools },
    )
}

fun aggregateFailureAttributions(stats: List<ModelRequestStatistics>): List<FailureAttributionItem> {
    val counts = linkedMapOf<String, Int>()
    for (entry in stats) {
        for (item in entry.failureReasons) {
            if (item.count <= 0) continue
            val label = item.reason?.takeIf { it.isNotBlank() } ?: "未知异常/中断"
            counts[label] = (counts[label] ?: 0) + item.count
        }
    }
    val total = counts.values.sum()
    if (total == 0) return emptyList()
    return counts.entries
        .sortedByDescending { it.value }
        .take(6)
        .map { (reason, count) ->
            FailureAttributionItem(
                reason = reason,
                count = count,
                sharePercent = count * 100f / total,
            )
        }
}

fun aggregateModelEfficiency(
    models: List<MetricModel>,
    requestStats: List<ModelRequestStatistics>,
): List<ModelEfficiencyRow> {
    val statsByModel = requestStats.associateBy { "${it.key.providerId}:${it.key.modelId}" }
    return models
        .groupBy { "${it.providerId}:${it.modelId}" }
        .entries
        .map { (key, entries) ->
            val name = entries.firstOrNull()?.name?.ifBlank { entries.first().modelId } ?: key.substringAfter(':')
            val totalTokens = entries.mapNotNull { it.metrics.reportedTotalTokens() }.takeIf { it.isNotEmpty() }?.sum()
            val stats = statsByModel[key]
            ModelEfficiencyRow(
                modelName = name,
                requests = stats?.completed ?: entries.sumOf { it.metrics.requestAttempts },
                failed = stats?.failed ?: 0,
                totalTokens = totalTokens,
                avgFirstTextMs = stats?.firstText?.p50Ms,
                avgTotalMs = stats?.total?.p50Ms,
            )
        }
        .sortedByDescending { it.requests }
}

private fun formatCompactNumber(value: Long): String = when {
    value >= 1_000_000L -> "%.1fM".format(value / 1_000_000.0)
    value >= 1_000L -> "%.1fK".format(value / 1_000.0)
    else -> NumberFormat.getIntegerInstance().format(value)
}

private fun formatDurationCompact(ms: Long?): String = when {
    ms == null -> "—"
    ms < 1_000L -> "${ms}ms"
    else -> "%.2fs".format(ms / 1_000.0)
}

@Composable
fun UnifiedKpiSummaryCard(
    summary: UnifiedKpiSummary,
    modifier: Modifier = Modifier,
    costLabel: String? = null,
) {
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current
    Card(
        modifier = modifier
            .fillMaxWidth()
            .nexoTokenCardSurface(cornerRadius = themeTokens.radius.card),
        cornerRadius = themeTokens.radius.card,
        colors = CardDefaults.defaultColors(Color.Transparent, colors.onSurface),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                KpiCell(
                    label = "运行与成功率",
                    value = "${summary.totalRuns} 次",
                    detail = summary.successRatePercent?.let { "%.0f%% 成功 · %d 失败".format(it, summary.failedRuns) }
                        ?: "运行中 ${summary.activeRuns} 次",
                    accent = Color(0xFF18B57E),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                KpiCell(
                    label = "Token 与缓存",
                    value = formatCompactNumber(summary.totalTokens),
                    detail = summary.cacheHitPercent?.let { "缓存命中 %.1f%%".format(it) } ?: "暂无缓存数据",
                    accent = Color(0xFF2D7FF9),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                KpiCell(
                    label = if (costLabel.isNullOrBlank()) "工具执行" else "预估费用",
                    value = costLabel?.takeIf { it.isNotBlank() } ?: "${summary.totalToolCalls} 次",
                    detail = if (costLabel.isNullOrBlank()) "失败 ${summary.failedTools} 次" else "工具调用 ${summary.totalToolCalls} 次",
                    accent = Color(0xFFF58A1F),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                KpiCell(
                    label = "平均耗时",
                    value = formatDurationCompact(summary.avgDurationMs),
                    detail = "已统计完成运行",
                    accent = Color(0xFF7B61FF),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun KpiCell(
    label: String,
    value: String,
    detail: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current
    val cellRadius = themeTokens.radius.innerFor(themeTokens.radius.card, 10.dp)
    Column(
        modifier = modifier
            .nexoTokenWellSurface(cornerRadius = cellRadius)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
            NexoSingleLineText(
                label,
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
            )
        }
        NexoSingleLineText(value, style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.Bold, color = colors.onSurface)
        NexoSingleLineText(detail, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
    }
}

@Composable
fun FailureAttributionCard(
    items: List<FailureAttributionItem>,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current
    val maxCount = items.maxOf { it.count }.coerceAtLeast(1)
    Card(
        modifier = modifier
            .fillMaxWidth()
            .nexoTokenCardSurface(cornerRadius = themeTokens.radius.card),
        cornerRadius = themeTokens.radius.card,
        colors = CardDefaults.defaultColors(Color.Transparent, colors.onSurface),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("异常归因分布", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
            items.forEach { item ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        NexoSingleLineText(
                            item.reason,
                            style = MiuixTheme.textStyles.footnote1,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        NexoNumberColumn(
                            "${item.count} 次 · %.0f%%".format(item.sharePercent),
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.error,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(themeTokens.border.hairlineColor),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth((item.count.toFloat() / maxCount).coerceIn(0.08f, 1f))
                                .height(5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(colors.error.copy(alpha = 0.78f)),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ModelEfficiencyComparisonCard(
    rows: List<ModelEfficiencyRow>,
    modifier: Modifier = Modifier,
) {
    if (rows.isEmpty()) return
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current
    val rowRadius = themeTokens.radius.innerFor(themeTokens.radius.card, 10.dp)
    Card(
        modifier = modifier
            .fillMaxWidth()
            .nexoTokenCardSurface(cornerRadius = themeTokens.radius.card),
        cornerRadius = themeTokens.radius.card,
        colors = CardDefaults.defaultColors(Color.Transparent, colors.onSurface),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("模型效率对比", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
            rows.take(8).forEach { row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .nexoTokenWellSurface(cornerRadius = rowRadius)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        NexoSingleLineText(
                            row.modelName,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.Medium,
                        )
                        NexoSingleLineText(
                            "${row.requests} 请求 · 失败 ${row.failed} · Token ${row.totalTokens?.let(::formatCompactNumber) ?: "—"}",
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        NexoNumberColumn(
                            "首字 ${formatDurationCompact(row.avgFirstTextMs)}",
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.primary,
                        )
                        NexoNumberColumn(
                            "总计 ${formatDurationCompact(row.avgTotalMs)}",
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}
