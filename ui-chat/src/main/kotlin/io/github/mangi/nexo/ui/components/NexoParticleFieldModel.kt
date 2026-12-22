package io.github.mangi.nexo.ui.components

import android.graphics.Path as AndroidPath
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Region
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class NexoParticleFieldModel(
    val kind: NexoParticleStageKind,
    val count: Int,
    val normX: FloatArray,
    val normY: FloatArray,
    val normZ: FloatArray,
    val paramU: FloatArray,
    val paramV: FloatArray,
    val colorWeight: FloatArray,
    val sizeDp: FloatArray,
    val phase: FloatArray,
    val tier: ByteArray,
    val isWordmark: BooleanArray,
    val helixPairCount: Int,
    val lorenzTrailCount: Int,
    val lorenzX: FloatArray,
    val lorenzY: FloatArray,
    val lorenzZ: FloatArray,
    val streamCount: Int,
    val streamOffset: FloatArray,
    val streamSpeed: FloatArray,
    val streamLane: FloatArray,
    val streamSizeDp: FloatArray,
    val dustCount: Int,
    val dustBaseAngle: FloatArray,
    val dustAngularSpeed: FloatArray,
    val dustOrbitScale: FloatArray,
    val dustSizeDp: FloatArray,
    val dustPhase: FloatArray,
)

internal val TESSERACT_EDGES: IntArray = run {
    val list = ArrayList<Int>(64)
    for (i in 0 until 16) {
        for (bit in 0 until 4) {
            val neighbor = i xor (1 shl bit)
            if (i < neighbor) {
                list += i
                list += neighbor
            }
        }
    }
    list.toIntArray()
}

internal val OCTA_EDGES: IntArray = intArrayOf(
    0, 2, 0, 3, 0, 4, 0, 5,
    1, 2, 1, 3, 1, 4, 1, 5,
    2, 4, 4, 3, 3, 5, 5, 2,
)

/**
 * 构建与 Nexo 桌面图标完全一致的双晶翼路径（支持任意中心与缩放半径）。
 */
internal fun buildBothWingsAndroidPath(out: AndroidPath, cx: Float, cy: Float, r: Float) {
    appendWingPath(out, cx, cy, r, sign = 1f)
    appendWingPath(out, cx, cy, r, sign = -1f)
}

private fun appendWingPath(out: AndroidPath, cx: Float, cy: Float, r: Float, sign: Float) {
    fun px(u: Float) = cx + u * r * sign
    fun py(v: Float) = cy + v * r * sign

    out.moveTo(px(-0.96f), py(-0.92f))
    out.lineTo(px(0.11f), py(-0.14f))
    out.quadTo(px(0.22f), py(-0.06f), px(0.09f), py(0.01f))
    out.lineTo(px(-0.27f), py(0.17f))
    out.quadTo(px(-0.38f), py(0.23f), px(-0.26f), py(0.33f))
    out.lineTo(px(0.46f), py(0.96f))
    out.lineTo(px(-0.38f), py(0.96f))
    out.cubicTo(
        px(-0.72f),
        py(0.96f),
        px(-0.96f),
        py(0.72f),
        px(-0.96f),
        py(0.38f),
    )
    out.close()
}

internal fun createNexoParticleFieldModel(kind: NexoParticleStageKind): NexoParticleFieldModel {
    val normXs = ArrayList<Float>(560)
    val normYs = ArrayList<Float>(560)
    val normZs = ArrayList<Float>(560)
    val paramUs = ArrayList<Float>(560)
    val paramVs = ArrayList<Float>(560)
    val colorWeights = ArrayList<Float>(560)
    val sizes = ArrayList<Float>(560)
    val phases = ArrayList<Float>(560)
    val tiers = ArrayList<Byte>(560)
    val wordmarks = ArrayList<Boolean>(560)

    var seed = 0x4E45584FL xor (kind.index.toLong() * 0x9E3779B97F4A7C15UL.toLong())
    fun nextRand(): Float {
        seed = (seed * 6364136223846793005L + 1442695040888963407L)
        return ((seed ushr 40).toInt() and 0xFFFFFF) / 16777216f
    }

    fun addParticle(
        nx: Float,
        ny: Float,
        nz: Float = 0f,
        u: Float = 0f,
        v: Float = 0f,
        colorW: Float = 0.5f,
        size: Float,
        phase: Float,
        tier: Byte,
        isWordmark: Boolean = false,
    ) {
        normXs += nx
        normYs += ny
        normZs += nz
        paramUs += u
        paramVs += v
        colorWeights += colorW.coerceIn(0f, 1f)
        sizes += size
        phases += phase
        tiers += tier
        wordmarks += isWordmark
    }

    var helixPairCount = 0
    val lorenzXList = ArrayList<Float>()
    val lorenzYList = ArrayList<Float>()
    val lorenzZList = ArrayList<Float>()

    when (kind) {
        NexoParticleStageKind.NEXO_CREST -> {
            val scale = 500f
            val path = AndroidPath()
            buildBothWingsAndroidPath(path, 0f, 0f, scale)

            val measure = PathMeasure(path, false)
            val pos = FloatArray(2)
            var contourIndex = 0
            do {
                val length = measure.length
                val samples = 78
                for (i in 0 until samples) {
                    val d = (i + 0.5f) / samples * length
                    if (measure.getPosTan(d, pos, null)) {
                        addParticle(
                            nx = pos[0] / scale,
                            ny = pos[1] / scale,
                            colorW = i.toFloat() / samples,
                            size = 1.55f + nextRand() * 0.75f,
                            phase = nextRand() * 2f * PI.toFloat() + contourIndex * 1.1f,
                            tier = TIER_RIM,
                        )
                    }
                }
                contourIndex++
            } while (measure.nextContour())

            val bounds = RectF()
            path.computeBounds(bounds, true)
            val clipRegion = Region(
                bounds.left.toInt() - 2,
                bounds.top.toInt() - 2,
                bounds.right.toInt() + 2,
                bounds.bottom.toInt() + 2,
            )
            val wingRegion = Region()
            wingRegion.setPath(path, clipRegion)

            val goldenAngle = (PI * (3.0 - sqrt(5.0))).toFloat()
            val candidates = 420
            for (i in 1..candidates) {
                val rNorm = sqrt(i.toFloat() / candidates) * 1.18f
                val theta = i * goldenAngle
                val ux = cos(theta) * rNorm + (nextRand() - 0.5f) * 0.035f
                val uy = sin(theta) * rNorm + (nextRand() - 0.5f) * 0.035f
                if (wingRegion.contains((ux * scale).toInt(), (uy * scale).toInt())) {
                    addParticle(
                        nx = ux,
                        ny = uy,
                        colorW = rNorm.coerceIn(0f, 1f),
                        size = 1.10f + nextRand() * 0.95f,
                        phase = nextRand() * 2f * PI.toFloat(),
                        tier = TIER_INTERIOR,
                    )
                }
            }
        }

        NexoParticleStageKind.AURORA_MOBIUS -> {
            // 莫比乌斯双边流环轮廓 + 内部丝绒流带粒子
            val rimSamples = 148
            for (i in 0 until rimSamples) {
                val u = (i.toFloat() / rimSamples) * 4f * PI.toFloat()
                val v = if (i % 2 == 0) 0.28f else -0.28f
                addParticle(
                    nx = cos(u),
                    ny = sin(u),
                    u = u,
                    v = v,
                    colorW = ((sin(u * 0.5f) + 1f) * 0.5f),
                    size = 1.55f + nextRand() * 0.85f,
                    phase = nextRand() * 2f * PI.toFloat(),
                    tier = TIER_RIM,
                )
            }
            val bodySamples = 250
            for (i in 0 until bodySamples) {
                val u = (i.toFloat() / bodySamples) * 4f * PI.toFloat() + (nextRand() - 0.5f) * 0.08f
                val v = (nextRand() * 2f - 1f) * 0.26f
                addParticle(
                    nx = cos(u),
                    ny = sin(u),
                    u = u,
                    v = v,
                    colorW = ((cos(u * 0.5f) + 1f) * 0.5f),
                    size = 1.05f + nextRand() * 0.95f,
                    phase = nextRand() * 2f * PI.toFloat(),
                    tier = TIER_INTERIOR,
                )
            }
        }

        NexoParticleStageKind.CELESTIAL_ARMILLARY -> {
            // 中心 3D 斐波那契晶球 + 外层 3 道倾角陀螺星环
            val goldenAngle = (PI * (3.0 - sqrt(5.0))).toFloat()
            val corePoints = 190
            for (i in 0 until corePoints) {
                val y = 1f - (i.toFloat() / (corePoints - 1)) * 2f
                val radiusAtY = sqrt((1f - y * y).coerceAtLeast(0f))
                val theta = i * goldenAngle
                val sphereScale = 0.50f
                val x = cos(theta) * radiusAtY * sphereScale
                val z = sin(theta) * radiusAtY * sphereScale
                addParticle(
                    nx = x,
                    ny = y * sphereScale,
                    nz = z,
                    u = theta,
                    v = -1f, // < 0 代表中心晶球
                    colorW = (y + 1f) * 0.5f,
                    size = 1.15f + nextRand() * 0.85f,
                    phase = nextRand() * 2f * PI.toFloat(),
                    tier = if (i % 5 == 0) TIER_RIM else TIER_INTERIOR,
                )
            }
            for (ring in 0..2) {
                val ringPoints = 72
                for (k in 0 until ringPoints) {
                    val u = (k.toFloat() / ringPoints) * 2f * PI.toFloat()
                    val jitter = (nextRand() - 0.5f) * 0.5f
                    addParticle(
                        nx = cos(u),
                        ny = sin(u),
                        nz = jitter,
                        u = u,
                        v = ring.toFloat(),
                        colorW = ring / 2f,
                        size = 1.45f + nextRand() * 0.78f,
                        phase = nextRand() * 2f * PI.toFloat(),
                        tier = TIER_RIM,
                    )
                }
            }
        }

        NexoParticleStageKind.BIOLUM_HELIX -> {
            // 32 对双螺旋主链配对节点 + 链间悬浮荧光云粒子
            helixPairCount = 34
            for (p in 0 until helixPairCount) {
                val u = -0.95f + (p.toFloat() / (helixPairCount - 1)) * 1.90f
                val cw = (p.toFloat() / (helixPairCount - 1))
                // Strand A
                addParticle(
                    nx = u,
                    ny = u,
                    nz = 0f,
                    u = u,
                    v = 1f,
                    colorW = cw,
                    size = 1.85f + nextRand() * 0.65f,
                    phase = p * 0.25f,
                    tier = TIER_RIM,
                )
                // Strand B
                addParticle(
                    nx = -u,
                    ny = u,
                    nz = 0f,
                    u = u,
                    v = -1f,
                    colorW = 1f - cw,
                    size = 1.85f + nextRand() * 0.65f,
                    phase = p * 0.25f + PI.toFloat(),
                    tier = TIER_RIM,
                )
            }
            // 螺旋护套微粒与碱基横档内插微粒
            val ribbonPoints = 290
            for (i in 0 until ribbonPoints) {
                val u = (nextRand() * 2f - 1f) * 0.96f
                val strand = if (i % 2 == 0) 1f else -1f
                val radialJitter = (nextRand() - 0.5f) * 0.16f
                addParticle(
                    nx = u,
                    ny = u,
                    nz = radialJitter,
                    u = u,
                    v = strand,
                    colorW = ((u + 1f) * 0.5f),
                    size = 1.05f + nextRand() * 0.85f,
                    phase = nextRand() * 2f * PI.toFloat(),
                    tier = TIER_INTERIOR,
                )
            }
        }

        NexoParticleStageKind.LORENZ_BUTTERFLY -> {
            // 数值积分生成经典洛伦兹混沌吸引子 3D 轨线 (σ=10, ρ=28, β=8/3)
            var lx = 0.1f
            var ly = 0.0f
            var lz = 0.0f
            val dt = 0.0055f
            for (warm in 0 until 240) {
                val dx = 10f * (ly - lx)
                val dy = lx * (28f - lz) - ly
                val dz = lx * ly - (8f / 3f) * lz
                lx += dx * dt
                ly += dy * dt
                lz += dz * dt
            }
            val totalSteps = 390
            for (s in 0 until totalSteps) {
                repeat(3) {
                    val dx = 10f * (ly - lx)
                    val dy = lx * (28f - lz) - ly
                    val dz = lx * ly - (8f / 3f) * lz
                    lx += dx * dt
                    ly += dy * dt
                    lz += dz * dt
                }
                val nx = (lx / 21.5f).coerceIn(-1.15f, 1.15f)
                val ny = (-(lz - 25f) / 22.5f).coerceIn(-1.15f, 1.15f)
                val nz = (ly / 23.5f).coerceIn(-1.15f, 1.15f)
                lorenzXList += nx
                lorenzYList += ny
                lorenzZList += nz

                val jitterX = (nextRand() - 0.5f) * 0.045f
                val jitterY = (nextRand() - 0.5f) * 0.045f
                val isRim = (s % 3 == 0)
                addParticle(
                    nx = nx + jitterX,
                    ny = ny + jitterY,
                    nz = nz,
                    colorW = (s.toFloat() / totalSteps),
                    size = if (isRim) 1.55f + nextRand() * 0.75f else 1.05f + nextRand() * 0.80f,
                    phase = s * 0.08f,
                    tier = if (isRim) TIER_RIM else TIER_INTERIOR,
                )
            }
        }

        NexoParticleStageKind.PRISM_TESSERACT -> {
            // 32 条四维超立方晶棱上的折射粒子 + 外层正二十面体星云护盾
            val edgeCount = TESSERACT_EDGES.size / 2
            val perEdge = 8
            for (e in 0 until edgeCount) {
                for (k in 0 until perEdge) {
                    val u = (k + 0.5f) / perEdge
                    addParticle(
                        nx = u * 2f - 1f,
                        ny = (e.toFloat() / edgeCount) * 2f - 1f,
                        u = u,
                        v = e.toFloat(),
                        colorW = e.toFloat() / edgeCount,
                        size = if (k == 0 || k == perEdge - 1) 1.85f else 1.25f + nextRand() * 0.55f,
                        phase = (e * 0.4f + k * 0.3f),
                        tier = if (k == 0 || k == perEdge - 1 || e < 12) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
            val goldenAngle = (PI * (3.0 - sqrt(5.0))).toFloat()
            val haloShell = 130
            for (i in 0 until haloShell) {
                val y = 1f - (i.toFloat() / (haloShell - 1)) * 2f
                val rAtY = sqrt((1f - y * y).coerceAtLeast(0f))
                val theta = i * goldenAngle
                val shellR = 0.94f + (nextRand() - 0.5f) * 0.12f
                addParticle(
                    nx = cos(theta) * rAtY * shellR,
                    ny = y * shellR,
                    nz = sin(theta) * rAtY * shellR,
                    u = theta,
                    v = -1f,
                    colorW = (y + 1f) * 0.5f,
                    size = 1.05f + nextRand() * 0.75f,
                    phase = nextRand() * 2f * PI.toFloat(),
                    tier = TIER_INTERIOR,
                )
            }
        }

        NexoParticleStageKind.AURORA_SILK_RIBBON -> {
            // 5 条 3D 极光丝绸流带边缘高光节点与丝绒内部微粒
            val ribbons = 5
            val samplesPerRibbon = 76
            for (r in 0 until ribbons) {
                for (s in 0 until samplesPerRibbon) {
                    val u = (s.toFloat() / (samplesPerRibbon - 1)) * 2f - 1f
                    val isEdge = (s % 2 == 0)
                    val edgePos = if (isEdge) (if ((s / 2) % 2 == 0) 1f else -1f) else (nextRand() * 2f - 1f) * 0.75f
                    addParticle(
                        nx = u,
                        ny = (r - 2) * 0.22f,
                        nz = edgePos,
                        u = u,
                        v = r.toFloat(),
                        colorW = (r.toFloat() / (ribbons - 1) * 0.65f + (u + 1f) * 0.175f).coerceIn(0f, 1f),
                        size = if (isEdge) 1.50f + nextRand() * 0.72f else 1.05f + nextRand() * 0.75f,
                        phase = nextRand() * 2f * PI.toFloat(),
                        tier = if (isEdge) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }

        NexoParticleStageKind.QUANTUM_GRAVITY_RIPPLE -> {
            // 8 圈极坐标相干引力波纹谐振节点
            val rings = 8
            for (rIdx in 1..rings) {
                val rNorm = rIdx.toFloat() / rings
                val countOnRing = 18 + rIdx * 5
                for (k in 0 until countOnRing) {
                    val theta = (k.toFloat() / countOnRing) * 2f * PI.toFloat()
                    val isCrest = (rIdx % 2 == 0 && k % 2 == 0)
                    addParticle(
                        nx = cos(theta) * rNorm,
                        ny = sin(theta) * rNorm,
                        nz = rNorm,
                        u = rNorm,
                        v = theta,
                        colorW = rNorm.coerceIn(0f, 1f),
                        size = if (isCrest) 1.55f + nextRand() * 0.70f else 1.08f + nextRand() * 0.68f,
                        phase = rNorm * 4f + theta,
                        tier = if (isCrest) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }

        NexoParticleStageKind.HOLO_CRYSTAL_PRISM -> {
            // 12 条八面体水晶晶棱节点 + 内部全息焦散悬浮星核
            val edgeCount = OCTA_EDGES.size / 2
            val perEdge = 20
            for (e in 0 until edgeCount) {
                for (k in 0 until perEdge) {
                    val u = (k + 0.5f) / perEdge
                    addParticle(
                        nx = u * 2f - 1f,
                        ny = (e.toFloat() / edgeCount) * 2f - 1f,
                        u = u,
                        v = e.toFloat(),
                        colorW = e.toFloat() / edgeCount,
                        size = if (k == 0 || k == perEdge - 1) 1.95f else 1.35f + nextRand() * 0.65f,
                        phase = e * 0.5f + k * 0.25f,
                        tier = TIER_RIM,
                    )
                }
            }
            val goldenAngle = (PI * (3.0 - sqrt(5.0))).toFloat()
            val innerCaustics = 140
            for (i in 0 until innerCaustics) {
                val y = 1f - (i.toFloat() / (innerCaustics - 1)) * 2f
                val rAtY = sqrt((1f - y * y).coerceAtLeast(0f))
                val theta = i * goldenAngle
                val rad = 0.38f + nextRand() * 0.48f
                addParticle(
                    nx = cos(theta) * rAtY * rad,
                    ny = y * rad,
                    nz = sin(theta) * rAtY * rad,
                    u = theta,
                    v = -1f,
                    colorW = (y + 1f) * 0.5f,
                    size = 1.05f + nextRand() * 0.80f,
                    phase = nextRand() * 2f * PI.toFloat(),
                    tier = TIER_INTERIOR,
                )
            }
        }

        NexoParticleStageKind.GARGANTUA_ACCRETION -> {
            // 赤道高密度旋转吸积盘粒子 + 上下引力透镜光子环
            val diskCount = 260
            for (i in 0 until diskCount) {
                val u = (i.toFloat() / diskCount) * 2f * PI.toFloat() + (nextRand() - 0.5f) * 0.08f
                val radial = 0.52f + nextRand() * 0.56f
                val isInner = radial < 0.72f
                addParticle(
                    nx = cos(u) * radial,
                    ny = sin(u) * radial * 0.35f,
                    nz = radial,
                    u = u,
                    v = 0f,
                    colorW = ((radial - 0.52f) / 0.56f).coerceIn(0f, 1f),
                    size = if (isInner) 1.65f + nextRand() * 0.75f else 1.10f + nextRand() * 0.75f,
                    phase = nextRand() * 2f * PI.toFloat(),
                    tier = if (isInner) TIER_RIM else TIER_INTERIOR,
                )
            }
            val lensCount = 64
            for (mode in 1..2) {
                for (i in 0 until lensCount) {
                    val u = (i.toFloat() / lensCount) * 2f * PI.toFloat()
                    val radial = 0.62f + (nextRand() - 0.5f) * 0.12f
                    addParticle(
                        nx = cos(u) * radial,
                        ny = sin(u) * radial,
                        nz = radial,
                        u = u,
                        v = mode.toFloat(),
                        colorW = if (mode == 1) 0.18f else 0.82f,
                        size = 1.45f + nextRand() * 0.65f,
                        phase = u,
                        tier = TIER_RIM,
                    )
                }
            }
        }

        NexoParticleStageKind.CYBER_NEON_TOPOGRAPHY -> {
            // 11 条 3D 赛博山形等高线脊线采样点
            val rows = 11
            val cols = 34
            for (rIdx in 0 until rows) {
                val v = (rIdx.toFloat() / (rows - 1)) * 2f - 1f
                for (cIdx in 0 until cols) {
                    val u = (cIdx.toFloat() / (cols - 1)) * 2f - 1f
                    val isRidge = abs(u) < 0.36f
                    addParticle(
                        nx = u,
                        ny = v,
                        nz = 1f - abs(u),
                        u = u,
                        v = v,
                        colorW = ((rIdx.toFloat() / (rows - 1)) * 0.6f + (1f - abs(u)) * 0.4f).coerceIn(0f, 1f),
                        size = if (isRidge) 1.55f + nextRand() * 0.72f else 1.05f + nextRand() * 0.65f,
                        phase = (u + v) * 2.2f,
                        tier = if (isRidge) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }

        NexoParticleStageKind.SACRED_FIBONACCI_BLOOM -> {
            // 16 条正反双向黄金螺线花瓣流光束
            val arms = 16
            val perArm = 24
            for (arm in 0 until arms) {
                for (k in 0 until perArm) {
                    val rNorm = (k + 0.5f) / perArm
                    val isTip = k >= perArm - 4 || k <= 2
                    addParticle(
                        nx = cos(arm * 0.4f) * rNorm,
                        ny = sin(arm * 0.4f) * rNorm,
                        nz = rNorm,
                        u = rNorm,
                        v = arm.toFloat(),
                        colorW = rNorm.coerceIn(0f, 1f),
                        size = if (isTip) 1.65f + nextRand() * 0.72f else 1.15f + nextRand() * 0.70f,
                        phase = arm * 0.38f + rNorm * 3.2f,
                        tier = if (isTip || arm % 2 == 0) TIER_RIM else TIER_INTERIOR,
                    )
                }
            }
        }
        else -> populateExtendedStageParticles(kind, ::nextRand) { nx, ny, nz, u, v, cw, sz, ph, tier ->
            addParticle(nx = nx, ny = ny, nz = nz, u = u, v = v, colorW = cw, size = sz, phase = ph, tier = tier)
        }
    }

    // 底部宽字距建筑感 `N E X O` 粒子字标（6 个舞台共享品牌锚点）
    fun addStroke(x0: Float, y0: Float, x1: Float, y1: Float, steps: Int) {
        for (s in 0..steps) {
            val t = if (steps == 0) 0f else s.toFloat() / steps
            val wx = x0 + (x1 - x0) * t
            val wy = y0 + (y1 - y0) * t
            addParticle(
                nx = wx,
                ny = wy,
                colorW = ((wx + 1f) * 0.5f),
                size = 1.15f + nextRand() * 0.35f,
                phase = nextRand() * 2f * PI.toFloat(),
                tier = TIER_WORDMARK,
                isWordmark = true,
            )
        }
    }

    // N (-0.88 .. -0.50)
    addStroke(-0.88f, 0.85f, -0.88f, -0.85f, 8)
    addStroke(-0.84f, -0.72f, -0.54f, 0.72f, 9)
    addStroke(-0.50f, 0.85f, -0.50f, -0.85f, 8)

    // E (-0.26 .. 0.08)
    addStroke(-0.26f, -0.85f, -0.26f, 0.85f, 8)
    addStroke(-0.20f, -0.85f, 0.08f, -0.85f, 5)
    addStroke(-0.20f, 0.0f, 0.03f, 0.0f, 4)
    addStroke(-0.20f, 0.85f, 0.08f, 0.85f, 5)

    // X (0.28 .. 0.64)
    addStroke(0.28f, -0.85f, 0.64f, 0.85f, 9)
    addStroke(0.64f, -0.85f, 0.28f, 0.85f, 9)

    // O (center 0.90, rx 0.18, ry 0.86)
    val oPoints = 22
    for (k in 0 until oPoints) {
        val ang = (k.toFloat() / oPoints) * 2f * PI.toFloat()
        val wx = 0.90f + cos(ang) * 0.18f
        val wy = sin(ang) * 0.86f
        addParticle(
            nx = wx,
            ny = wy,
            colorW = 0.9f,
            size = 1.15f + nextRand() * 0.35f,
            phase = nextRand() * 2f * PI.toFloat(),
            tier = TIER_WORDMARK,
            isWordmark = true,
        )
    }
    for (idx in normXs.indices) {
        if (wordmarks[idx]) {
            normXs[idx] = normXs[idx] - 0.10f
        }
    }

    val streamCount = 36
    val streamOffset = FloatArray(streamCount) { i -> (i.toFloat() / streamCount + nextRand() * 0.03f) % 1f }
    val streamSpeed = FloatArray(streamCount) { 0.13f + nextRand() * 0.09f }
    val streamLane = FloatArray(streamCount) { (nextRand() * 2f - 1f) }
    val streamSizeDp = FloatArray(streamCount) { 1.25f + nextRand() * 0.95f }

    val dustCount = 28
    val dustBaseAngle = FloatArray(dustCount) { nextRand() * 2f * PI.toFloat() }
    val dustAngularSpeed = FloatArray(dustCount) { (if (it % 2 == 0) 1f else -1f) * (0.04f + nextRand() * 0.05f) }
    val dustOrbitScale = FloatArray(dustCount) { 1.18f + nextRand() * 0.62f }
    val dustSizeDp = FloatArray(dustCount) { 0.9f + nextRand() * 0.85f }
    val dustPhase = FloatArray(dustCount) { nextRand() * 2f * PI.toFloat() }

    val total = normXs.size
    return NexoParticleFieldModel(
        kind = kind,
        count = total,
        normX = FloatArray(total) { normXs[it] },
        normY = FloatArray(total) { normYs[it] },
        normZ = FloatArray(total) { normZs[it] },
        paramU = FloatArray(total) { paramUs[it] },
        paramV = FloatArray(total) { paramVs[it] },
        colorWeight = FloatArray(total) { colorWeights[it] },
        sizeDp = FloatArray(total) { sizes[it] },
        phase = FloatArray(total) { phases[it] },
        tier = ByteArray(total) { tiers[it] },
        isWordmark = BooleanArray(total) { wordmarks[it] },
        helixPairCount = helixPairCount,
        lorenzTrailCount = lorenzXList.size,
        lorenzX = FloatArray(lorenzXList.size) { lorenzXList[it] },
        lorenzY = FloatArray(lorenzYList.size) { lorenzYList[it] },
        lorenzZ = FloatArray(lorenzZList.size) { lorenzZList[it] },
        streamCount = streamCount,
        streamOffset = streamOffset,
        streamSpeed = streamSpeed,
        streamLane = streamLane,
        streamSizeDp = streamSizeDp,
        dustCount = dustCount,
        dustBaseAngle = dustBaseAngle,
        dustAngularSpeed = dustAngularSpeed,
        dustOrbitScale = dustOrbitScale,
        dustSizeDp = dustSizeDp,
        dustPhase = dustPhase,
    )
}
