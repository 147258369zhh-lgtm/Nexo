package io.github.mangi.nexo.ui.components

import android.graphics.Path as AndroidPath
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Region
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.nexo.ui.layout.horizontalCutoutPadding
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 新建会话空白态 20 大交互视觉舞台轮换器（含 8 套全新高精度 3D/光学艺术场 + 12 套经典拓扑/流体动态场）：
 * 每次点击「新建会话」或从已有对话切回空白会话时自动轮换下一个舞台，也可在空白态双击画布即时切换。
 */
internal object NexoEmptyStageRotation {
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

internal enum class NexoParticleStageKind(val index: Int) {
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

/**
 * 首页新建会话空白态专属视觉舞台：
 * 内置 6 套不同几何拓扑、材质光泽与色彩张力的 3D/4D 交互粒子物理场，
 * 采用零帧间分配的原生弹簧物理场与前台生命周期门控，兼顾可玩性与 120Hz 低功耗流畅度。
 */
@Composable
internal fun NexoLogoParticleStage(
    active: Boolean = true,
    stageIndex: Int = NexoEmptyStageRotation.currentStageIndex,
    contentDescriptionText: String = "Nexo",
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.42f
    val primary = scheme.primary

    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val animationsEnabled = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) > 0f
        }.getOrDefault(true)
    }

    val stageKind = NexoParticleStageKind.fromIndex(stageIndex)
    val model = remember(stageKind) { buildNexoParticleFieldModel(stageKind) }
    val sim = remember(model) { NexoParticleSimulation(model) }

    var frameTick by remember { mutableLongStateOf(0L) }
    val shouldAnimate = active && isResumed && animationsEnabled

    LaunchedEffect(shouldAnimate, sim) {
        if (!shouldAnimate) {
            sim.settleImmediately()
            frameTick++
            return@LaunchedEffect
        }
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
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

    Box(
        modifier = modifier
            .fillMaxSize()
            .horizontalCutoutPadding()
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
            val emblemRadius = (minDim * 0.23f).coerceIn(60.dp.toPx(), 112.dp.toPx())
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
                    radius = model.dustSizeDp[i].dp.toPx(),
                    center = Offset(dx, dy),
                )
            }

            // 4. 主体弹簧粒子群（支持 3D 深度缩放、色相插值与触控冲击波）
            val count = model.count
            val pulseAge = sim.pulseAgeSeconds
            val pulseActive = pulseAge in 0f..1.45f
            val pulseWaveR = pulseAge * emblemRadius * 2.2f
            val pulseBand = emblemRadius * 0.38f

            for (i in 0 until count) {
                val px = sim.posX[i]
                val py = sim.posY[i]
                val pz = sim.posZ[i] // [-1.2, +1.2]，正值代表朝向屏幕前景
                val tier = model.tier[i]
                val ph = model.phase[i]
                val colorMix = model.colorWeight[i]
                val nx = model.normX[i]
                val ny = model.normY[i]

                val depthFactor = (0.72f + 0.36f * ((pz + 1f) * 0.5f)).coerceIn(0.48f, 1.32f)
                val wave = 0.5f + 0.5f * sin(t * 1.65f - (nx * 0.78f + ny * 0.62f) * 2.6f + ph * 0.45f)
                var pulseBoost = 0f
                if (pulseActive) {
                    val dist = hypot(px - sim.pulseOriginX, py - sim.pulseOriginY)
                    val delta = abs(dist - pulseWaveR)
                    if (delta < pulseBand) {
                        val envelope = (1f - pulseAge / 1.45f)
                        pulseBoost = (1f - delta / pulseBand) * envelope
                    }
                }

                val baseRadiusPx = model.sizeDp[i].dp.toPx()
                val radiusPx = baseRadiusPx * depthFactor * (0.86f + 0.26f * wave + 0.38f * pulseBoost)

                val particleAccent = when {
                    colorMix < 0.5f -> lerp(palette.accentA, palette.accentB, colorMix * 2f)
                    else -> lerp(palette.accentB, palette.accentC, (colorMix - 0.5f) * 2f)
                }

                val color = when (tier) {
                    TIER_RIM -> {
                        val a = ((0.54f + 0.36f * wave + 0.25f * pulseBoost) * depthFactor).coerceIn(0.18f, 0.98f)
                        val base = if (stageKind == NexoParticleStageKind.NEXO_CREST) {
                            palette.rimInk
                        } else {
                            lerp(palette.rimInk, particleAccent, 0.76f)
                        }
                        if (pulseBoost > 0.12f) {
                            lerp(base, palette.streamAccent, (pulseBoost * 0.65f).coerceAtMost(1f)).copy(alpha = a)
                        } else {
                            base.copy(alpha = a)
                        }
                    }
                    TIER_WORDMARK -> {
                        val a = (0.62f + 0.32f * wave + 0.22f * pulseBoost).coerceAtMost(0.98f)
                        lerp(palette.coreInk, particleAccent, if (stageKind == NexoParticleStageKind.NEXO_CREST) 0f else 0.28f)
                            .copy(alpha = a)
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

internal class StagePalette(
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

private fun buildStagePalette(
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

private fun DrawScope.drawStageBackdropStructure(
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

private fun DrawScope.drawStageEnergyStreams(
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

internal const val TIER_INTERIOR: Byte = 0
internal const val TIER_RIM: Byte = 1
internal const val TIER_WORDMARK: Byte = 2

internal class NexoParticleFieldModel(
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

internal class NexoParticleSimulation(private val model: NexoParticleFieldModel) {
    val posX = FloatArray(model.count)
    val posY = FloatArray(model.count)
    val posZ = FloatArray(model.count)
    private val homeX = FloatArray(model.count)
    private val homeY = FloatArray(model.count)
    private val velX = FloatArray(model.count)
    private val velY = FloatArray(model.count)

    val scratchPath = Path()
    val proj = FloatArray(3)
    val projB = FloatArray(3)
    val tesseractScreenX = FloatArray(16)
    val tesseractScreenY = FloatArray(16)
    val tesseractDepth = FloatArray(16)

    var timeSeconds: Float = 0f
        private set
    var pulseAgeSeconds: Float = 99f
        private set
    var pulseOriginX: Float = 0f
        private set
    var pulseOriginY: Float = 0f
        private set

    private var initialized = false
    private var lastCenterX = 0f
    private var lastEmblemY = 0f
    private var lastRadius = 0f
    private var lastWordmarkY = 0f
    private var lastWordmarkHalfW = 0f
    private var lastWordmarkHalfH = 0f

    private var pointerActive = false
    private var pointerX = 0f
    private var pointerY = 0f

    private val cachedAndroidPath = AndroidPath()
    private var cachedPathCx = Float.NaN
    private var cachedPathCy = Float.NaN
    private var cachedPathR = Float.NaN
    private var cachedComposePath: Path = Path()

    fun scaledEmblemPath(cx: Float, cy: Float, radius: Float): Path {
        if (cx != cachedPathCx || cy != cachedPathCy || radius != cachedPathR) {
            cachedAndroidPath.reset()
            buildBothWingsAndroidPath(cachedAndroidPath, cx, cy, radius)
            cachedComposePath = cachedAndroidPath.asComposePath()
            cachedPathCx = cx
            cachedPathCy = cy
            cachedPathR = radius
        }
        return cachedComposePath
    }

    fun updateViewport(
        centerX: Float,
        emblemCenterY: Float,
        emblemRadius: Float,
        wordmarkCenterY: Float,
        wordmarkHalfW: Float,
        wordmarkHalfH: Float,
    ) {
        val layoutChanged = abs(centerX - lastCenterX) > 0.5f ||
            abs(emblemCenterY - lastEmblemY) > 0.5f ||
            abs(emblemRadius - lastRadius) > 0.5f
        if (!layoutChanged && initialized) return

        lastCenterX = centerX
        lastEmblemY = emblemCenterY
        lastRadius = emblemRadius
        lastWordmarkY = wordmarkCenterY
        lastWordmarkHalfW = wordmarkHalfW
        lastWordmarkHalfH = wordmarkHalfH

        recomputeHomePositions(t = timeSeconds)

        for (i in 0 until model.count) {
            if (!initialized) {
                val spread = if (model.isWordmark[i]) 1.18f else 1.34f
                val cx = centerX
                val cy = if (model.isWordmark[i]) wordmarkCenterY else emblemCenterY
                posX[i] = cx + (homeX[i] - cx) * spread + cos(model.phase[i]) * emblemRadius * 0.14f
                posY[i] = cy + (homeY[i] - cy) * spread + sin(model.phase[i]) * emblemRadius * 0.14f
            } else {
                posX[i] = homeX[i]
                posY[i] = homeY[i]
            }
        }
        initialized = true
    }

    private fun recomputeHomePositions(t: Float) {
        val cx = lastCenterX
        val cy = lastEmblemY
        val r = lastRadius
        val p = proj
        val pB = projB
        for (i in 0 until model.count) {
            if (model.isWordmark[i]) {
                homeX[i] = cx + model.normX[i] * lastWordmarkHalfW
                homeY[i] = lastWordmarkY + model.normY[i] * lastWordmarkHalfH
                posZ[i] = 0.25f
                continue
            }
            when (model.kind) {
                NexoParticleStageKind.NEXO_CREST -> {
                    homeX[i] = cx + model.normX[i] * r
                    homeY[i] = cy + model.normY[i] * r
                    posZ[i] = 0.2f
                    continue
                }
                NexoParticleStageKind.AURORA_MOBIUS -> projectMobiusPoint(model.paramU[i], model.paramV[i], t, p)
                NexoParticleStageKind.CELESTIAL_ARMILLARY -> {
                    val ringTag = model.paramV[i].toInt()
                    if (ringTag < 0) project3DPoint(model.normX[i], model.normY[i], model.normZ[i], t * 0.42f, 0.28f + sin(t * 0.3f) * 0.15f, 0f, p)
                    else projectArmillaryRingPoint(ringTag, model.paramU[i] + model.normZ[i] * 0.04f, t, p)
                }
                NexoParticleStageKind.BIOLUM_HELIX -> projectHelixPoint(if (model.paramV[i] >= 0f) 0 else 1, model.paramU[i], model.normZ[i], t, p)
                NexoParticleStageKind.LORENZ_BUTTERFLY -> project3DPoint(model.normX[i], model.normY[i], model.normZ[i], t * 0.38f, 0.32f + sin(t * 0.25f) * 0.14f, 0f, p)
                NexoParticleStageKind.PRISM_TESSERACT -> {
                    val edgeIdx = model.paramV[i].toInt()
                    if (edgeIdx >= 0 && edgeIdx * 2 + 1 < TESSERACT_EDGES.size) {
                        projectTesseractVertex(TESSERACT_EDGES[edgeIdx * 2], t, p)
                        projectTesseractVertex(TESSERACT_EDGES[edgeIdx * 2 + 1], t, pB)
                        val u = model.paramU[i]
                        p[0] += (pB[0] - p[0]) * u
                        p[1] += (pB[1] - p[1]) * u
                        p[2] += (pB[2] - p[2]) * u
                    } else project3DPoint(model.normX[i], model.normY[i], model.normZ[i], -t * 0.34f, t * 0.22f, 0f, p)
                }
                NexoParticleStageKind.AURORA_SILK_RIBBON -> projectSilkRibbonPoint(model.paramV[i].toInt().coerceIn(0, 4), model.paramU[i], model.normZ[i], t, p)
                NexoParticleStageKind.QUANTUM_GRAVITY_RIPPLE -> projectGravityRipplePoint(model.paramU[i], model.paramV[i], t, p)
                NexoParticleStageKind.HOLO_CRYSTAL_PRISM -> {
                    val edgeIdx = model.paramV[i].toInt()
                    if (edgeIdx >= 0 && edgeIdx * 2 + 1 < OCTA_EDGES.size) {
                        projectOctaCrystalVertex(OCTA_EDGES[edgeIdx * 2], t, p)
                        projectOctaCrystalVertex(OCTA_EDGES[edgeIdx * 2 + 1], t, pB)
                        val u = model.paramU[i]
                        p[0] += (pB[0] - p[0]) * u
                        p[1] += (pB[1] - p[1]) * u
                        p[2] += (pB[2] - p[2]) * u
                    } else project3DPoint(model.normX[i], model.normY[i], model.normZ[i], t * 0.48f, 0.35f + sin(t * 0.3f) * 0.16f, 0f, p)
                }
                NexoParticleStageKind.GARGANTUA_ACCRETION -> projectGargantuaPoint(model.paramV[i].toInt(), model.paramU[i], model.normZ[i], t, p)
                NexoParticleStageKind.CYBER_NEON_TOPOGRAPHY -> projectTopographyWavePoint(model.paramU[i], model.paramV[i], t, p)
                NexoParticleStageKind.SACRED_FIBONACCI_BLOOM -> projectFibonacciBloomPoint(model.paramU[i], model.paramV[i].toInt(), t, p)
                else -> projectExtendedStagePoint(model.kind, model, i, t, p, pB)
            }
            homeX[i] = cx + p[0] * r
            homeY[i] = cy + p[1] * r
            posZ[i] = p[2]
        }
    }

    fun settleImmediately() {
        if (!initialized) return
        recomputeHomePositions(t = timeSeconds)
        for (i in 0 until model.count) {
            posX[i] = homeX[i]
            posY[i] = homeY[i]
            velX[i] = 0f
            velY[i] = 0f
        }
    }

    fun onPointer(x: Float, y: Float, isNewPulse: Boolean) {
        pointerActive = true
        pointerX = x
        pointerY = y
        if (isNewPulse) {
            pulseOriginX = x
            pulseOriginY = y
            pulseAgeSeconds = 0f
        }
    }

    fun onPointerRelease() {
        pointerActive = false
    }

    fun step(dt: Float) {
        timeSeconds += dt
        if (pulseAgeSeconds < 10f) {
            pulseAgeSeconds += dt
        }
        if (!initialized || lastRadius <= 0f) return

        if (model.kind != NexoParticleStageKind.NEXO_CREST) {
            recomputeHomePositions(t = timeSeconds)
        }

        val stiffness = 26f
        val damping = exp(-6.8f * dt)
        val floatAmp = lastRadius * 0.017f
        val repelRadius = lastRadius * 0.76f
        val repelRadiusSq = repelRadius * repelRadius
        val repelStrength = lastRadius * 17.5f

        for (i in 0 until model.count) {
            val ph = model.phase[i]
            val microScale = if (model.isWordmark[i]) 0.35f else 1.0f
            val targetX = homeX[i] + cos(timeSeconds * 1.25f + ph) * floatAmp * microScale
            val targetY = homeY[i] + sin(timeSeconds * 1.05f + ph * 1.3f) * floatAmp * microScale

            var ax = (targetX - posX[i]) * stiffness
            var ay = (targetY - posY[i]) * stiffness

            if (pointerActive) {
                val dx = posX[i] - pointerX
                val dy = posY[i] - pointerY
                val distSq = dx * dx + dy * dy
                if (distSq > 1e-3f && distSq < repelRadiusSq) {
                    val dist = sqrt(distSq)
                    val falloff = 1f - dist / repelRadius
                    val force = repelStrength * falloff * falloff
                    val nx = dx / dist
                    val ny = dy / dist
                    val swirl = if (model.kind == NexoParticleStageKind.AURORA_MOBIUS ||
                        model.kind == NexoParticleStageKind.LORENZ_BUTTERFLY ||
                        model.kind == NexoParticleStageKind.KLEIN_TORUS_VORTEX ||
                        model.kind == NexoParticleStageKind.GALACTIC_SPIRAL_COLLISION
                    ) {
                        0.48f
                    } else {
                        0.28f
                    }
                    ax += (nx - ny * swirl) * force
                    ay += (ny + nx * swirl) * force
                }
            }

            velX[i] = (velX[i] + ax * dt) * damping
            velY[i] = (velY[i] + ay * dt) * damping
            posX[i] += velX[i] * dt
            posY[i] += velY[i] * dt
        }
    }
}

internal fun project3DPoint(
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

private fun projectMobiusPoint(u: Float, v: Float, t: Float, out: FloatArray) {
    val twist = u * 0.5f + t * 0.55f
    val halfW = v * 0.85f
    val r = 0.78f + halfW * cos(twist)
    val x = r * cos(u + t * 0.22f)
    val y = r * sin(u + t * 0.22f) * 0.72f
    val z = halfW * sin(twist) + 0.28f * sin(u * 2f + t * 0.4f)
    project3DPoint(x, y, z, sin(t * 0.35f) * 0.42f, 0.52f + cos(t * 0.28f) * 0.16f, -0.24f, out)
}

private fun projectArmillaryRingPoint(ring: Int, u: Float, t: Float, out: FloatArray) {
    val ringScale = when (ring) { 0 -> 0.82f; 1 -> 0.96f; else -> 1.08f }
    val x = cos(u) * ringScale
    val y = sin(u) * ringScale
    when (ring) {
        0 -> project3DPoint(x, y, 0f, t * 0.62f, 0.72f, t * 0.18f, out)
        1 -> project3DPoint(x, y, 0f, -t * 0.46f, -0.58f, 0.65f + t * 0.15f, out)
        else -> project3DPoint(x, y, 0f, 0.48f + sin(t * 0.4f) * 0.4f, t * 0.52f, -0.42f, out)
    }
}

private fun projectHelixPoint(strand: Int, u: Float, radialJitter: Float, t: Float, out: FloatArray) {
    val angle = u * 2.65f * PI.toFloat() + t * 0.95f + strand * PI.toFloat()
    val radius = (0.52f + radialJitter) * (1f - 0.12f * u * u)
    project3DPoint(cos(angle) * radius, u * 0.94f, sin(angle) * radius, sin(t * 0.3f) * 0.25f, 0.22f, -0.36f, out)
}

private val TESSERACT_EDGES: IntArray = run {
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

private fun projectTesseractVertex(index: Int, t: Float, out: FloatArray) {
    var x = if ((index and 1) != 0) 0.56f else -0.56f
    var y = if ((index and 2) != 0) 0.56f else -0.56f
    val z = if ((index and 4) != 0) 0.56f else -0.56f
    var w = if ((index and 8) != 0) 0.56f else -0.56f
    val aXW = t * 0.52f
    val c1 = cos(aXW)
    val s1 = sin(aXW)
    val nx = x * c1 - w * s1
    w = x * s1 + w * c1
    x = nx
    val aYW = t * 0.36f
    val c2 = cos(aYW)
    val s2 = sin(aYW)
    val ny = y * c2 - w * s2
    w = y * s2 + w * c2
    y = ny
    val wScale = 1.42f / (1.58f - w)
    project3DPoint(x * wScale, y * wScale, z * wScale, t * 0.32f, 0.42f, 0.24f, out)
}

private fun projectSilkRibbonPoint(ribbon: Int, u: Float, edge: Float, t: Float, out: FloatArray) {
    val phase = ribbon * 0.72f
    val wave1 = sin(u * 2.9f + t * 1.15f + phase) * 0.32f
    val wave2 = cos(u * 1.7f - t * 0.82f + phase * 1.3f) * 0.22f
    val ribbonWidth = 0.14f * (1f - 0.38f * u * u)
    val x = u * 1.04f
    val y = (ribbon - 2) * 0.17f + wave1 + edge * ribbonWidth
    val z = wave2 + sin(u * 3.4f + t * 0.9f + edge) * 0.28f
    project3DPoint(x, y, z, sin(t * 0.32f) * 0.28f, 0.24f + cos(t * 0.26f) * 0.12f, -0.15f, out)
}

private fun projectGravityRipplePoint(rNorm: Float, theta: Float, t: Float, out: FloatArray) {
    val envelope = 1f - 0.32f * rNorm
    val rippleZ = sin(rNorm * 10.5f - t * 3.2f) * 0.26f * envelope + cos(theta * 3f + t * 1.2f) * 0.06f * rNorm
    val x = cos(theta) * rNorm * 1.02f
    val z = sin(theta) * rNorm * 1.02f
    val y = -rippleZ + 0.12f * exp(-rNorm * 3.2f) * sin(t * 2.4f)
    project3DPoint(x, y, z, t * 0.22f, 0.68f + sin(t * 0.3f) * 0.08f, 0f, out)
}

private val OCTA_EDGES: IntArray = intArrayOf(
    0, 2, 0, 3, 0, 4, 0, 5,
    1, 2, 1, 3, 1, 4, 1, 5,
    2, 4, 4, 3, 3, 5, 5, 2,
)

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

private fun projectOctaCrystalVertex(index: Int, t: Float, out: FloatArray) {
    val x: Float
    val y: Float
    val z: Float
    when (index) {
        0 -> { x = 0f; y = -1.02f; z = 0f }
        1 -> { x = 0f; y = 1.02f; z = 0f }
        2 -> { x = 0.82f; y = 0f; z = 0f }
        3 -> { x = -0.82f; y = 0f; z = 0f }
        4 -> { x = 0f; y = 0f; z = 0.82f }
        else -> { x = 0f; y = 0f; z = -0.82f }
    }
    project3DPoint(x, y, z, t * 0.54f, 0.34f + sin(t * 0.38f) * 0.18f, 0.18f + cos(t * 0.29f) * 0.12f, out)
}

private fun projectGargantuaPoint(mode: Int, u: Float, radial: Float, t: Float, out: FloatArray) {
    val spin = u + t * (1.25f / radial.coerceAtLeast(0.45f))
    val rotY = sin(t * 0.25f) * 0.18f
    when (mode) {
        0 -> project3DPoint(cos(spin) * radial, sin(spin * 2f + t) * 0.03f, sin(spin) * radial, rotY, 1.18f, -0.26f, out)
        1 -> project3DPoint(cos(spin) * radial * 0.78f, -abs(sin(spin)) * radial * 0.76f - 0.08f, cos(spin) * 0.22f, rotY, 0.15f, -0.26f, out)
        else -> project3DPoint(cos(spin) * radial * 0.78f, abs(sin(spin)) * radial * 0.72f + 0.08f, -cos(spin) * 0.22f, rotY, 0.15f, -0.26f, out)
    }
}

private fun projectTopographyWavePoint(u: Float, v: Float, t: Float, out: FloatArray) {
    val dist = hypot(u, v)
    val ridge = exp(-u * u * 2.2f) * (0.34f + 0.16f * sin(v * 3.8f - t * 1.6f))
    val harmonic = sin(u * 4.5f + t * 1.3f) * cos(v * 3.5f - t * 0.9f) * 0.14f
    val elevation = (ridge + harmonic) * (1.05f - 0.35f * dist.coerceAtMost(1.2f))
    project3DPoint(u * 1.02f, -elevation + 0.14f, v * 0.88f, sin(t * 0.24f) * 0.28f, 0.64f, 0f, out)
}

private fun projectFibonacciBloomPoint(rNorm: Float, arm: Int, t: Float, out: FloatArray) {
    val breath = 0.88f + 0.16f * sin(t * 1.35f - rNorm * 2.4f)
    val dir = if (arm % 2 == 0) 1f else -1f
    val angle = (arm.toFloat() / 16f) * 2f * PI.toFloat() + dir * rNorm * 2.2f * PI.toFloat() + t * 0.42f * dir
    val r = (0.14f + 0.88f * rNorm) * breath
    val z = sin(rNorm * PI.toFloat() * 2f - t * 1.6f) * 0.26f * (1f - 0.4f * rNorm)
    project3DPoint(cos(angle) * r, sin(angle) * r, z, sin(t * 0.3f) * 0.24f, 0.32f + cos(t * 0.25f) * 0.14f, t * 0.12f, out)
}

/**
 * 构建与 Nexo 桌面图标完全一致的双晶翼路径（支持任意中心与缩放半径）。
 */
private fun buildBothWingsAndroidPath(out: AndroidPath, cx: Float, cy: Float, r: Float) {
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

internal fun buildNexoParticleFieldModel(kind: NexoParticleStageKind): NexoParticleFieldModel {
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
