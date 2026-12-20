package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.zhh_lgtm.nexo.metrics.AgentRequestUsage
import io.github.zhh_lgtm.nexo.metrics.MetricRequest
import io.github.mangi.nexo.ui.screens.metrics.metricDuration
import io.github.mangi.nexo.ui.screens.metrics.requestOutputSpeed
import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentTokenCostEstimator
import io.github.mangi.nexo.ui.components.PreferenceIcon
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AgentRequestRow(request: MetricRequest, onClick: () -> Unit) {
    val cost = AgentTokenCostEstimator.estimateRequest(request.usage, request.price)
    Card(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            PreferenceIcon(requestStatusIcon(request.status))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            request.name.ifBlank { request.modelId },
                            style = MiuixTheme.textStyles.body2.copy(fontSize = 15.sp, lineHeight = 21.sp),
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            buildString {
                                request.round?.let { append("第 ").append(it).append(" 轮") }
                                if (isNotEmpty()) append(" · ")
                                append("尝试 ").append(request.attempt)
                                request.httpCode?.let { append(" · HTTP ").append(it) }
                            },
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        metricCostLabel(cost, request.recordId),
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = MiuixTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    RequestFact(stringResource(R.string.metrics_request_input, metricNumber(request.usage.inputTokens)))
                    RequestFact(stringResource(R.string.metrics_request_output, metricNumber(request.usage.outputTokens)))
                    RequestFact(stringResource(R.string.metrics_request_first_text, metricDuration(request.firstTextMs)))
                    RequestFact(stringResource(R.string.metrics_request_total, metricDuration(request.totalMs)))
                    requestOutputSpeed(request.usage, request.firstTextMs, request.totalMs)?.let {
                        RequestFact(stringResource(R.string.metrics_request_speed, it))
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        metricStatusLabel(request.status),
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = requestStatusColor(request.status),
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "· ${request.providerId.ifBlank { stringResource(R.string.metrics_request_provider_unknown) }}",
                        modifier = Modifier.weight(1f),
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun RequestFact(text: String) {
    Text(
        text,
        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 17.sp),
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        maxLines = 1,
    )
}

@Composable
internal fun AgentRequestDetails(
    request: MetricRequest,
    localSample: io.github.mangi.nexo.agent.runtime.LocalModelMetricSample? = null,
) {
    val cost = AgentTokenCostEstimator.estimateRequest(request.usage, request.price)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            PreferenceIcon(requestStatusIcon(request.status))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(request.name.ifBlank { request.modelId }, style = MiuixTheme.textStyles.body1)
                Text(
                    buildString {
                        append(request.providerId.ifBlank { stringResource(R.string.metrics_request_provider_unknown) })
                        append(" · ").append(request.modelId)
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        RequestDetailLine(stringResource(R.string.metrics_request_round_attempt,
            request.round ?: 0, request.attempt))
        RequestDetailLine(stringResource(R.string.metrics_request_status_http,
            metricStatusLabel(request.status), request.httpCode?.toString() ?: "—"))
        RequestDetailLine(stringResource(R.string.metrics_request_timing_detail,
            metricDuration(request.responseMs), metricDuration(request.firstTextMs), metricDuration(request.totalMs)))
        RequestDetailLine(requestUsageSummary(request.usage))
        RequestDetailLine(stringResource(R.string.metrics_request_speed_line,
            requestOutputSpeed(request.usage, request.firstTextMs, request.totalMs) ?: "—"))
        if (request.usage.reported) {
            RequestDetailLine("上下文 ${metricNumber(request.usage.contextTokens?.toLong())} · 未缓存输入 ${metricNumber(request.usage.uncachedInputTokens)} · 计费输出 ${metricNumber(request.usage.billableOutputTokens)}")
        }
        localSample?.let { sample ->
            val local = sample.metrics
            val decodeStr = local.tokensPerSecond?.let { String.format(java.util.Locale.US, "%.1f tok/s", it) } ?: "—"
            val prefillStr = local.promptTokens?.takeIf { it > 0 }?.let { pt ->
                local.prefillMs?.takeIf { it > 0L }?.let { pm ->
                    String.format(java.util.Locale.US, "%.1f tok/s", pt * 1_000.0 / pm)
                }
            } ?: "—"
            val kvStr = if (local.kvCacheUsedTokens != null && (local.kvCacheCapacityTokens ?: local.contextWindow) != null) {
                "${local.kvCacheUsedTokens}/${local.kvCacheCapacityTokens ?: local.contextWindow}"
            } else "—"
            RequestDetailLine("本地硬件：${local.modelFormat} · ${local.backendDetail ?: local.backend.name}")
            RequestDetailLine("本地速度：Decode $decodeStr · Prefill $prefillStr · KV 缓存 $kvStr · 加载 ${metricDuration(local.loadMs)}")
        }
        RequestDetailLine(metricCostLabel(cost, request.recordId))
        RequestDetailLine(request.price?.let { price ->
            val source = when {
                price.revision.startsWith("models.dev:") -> "models.dev 公开参考价（不是中转站实扣）"
                price.revision.startsWith("official:") -> "官方报价（按用量估算）"
                else -> "已配置单价（按用量估算）"
            }
            "$source · 每百万 Token ${price.currency} · 输入 ${price.input} / 输出 ${price.output} / 缓存读取 ${price.cacheRead ?: "—"} / 缓存写入 ${price.cacheWrite ?: "—"}"
        } ?: "没有本次请求的单价快照，不能核算费用")
        if (request.failureCode.isNotBlank()) {
            RequestDetailLine(stringResource(R.string.metrics_request_failure, request.failureCode))
        }
        Text(
            stringResource(R.string.metrics_request_privacy),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun RequestDetailLine(text: String) {
    Text(text, style = MiuixTheme.textStyles.body2)
}

private fun requestStatusIcon(status: String) = when (status) {
    AgentMetricStatus.SUCCEEDED -> NexoIcons.CheckCircle
    AgentMetricStatus.FAILED -> NexoIcons.ErrorOutline
    AgentMetricStatus.CANCELLED -> NexoIcons.Cancel
    AgentMetricStatus.INTERRUPTED -> NexoIcons.Block
    else -> NexoIcons.HourglassTop
}

@Composable
private fun requestStatusColor(status: String): Color = when (status) {
    AgentMetricStatus.SUCCEEDED -> MiuixTheme.colorScheme.primary
    AgentMetricStatus.FAILED -> MiuixTheme.colorScheme.error
    else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
}

@Composable
internal fun requestUsageSummary(usage: AgentRequestUsage): String {
    if (!usage.reported) return stringResource(R.string.metrics_request_usage_not_reported)
    return stringResource(
        R.string.metrics_request_usage_detail,
        metricNumber(usage.inputTokens),
        metricNumber(usage.outputTokens),
        metricNumber(usage.reasoningTokens),
        metricNumber(usage.cacheReadTokens ?: usage.cachedTokens),
        metricNumber(usage.cacheWriteTokens),
    )
}
