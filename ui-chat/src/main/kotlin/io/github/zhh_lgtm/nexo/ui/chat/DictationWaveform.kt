package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFrameEffect
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

private const val WAVEFORM_STEPS = 80
private val WaveformBaseColors = arrayOf(
    Color(0xFF3BDFF1),
    Color(0xFF84EBFF),
    Color(0xFF8B9BFF),
    Color(0xFFDD8EF3),
)
private val WaveformLineColors = listOf(
    Color.Transparent,
    Color(0xFFBDEFFF).copy(alpha = .42f),
    Color.Transparent,
)
private val WaveformT = FloatArray(WAVEFORM_STEPS + 1) { it / WAVEFORM_STEPS.toFloat() }
private val WaveformEnvelope = FloatArray(WAVEFORM_STEPS + 1) { step ->
    val t = step / WAVEFORM_STEPS.toFloat()
    (exp(-((t - .5f) * (t - .5f) * 21f)) * sin(PI * t)).toFloat()
}

/** Transparent, audio-reactive overlapping ribbons; the phase is read only during drawing. */
@Composable
fun DictationWaveform(
    active: Boolean,
    level: () -> Float,
    samples: () -> FloatArray,
    modifier: Modifier = Modifier,
) {
    val phase = remember { mutableFloatStateOf(0f) }
    val levelProvider = rememberUpdatedState(level)
    val samplesProvider = rememberUpdatedState(samples)
    NexoFrameEffect(running = active) { deltaNanos ->
        phase.floatValue += deltaNanos / 1_000_000_000f
    }
    val drawMod = remember(active, phase, levelProvider, samplesProvider) {
        Modifier.drawWithCache {
            val mid = size.height * .48f
            val half = size.width * .47f
            val halfW = size.width * .5f
            val lineStart = Offset(size.width * .04f, mid)
            val lineEnd = Offset(size.width * .96f, mid)
            val lineStrokePx = 1.dp.toPx()
            val lineBrush = Brush.horizontalGradient(WaveformLineColors)
            val wideStroke = Stroke(9.dp.toPx())
            val midStroke = Stroke(3.dp.toPx())
            val thinStroke = Stroke(1.15.dp.toPx())
            val tintAlpha = if (active) .84f else .45f
            val layerTints = Array(WaveformBaseColors.size) { WaveformBaseColors[it].copy(alpha = tintAlpha) }
            val layerGlowWide = Array(WaveformBaseColors.size) { layerTints[it].copy(alpha = .045f) }
            val layerGlowMid = Array(WaveformBaseColors.size) { layerTints[it].copy(alpha = .18f) }
            val fillBrushes = Array(WaveformBaseColors.size) { idx ->
                val tint = layerTints[idx]
                Brush.verticalGradient(listOf(tint.copy(alpha = .015f), tint.copy(alpha = .075f), tint.copy(alpha = .015f)))
            }
            val xs = FloatArray(WAVEFORM_STEPS + 1) { step -> halfW + (WaveformT[step] * 2f - 1f) * half }
            val topYs = FloatArray(WAVEFORM_STEPS + 1)
            val upper = Path()
            val lower = Path()
            val fill = Path()
            onDrawBehind {
                val time = phase.floatValue
                val energy = if (active) levelProvider.value().coerceIn(0f, 1f) else 0f
                val audio = samplesProvider.value()
                val audioLast = audio.size - 1
                val height = size.height * (.15f + .22f * energy)
                drawLine(lineBrush, lineStart, lineEnd, lineStrokePx)
                repeat(8) { layer ->
                    upper.rewind()
                    lower.rewind()
                    fill.rewind()
                    val colorIdx = layer % WaveformBaseColors.size
                    val freq = PI * (5.4 + layer * .22)
                    val timePhase = time * (1.3 + layer * .055) - layer * .49
                    val layerAmp = height * (1f - layer * .035f)
                    val sampleAmp = height * .14f
                    for (step in 0..WAVEFORM_STEPS) {
                        val t = WaveformT[step]
                        val x = xs[step]
                        val sample = if (audioLast < 0) 0f else audio[(t * audioLast).toInt()].coerceIn(-1f, 1f)
                        val wave = sin(t * freq - timePhase).toFloat()
                        val y = WaveformEnvelope[step] * (wave * layerAmp + sample * sampleAmp)
                        val topY = mid - y
                        topYs[step] = topY
                        if (step == 0) {
                            upper.moveTo(x, topY)
                            lower.moveTo(x, mid + y)
                            fill.moveTo(x, topY)
                        } else {
                            upper.lineTo(x, topY)
                            lower.lineTo(x, mid + y)
                            fill.lineTo(x, topY)
                        }
                    }
                    for (step in WAVEFORM_STEPS downTo 0) {
                        fill.lineTo(xs[step], mid * 2f - topYs[step])
                    }
                    fill.close()
                    drawPath(fill, fillBrushes[colorIdx])
                    val wideColor = layerGlowWide[colorIdx]
                    val midColor = layerGlowMid[colorIdx]
                    val coreColor = layerTints[colorIdx]
                    drawPath(upper, wideColor, style = wideStroke)
                    drawPath(upper, midColor, style = midStroke)
                    drawPath(upper, coreColor, style = thinStroke)
                    drawPath(lower, wideColor, style = wideStroke)
                    drawPath(lower, midColor, style = midStroke)
                    drawPath(lower, coreColor, style = thinStroke)
                }
            }
        }
    }
    Spacer(modifier.then(drawMod))
}
