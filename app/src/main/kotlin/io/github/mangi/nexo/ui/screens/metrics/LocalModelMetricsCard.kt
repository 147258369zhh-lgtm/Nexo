package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.runtime.HardwareHistory
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeState
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale

/**
 * 本地大模型专属硬件与推理监测看板。
 * 严格仅在存在本地模型运行记录或本地引擎活动状态时显示；纯在线大模型会话与详情页完全隐藏。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalModelHardwareMetricsCard(
    history: HardwareHistory,
    liveRuntime: LocalModelRuntimeSnapshot? = null,
    title: String = "本地大模型硬件监测",
    showSampleList: Boolean = true,
) {
    val activeLive = liveRuntime?.takeIf {
        !it.recordId.isNullOrBlank() && it.state in setOf(
            LocalModelRuntimeState.STARTING,
            LocalModelRuntimeState.READY,
            LocalModelRuntimeState.GENERATING,
        )
    }
    if (history.count == 0L && activeLive == null) return

    val colors = MiuixTheme.colorScheme
    val latest = history.recent.firstOrNull()
    val avgDecode = history.decode ?: activeLive?.liveTokensPerSecond
    val avgPrefill = history.prefill
    val avgTtft = history.firstTokenMs ?: activeLive?.liveFirstTokenMs
    val avgLoad = history.loadMs
    val kvUsed = latest?.metrics?.kvCacheUsedTokens
    val kvCap = latest?.metrics?.kvCacheCapacityTokens ?: latest?.metrics?.contextWindow
    val cacheHits = history.cacheHitPercent

    Column(Modifier.fillMaxWidth()) {
        NexoSettingsSmallTitle(title)
        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NexoIconTile(
                        icon = Icons.Rounded.Memory,
                        tone = NexoIconTone.MODEL,
                        accentColor = Color(0xFF2AA978),
                        size = 32.dp,
                        glyphSize = 18.dp,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = when {
                                activeLive?.state == LocalModelRuntimeState.GENERATING ->
                                    activeLive.message.ifBlank { "本地推理生成中…" }
                                latest != null ->
                                    "${latest.metrics.modelFormat} · ${latest.metrics.backendDetail ?: latest.metrics.backend.name}"
                                else -> activeLive?.backend?.ifBlank { "本地推理引擎" } ?: "本地推理引擎"
                            },
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (activeLive != null) {
                                buildList {
                                    add(
                                        when (activeLive.state) {
                                            LocalModelRuntimeState.GENERATING -> "实时推理中"
                                            LocalModelRuntimeState.STARTING -> "引擎启动中"
                                            else -> "常驻就绪"
                                        },
                                    )
                                    if (activeLive.backend.isNotBlank()) add(activeLive.backend)
                                    if (history.recent.isNotEmpty()) add("累计 ${history.count} 次本地请求")
                                }.joinToString(" · ")
                            } else {
                                "端侧硬件采样 ${history.count} 次"
                            },
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    if (activeLive?.state == LocalModelRuntimeState.GENERATING) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xFF10B981).copy(alpha = 0.14f))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(Modifier.size(6.dp).background(Color(0xFF10B981), CircleShape))
                                Text("LIVE", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF10B981))
                            }
                        }
                    }
                }

                // 核心硬件指标网格
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocalKpiCell(
                            label = "生成速度 (Decode)",
                            value = avgDecode?.let { String.format(Locale.US, "%.1f tok/s", it) } ?: "—",
                            accent = Color(0xFF2AA978),
                            modifier = Modifier.weight(1f),
                        )
                        LocalKpiCell(
                            label = "首字延迟 (TTFT)",
                            value = avgTtft?.let(::formatMilliseconds) ?: "—",
                            accent = Color(0xFF4C7CF3),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocalKpiCell(
                            label = "预填充 (Prefill)",
                            value = avgPrefill?.let { String.format(Locale.US, "%.1f tok/s", it) } ?: "—",
                            accent = Color(0xFF9A6BE8),
                            modifier = Modifier.weight(1f),
                        )
                        LocalKpiCell(
                            label = "KV 缓存占用",
                            value = if (kvUsed != null && kvCap != null && kvCap > 0) {
                                val pct = (kvUsed * 100.0 / kvCap).toInt().coerceIn(0, 100)
                                "$kvUsed/$kvCap ($pct%)"
                            } else "—",
                            accent = Color(0xFFF0A23A),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (avgLoad != null || cacheHits != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            LocalKpiCell(
                                label = "冷加载耗时",
                                value = avgLoad?.let(::formatMilliseconds) ?: "—",
                                accent = Color(0xFF2AA6B8),
                                modifier = Modifier.weight(1f),
                            )
                            LocalKpiCell(
                                label = "Prefix Cache 命中",
                                value = if (cacheHits != null) String.format(Locale.US, "%.0f%%", cacheHits) else "未报告",
                                accent = Color(0xFFE05A67),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                if (showSampleList && history.recent.isNotEmpty()) {
                    Box(Modifier.fillMaxWidth().background(colors.dividerLine.copy(alpha = 0.2f)).padding(top = 0.5.dp))
                    Text("最近本地推理明细", style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium)
                    history.recent.forEach { sample ->
                        val m = sample.metrics
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.surfaceContainerHigh.copy(alpha = 0.65f))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "${m.modelFormat} · ${m.backendDetail ?: m.backend.name}",
                                style = MiuixTheme.textStyles.footnote2,
                                fontWeight = FontWeight.SemiBold,
                            )
                            m.tokensPerSecond?.let {
                                Text(String.format(Locale.US, "%.1f tok/s", it), style = MiuixTheme.textStyles.footnote2, color = Color(0xFF2AA978))
                            }
                            m.firstTokenMs?.let {
                                Text("首字 ${formatMilliseconds(it)}", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                            }
                            if (m.promptTokens != null || m.generatedTokens != null) {
                                Text(
                                    "输入 ${m.promptTokens ?: "—"} / 生成 ${m.generatedTokens ?: "—"}",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalKpiCell(label: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceContainerHigh.copy(alpha = 0.7f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary, maxLines = 1)
        Text(value, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Bold, color = accent, maxLines = 1)
    }
}
