package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class MonotoneCubicSegment(
    val p0: Offset,
    val c1: Offset,
    val c2: Offset,
    val p1: Offset,
)

/**
 * Fritsch-Carlson 单调三次 Hermite 样条：保证经过全部关键节点、一阶导数连续顺滑，
 * 且严格单调不出现过冲（不会下穿 0 轴或冲出峰值区间）。
 */
internal fun computeMonotoneCubicSegments(
    points: List<Offset>,
    minY: Float = Float.NEGATIVE_INFINITY,
    maxY: Float = Float.POSITIVE_INFINITY,
): List<MonotoneCubicSegment> {
    val n = points.size
    if (n < 2) return emptyList()
    val dx = FloatArray(n - 1) { i -> (points[i + 1].x - points[i].x).coerceAtLeast(1e-4f) }
    val slope = FloatArray(n - 1) { i -> (points[i + 1].y - points[i].y) / dx[i] }
    val tangent = FloatArray(n)
    tangent[0] = slope[0]
    tangent[n - 1] = slope[n - 2]
    for (i in 1 until n - 1) {
        val dPrev = slope[i - 1]
        val dNext = slope[i]
        if (dPrev * dNext <= 0f) {
            tangent[i] = 0f
        } else {
            val w1 = 2f * dx[i] + dx[i - 1]
            val w2 = dx[i] + 2f * dx[i - 1]
            tangent[i] = (w1 + w2) / (w1 / dPrev + w2 / dNext)
        }
    }
    for (i in 0 until n - 1) {
        val d = slope[i]
        if (abs(d) < 1e-6f) {
            tangent[i] = 0f
            tangent[i + 1] = 0f
        } else {
            val alpha = tangent[i] / d
            val beta = tangent[i + 1] / d
            val normSq = alpha * alpha + beta * beta
            if (normSq > 9f) {
                val tau = 3f / sqrt(normSq)
                tangent[i] = tau * alpha * d
                tangent[i + 1] = tau * beta * d
            }
        }
    }
    return List(n - 1) { i ->
        val p0 = points[i]
        val p1 = points[i + 1]
        val step = dx[i] / 3f
        val c1y = (p0.y + tangent[i] * step).coerceIn(minY, maxY)
        val c2y = (p1.y - tangent[i + 1] * step).coerceIn(minY, maxY)
        MonotoneCubicSegment(
            p0 = p0,
            c1 = Offset(p0.x + step, c1y),
            c2 = Offset(p1.x - step, c2y),
            p1 = p1,
        )
    }
}

private val MODEL_NODE_PALETTE = listOf(
    Color(0xFF2AA978),
    Color(0xFF4C7CF3),
    Color(0xFFF0A23A),
    Color(0xFF9C6ADE),
    Color(0xFFE05D79),
    Color(0xFF20A4B8),
)

private fun modelBadgeColor(modelKey: String): Color {
    val hash = modelKey.hashCode()
    val idx = ((hash % MODEL_NODE_PALETTE.size) + MODEL_NODE_PALETTE.size) % MODEL_NODE_PALETTE.size
    return MODEL_NODE_PALETTE[idx]
}

private fun formatSpeedDurationShort(durationMs: Long): String = when {
    durationMs <= 0L -> ""
    durationMs < 1_000L -> "${durationMs}ms"
    durationMs < 60_000L -> String.format(Locale.US, "%.1fs", durationMs / 1000.0)
    else -> {
        val totalSec = durationMs / 1000L
        "${totalSec / 60L}m${totalSec % 60L}s"
    }
}

internal fun niceSpeedAxisCeiling(rawMax: Double): Double {
    if (!rawMax.isFinite() || rawMax <= 0.0) return 10.0
    if (rawMax <= 5.0) return ceil(rawMax).coerceAtLeast(2.0)
    if (rawMax <= 10.0) return 10.0
    return niceAxisCeiling(ceil(rawMax).toLong()).toDouble()
}

private fun formatSpeedAxisTick(value: Double): String =
    if (value >= 10.0 || abs(value - value.roundToInt()) < 0.05) {
        String.format(Locale.US, "%.0f", value)
    } else {
        String.format(Locale.US, "%.1f", value)
    }

@Composable
internal fun AgentTokenSpeedLineChartCard(
    timeline: MetricTimeline,
    focusLabel: String? = null,
    onClearFocus: (() -> Unit)? = null,
    onSelectWindow: ((Long, Long) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val displayTimeline = remember(timeline) { padShortDisplayTimeline(compactActiveTimeline(timeline)) }
    val buckets = displayTimeline.buckets
    val activePoints = remember(buckets) {
        buckets.mapIndexedNotNull { idx, bucket ->
            bucket.tokensPerSec?.takeIf { it.isFinite() && it > 0.0 }?.let { idx to it }
        }
    }
    val avgSpeed = remember(activePoints) {
        activePoints.takeIf { it.isNotEmpty() }?.map { it.second }?.average()
    }
    val peakSpeed = remember(buckets, activePoints) {
        val bucketPeaks = buckets.mapNotNull { it.peakTokensPerSec?.takeIf { v -> v.isFinite() && v > 0.0 } }
        val pointPeaks = activePoints.map { it.second }
        (bucketPeaks + pointPeaks).maxOrNull()
    }
    val peakPointIdx = remember(activePoints) { activePoints.maxByOrNull { it.second }?.first }
    val yCeiling = remember(activePoints) {
        niceSpeedAxisCeiling(activePoints.maxOfOrNull { it.second } ?: 0.0)
    }
    var selectedIdx by remember(buckets) { mutableIntStateOf(-1) }
    val selectedBucket = buckets.getOrNull(selectedIdx)
    val selectedSpeed = selectedBucket?.tokensPerSec?.takeIf { it.isFinite() && it > 0.0 }
    val distinctModelCount = remember(buckets) {
        buckets.flatMap { it.models }.map { "${it.providerId}:${it.modelId}" }.distinct().size
    }

    val lineColor = Color(0xFF2AA978)
    val peakColor = Color(0xFFF0A23A)
    val meanColor = Color(0xFF4C7CF3)

    NexoSettingsCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Token 速度趋势",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = buildString {
                            append(displayTimeline.granularity)
                            append(" · ")
                            append(dynamicAxisSpanLabel(buckets))
                            if (!focusLabel.isNullOrBlank()) append(" · 聚焦 $focusLabel")
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (avgSpeed != null && peakSpeed != null) {
                    Box(
                        modifier = Modifier
                            .background(lineColor.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = String.format(Locale.US, "均 %.1f · 峰 %.1f tok/s", avgSpeed, peakSpeed),
                            style = MiuixTheme.textStyles.footnote2.copy(
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            color = lineColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                } else if (onClearFocus != null && !focusLabel.isNullOrBlank()) {
                    NexoCompactAction(text = "恢复全览", onClick = onClearFocus)
                }
            }

            if (activePoints.isEmpty()) {
                Text(
                    text = "暂无可用的输出速率样本（完成含输出 Token 的回复后自动绘制 tok/s 折线）",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                )
                return@Column
            }

            if (selectedBucket != null && selectedSpeed != null) {
                val zone = remember { ZoneId.systemDefault() }
                val bucketModels = selectedBucket.models
                val durationLabel = formatSpeedDurationShort(selectedBucket.durationMs)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp))
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "%s · %.1f tok/s%s",
                                    selectedBucket.label,
                                    selectedSpeed,
                                    selectedBucket.peakTokensPerSec?.takeIf { it > selectedSpeed + 0.2 }
                                        ?.let { String.format(Locale.US, "（峰值 %.1f）", it) }
                                        .orEmpty(),
                                ),
                                style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append("${selectedBucket.runs} 次运行 · 输出 ${compactMetric(selectedBucket.output ?: 0L)} Token")
                                    if (durationLabel.isNotEmpty()) append(" · 耗时 $durationLabel")
                                },
                                style = MiuixTheme.textStyles.footnote2.copy(fontFeatureSettings = "tnum"),
                                color = colors.onSurfaceVariantSummary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (onSelectWindow != null) {
                            NexoCompactAction(
                                text = "查看明细",
                                onClick = {
                                    val startMs = selectedBucket.start.atZone(zone).toInstant().toEpochMilli()
                                    val endMs = selectedBucket.endExclusive.atZone(zone).toInstant().toEpochMilli()
                                    onSelectWindow(startMs, endMs)
                                },
                            )
                        }
                    }
                    if (bucketModels.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            bucketModels.take(4).forEach { modelSpeed ->
                                val modelTint = modelBadgeColor("${modelSpeed.providerId}:${modelSpeed.modelId}")
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(colors.surfaceContainer.copy(alpha = 0.72f), RoundedCornerShape(8.dp))
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(Modifier.size(7.dp).background(modelTint, CircleShape))
                                    Text(
                                        text = modelSpeed.displayName,
                                        style = MiuixTheme.textStyles.footnote2,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "%.1f tok/s · %s",
                                            modelSpeed.tokensPerSec,
                                            compactMetric(modelSpeed.outputTokens),
                                        ),
                                        style = MiuixTheme.textStyles.footnote2.copy(
                                            fontSize = 10.5.sp,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        color = modelTint,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                            if (bucketModels.size > 4) {
                                Text(
                                    text = "另有 ${bucketModels.size - 4} 个模型参与该时段输出",
                                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp),
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
            }

            val chartHeight = 148.dp
            val gridColor = colors.onSurface.copy(alpha = 0.08f)
            val surfaceBg = colors.surfaceContainer
            val labelStep = max(1, (buckets.size + 4) / 5)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier
                        .width(34.dp)
                        .height(chartHeight),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End,
                ) {
                    Text(
                        text = formatSpeedAxisTick(yCeiling),
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp, fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                    Text(
                        text = formatSpeedAxisTick(yCeiling * 0.5),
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
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(chartHeight)
                            .semantics {
                                contentDescription = String.format(
                                    Locale.US,
                                    "Token 速度折线图，均值 %.1f tok/s，峰值 %.1f tok/s",
                                    avgSpeed ?: 0.0,
                                    peakSpeed ?: 0.0,
                                )
                            }
                            .pointerInput(buckets, activePoints) {
                                fun findNearestActiveBucket(x: Float): Int {
                                    if (buckets.isEmpty() || activePoints.isEmpty()) return -1
                                    val padX = 10.dp.toPx()
                                    val usableW = (size.width - padX * 2f).coerceAtLeast(1f)
                                    val slotCount = buckets.size
                                    var bestIdx = -1
                                    var bestDist = Float.MAX_VALUE
                                    for ((idx, _) in activePoints) {
                                        val px = if (slotCount <= 1) {
                                            size.width * 0.5f
                                        } else {
                                            padX + usableW * (idx.toFloat() / (slotCount - 1).toFloat())
                                        }
                                        val dist = abs(x - px)
                                        if (dist < bestDist) {
                                            bestDist = dist
                                            bestIdx = idx
                                        }
                                    }
                                    return bestIdx
                                }
                                detectTapGestures { offset ->
                                    val bestIdx = findNearestActiveBucket(offset.x)
                                    if (bestIdx >= 0) {
                                        selectedIdx = if (bestIdx == selectedIdx) -1 else bestIdx
                                    }
                                }
                            }
                            .pointerInput(buckets, activePoints) {
                                fun findNearestActiveBucket(x: Float): Int {
                                    if (buckets.isEmpty() || activePoints.isEmpty()) return -1
                                    val padX = 10.dp.toPx()
                                    val usableW = (size.width - padX * 2f).coerceAtLeast(1f)
                                    val slotCount = buckets.size
                                    var bestIdx = -1
                                    var bestDist = Float.MAX_VALUE
                                    for ((idx, _) in activePoints) {
                                        val px = if (slotCount <= 1) {
                                            size.width * 0.5f
                                        } else {
                                            padX + usableW * (idx.toFloat() / (slotCount - 1).toFloat())
                                        }
                                        val dist = abs(x - px)
                                        if (dist < bestDist) {
                                            bestDist = dist
                                            bestIdx = idx
                                        }
                                    }
                                    return bestIdx
                                }
                                detectHorizontalDragGestures(
                                    onDragStart = { startOffset ->
                                        val nearest = findNearestActiveBucket(startOffset.x)
                                        if (nearest >= 0) selectedIdx = nearest
                                    },
                                    onHorizontalDrag = { change, _ ->
                                        val nearest = findNearestActiveBucket(change.position.x)
                                        if (nearest >= 0) selectedIdx = nearest
                                    },
                                )
                            },
                    ) {
                        val padTop = 10.dp.toPx()
                        val padBottom = 8.dp.toPx()
                        val padX = 10.dp.toPx()
                        val usableH = (size.height - padTop - padBottom).coerceAtLeast(1f)
                        val usableW = (size.width - padX * 2f).coerceAtLeast(1f)
                        val bottomY = padTop + usableH

                        fun xFor(index: Int): Float = if (buckets.size <= 1) {
                            size.width * 0.5f
                        } else {
                            padX + usableW * (index.toFloat() / (buckets.size - 1).toFloat())
                        }

                        fun yFor(speed: Double): Float {
                            val ratio = (speed / yCeiling).coerceIn(0.0, 1.0).toFloat()
                            return bottomY - ratio * usableH
                        }

                        // Horizontal reference grid lines (top, mid, bottom)
                        for (g in 0..2) {
                            val gy = padTop + usableH * (g / 2f)
                            drawLine(
                                color = gridColor,
                                start = Offset(0f, gy),
                                end = Offset(size.width, gy),
                                strokeWidth = 1.dp.toPx(),
                            )
                        }

                        // Dashed average speed line
                        if (avgSpeed != null && avgSpeed > 0.0) {
                            val avgY = yFor(avgSpeed)
                            drawLine(
                                color = meanColor.copy(alpha = 0.52f),
                                start = Offset(padX * 0.5f, avgY),
                                end = Offset(size.width - padX * 0.5f, avgY),
                                strokeWidth = 1.1.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f),
                            )
                        }

                        val coords = activePoints.map { (idx, spd) -> Triple(idx, Offset(xFor(idx), yFor(spd)), spd) }
                        val strokeW = 2.4.dp.toPx()

                        if (coords.size >= 2) {
                            // 全量关键节点采用 Fritsch-Carlson 单调三次样条贯通平滑绘制，消除生硬直连与梯级折角。
                            val splinePoints = coords.map { it.second }
                            val segments = computeMonotoneCubicSegments(
                                points = splinePoints,
                                minY = padTop,
                                maxY = bottomY,
                            )
                            val linePath = Path().apply {
                                moveTo(splinePoints.first().x, splinePoints.first().y)
                                for (seg in segments) {
                                    cubicTo(seg.c1.x, seg.c1.y, seg.c2.x, seg.c2.y, seg.p1.x, seg.p1.y)
                                }
                            }
                            val fillPath = Path().apply {
                                moveTo(splinePoints.first().x, bottomY)
                                lineTo(splinePoints.first().x, splinePoints.first().y)
                                for (seg in segments) {
                                    cubicTo(seg.c1.x, seg.c1.y, seg.c2.x, seg.c2.y, seg.p1.x, seg.p1.y)
                                }
                                lineTo(splinePoints.last().x, bottomY)
                                close()
                            }
                            drawPath(
                                path = fillPath,
                                brush = Brush.verticalGradient(
                                    colors = listOf(
                                        lineColor.copy(alpha = 0.24f),
                                        meanColor.copy(alpha = 0.06f),
                                        Color.Transparent,
                                    ),
                                    startY = padTop,
                                    endY = bottomY,
                                ),
                            )
                            drawPath(
                                path = linePath,
                                color = lineColor.copy(alpha = 0.14f),
                                style = Stroke(width = strokeW * 2.4f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                            drawPath(
                                path = linePath,
                                color = lineColor,
                                style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }

                        // Vertical guide for selected bucket
                        if (selectedIdx >= 0) {
                            coords.firstOrNull { it.first == selectedIdx }?.let { (_, pt, _) ->
                                drawLine(
                                    color = colors.primary.copy(alpha = 0.36f),
                                    start = Offset(pt.x, padTop),
                                    end = Offset(pt.x, bottomY),
                                    strokeWidth = 1.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f), 0f),
                                )
                            }
                        }

                        // Data point nodes（多模型时按该节点主模型自动配色区分）
                        for ((idx, pt, _) in coords) {
                            val isSelected = idx == selectedIdx
                            val isPeak = idx == peakPointIdx && coords.size > 1
                            val primaryModel = buckets.getOrNull(idx)?.models?.firstOrNull()
                            val nodeTint = when {
                                isSelected -> colors.primary
                                isPeak -> peakColor
                                distinctModelCount > 1 && primaryModel != null ->
                                    modelBadgeColor("${primaryModel.providerId}:${primaryModel.modelId}")
                                else -> lineColor
                            }
                            if (isSelected || isPeak || coords.size == 1) {
                                drawCircle(
                                    color = nodeTint.copy(alpha = 0.22f),
                                    radius = if (isSelected) 9.5.dp.toPx() else 7.dp.toPx(),
                                    center = pt,
                                )
                            }
                            drawCircle(
                                color = nodeTint,
                                radius = if (isSelected) 4.6.dp.toPx() else 3.5.dp.toPx(),
                                center = pt,
                            )
                            drawCircle(
                                color = surfaceBg,
                                radius = if (isSelected) 2.0.dp.toPx() else 1.4.dp.toPx(),
                                center = pt,
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        buckets.forEachIndexed { idx, bucket ->
                            val show = idx == 0 || idx == buckets.lastIndex || idx % labelStep == 0
                            if (show) {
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpeedLegendChip("速度 (tok/s)", lineColor)
                SpeedLegendChip("均值参考", meanColor)
                if (activePoints.size > 1) SpeedLegendChip("峰值", peakColor)
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (distinctModelCount > 1) "汇总 $distinctModelCount 模型 · 点/滑节点看模型" else "点/滑节点查看模型",
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp),
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SpeedLegendChip(label: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
        )
    }
}
