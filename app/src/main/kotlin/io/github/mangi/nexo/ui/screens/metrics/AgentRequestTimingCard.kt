package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.metrics.AgentRequestTimingSummary
import io.github.zhh_lgtm.nexo.metrics.ModelRequestStatistics
import io.github.zhh_lgtm.nexo.metrics.RequestLatencyPercentiles
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AgentModelRequestStatisticsCard(stats: ModelRequestStatistics, providerName: String) {
    fun latency(percentiles: RequestLatencyPercentiles?): String = percentiles?.let {
        "${formatMilliseconds(it.p50Ms)} / ${formatMilliseconds(it.p95Ms)}"
    } ?: "—"
    val detailsStyle = MiuixTheme.textStyles.footnote1
    val detailsColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stats.name, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                Text(providerName, style = detailsStyle, color = detailsColor)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricValue("首字 P50 / P95", latency(stats.firstText), Modifier.weight(1f))
                MetricValue("总耗时 P50 / P95", latency(stats.total), Modifier.weight(1f))
            }
            Text("成功请求样本：首字 ${stats.firstText?.samples ?: "—"} · 耗时 ${stats.total?.samples ?: "—"}",
                style = detailsStyle, color = detailsColor)
            val retry = stats.retry
            val retryText = if (retry == null) "重试结果 —"
                else "重试成功 ${retry.succeeded}/${retry.completed}"
            Text("已记录失败 ${stats.failed}/${stats.completed} · $retryText", style = detailsStyle, color = detailsColor)
            if (stats.failureReasons.isNotEmpty()) {
                val shown = stats.failureReasons.take(3).joinToString(" · ") { "${it.reason ?: "原因未记录"} ×${it.count}" }
                val remaining = stats.failureReasons.size - 3
                Text(if (remaining > 0) "$shown · 另 $remaining 类" else shown, style = detailsStyle, color = detailsColor)
            }
        }
    }
}

@Composable
internal fun AgentRequestTimingCard(summaries: List<AgentRequestTimingSummary>) {
    val responseCount = summaries.sumOf { it.responseSamples }
    val firstTextCount = summaries.sumOf { it.firstTextSamples }
    val durationCount = summaries.sumOf { it.durationSamples }
    fun average(sum: Long, count: Long) = if(count > 0L) formatMilliseconds(sum / count) else "—"
    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("请求响应", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricValue("平均首字", average(summaries.sumOf { it.firstTextSumMs }, firstTextCount), Modifier.weight(1f))
                MetricValue("平均响应", average(summaries.sumOf { it.responseSumMs }, responseCount), Modifier.weight(1f))
                MetricValue("平均请求耗时", average(summaries.sumOf { it.durationSumMs }, durationCount), Modifier.weight(1f))
            }
            Text("有效样本：首字 $firstTextCount · 响应 $responseCount · 请求耗时 $durationCount",
                style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

@Composable
internal fun AgentRuntimePhaseCard(stats: List<io.github.zhh_lgtm.nexo.metrics.RuntimePhaseSummary>) {
    NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("分阶段耗时", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
            stats.forEach { sample ->
                val name = when (sample.phase.name) {
                    "APPROVAL_WAIT" -> "审批等待"
                    "TASK_QUEUE" -> "任务排队"
                    "AUTH_DISCOVERY" -> "授权发现"
                    "AUTH_BROWSER" -> "浏览器授权等待"
                    "AUTH_EXCHANGE" -> "授权换票"
                    "AUTH_RESOURCE" -> "授权验证与保存"
                    "VOICE_CAPTURE_AND_ASR" -> "录音与识别"
                    "VOICE_REFINEMENT" -> "识别文本整理"
                    "VOICE_AGENT" -> "语音助手处理"
                    "VOICE_FIRST_AUDIO" -> "首段音频"
                    "VOICE_PLAYBACK" -> "语音播报"
                    else -> sample.phase.name
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, Modifier.weight(1f), style = MiuixTheme.textStyles.body2)
                    Text("${sample.p50Ms?.let(::formatMilliseconds) ?: "—"} · ${sample.count} 次" +
                        if (sample.failures > 0) " · 失败 ${sample.failures}" else "",
                        style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        }
    }
}
