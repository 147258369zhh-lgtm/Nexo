package io.github.mangi.nexo.ui.voice

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.rememberIsForegroundAnimationActive
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private val FluidPalette = listOf(
    Color(0xFF38BDF8), // 清透电光青
    Color(0xFF3B82F6), // 星海皇家蓝
    Color(0xFFA855F7), // 极光流光紫
    Color(0xFFEC4899), // 多巴胺珊瑚粉
    Color(0xFFF59E0B), // 暖阳星芒金
)

private val OrbGlowBaseColors = listOf(
    FluidPalette[0].copy(alpha = 0.34f),
    FluidPalette[2].copy(alpha = 0.20f),
    Color.Transparent,
)

private class VoiceFluidParticle(
    val seedAngle: Float,
    val seedBand: Float,
    val speedMul: Float,
    val radiusScale: Float,
    val sizeMul: Float,
    val colorIndex: Int,
    val phaseOffset: Float,
)

/**
 * 新建会话同款 3D 流体星尘粒子灵动场：
 * 摒弃传统死板的同心圆圈与绿底波纹，采用 84 颗 3D 莫比乌斯流体涡旋粒子，
 * 随说话音量产生三维流场湍流、景深透视呼吸与多巴胺星芒流光。
 */
@Composable
internal fun ComposerVoiceOrb(
    active: Boolean,
    level: () -> Float,
    modifier: Modifier = Modifier,
    emphasis: () -> Float = { 0f },
) {
    val phase = remember { mutableFloatStateOf(0f) }
    val smoothEnergy = remember { mutableFloatStateOf(0f) }
    val particles = remember {
        val count = 84
        val goldenAngle = (PI * (3.0 - sqrt(5.0))).toFloat()
        List(count) { i ->
            val frac = i.toFloat() / count
            VoiceFluidParticle(
                seedAngle = i * goldenAngle,
                seedBand = (i % 3) / 2f,
                speedMul = 0.72f + (i % 7) * 0.11f,
                radiusScale = 0.28f + 0.68f * sqrt(frac),
                sizeMul = 0.70f + (i % 5) * 0.18f,
                colorIndex = i % FluidPalette.size,
                phaseOffset = i * 0.37f,
            )
        }
    }

    val animate = active && rememberIsForegroundAnimationActive()
    LaunchedEffect(animate) {
        if (!animate) {
            smoothEnergy.floatValue = 0f
            return@LaunchedEffect
        }
        val start = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                phase.floatValue = ((now - start) / 1_000_000_000.0).toFloat()
                val rawLevel = sqrt(level().coerceIn(0f, 1f))
                val current = smoothEnergy.floatValue
                smoothEnergy.floatValue = current + (rawLevel - current) * if (rawLevel > current) 0.36f else 0.12f
            }
        }
    }

    val emphasisProvider = rememberUpdatedState(emphasis)
    val orbDrawMod = remember(active, particles, phase, smoothEnergy, emphasisProvider) {
        Modifier.drawWithCache {
            val minDim = size.minDimension
            val cx = size.width * 0.5f
            val cy = size.height * 0.5f
            val baseHaloR = (minDim * 0.506f).coerceAtLeast(1f)
            val haloBrush = Brush.radialGradient(OrbGlowBaseColors, center = Offset(cx, cy), radius = baseHaloR)
            val minDotPx = 0.9.dp.toPx()
            val maxDotPx = 4.2.dp.toPx()
            onDrawBehind {
                if (minDim <= 4f) return@onDrawBehind
                val t = phase.floatValue
                val energy = smoothEnergy.floatValue
                val bright = emphasisProvider.value().coerceIn(0f, 1f)
                val maxR = minDim * (0.44f + 0.08f * energy + 0.04f * bright)
                val haloScale = (maxR * 1.15f) / baseHaloR
                val haloAlpha = if (active) (0.53f + 0.47f * energy).coerceIn(0f, 1f) else 0.24f

                // 柔和星云流体中心氛围微晕（无硬边、无绿底）
                withTransform({ scale(haloScale, haloScale, pivot = Offset(cx, cy)) }) {
                    drawCircle(
                        brush = haloBrush,
                        radius = baseHaloR,
                        center = Offset(cx, cy),
                        alpha = haloAlpha,
                    )
                }

                val speed = if (active) (1.35f + energy * 2.1f + bright * 0.6f) else 0.45f
                val flowTime = t * speed

                for (p in particles) {
                    val theta = p.seedAngle + flowTime * p.speedMul
                    val curlWave = sin(theta * 2f + p.phaseOffset) * 0.28f +
                        cos(flowTime * 1.4f + p.seedAngle) * (0.16f + 0.34f * energy)
                    val rNorm = (p.radiusScale + curlWave * 0.26f).coerceIn(0.10f, 1.05f)
                    // 3D 莫比乌斯扭转流体轨迹
                    val tilt = p.seedBand * 1.1f + sin(flowTime * 0.7f + p.phaseOffset) * 0.45f
                    val cosTilt = cos(tilt)
                    val sinTheta = sin(theta)
                    val x3d = cos(theta) * rNorm
                    val y3d = sinTheta * rNorm * cosTilt + sin(theta * 3f + flowTime) * (0.12f + 0.22f * energy)
                    val z3d = sinTheta * rNorm * sin(tilt)

                    val perspective = 1.65f / (1.65f - z3d * 0.55f)
                    val px = cx + x3d * maxR * perspective
                    val py = cy + y3d * maxR * perspective

                    val depthAlpha = ((z3d + 1f) * 0.5f).coerceIn(0.15f, 1f)
                    val baseColor = FluidPalette[p.colorIndex]
                    val nextColor = FluidPalette[(p.colorIndex + 1) % FluidPalette.size]
                    val particleColor = lerp(baseColor, nextColor, 0.5f + 0.5f * sin(flowTime + p.phaseOffset))
                    val alpha = (if (active) (0.38f + 0.58f * depthAlpha) else (0.18f + 0.28f * depthAlpha)).coerceIn(0.08f, 0.98f)
                    val dotRadius = (minDim * 0.028f * p.sizeMul * perspective * (1f + 0.38f * energy)).coerceIn(minDotPx, maxDotPx)

                    // 流体拖尾微影
                    if (active && (energy > 0.08f || depthAlpha > 0.65f)) {
                        val tailAngle = theta - 0.18f * p.speedMul
                        val tx = cx + cos(tailAngle) * rNorm * maxR * perspective * 0.96f
                        val ty = cy + (sin(tailAngle) * rNorm * cosTilt) * maxR * perspective * 0.96f
                        drawCircle(
                            color = particleColor.copy(alpha = alpha * 0.28f),
                            radius = dotRadius * 1.15f,
                            center = Offset(tx, ty),
                        )
                    }

                    // 粒子本体
                    drawCircle(
                        color = particleColor.copy(alpha = alpha),
                        radius = dotRadius,
                        center = Offset(px, py),
                    )
                    // 前景高光星核
                    if (z3d > 0.22f && active) {
                        drawCircle(
                            color = Color.White.copy(alpha = alpha * 0.72f),
                            radius = dotRadius * 0.42f,
                            center = Offset(px, py),
                        )
                    }
                }
            }
        }
    }
    Spacer(modifier.then(orbDrawMod))
}

/**
 * 新建会话同款横向 3D 流体星尘粒子流光带：
 * 由 56 颗彩色流体微粒组成双股交织正弦流场，随语音电平产生柔和的流体起伏与星点闪烁。
 */
@Composable
internal fun NexoFluidSpectrumWave(
    active: Boolean,
    level: () -> Float,
    modifier: Modifier = Modifier,
    barCount: Int = 19,
    primaryColor: Color = FluidPalette[0],
    secondaryColor: Color = FluidPalette[2],
) {
    val frameTick = remember { mutableLongStateOf(0L) }
    val phaseSec = remember { mutableFloatStateOf(0f) }
    val smoothLevel = remember { mutableFloatStateOf(0f) }

    val animate = active && rememberIsForegroundAnimationActive()
    LaunchedEffect(animate) {
        if (!animate) {
            smoothLevel.floatValue = 0f
            return@LaunchedEffect
        }
        val start = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                frameTick.longValue = now
                phaseSec.floatValue = ((now - start) / 1_000_000_000.0).toFloat()
                val target = sqrt(level().coerceIn(0f, 1f))
                val cur = smoothLevel.floatValue
                smoothLevel.floatValue = cur + (target - cur) * if (target > cur) 0.42f else 0.14f
            }
        }
    }

    Canvas(modifier = modifier) {
        frameTick.longValue
        val w = size.width
        val h = size.height
        if (w <= 4f || h <= 2f) return@Canvas
        val cy = h * 0.5f
        val energy = smoothLevel.floatValue
        val t = phaseSec.floatValue * (if (active) (2.4f + energy * 2.2f) else 0.8f)
        val particleCount = 44

        for (i in 0 until particleCount) {
            val u = i.toFloat() / (particleCount - 1)
            val x = w * (0.03f + 0.94f * u)
            val envelope = sin(u * PI.toFloat())
            val strand = if (i % 2 == 0) 1f else -1f
            val wave1 = sin(u * 7.5f - t * 1.6f + (i % 3) * 0.4f)
            val wave2 = cos(u * 12f + t * 1.1f) * 0.45f
            val amp = h * (if (active) (0.16f + 0.34f * energy) else 0.10f) * envelope
            val y = cy + strand * (wave1 * 0.7f + wave2 * 0.3f) * amp
            val z = cos(u * 6.5f - t * 1.3f + strand * 0.8f)
            val depth = ((z + 1f) * 0.5f).coerceIn(0.2f, 1f)

            val c1 = FluidPalette[i % FluidPalette.size]
            val c2 = lerp(secondaryColor, primaryColor, u)
            val dotColor = lerp(c1, c2, 0.45f)
            val radius = (1.2.dp.toPx() + 1.4.dp.toPx() * depth * (0.75f + 0.45f * energy) * envelope)
            val alpha = (if (active) (0.35f + 0.60f * depth * envelope) else (0.18f + 0.25f * envelope)).coerceIn(0.10f, 0.96f)

            if (active && energy > 0.12f && depth > 0.6f) {
                drawCircle(
                    color = dotColor.copy(alpha = alpha * 0.24f),
                    radius = radius * 1.8f,
                    center = Offset(x, y),
                )
            }
            drawCircle(
                color = dotColor.copy(alpha = alpha),
                radius = radius,
                center = Offset(x, y),
            )
        }
    }
}
