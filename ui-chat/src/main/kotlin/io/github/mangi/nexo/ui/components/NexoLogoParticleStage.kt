package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.nexoRenderingActive
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 新建会话空白态 20 大交互视觉舞台轮换器（含 8 套全新高精度 3D/光学艺术场 + 12 套经典拓扑/流体动态场）：
 * 每次点击「新建会话」或从已有对话切回空白会话时自动轮换下一个舞台，也可在空白态双击画布即时切换。
 */
object NexoEmptyStageRotation {
    const val STAGE_COUNT = 20
    private val counter = AtomicInteger(0)
    var currentStageIndex by mutableIntStateOf(0)
        private set

    fun advance(): Int {
        val next = counter.incrementAndGet().mod(STAGE_COUNT)
        currentStageIndex = next
        return next
    }
}

enum class NexoParticleStageKind(val index: Int) {
    /** 0. 曜石钛晶·双翼星尘标志（经典 Nexo 品牌标志 + S 流道） */
    NEXO_CREST(0),
    /** 1. 琉璃莲华·光学焦散圣境（3 层 3D 球谐晶体莲冠 + 金青光学焦散 + 升腾花尘流） */
    CELESTIAL_LOTUS_CAUSTICS(1),
    /** 2. 幻彩克莱因·超环面涡旋场（3D 霍普夫纤维丛/克利福德环面内外翻转涡旋） */
    KLEIN_TORUS_VORTEX(2),
    /** 3. 脉冲星云·双极相对论喷流（磁星日冕核 + 6 道偶极磁感线 + 双极螺旋喷流） */
    SUPERNOVA_PULSAR_JET(3),
    /** 4. 深渊水母·生物发光星云（3D 脉动半透明伞冠 + 12 道发光神经棱 + 10 条丝绸触须） */
    BIOLUM_JELLYFISH_NEBULA(4),
    /** 5. 戴森星环·正二十面体天体晶穹（恒星日冕核 + 20 面玻璃晶穹 + 逆向双戴森收集环） */
    ICOSAHEDRAL_DYSON_SWARM(5),
    /** 6. 双星旋涡·星系潮汐交响（3D 四旋臂对数星系 + 伴星矮星系 + 拱形潮汐星桥） */
    GALACTIC_SPIRAL_COLLISION(6),
    /** 7. 时空星盘·精密天体仪（精密刻度星盘环 + 偏心黄道环 + 旋转照准仪 + 四行星轨道） */
    CHRONO_ASTROLABE_ORRERY(7),
    /** 8. 克拉尼声波·量子驻波谐振盘（3D 声波驻波模态连续形变 + 谐振波节光网） */
    CYMATIC_CHLADNI_RESONANCE(8),
    /** 9. 极光琉璃·莫比乌斯无限流环（3D 扭结极光粒子流带） */
    AURORA_MOBIUS(9),
    /** 10. 流金星晷·量子引力浑天球（3D 斐波那契晶球 + 三轴陀螺星环） */
    CELESTIAL_ARMILLARY(10),
    /** 11. 赛博晶格·深海荧光双螺旋（3D 神经突触双螺旋 + 脉冲晶丝） */
    BIOLUM_HELIX(11),
    /** 12. 绯红星云·洛伦兹混沌吸引子（3D 混沌蝴蝶流形 + 彗星尾迹） */
    LORENZ_BUTTERFLY(12),
    /** 13. 液态水银·四维超立方棱镜（4D Tesseract 投影 + 棱镜折光粒子笼） */
    PRISM_TESSERACT(13),
    /** 14. 极光流体丝绸（多层 3D 半透明正弦交织极光丝绸流带与高光折光边） */
    AURORA_SILK_RIBBON(14),
    /** 15. 量子引力波纹（3D 极坐标时空曲率同心波纹网格与相干光波涟漪） */
    QUANTUM_GRAVITY_RIPPLE(15),
    /** 16. 全息水晶棱镜（3D 旋转八面体光学晶面与虹彩焦散折光束） */
    HOLO_CRYSTAL_PRISM(16),
    /** 17. 引力透镜星环（卡冈图雅黑洞视界、多普勒赤蓝吸积盘与引力透镜弯曲光冕） */
    GARGANTUA_ACCRETION(17),
    /** 18. 赛博流光山形（3D 透视多层动态正弦等高线波浪场与脉冲光脊） */
    CYBER_NEON_TOPOGRAPHY(18),
    /** 19. 斐波那契流光曼陀罗（黄金螺线神圣几何流体花瓣随呼吸相位开合流转） */
    SACRED_FIBONACCI_BLOOM(19),
    ;

    companion object {
        fun fromIndex(index: Int): NexoParticleStageKind =
            entries[index.mod(entries.size)]
    }
}

// Only the deterministic geometry is shared. Positions, paths and touch state belong to each simulation.
private val stageModels = object : android.util.LruCache<NexoParticleStageKind, NexoParticleFieldModel>(3) {
    override fun create(key: NexoParticleStageKind) = buildNexoParticleFieldModel(key)
}

// Leave room for vsync timestamp jitter without accepting a 120 Hz half interval.
internal fun particleFrameDue(now: Long, last: Long, simulatedSeconds: Float): Boolean {
    val interval = if (simulatedSeconds < 1.2f) 16_666_667L else 33_333_333L
    return last == 0L || now - last >= interval - 500_000L
}

/**
 * 首页新建会话空白态专属视觉舞台：
 * 内置 20 套不同几何拓扑、材质光泽与色彩张力的 3D/4D 交互粒子物理场，
 * 采用零帧间分配的原生弹簧物理场与前台生命周期门控，兼顾可玩性与空闲降频。
 */
@Composable
fun NexoLogoParticleStage(
    active: Boolean = true,
    stageIndex: Int = NexoEmptyStageRotation.currentStageIndex,
    contentDescriptionText: String = "Nexo",
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.42f
    val primary = scheme.primary

    val stageKind = NexoParticleStageKind.fromIndex(stageIndex)
    val model = remember(stageKind) { stageModels.get(stageKind) }
    val sim = remember(model) { NexoParticleSimulation(model) }

    var frameTick by remember { mutableLongStateOf(0L) }
    val shouldAnimate = active && nexoRenderingActive()

    LaunchedEffect(shouldAnimate, sim) {
        if (!shouldAnimate) {
            return@LaunchedEffect
        }
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (!particleFrameDue(now, lastNanos, sim.timeSeconds)) return@withFrameNanos
                val dt = if (lastNanos == 0L) {
                    1f / 60f
                } else {
                    ((now - lastNanos) * 1e-9f).coerceIn(1f / 240f, 0.045f)
                }
                lastNanos = now
                sim.step(dt)
                frameTick = now
            }
        }
    }

    val palette = remember(stageKind, dark, primary) {
        buildStagePalette(stageKind, dark, primary)
    }

    val particleAccents = remember(model, palette) {
        Array(model.count) { i ->
            val mix = model.colorWeight[i]
            if (mix < 0.5f) lerp(palette.accentA, palette.accentB, mix * 2f)
            else lerp(palette.accentB, palette.accentC, (mix - 0.5f) * 2f)
        }
    }
    val fixedInks = remember(model, palette) {
        val crest = stageKind == NexoParticleStageKind.NEXO_CREST
        Array(model.count) { i ->
            when (model.tier[i]) {
                TIER_RIM -> if (crest) palette.rimInk else lerp(palette.rimInk, particleAccents[i], 0.76f)
                TIER_WORDMARK -> if (crest) palette.coreInk else lerp(palette.coreInk, particleAccents[i], 0.28f)
                else -> palette.mistInk
            }
        }
    }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val minRadiusPx = with(density) { 60.dp.toPx() }
    val maxRadiusPx = with(density) { 112.dp.toPx() }
    val particleBaseRadiiPx = remember(model, density) {
        FloatArray(model.count) { with(density) { model.sizeDp[it].dp.toPx() } }
    }
    val dustRadiiPx = remember(model, density) {
        FloatArray(model.dustCount) { with(density) { model.dustSizeDp[it].dp.toPx() } }
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(
                WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal),
            )
            .padding(horizontal = 24.dp, vertical = 16.dp)
            .semantics { contentDescription = contentDescriptionText },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(sim) {
                    var lastTapTimeMillis = 0L
                    var lastTapPos = Offset.Zero
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downTime = down.uptimeMillis
                        val isDoubleTap = (downTime - lastTapTimeMillis) in 40L..310L &&
                            (down.position - lastTapPos).getDistance() < 48.dp.toPx()
                        lastTapTimeMillis = downTime
                        lastTapPos = down.position
                        if (isDoubleTap) {
                            NexoEmptyStageRotation.advance()
                        }
                        sim.onPointer(down.position.x, down.position.y, isNewPulse = true)
                        var pointerId = down.id
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId }
                                ?: event.changes.firstOrNull()
                            if (change == null || !change.pressed) {
                                sim.onPointerRelease()
                                break
                            }
                            pointerId = change.id
                            sim.onPointer(change.position.x, change.position.y, isNewPulse = false)
                        }
                    }
                },
        ) {
            val unusedTick = frameTick
            if (unusedTick == Long.MIN_VALUE) return@Canvas

            val w = size.width
            val h = size.height
            if (w <= 8f || h <= 8f) return@Canvas

            val minDim = min(w, h)
            val emblemRadius = (minDim * 0.23f).coerceIn(minRadiusPx, maxRadiusPx)
            val centerX = w * 0.5f
            val emblemCenterY = h * 0.455f
            val wordmarkCenterY = emblemCenterY + emblemRadius * 1.44f
            val wordmarkHalfW = emblemRadius * 0.96f
            val wordmarkHalfH = emblemRadius * 0.165f

            sim.updateViewport(
                centerX = centerX,
                emblemCenterY = emblemCenterY,
                emblemRadius = emblemRadius,
                wordmarkCenterY = wordmarkCenterY,
                wordmarkHalfW = wordmarkHalfW,
                wordmarkHalfH = wordmarkHalfH,
            )

            val t = sim.timeSeconds
            val breath = 0.5f + 0.5f * sin(t * 1.15f)

            // 1. 柔和光学呼吸背光晕
            val haloRadius = emblemRadius * (1.76f + 0.08f * breath)
            val haloScale = (haloRadius / 100f).coerceAtLeast(1e-3f)
            withTransform({
                translate(left = centerX, top = emblemCenterY)
                scale(scaleX = haloScale, scaleY = haloScale, pivot = Offset.Zero)
            }) {
                drawCircle(brush = palette.haloBrush, radius = 100f, center = Offset.Zero)
            }

            // 2. 舞台专属几何底影与动态连接丝线
            drawStageBackdropStructure(
                kind = stageKind,
                sim = sim,
                model = model,
                palette = palette,
                centerX = centerX,
                centerY = emblemCenterY,
                radius = emblemRadius,
                t = t,
                dark = dark,
            )

            // 3. 游离星尘环境微粒（远景层）
            val dustCount = model.dustCount
            for (i in 0 until dustCount) {
                val angle = model.dustBaseAngle[i] + t * model.dustAngularSpeed[i]
                val orbitR = emblemRadius * model.dustOrbitScale[i] * (1f + 0.05f * sin(t * 0.8f + model.dustPhase[i]))
                val dx = centerX + cos(angle) * orbitR
                val dy = emblemCenterY + sin(angle) * orbitR * 0.86f
                val twinkle = 0.35f + 0.65f * (0.5f + 0.5f * sin(t * 1.9f + model.dustPhase[i]))
                val dustTint = if (i % 3 == 0) palette.accentA else palette.mistInk
                drawCircle(
                    color = dustTint.copy(alpha = (if (dark) 0.28f else 0.22f) * twinkle),
                    radius = dustRadiiPx[i],
                    center = Offset(dx, dy),
                )
            }

            // 4. 主体弹簧粒子群（支持 3D 深度缩放、色相插值与触控冲击波）
            val count = model.count
            val pulseAge = sim.pulseAgeSeconds
            val pulseActive = pulseAge in 0f..1.45f
            val pulseWaveR = pulseAge * emblemRadius * 2.2f
            val pulseBand = emblemRadius * 0.38f
            val waveSin = sin(t * 1.65f)
            val waveCos = cos(t * 1.65f)

            for (i in 0 until count) {
                val px = sim.posX[i]
                val py = sim.posY[i]
                val pz = sim.posZ[i] // [-1.2, +1.2]，正值代表朝向屏幕前景
                val tier = model.tier[i]

                val depthFactor = (0.72f + 0.36f * ((pz + 1f) * 0.5f)).coerceIn(0.48f, 1.32f)
                val wave = 0.5f + 0.5f * (waveSin * sim.waveCos[i] + waveCos * sim.waveSin[i])
                var pulseBoost = 0f
                if (pulseActive) {
                    val dist = hypot(px - sim.pulseOriginX, py - sim.pulseOriginY)
                    val delta = abs(dist - pulseWaveR)
                    if (delta < pulseBand) {
                        val envelope = (1f - pulseAge / 1.45f)
                        pulseBoost = (1f - delta / pulseBand) * envelope
                    }
                }

                val baseRadiusPx = particleBaseRadiiPx[i]
                val radiusPx = baseRadiusPx * depthFactor * (0.86f + 0.26f * wave + 0.38f * pulseBoost)

                val particleAccent = particleAccents[i]

                val color = when (tier) {
                    TIER_RIM -> {
                        val a = ((0.54f + 0.36f * wave + 0.25f * pulseBoost) * depthFactor).coerceIn(0.18f, 0.98f)
                        val base = fixedInks[i]
                        if (pulseBoost > 0.12f) {
                            lerp(base, palette.streamAccent, (pulseBoost * 0.65f).coerceAtMost(1f)).copy(alpha = a)
                        } else {
                            base.copy(alpha = a)
                        }
                    }
                    TIER_WORDMARK -> {
                        val a = (0.62f + 0.32f * wave + 0.22f * pulseBoost).coerceAtMost(0.98f)
                        fixedInks[i].copy(alpha = a)
                    }
                    else -> {
                        val a = ((0.25f + 0.40f * wave + 0.28f * pulseBoost) * depthFactor).coerceIn(0.12f, 0.92f)
                        val base = if (stageKind == NexoParticleStageKind.NEXO_CREST) {
                            lerp(palette.mistInk, palette.coreInk, wave * 0.72f + pulseBoost * 0.28f)
                        } else {
                            lerp(palette.mistInk, particleAccent, 0.52f + 0.38f * wave)
                        }
                        base.copy(alpha = a)
                    }
                }

                if ((tier == TIER_RIM && wave > 0.78f && depthFactor > 0.88f) || pulseBoost > 0.35f) {
                    val glowTint = if (stageKind == NexoParticleStageKind.NEXO_CREST) palette.streamAccent else particleAccent
                    drawCircle(
                        color = glowTint.copy(alpha = ((wave - 0.65f).coerceAtLeast(0.1f) * 0.38f + pulseBoost * 0.32f).coerceAtMost(0.55f)),
                        radius = radiusPx * 2.35f,
                        center = Offset(px, py),
                    )
                }
                drawCircle(
                    color = color,
                    radius = radiusPx,
                    center = Offset(px, py),
                )
            }

            // 5. 高速流道/轨道彗星能量粒子流
            drawStageEnergyStreams(
                kind = stageKind,
                sim = sim,
                model = model,
                palette = palette,
                centerX = centerX,
                centerY = emblemCenterY,
                radius = emblemRadius,
                t = t,
                dark = dark,
            )
        }
    }
}

const val TIER_INTERIOR: Byte = 0
const val TIER_RIM: Byte = 1
const val TIER_WORDMARK: Byte = 2

fun project3DPoint(
    x: Float,
    y: Float,
    z: Float,
    rotY: Float,
    rotX: Float,
    rotZ: Float = 0f,
    out: FloatArray,
) {
    val cy = cos(rotY)
    val sy = sin(rotY)
    val x1 = x * cy + z * sy
    val z1 = -x * sy + z * cy
    val cx = cos(rotX)
    val sx = sin(rotX)
    val y2 = y * cx - z1 * sx
    val z2 = y * sx + z1 * cx
    val cz = cos(rotZ)
    val sz = sin(rotZ)
    val x3 = x1 * cz - y2 * sz
    val y3 = x1 * sz + y2 * cz
    val perspective = 2.6f / (2.6f - z2.coerceIn(-1.4f, 1.4f))
    out[0] = x3 * perspective
    out[1] = y3 * perspective
    out[2] = z2
}

fun buildNexoParticleFieldModel(kind: NexoParticleStageKind): NexoParticleFieldModel =
    createNexoParticleFieldModel(kind)
