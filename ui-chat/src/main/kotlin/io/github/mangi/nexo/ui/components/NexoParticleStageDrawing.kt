package io.github.mangi.nexo.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class StagePalette(
    val isDark: Boolean,
    val coreInk: Color,
    val rimInk: Color,
    val mistInk: Color,
    val accentA: Color,
    val accentB: Color,
    val accentC: Color,
    val streamAccent: Color,
    val haloCenter: Color,
    val haloOuter: Color,
) {
    val haloBrush: Brush = Brush.radialGradient(listOf(haloCenter, haloOuter, Color.Transparent), Offset.Zero, 100f)
    val solarCoreBrush: Brush = Brush.radialGradient(
        listOf(
            streamAccent.copy(alpha = if (isDark) 0.52f else 0.36f),
            accentA.copy(alpha = if (isDark) 0.28f else 0.20f),
            accentB.copy(alpha = if (isDark) 0.10f else 0.06f),
            Color.Transparent,
        ),
        Offset.Zero,
        100f,
    )
    val horizonBrush: Brush = Brush.radialGradient(
        listOf(
            if (isDark) Color(0xFF04060A) else Color(0xFF121620),
            if (isDark) Color(0xFF080C14) else Color(0xFF1E2433),
            accentA.copy(alpha = 0.35f),
            Color.Transparent,
        ),
        Offset.Zero,
        100f,
    )
    val ribbonBrushes: Array<Brush> = Array(5) { ribbon ->
        val rf = ribbon / 4f
        val tint = if (rf < 0.5f) lerp(accentA, accentB, rf * 2f) else lerp(accentB, accentC, (rf - 0.5f) * 2f)
        Brush.linearGradient(
            listOf(
                tint.copy(alpha = if (isDark) 0.04f else 0.03f),
                tint.copy(alpha = if (isDark) 0.18f else 0.14f),
                streamAccent.copy(alpha = if (isDark) 0.14f else 0.11f),
                tint.copy(alpha = if (isDark) 0.04f else 0.03f),
            ),
            start = Offset(-100f, -45f),
            end = Offset(100f, 45f),
        )
    }
    val causticRayBrushes: Array<Brush> = Array(3) { idx ->
        val tint = when (idx) { 0 -> accentA; 1 -> accentB; else -> accentC }
        val rayAlpha = if (isDark) 0.28f else 0.22f
        Brush.linearGradient(
            listOf(tint.copy(alpha = rayAlpha), Color.Transparent),
            start = Offset.Zero,
            end = Offset(100f, 0f),
        )
    }
}

internal fun buildStagePalette(
    kind: NexoParticleStageKind,
    dark: Boolean,
    primary: Color,
): StagePalette {
    val coreInk = if (dark) Color(0xFFF4F6FA) else Color(0xFF171A21)
    val rimInk = if (dark) Color(0xFFFFFFFF) else Color(0xFF0E1015)
    val mistInk = if (dark) Color(0xFF94A0B4) else Color(0xFF5A6272)
    if (kind.isExtendedArtwork) {
        return buildExtendedStagePalette(kind, dark, coreInk, rimInk, mistInk)
    }

    return when (kind) {
        NexoParticleStageKind.NEXO_CREST -> {
            val stream = if (dark) lerp(Color(0xFFE8ECF4), primary, 0.42f) else lerp(Color(0xFF1E2430), primary, 0.48f)
            val halo = if (dark) {
                lerp(Color(0xFF2B303C), primary, 0.18f).copy(alpha = 0.22f)
            } else {
                lerp(Color(0xFFFFFFFF), primary, 0.08f).copy(alpha = 0.55f)
            }
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = stream,
                accentB = coreInk,
                accentC = mistInk,
                streamAccent = stream,
                haloCenter = halo,
                haloOuter = halo.copy(alpha = halo.alpha * 0.35f),
            )
        }
        NexoParticleStageKind.AURORA_MOBIUS -> {
            // 极光琉璃：翡翠灵绿 -> 冰川青 -> 暮光星紫
            val a = if (dark) Color(0xFF34D399) else Color(0xFF059669)
            val b = if (dark) Color(0xFF38BDF8) else Color(0xFF0284C7)
            val c = if (dark) Color(0xFFA78BFA) else Color(0xFF7C3AED)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFF67E8F9) else Color(0xFF0891B2),
                haloCenter = b.copy(alpha = if (dark) 0.18f else 0.14f),
                haloOuter = c.copy(alpha = if (dark) 0.07f else 0.05f),
            )
        }
        NexoParticleStageKind.CELESTIAL_ARMILLARY -> {
            // 流金星晷：香槟流金 -> 琥珀日冕 -> 铂金星芒
            val a = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
            val b = if (dark) Color(0xFFFB923C) else Color(0xFFEA580C)
            val c = if (dark) Color(0xFFFDE68A) else Color(0xFFB45309)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFFEF08A) else Color(0xFFD97706),
                haloCenter = a.copy(alpha = if (dark) 0.18f else 0.14f),
                haloOuter = b.copy(alpha = if (dark) 0.06f else 0.05f),
            )
        }
        NexoParticleStageKind.BIOLUM_HELIX -> {
            // 深海荧光双螺旋：电光青 -> 荧光薄荷 -> 深海蓝宝
            val a = if (dark) Color(0xFF22D3EE) else Color(0xFF0891B2)
            val b = if (dark) Color(0xFF2DD4BF) else Color(0xFF0D9488)
            val c = if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFA5F3FC) else Color(0xFF06B6D4),
                haloCenter = a.copy(alpha = if (dark) 0.17f else 0.13f),
                haloOuter = c.copy(alpha = if (dark) 0.06f else 0.05f),
            )
        }
        NexoParticleStageKind.LORENZ_BUTTERFLY -> {
            // 绯红星云吸引子：珊瑚绯红 -> 暮光紫晶 -> 琥珀流光
            val a = if (dark) Color(0xFFFB7185) else Color(0xFFE11D48)
            val b = if (dark) Color(0xFFC084FC) else Color(0xFF9333EA)
            val c = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFFDA4AF) else Color(0xFFF43F5E),
                haloCenter = a.copy(alpha = if (dark) 0.17f else 0.13f),
                haloOuter = b.copy(alpha = if (dark) 0.07f else 0.05f),
            )
        }
        NexoParticleStageKind.PRISM_TESSERACT -> {
            // 四维超立方棱镜：液态水银 -> 钻石冰青 -> 霓虹兰紫
            val a = if (dark) Color(0xFF67E8F9) else Color(0xFF0284C7)
            val b = if (dark) Color(0xFFE2E8F0) else Color(0xFF334155)
            val c = if (dark) Color(0xFFE879F9) else Color(0xFFA21CAF)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFBAE6FD) else Color(0xFF0284C7),
                haloCenter = a.copy(alpha = if (dark) 0.16f else 0.12f),
                haloOuter = c.copy(alpha = if (dark) 0.06f else 0.04f),
            )
        }
        NexoParticleStageKind.AURORA_SILK_RIBBON -> {
            // 极光流体丝绸：冰川极光青 -> 幻彩孔雀绿 -> 星云玫瑰紫
            val a = if (dark) Color(0xFF2DD4BF) else Color(0xFF0D9488)
            val b = if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB)
            val c = if (dark) Color(0xFFF472B6) else Color(0xFFDB2777)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFF99F6E4) else Color(0xFF0F766E),
                haloCenter = a.copy(alpha = if (dark) 0.19f else 0.14f),
                haloOuter = c.copy(alpha = if (dark) 0.07f else 0.05f),
            )
        }
        NexoParticleStageKind.QUANTUM_GRAVITY_RIPPLE -> {
            // 量子引力波纹：克莱因量子蓝 -> 电光天青 -> 钛白波峰
            val a = if (dark) Color(0xFF38BDF8) else Color(0xFF0284C7)
            val b = if (dark) Color(0xFF818CF8) else Color(0xFF4F46E5)
            val c = if (dark) Color(0xFF22D3EE) else Color(0xFF0891B2)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFBAE6FD) else Color(0xFF0369A1),
                haloCenter = a.copy(alpha = if (dark) 0.18f else 0.13f),
                haloOuter = b.copy(alpha = if (dark) 0.07f else 0.05f),
            )
        }
        NexoParticleStageKind.HOLO_CRYSTAL_PRISM -> {
            // 全息水晶棱镜：棱镜冰蓝 -> 虹彩紫晶 -> 琉璃暖金
            val a = if (dark) Color(0xFF7DD3FC) else Color(0xFF0284C7)
            val b = if (dark) Color(0xFFC084FC) else Color(0xFF7C3AED)
            val c = if (dark) Color(0xFFFDE047) else Color(0xFFD97706)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFE0F2FE) else Color(0xFF0369A1),
                haloCenter = b.copy(alpha = if (dark) 0.18f else 0.14f),
                haloOuter = a.copy(alpha = if (dark) 0.07f else 0.05f),
            )
        }
        NexoParticleStageKind.GARGANTUA_ACCRETION -> {
            // 引力透镜星环：日冕炽金 -> 多普勒赤红 -> 蓝移电光青
            val a = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
            val b = if (dark) Color(0xFFF97316) else Color(0xFFEA580C)
            val c = if (dark) Color(0xFF38BDF8) else Color(0xFF0284C7)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFFEF3C7) else Color(0xFFB45309),
                haloCenter = b.copy(alpha = if (dark) 0.19f else 0.14f),
                haloOuter = c.copy(alpha = if (dark) 0.07f else 0.05f),
            )
        }
        NexoParticleStageKind.CYBER_NEON_TOPOGRAPHY -> {
            // 赛博流光山形：翡翠矩阵绿 -> 赛博霓虹青 -> 深空靛蓝
            val a = if (dark) Color(0xFF34D399) else Color(0xFF059669)
            val b = if (dark) Color(0xFF22D3EE) else Color(0xFF0891B2)
            val c = if (dark) Color(0xFF818CF8) else Color(0xFF4F46E5)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFA7F3D0) else Color(0xFF047857),
                haloCenter = b.copy(alpha = if (dark) 0.17f else 0.13f),
                haloOuter = c.copy(alpha = if (dark) 0.06f else 0.05f),
            )
        }
        NexoParticleStageKind.SACRED_FIBONACCI_BLOOM -> {
            // 斐波那契流光曼陀罗：琥珀流金 -> 玫瑰珊瑚 -> 琉璃青莲
            val a = if (dark) Color(0xFFF59E0B) else Color(0xFFD97706)
            val b = if (dark) Color(0xFFFB7185) else Color(0xFFE11D48)
            val c = if (dark) Color(0xFF2DD4BF) else Color(0xFF0D9488)
            StagePalette(
                isDark = dark,
                coreInk = coreInk,
                rimInk = rimInk,
                mistInk = mistInk,
                accentA = a,
                accentB = b,
                accentC = c,
                streamAccent = if (dark) Color(0xFFFDE68A) else Color(0xFFB45309),
                haloCenter = a.copy(alpha = if (dark) 0.18f else 0.14f),
                haloOuter = b.copy(alpha = if (dark) 0.07f else 0.05f),
            )
        }
        else -> buildExtendedStagePalette(kind, dark, coreInk, rimInk, mistInk)
    }
}

private val OCTA_FACES: IntArray = intArrayOf(
    0, 2, 4,
    0, 4, 3,
    0, 3, 5,
    0, 5, 2,
    1, 4, 2,
    1, 3, 4,
    1, 5, 3,
    1, 2, 5,
)

internal fun DrawScope.drawStageBackdropStructure(
    kind: NexoParticleStageKind,
    sim: NexoParticleSimulation,
    model: NexoParticleFieldModel,
    palette: StagePalette,
    centerX: Float,
    centerY: Float,
    radius: Float,
    t: Float,
    dark: Boolean,
) {
    if (kind.isExtendedArtwork) {
        drawExtendedStageBackdrop(kind, sim, palette, centerX, centerY, radius, t, dark)
        return
    }
    when (kind) {
        NexoParticleStageKind.NEXO_CREST -> {
            val silhouettePath = sim.scaledEmblemPath(centerX, centerY, radius)
            drawPath(
                path = silhouettePath,
                color = palette.coreInk.copy(alpha = if (dark) 0.045f else 0.038f),
            )
            drawPath(
                path = silhouettePath,
                color = palette.rimInk.copy(alpha = if (dark) 0.11f else 0.09f),
                style = Stroke(width = 0.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
        NexoParticleStageKind.AURORA_MOBIUS -> {
            val path = sim.scratchPath
            val p = sim.proj
            path.rewind()
            val steps = 84
            for (s in 0..steps) {
                projectMobiusPoint((s.toFloat() / steps) * 2f * PI.toFloat(), v = 0f, t = t, out = p)
                val x = centerX + p[0] * radius
                val y = centerY + p[1] * radius
                if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            drawPath(path, palette.accentB.copy(alpha = if (dark) 0.14f else 0.11f), style = Stroke(width = 1.1.dp.toPx(), cap = StrokeCap.Round))
        }
        NexoParticleStageKind.CELESTIAL_ARMILLARY -> {
            val ringStroke = Stroke(width = 0.85.dp.toPx())
            val p = sim.proj
            for (ring in 0..2) {
                val path = sim.scratchPath
                path.rewind()
                val steps = 64
                for (s in 0..steps) {
                    projectArmillaryRingPoint(ring, (s.toFloat() / steps) * 2f * PI.toFloat(), t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                val ringTint = when (ring) { 0 -> palette.accentA; 1 -> palette.accentB; else -> palette.accentC }
                drawPath(path, ringTint.copy(alpha = if (dark) 0.16f else 0.13f), style = ringStroke)
            }
        }
        NexoParticleStageKind.BIOLUM_HELIX -> {
            // 双螺旋碱基横档突触连线（连接成对的螺旋节点）
            val rungStroke = 0.95.dp.toPx()
            val pairCount = min(model.helixPairCount, model.count / 2)
            for (p in 0 until pairCount) {
                val idxA = p * 2
                val idxB = p * 2 + 1
                val ax = sim.posX[idxA]
                val ay = sim.posY[idxA]
                val bx = sim.posX[idxB]
                val by = sim.posY[idxB]
                val zAvg = (sim.posZ[idxA] + sim.posZ[idxB]) * 0.5f
                val pulse = 0.5f + 0.5f * sin(t * 2.4f - p * 0.45f)
                val alpha = ((0.10f + 0.18f * pulse) * (0.75f + 0.25f * zAvg)).coerceIn(0.04f, 0.34f)
                drawLine(
                    color = lerp(palette.accentA, palette.accentB, pulse).copy(alpha = alpha),
                    start = Offset(ax, ay),
                    end = Offset(bx, by),
                    strokeWidth = rungStroke,
                    cap = StrokeCap.Round,
                )
            }
        }
        NexoParticleStageKind.LORENZ_BUTTERFLY -> {
            // 双翼混沌核引力奇点微光环
            val lobeOffset = radius * 0.44f
            val tilt = sin(t * 0.35f) * radius * 0.08f
            val leftCenter = Offset(centerX - lobeOffset, centerY - tilt)
            val rightCenter = Offset(centerX + lobeOffset, centerY + tilt)
            drawCircle(
                color = palette.accentA.copy(alpha = if (dark) 0.11f else 0.08f),
                radius = radius * 0.24f,
                center = leftCenter,
                style = Stroke(width = 0.9.dp.toPx()),
            )
            drawCircle(
                color = palette.accentB.copy(alpha = if (dark) 0.11f else 0.08f),
                radius = radius * 0.24f,
                center = rightCenter,
                style = Stroke(width = 0.9.dp.toPx()),
            )
        }
        NexoParticleStageKind.PRISM_TESSERACT -> {
            val vx = sim.tesseractScreenX
            val vy = sim.tesseractScreenY
            val vz = sim.tesseractDepth
            val p = sim.proj
            for (v in 0 until 16) {
                projectTesseractVertex(v, t, p)
                vx[v] = centerX + p[0] * radius
                vy[v] = centerY + p[1] * radius
                vz[v] = p[2]
            }
            val edgeW = 1.05.dp.toPx()
            for (e in 0 until TESSERACT_EDGES.size step 2) {
                val a = TESSERACT_EDGES[e]
                val b = TESSERACT_EDGES[e + 1]
                val depth = ((vz[a] + vz[b]) * 0.5f + 1f) * 0.5f
                val edgeColor = when { a < 8 && b < 8 -> palette.accentA; a >= 8 && b >= 8 -> palette.accentB; else -> palette.accentC }
                val alpha = ((if (dark) 0.14f else 0.11f) + 0.18f * depth).coerceIn(0.06f, 0.36f)
                drawLine(edgeColor.copy(alpha = alpha), Offset(vx[a], vy[a]), Offset(vx[b], vy[b]), edgeW * (0.75f + 0.45f * depth), StrokeCap.Round)
            }
        }
        NexoParticleStageKind.AURORA_SILK_RIBBON -> {
            val ribbonCount = 5
            val steps = 56
            val p = sim.proj
            val rScale = (radius / 100f).coerceAtLeast(1e-3f)
            val scaledRibbonStroke = Stroke(width = 1.05.dp.toPx() / rScale, cap = StrokeCap.Round, join = StrokeJoin.Round)
            for (ribbon in 0 until ribbonCount) {
                val rf = ribbon.toFloat() / (ribbonCount - 1)
                val ribbonTint = if (rf < 0.5f) lerp(palette.accentA, palette.accentB, rf * 2f) else lerp(palette.accentB, palette.accentC, (rf - 0.5f) * 2f)
                val fillPath = sim.scratchPath
                fillPath.rewind()
                for (s in 0..steps) {
                    projectSilkRibbonPoint(ribbon, (s.toFloat() / steps) * 2f - 1f, edge = 1f, t = t, out = p)
                    val x = p[0] * 100f
                    val y = p[1] * 100f
                    if (s == 0) fillPath.moveTo(x, y) else fillPath.lineTo(x, y)
                }
                for (s in steps downTo 0) {
                    projectSilkRibbonPoint(ribbon, (s.toFloat() / steps) * 2f - 1f, edge = -1f, t = t, out = p)
                    fillPath.lineTo(p[0] * 100f, p[1] * 100f)
                }
                fillPath.close()
                withTransform({
                    translate(left = centerX, top = centerY)
                    scale(scaleX = rScale, scaleY = rScale, pivot = Offset.Zero)
                }) {
                    drawPath(path = fillPath, brush = palette.ribbonBrushes[ribbon])
                    drawPath(fillPath, ribbonTint.copy(alpha = if (dark) 0.32f else 0.25f), style = scaledRibbonStroke)
                }
            }
        }
        NexoParticleStageKind.QUANTUM_GRAVITY_RIPPLE -> {
            val rings = 8
            val segs = 54
            val p = sim.proj
            for (rIdx in 1..rings) {
                val rNorm = rIdx.toFloat() / rings
                val path = sim.scratchPath
                path.rewind()
                for (s in 0..segs) {
                    projectGravityRipplePoint(rNorm, (s.toFloat() / segs) * 2f * PI.toFloat(), t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                val waveCrest = 0.5f + 0.5f * sin(rNorm * 9.5f - t * 3.1f)
                val ringTint = lerp(palette.accentB, palette.accentA, waveCrest)
                drawPath(path, ringTint.copy(alpha = (if (dark) 0.14f else 0.11f) + 0.22f * waveCrest), style = Stroke(width = (0.8f + 0.8f * waveCrest).dp.toPx()))
            }
            val spokes = 12
            val spokeSteps = 22
            val spokeStroke = Stroke(width = 0.75.dp.toPx(), cap = StrokeCap.Round)
            val spokeColor = palette.accentC.copy(alpha = if (dark) 0.14f else 0.10f)
            for (sp in 0 until spokes) {
                val theta = (sp.toFloat() / spokes) * 2f * PI.toFloat() + t * 0.12f
                val path = sim.scratchPath
                path.rewind()
                for (s in 1..spokeSteps) {
                    projectGravityRipplePoint(s.toFloat() / spokeSteps, theta, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 1) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, spokeColor, style = spokeStroke)
            }
        }
        NexoParticleStageKind.HOLO_CRYSTAL_PRISM -> {
            val rayWidthPx = 8.dp.toPx()
            val radToDeg = 180f / PI.toFloat()
            for (ray in 0 until 6) {
                val rayAngle = ray * (PI.toFloat() / 3f) + t * 0.28f
                val len = radius * (1.02f + 0.12f * sin(t * 1.8f + ray))
                val dx = cos(rayAngle) * len
                val dy = sin(rayAngle) * len * 0.85f
                val rayDist = hypot(dx, dy)
                if (rayDist > 1f) {
                    val rayScale = (rayDist / 100f).coerceAtLeast(1e-3f)
                    val angleDeg = atan2(dy, dx) * radToDeg
                    withTransform({
                        translate(left = centerX, top = centerY)
                        rotate(degrees = angleDeg, pivot = Offset.Zero)
                        scale(scaleX = rayScale, scaleY = rayScale, pivot = Offset.Zero)
                    }) {
                        drawLine(
                            brush = palette.causticRayBrushes[ray % 3],
                            start = Offset.Zero,
                            end = Offset(100f, 0f),
                            strokeWidth = rayWidthPx / rayScale,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
            val vx = sim.tesseractScreenX
            val vy = sim.tesseractScreenY
            val vz = sim.tesseractDepth
            val p = sim.proj
            for (v in 0 until 6) {
                projectOctaCrystalVertex(v, t, p)
                vx[v] = centerX + p[0] * radius
                vy[v] = centerY + p[1] * radius
                vz[v] = p[2]
            }
            val faceStroke = Stroke(width = 1.15.dp.toPx(), join = StrokeJoin.Round)
            for (f in 0 until OCTA_FACES.size step 3) {
                val a = OCTA_FACES[f]
                val b = OCTA_FACES[f + 1]
                val c = OCTA_FACES[f + 2]
                val zAvg = (vz[a] + vz[b] + vz[c]) / 3f
                val path = sim.scratchPath
                path.rewind()
                path.moveTo(vx[a], vy[a])
                path.lineTo(vx[b], vy[b])
                path.lineTo(vx[c], vy[c])
                path.close()
                val faceTint = when ((f / 3) % 3) { 0 -> palette.accentA; 1 -> palette.accentB; else -> palette.accentC }
                val faceAlpha = ((if (dark) 0.08f else 0.06f) + (zAvg + 1f) * 0.055f).coerceIn(0.03f, 0.22f)
                drawPath(path, faceTint.copy(alpha = faceAlpha))
                drawPath(path, lerp(faceTint, palette.rimInk, 0.35f).copy(alpha = (faceAlpha * 2.2f).coerceAtMost(0.48f)), style = faceStroke)
            }
        }
        NexoParticleStageKind.GARGANTUA_ACCRETION -> {
            val steps = 72
            val p = sim.proj
            val lensStroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
            val lensColor = palette.accentA.copy(alpha = if (dark) 0.22f else 0.18f)
            for (mode in 1..2) {
                val lensPath = sim.scratchPath
                lensPath.rewind()
                for (s in 0..steps) {
                    projectGargantuaPoint(mode = mode, u = (s.toFloat() / steps) * 2f * PI.toFloat(), radial = 0.66f, t = t, out = p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) lensPath.moveTo(x, y) else lensPath.lineTo(x, y)
                }
                lensPath.close()
                drawPath(lensPath, lensColor, style = lensStroke)
            }
            for (band in 0..3) {
                val rBand = 0.72f + band * 0.11f
                val diskPath = sim.scratchPath
                diskPath.rewind()
                for (s in 0..steps) {
                    projectGargantuaPoint(mode = 0, u = (s.toFloat() / steps) * 2f * PI.toFloat(), radial = rBand, t = t, out = p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (s == 0) diskPath.moveTo(x, y) else diskPath.lineTo(x, y)
                }
                diskPath.close()
                val bandColor = when (band) { 0 -> palette.streamAccent; 1 -> palette.accentA; 2 -> palette.accentB; else -> palette.accentC }
                drawPath(diskPath, bandColor.copy(alpha = (if (dark) 0.28f else 0.22f) - band * 0.04f), style = Stroke(width = (2.2f - band * 0.35f).dp.toPx(), cap = StrokeCap.Round))
            }
            val horizonR = radius * 0.34f
            val horizonScale = (horizonR * 1.32f / 100f).coerceAtLeast(1e-3f)
            withTransform({
                translate(left = centerX, top = centerY)
                scale(scaleX = horizonScale, scaleY = horizonScale, pivot = Offset.Zero)
            }) {
                drawCircle(brush = palette.horizonBrush, radius = 100f, center = Offset.Zero)
            }
            drawCircle(palette.streamAccent.copy(alpha = if (dark) 0.55f else 0.45f), horizonR, Offset(centerX, centerY), style = Stroke(width = 1.25.dp.toPx()))
        }
        NexoParticleStageKind.CYBER_NEON_TOPOGRAPHY -> {
            val rows = 11
            val cols = 44
            val p = sim.proj
            for (rIdx in 0 until rows) {
                val v = (rIdx.toFloat() / (rows - 1)) * 2f - 1f
                val path = sim.scratchPath
                path.rewind()
                for (cIdx in 0..cols) {
                    projectTopographyWavePoint((cIdx.toFloat() / cols) * 2f - 1f, v, t, p)
                    val x = centerX + p[0] * radius
                    val y = centerY + p[1] * radius
                    if (cIdx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                val rowMix = rIdx.toFloat() / (rows - 1)
                val lineTint = if (rowMix < 0.5f) lerp(palette.accentC, palette.accentB, rowMix * 2f) else lerp(palette.accentB, palette.accentA, (rowMix - 0.5f) * 2f)
                val alpha = (if (dark) 0.14f else 0.11f) + 0.22f * (1f - abs(v) * 0.5f)
                drawPath(path, lineTint.copy(alpha = alpha), style = Stroke(width = (0.9f + 0.7f * rowMix).dp.toPx(), cap = StrokeCap.Round))
            }
        }
        NexoParticleStageKind.SACRED_FIBONACCI_BLOOM -> {
            val layers = 3
            val petalsPerLayer = 8
            val steps = 64
            val petalStroke = Stroke(width = 1.15.dp.toPx(), join = StrokeJoin.Round)
            for (layer in 0 until layers) {
                val path = sim.scratchPath
                path.rewind()
                val layerScale = 0.52f + layer * 0.24f
                val rot = t * (0.28f - layer * 0.11f) + layer * 0.4f
                val dir = if (layer % 2 == 0) 1f else -1f
                for (s in 0..steps) {
                    val theta = (s.toFloat() / steps) * 2f * PI.toFloat()
                    val bloom = 0.76f + 0.24f * cos(petalsPerLayer * theta + t * 1.4f * dir)
                    val rNow = radius * layerScale * bloom
                    val x = centerX + cos(theta + rot) * rNow
                    val y = centerY + sin(theta + rot) * rNow
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                val layerTint = when (layer) { 0 -> palette.accentA; 1 -> palette.accentB; else -> palette.accentC }
                drawPath(path, layerTint.copy(alpha = if (dark) 0.08f else 0.06f))
                drawPath(path, layerTint.copy(alpha = if (dark) 0.30f else 0.24f), style = petalStroke)
            }
        }
        else -> Unit
    }
}

internal fun DrawScope.drawStageEnergyStreams(
    kind: NexoParticleStageKind,
    sim: NexoParticleSimulation,
    model: NexoParticleFieldModel,
    palette: StagePalette,
    centerX: Float,
    centerY: Float,
    radius: Float,
    t: Float,
    dark: Boolean,
) {
    val streamCount = model.streamCount
    val p = sim.proj
    val pB = sim.projB
    for (i in 0 until streamCount) {
        val progress = ((model.streamOffset[i] + t * model.streamSpeed[i]) % 1f + 1f) % 1f
        val fade = sin(progress * PI.toFloat()).coerceIn(0f, 1f)
        val alpha = fade * (if (dark) 0.82f else 0.74f)
        if (alpha <= 0.02f) continue

        val pt: Offset = when (kind) {
            NexoParticleStageKind.NEXO_CREST -> {
                val s = sampleSChannel(progress, model.streamLane[i])
                Offset(centerX + s.x * radius, centerY + s.y * radius)
            }
            NexoParticleStageKind.AURORA_MOBIUS -> {
                projectMobiusPoint(progress * 4f * PI.toFloat(), model.streamLane[i] * 0.24f, t, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            NexoParticleStageKind.CELESTIAL_ARMILLARY -> {
                projectArmillaryRingPoint(i % 3, progress * 2f * PI.toFloat(), t, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            NexoParticleStageKind.BIOLUM_HELIX -> {
                projectHelixPoint(i % 2, progress * 2f - 1f, model.streamLane[i] * 0.04f, t, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            NexoParticleStageKind.LORENZ_BUTTERFLY -> {
                val idx = ((progress * (model.lorenzTrailCount - 1)).toInt()).coerceIn(0, (model.lorenzTrailCount - 1).coerceAtLeast(0))
                project3DPoint(model.lorenzX[idx], model.lorenzY[idx], model.lorenzZ[idx], t * 0.38f, 0.32f + sin(t * 0.25f) * 0.14f, 0f, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            NexoParticleStageKind.PRISM_TESSERACT -> {
                val edgeIndex = (i % (TESSERACT_EDGES.size / 2)) * 2
                projectTesseractVertex(TESSERACT_EDGES[edgeIndex], t, p)
                projectTesseractVertex(TESSERACT_EDGES[edgeIndex + 1], t, pB)
                Offset(centerX + (p[0] + (pB[0] - p[0]) * progress) * radius, centerY + (p[1] + (pB[1] - p[1]) * progress) * radius)
            }
            NexoParticleStageKind.AURORA_SILK_RIBBON -> {
                projectSilkRibbonPoint(i % 5, progress * 2f - 1f, model.streamLane[i] * 0.6f, t, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            NexoParticleStageKind.QUANTUM_GRAVITY_RIPPLE -> {
                val theta = (i.toFloat() / streamCount) * 2f * PI.toFloat() + t * 0.35f
                projectGravityRipplePoint(progress.coerceIn(0.08f, 1f), theta, t, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            NexoParticleStageKind.HOLO_CRYSTAL_PRISM -> {
                val edgeIdx = (i % (OCTA_EDGES.size / 2)) * 2
                projectOctaCrystalVertex(OCTA_EDGES[edgeIdx], t, p)
                projectOctaCrystalVertex(OCTA_EDGES[edgeIdx + 1], t, pB)
                Offset(centerX + (p[0] + (pB[0] - p[0]) * progress) * radius, centerY + (p[1] + (pB[1] - p[1]) * progress) * radius)
            }
            NexoParticleStageKind.GARGANTUA_ACCRETION -> {
                val mode = if (i % 5 == 0) 1 else if (i % 5 == 1) 2 else 0
                projectGargantuaPoint(mode, progress * 2f * PI.toFloat(), 0.68f + (i % 4) * 0.10f, t, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            NexoParticleStageKind.CYBER_NEON_TOPOGRAPHY -> {
                projectTopographyWavePoint(progress * 2f - 1f, ((i % 9).toFloat() / 8f) * 2f - 1f, t, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            NexoParticleStageKind.SACRED_FIBONACCI_BLOOM -> {
                projectFibonacciBloomPoint(progress, i % 8, t, p)
                Offset(centerX + p[0] * radius, centerY + p[1] * radius)
            }
            else -> sampleExtendedStageStreamPoint(kind, i, progress, model.streamLane[i], t, centerX, centerY, radius, p, pB)
        }

        val r = model.streamSizeDp[i].dp.toPx() * (0.75f + 0.42f * fade)
        val tint = if (i % 2 == 0) palette.streamAccent else palette.accentA
        drawCircle(tint.copy(alpha = alpha * 0.26f), r * 2.45f, pt)
        drawCircle(tint.copy(alpha = alpha), r, pt)
    }
}

private fun sampleSChannel(t: Float, lane: Float): Offset {
    val u = t.coerceIn(0f, 1f)
    val base = when {
        u < 0.36f -> {
            val s = u / 0.36f
            val ease = s * s * (3f - 2f * s)
            Offset(
                x = -0.72f + (0.20f - (-0.72f)) * s,
                y = -0.94f + (-0.11f - (-0.94f)) * ease,
            )
        }
        u < 0.64f -> {
            val s = (u - 0.36f) / 0.28f
            val ease = s * s * (3f - 2f * s)
            Offset(
                x = 0.20f + (-0.20f - 0.20f) * ease,
                y = -0.11f + (0.11f - (-0.11f)) * s,
            )
        }
        else -> {
            val s = (u - 0.64f) / 0.36f
            val ease = s * s * (3f - 2f * s)
            Offset(
                x = -0.20f + (0.72f - (-0.20f)) * s,
                y = 0.11f + (0.94f - 0.11f) * ease,
            )
        }
    }
    val offsetSpread = lane * 0.042f
    return Offset(base.x + offsetSpread, base.y - offsetSpread * 0.6f)
}
