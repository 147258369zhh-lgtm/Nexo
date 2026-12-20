package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearanceHapticStrength
import io.github.mangi.nexo.data.model.AppearanceIconStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.rememberNexoPressIndication
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class NexoHapticEvent {
    TAP,
    SWITCH,
    SLIDER_STEP,
    LONG_PRESS,
}

internal fun performNexoHaptic(
    view: View,
    appearance: AppearanceSettings,
    event: NexoHapticEvent = NexoHapticEvent.TAP,
) {
    if (!appearance.pressFeedbackEnabled || appearance.hapticStrength == AppearanceHapticStrength.OFF) return
    val eventEnabled = when (event) {
        NexoHapticEvent.TAP -> appearance.hapticOnTap
        NexoHapticEvent.SWITCH -> appearance.hapticOnSwitch
        NexoHapticEvent.SLIDER_STEP -> appearance.hapticOnSliderStep
        NexoHapticEvent.LONG_PRESS -> appearance.hapticOnLongPress
    }
    if (!eventEnabled) return
    val code = when (appearance.hapticStrength) {
        AppearanceHapticStrength.OFF -> return
        AppearanceHapticStrength.LIGHT_TICK -> HapticFeedbackConstants.CLOCK_TICK
        AppearanceHapticStrength.CRISP_TICK -> when (event) {
            NexoHapticEvent.SLIDER_STEP -> HapticFeedbackConstants.CLOCK_TICK
            NexoHapticEvent.LONG_PRESS -> HapticFeedbackConstants.LONG_PRESS
            else -> HapticFeedbackConstants.KEYBOARD_TAP
        }
        AppearanceHapticStrength.MECHANICAL_CLICK -> when (event) {
            NexoHapticEvent.SLIDER_STEP -> HapticFeedbackConstants.KEYBOARD_TAP
            else -> HapticFeedbackConstants.CONTEXT_CLICK
        }
        AppearanceHapticStrength.HEAVY_IMPACT -> HapticFeedbackConstants.LONG_PRESS
    }
    runCatching { view.performHapticFeedback(code) }
}

/** Shared spacing and motion values for the unified Design System 2.0. */
internal object NexoUiMetrics {
    val pageHorizontal = 16.dp
    val cardPadding = 16.dp
    val groupGap = 12.dp
    val cardGap = 8.dp
    val rowMinHeight = 56.dp
    val iconTile = 32.dp
    val iconGlyph = 18.dp
    val iconCorner = 9.dp
    val statusMinHeight = 26.dp
}

/**
 * 全软件统一 6 级标准字阶体系（Unified 6-Level Typographic Scale）：
 * 1. PageTitle: 20sp / 26sp
 * 2. SectionHeadline: 17sp / 23sp
 * 3. RowTitle / CardTitle: 15.5sp / 21sp
 * 4. BodyPrimary / Value: 14.5sp / 20sp (Value 13.5sp / 19sp)
 * 5. GroupHeader / Secondary: 13sp / 18sp
 * 6. Supporting / Status / Footnote: 12sp / 17sp (Status Pill 11.5sp / 15.5sp)
 */
internal object NexoTypography {
    val pageTitleSize = 20.sp
    val pageTitleLineHeight = 26.sp
    val headlineSize = 17.sp
    val headlineLineHeight = 23.sp
    val sectionSize = 13.sp
    val sectionLineHeight = 18.sp
    val rowTitleSize = 15.5.sp
    val rowTitleLineHeight = 21.sp
    val bodySize = 14.5.sp
    val bodyLineHeight = 20.sp
    val valueSize = 13.5.sp
    val valueLineHeight = 19.sp
    val statusSize = 11.5.sp
    val statusLineHeight = 15.5.sp
    val supportingSize = 12.sp
    val supportingLineHeight = 17.sp
    val metricValueSize = 24.sp
    val metricValueLineHeight = 30.sp
}

internal object NexoMotion {
    const val press = 75
    const val state = 180
    const val content = 220
    const val card = 260
    const val chart = 420

    fun <T> standard(duration: Int = state) = tween<T>(
        durationMillis = duration,
        easing = FastOutSlowInEasing,
    )

    /** 按下瞬间：高刚度机械微动下沉，30ms 内跟手触底。 */
    fun <T> downPressSpring() = spring<T>(
        dampingRatio = 0.78f,
        stiffness = 920f,
    )

    /** 松手回弹：Q 弹果冻过冲弹簧（自然回跃约 3.5%~4.5% 后丝滑归位）。 */
    fun <T> releaseBounceSpring() = spring<T>(
        dampingRatio = 0.48f,
        stiffness = 450f,
    )

    /** 主行动球与图标形变专用高活性果冻弹簧。 */
    fun <T> jellyBounceSpring() = spring<T>(
        dampingRatio = 0.44f,
        stiffness = 410f,
    )

    fun <T> pressSpring() = releaseBounceSpring<T>()

    /** 液态玻璃水滴弹性弹簧（轻盈Q弹、灵动回跃）。 */
    fun <T> liquidSpring() = spring<T>(
        dampingRatio = 0.56f,
        stiffness = 440f,
    )

    /** 柔雾毛玻璃拟态触感弹簧（温润微弹、扎实贴手）。 */
    fun <T> frostedSpring() = spring<T>(
        dampingRatio = 0.66f,
        stiffness = 430f,
    )

    fun <T> fluidSpring() = spring<T>(
        dampingRatio = 0.68f,
        stiffness = 420f,
    )

    fun <T> overlaySpring() = spring<T>(
        dampingRatio = 0.66f,
        stiffness = 480f,
    )

    fun <T> layoutSpring() = spring<T>(
        dampingRatio = 0.80f,
        stiffness = 380f,
    )
}

internal enum class NexoIconTone(
    val accent: Color,
    val darkAccent: Color,
) {
    MODEL(ColorOsIconPalette.CobaltBlueLight, ColorOsIconPalette.CobaltBlueDark),
    MEMORY(ColorOsIconPalette.WarmCoralLight, ColorOsIconPalette.WarmCoralDark),
    AUTOMATION(ColorOsIconPalette.SoftAmberLight, ColorOsIconPalette.SoftAmberDark),
    TOOL(ColorOsIconPalette.CobaltBlueLight, ColorOsIconPalette.CobaltBlueDark),
    SYSTEM(ColorOsIconPalette.LeafGreenLight, ColorOsIconPalette.LeafGreenDark),
    DATA(ColorOsIconPalette.WarmCoralLight, ColorOsIconPalette.WarmCoralDark),
    RISK(ColorOsIconPalette.CrimsonLight, ColorOsIconPalette.CrimsonDark),
}

@Composable
internal fun NexoIconTile(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tone: NexoIconTone = NexoIconTone.MODEL,
    accentColor: Color? = null,
    enabled: Boolean = true,
    size: Dp = if (LocalNexoSettingsVisuals.current) 24.dp else 38.dp,
    glyphSize: Dp = if (LocalNexoSettingsVisuals.current) 22.dp else 20.dp,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val inSettings = LocalNexoSettingsVisuals.current
    val appearance = LocalAppearanceSettings.current
    val isDark = themeTokens.isDark
    val rawAccent = accentColor ?: if (isDark) tone.darkAccent else tone.accent
    val calibratedAccent = remember(rawAccent, isDark) { resolveColorOsIconTint(rawAccent, isDark) }

    val userIconSize = appearance.iconSizeDp.coerceIn(18f, 30f).dp
    val cutoutColor = when {
        themeTokens.isGlass -> lerp(
            themeTokens.surface.canvas,
            themeTokens.surface.card.copy(alpha = 1f),
            themeTokens.glass.fillAlpha.coerceIn(0.35f, 0.92f),
        )
        isDark && appearance.pureBlackEnabled -> Color(0xFF14161D)
        else -> themeTokens.surface.card.copy(alpha = 1f)
    }

    val useCompactSettingsRowIcon = inSettings && size <= 30.dp
    if (useCompactSettingsRowIcon) {
        val containerSize = maxOf(26.dp, userIconSize + 2.dp)
        val effectiveGlyphSize = (userIconSize - 1.dp).coerceIn(18.dp, 28.dp)
        Box(
            modifier = modifier.size(containerSize),
            contentAlignment = Alignment.Center,
        ) {
            NexoDuotoneCanvasIcon(
                icon = icon,
                accent = calibratedAccent,
                size = effectiveGlyphSize,
                secondaryAlpha = appearance.iconSecondaryAlpha,
                cutoutColor = cutoutColor,
                enabled = enabled,
                style = appearance.iconStyle,
                vibrancy = appearance.iconVibrancy,
            )
        }
        return
    }

    // ColorOS File-Manager-style soft-tinted rounded squircle tile for category / hub / empty-state icons.
    val tileSize = if (!inSettings && size == 38.dp) 34.dp else size.coerceAtLeast(32.dp)
    val tileCorner = if (tileSize == 34.dp) 10.dp else (tileSize * 0.29f).coerceIn(9.dp, 14.dp)
    val tileShape = remember(tileCorner) { RoundedCornerShape(tileCorner) }
    val tileBgAlpha = (if (isDark) 0.16f else 0.12f) * if (enabled) 1f else 0.55f
    val resolvedGlyphSize = minOf(glyphSize, tileSize * 0.62f).coerceAtLeast(16.dp)
    val innerStyle = if (appearance.iconStyle == AppearanceIconStyle.CLASSIC_CRYSTAL_RELIEF) {
        AppearanceIconStyle.DUOTONE
    } else {
        appearance.iconStyle
    }

    Box(
        modifier = modifier
            .size(tileSize)
            .clip(tileShape)
            .background(calibratedAccent.copy(alpha = tileBgAlpha), tileShape),
        contentAlignment = Alignment.Center,
    ) {
        NexoDuotoneCanvasIcon(
            icon = icon,
            accent = calibratedAccent,
            size = resolvedGlyphSize,
            secondaryAlpha = appearance.iconSecondaryAlpha,
            cutoutColor = cutoutColor,
            enabled = enabled,
            style = innerStyle,
            vibrancy = appearance.iconVibrancy,
        )
    }
}

/**
 * 高清矢量图标原语：单层硬件加速渲染，避免双层重影发虚与多余离屏图层开销。
 */
@Composable
internal fun NexoSculptedIcon(
    icon: ImageVector,
    contentDescription: String?,
    tint: Color,
    size: Dp,
    modifier: Modifier = Modifier,
    shadowAlpha: Float = 0f,
) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier.size(size),
    )
}

internal enum class NexoStatusTone { Neutral, Positive, Warning, Danger }

private val NexoStatusPillShape = RoundedCornerShape(50)

@Composable
internal fun NexoStatusPill(
    text: String,
    modifier: Modifier = Modifier,
    tone: NexoStatusTone = NexoStatusTone.Neutral,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val dark = themeTokens.isDark
    val color = when (tone) {
        NexoStatusTone.Neutral -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        NexoStatusTone.Positive -> if (dark) NexoIconTone.SYSTEM.darkAccent else NexoIconTone.SYSTEM.accent
        NexoStatusTone.Warning -> if (dark) NexoIconTone.MEMORY.darkAccent else NexoIconTone.MEMORY.accent
        NexoStatusTone.Danger -> if (dark) NexoIconTone.RISK.darkAccent else NexoIconTone.RISK.accent
    }
    val container by animateColorAsState(
        targetValue = color.copy(alpha = if (dark) 0.16f else 0.10f),
        animationSpec = tween(NexoMotion.state, easing = FastOutSlowInEasing),
        label = "nexo-status-container",
    )
    val border by animateColorAsState(
        targetValue = color.copy(alpha = if (dark) 0.28f else 0.18f),
        animationSpec = tween(NexoMotion.state, easing = FastOutSlowInEasing),
        label = "nexo-status-border",
    )
    val shape = NexoStatusPillShape
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = NexoUiMetrics.statusMinHeight)
            .clip(shape)
            .background(container, shape)
            .border(themeTokens.border.hairlineWidth, border, shape)
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .semantics { contentDescription = text },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Crossfade(
                targetState = text,
                animationSpec = NexoMotion.standard(),
                label = "nexo-status-content",
            ) { current ->
                NexoSingleLineText(
                    text = current,
                    fontSize = NexoTypography.statusSize,
                    lineHeight = NexoTypography.statusLineHeight,
                    letterSpacing = themeTokens.typography.labelLetterSpacing,
                    fontWeight = FontWeight.Medium,
                    color = color,
                )
            }
        }
    }
}

@Composable
internal fun NexoInteractiveRow(
    interactionSource: MutableInteractionSource,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = NexoUiMetrics.rowMinHeight)
            .nexoPressScale(
                interactionSource = interactionSource,
                enabled = enabled,
                pressedScale = 0.968f,
                label = "nexo-row-press",
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/**
 * 全软件统一「物理按键下沉 + Q 弹果冻回跃」压感引擎（Modifier.Node 零空闲开销架构）：
 * 1. 空闲态零 Channel、零 LaunchedEffect、零 Animatable、零 MutableState、零离屏 graphicsLayer；
 * 2. 按下瞬间在 LayoutModifierNode 的图层阶段动态挂载 placeWithLayer 并懒分配 Animatable，
 *    回弹落位后立刻卸载图层，全过程 0 重组；
 * 3. 松手走低阻尼弹簧自然回跃归位，滚动取消时平滑复原不误触回弹。
 */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun Modifier.nexoPressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean,
    pressedScale: Float,
    label: String,
): Modifier {
    val appearance = LocalAppearanceSettings.current
    if (!appearance.pressFeedbackEnabled || !enabled) return this
    val tokens = LocalNexoDesignTokens.current
    val isClear = tokens.skin.isGlass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val resolvedScale = if (isClear) (pressedScale * 0.99f).coerceAtLeast(0.84f) else pressedScale
    return this.then(
        NexoPressScaleElement(
            interactionSource = interactionSource,
            pressedScale = resolvedScale,
            extraBouncy = isClear,
        ),
    )
}

/**
 * 面向自管点击组件（如设置页 ArrowPreference / SwitchPreference / 列表卡片）的无侵入式 Q 弹触感修饰器：
 * 通过 PointerInputModifierNode 在 `Initial` 通道同步旁路观测触摸事件（绝不消费事件、零空闲协程），
 * 采用 1.15x touchSlop 容错避免大拇指微移误取消；有效快点保底完成短促下压冲量与果冻回弹。
 */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun Modifier.nexoTactileBounce(
    enabled: Boolean = true,
    pressedScale: Float = 0.968f,
    scrollSafe: Boolean = true,
    label: String = "tactile-bounce",
): Modifier {
    val appearance = LocalAppearanceSettings.current
    if (!appearance.pressFeedbackEnabled || !enabled) return this
    val tokens = LocalNexoDesignTokens.current
    val isClear = tokens.skin.isGlass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    return this.then(
        NexoTactileBounceElement(
            pressedScale = pressedScale,
            scrollSafe = scrollSafe,
            extraBouncy = isClear,
        ),
    )
}

private data class NexoPressScaleElement(
    val interactionSource: InteractionSource,
    val pressedScale: Float,
    val extraBouncy: Boolean,
) : ModifierNodeElement<NexoPressScaleNode>() {
    override fun create(): NexoPressScaleNode = NexoPressScaleNode(
        interactionSource = interactionSource,
        pressedScale = pressedScale,
        extraBouncy = extraBouncy,
    )

    override fun update(node: NexoPressScaleNode) {
        node.updateParams(
            newSource = interactionSource,
            newPressedScale = pressedScale,
            newExtraBouncy = extraBouncy,
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "nexoPressScale"
        properties["pressedScale"] = pressedScale
        properties["extraBouncy"] = extraBouncy
    }
}

private data class NexoTactileBounceElement(
    val pressedScale: Float,
    val scrollSafe: Boolean,
    val extraBouncy: Boolean,
) : ModifierNodeElement<NexoTactileBounceNode>() {
    override fun create(): NexoTactileBounceNode = NexoTactileBounceNode(
        pressedScale = pressedScale,
        scrollSafe = scrollSafe,
        extraBouncy = extraBouncy,
    )

    override fun update(node: NexoTactileBounceNode) {
        node.pressedScale = pressedScale
        node.scrollSafe = scrollSafe
        node.extraBouncy = extraBouncy
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "nexoTactileBounce"
        properties["pressedScale"] = pressedScale
        properties["scrollSafe"] = scrollSafe
        properties["extraBouncy"] = extraBouncy
    }
}

private abstract class NexoTactilePressBaseNode(
    var pressedScale: Float,
    var extraBouncy: Boolean,
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {
    override val shouldAutoInvalidate: Boolean = false

    private var progress: Animatable<Float, AnimationVector1D>? = null
    private var isLayerActive: Boolean = false
    private var animJob: Job? = null
    private var pressDownTimeMs: Long = 0L
    private var activeSquish: Float = 0.032f

    protected fun triggerDown() {
        if (!isAttached) return
        val appearance = currentValueOf(LocalAppearanceSettings)
        val view = currentValueOf(LocalView)
        pressDownTimeMs = android.os.SystemClock.uptimeMillis()
        performNexoHaptic(view, appearance, NexoHapticEvent.TAP)
        val bounceMul = appearance.bounceIntensity.coerceIn(0f, 1.6f)
        animJob?.cancel()
        if (bounceMul <= 0.02f) return
        activeSquish = ((1f - pressedScale) * bounceMul).coerceIn(0.012f, 0.24f)
        val anim = progress ?: Animatable(0f).also { progress = it }
        if (!isLayerActive) {
            isLayerActive = true
            invalidatePlacement()
        }
        animJob = coroutineScope.launch {
            anim.animateTo(
                targetValue = 1f,
                animationSpec = NexoMotion.downPressSpring(),
            )
        }
    }

    protected fun triggerRelease() {
        if (!isAttached) return
        val appearance = currentValueOf(LocalAppearanceSettings)
        val view = currentValueOf(LocalView)
        val heldMs = android.os.SystemClock.uptimeMillis() - pressDownTimeMs
        val bounceMul = appearance.bounceIntensity.coerceIn(0f, 1.6f)
        val speedScale = appearance.animationSpeedScale.coerceIn(0.5f, 1.5f)
        animJob?.cancel()
        if (bounceMul <= 0.02f) {
            if (heldMs > 160L) {
                performNexoHaptic(view, appearance, NexoHapticEvent.LONG_PRESS)
            }
            deactivateLayer()
            return
        }
        activeSquish = ((1f - pressedScale) * bounceMul).coerceIn(0.012f, 0.24f)
        val anim = progress ?: Animatable(0f).also { progress = it }
        if (!isLayerActive) {
            isLayerActive = true
            invalidatePlacement()
        }
        val bouncy = extraBouncy
        animJob = coroutineScope.launch {
            if (anim.value < 0.78f) {
                anim.animateTo(
                    targetValue = 0.88f,
                    animationSpec = tween(
                        durationMillis = (38f / speedScale).toInt().coerceIn(22, 62),
                        easing = FastOutSlowInEasing,
                    ),
                )
            } else if (heldMs > 160L) {
                performNexoHaptic(view, appearance, NexoHapticEvent.LONG_PRESS)
            }
            val customDamping = (appearance.springDamping * if (bouncy) 0.92f else 1f).coerceIn(0.24f, 0.92f)
            val customStiffness = (appearance.springStiffness * speedScale).coerceIn(180f, 1100f)
            anim.animateTo(
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = customDamping,
                    stiffness = customStiffness,
                ),
            )
            deactivateLayer()
        }
    }

    protected fun triggerCancel() {
        animJob?.cancel()
        val anim = progress
        if (!isLayerActive && (anim == null || anim.value == 0f)) return
        if (!isAttached || anim == null) {
            deactivateLayer()
            return
        }
        animJob = coroutineScope.launch {
            anim.animateTo(
                targetValue = 0f,
                animationSpec = spring(dampingRatio = 0.88f, stiffness = 680f),
            )
            deactivateLayer()
        }
    }

    private fun deactivateLayer() {
        if (isLayerActive) {
            isLayerActive = false
            if (isAttached) invalidatePlacement()
        }
    }

    override fun onDetach() {
        animJob?.cancel()
        animJob = null
        isLayerActive = false
        progress = null
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        val minTravelPx = 0.6.dp.toPx()
        val maxTravelPx = 2.4.dp.toPx()
        val dpScale = density
        return layout(placeable.width, placeable.height) {
            val anim = progress
            if (!isLayerActive || anim == null) {
                placeable.place(0, 0)
            } else {
                val squish = activeSquish
                val travelPx = (squish * 20f * dpScale).coerceIn(minTravelPx, maxTravelPx)
                placeable.placeWithLayer(0, 0) {
                    val p = anim.value
                    scaleX = (1f - p * squish).coerceIn(0.76f, 1.12f)
                    scaleY = (1f - p * (squish * 1.08f)).coerceIn(0.74f, 1.14f)
                    translationY = p.coerceIn(-0.40f, 1f) * travelPx
                }
            }
        }
    }
}

private class NexoPressScaleNode(
    private var interactionSource: InteractionSource,
    pressedScale: Float,
    extraBouncy: Boolean,
) : NexoTactilePressBaseNode(pressedScale, extraBouncy) {
    private var collectJob: Job? = null

    override fun onAttach() {
        startCollecting()
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
        super.onDetach()
    }

    fun updateParams(
        newSource: InteractionSource,
        newPressedScale: Float,
        newExtraBouncy: Boolean,
    ) {
        pressedScale = newPressedScale
        extraBouncy = newExtraBouncy
        if (interactionSource !== newSource) {
            interactionSource = newSource
            if (isAttached) startCollecting()
        }
    }

    private fun startCollecting() {
        collectJob?.cancel()
        collectJob = coroutineScope.launch {
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> triggerDown()
                    is PressInteraction.Release -> triggerRelease()
                    is PressInteraction.Cancel -> triggerCancel()
                }
            }
        }
    }
}

private class NexoTactileBounceNode(
    pressedScale: Float,
    var scrollSafe: Boolean,
    extraBouncy: Boolean,
) : NexoTactilePressBaseNode(pressedScale, extraBouncy), PointerInputModifierNode {
    private var trackedPointerId: PointerId? = null
    private var downPosition: Offset = Offset.Zero

    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize,
    ) {
        if (pass != PointerEventPass.Initial) return
        val changes = pointerEvent.changes
        val activeId = trackedPointerId
        if (activeId == null) {
            for (i in changes.indices) {
                val change = changes[i]
                if (!change.previousPressed && change.pressed) {
                    trackedPointerId = change.id
                    downPosition = change.position
                    triggerDown()
                    return
                }
            }
        } else {
            var trackedChange: androidx.compose.ui.input.pointer.PointerInputChange? = null
            for (i in changes.indices) {
                val change = changes[i]
                if (change.id == activeId) {
                    trackedChange = change
                    break
                }
            }
            if (trackedChange == null || !trackedChange.pressed) {
                trackedPointerId = null
                triggerRelease()
                return
            }
            val slop = currentValueOf(LocalViewConfiguration).touchSlop * if (scrollSafe) 1.15f else 1.50f
            val dx = trackedChange.position.x - downPosition.x
            val dy = trackedChange.position.y - downPosition.y
            if (dx * dx + dy * dy > slop * slop) {
                trackedPointerId = null
                triggerCancel()
            }
        }
    }

    override fun onCancelPointerInput() {
        if (trackedPointerId != null) {
            trackedPointerId = null
            triggerCancel()
        }
    }

    override fun onDetach() {
        trackedPointerId = null
        super.onDetach()
    }
}

@Composable
internal fun rememberNexoInteractionSource(): MutableInteractionSource = remember { MutableInteractionSource() }

@Composable
internal fun nexoRippleIndication(): androidx.compose.foundation.Indication = rememberNexoPressIndication()

/**
 * Shared card finish: delegates to the unified Design System 2.0 optical surface.
 * Works consistently across both chat, tools, capability, and settings surfaces.
 */
@Composable
internal fun Modifier.nexoCardSurface(
    accent: Color = MiuixTheme.colorScheme.primary,
    cornerRadius: Dp = Dp.Unspecified,
): Modifier {
    val themeTokens = LocalNexoThemeTokens.current
    if (LocalNexoSettingsVisuals.current && !themeTokens.isGlass) return this
    val useThemeRadius = cornerRadius == Dp.Unspecified
    return nexoGlassSurface(
        cornerRadius = if (useThemeRadius) themeTokens.radius.card else cornerRadius,
        accent = accent,
        shadowElevation = themeTokens.elevation.cardShadow,
        scaleCorner = !useThemeRadius,
    )
}

/**
 * 光学画布氛围底色：
 * - 全透晶玻：在单次 `drawWithCache` 内绘制柔和流体光带与清澈明暗梯度，让透镜边缘产生真实折光感；
 * - 柔雾毛玻璃：在单次 `drawWithCache` 内布置温暖/主题柔光晕源，令前景磨砂卡片与弹窗真实透出背后漫射色彩。
 */
@Composable
internal fun Modifier.nexoPageAtmosphere(): Modifier {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val glass = tokens.skin.isGlass
    val atmosphereStrength = tokens.atmosphereIntensity
    val dark = colors.surface.luminance() < 0.42f
    if (dark && appearance.pureBlackEnabled) {
        return background(colors.background)
    }
    if (atmosphereStrength <= 0.02f ||
        appearance.performanceMode == io.github.mangi.nexo.data.model.AppearancePerformanceMode.ULTRA_SMOOTH
    ) {
        return background(colors.background)
    }
    if (LocalNexoSettingsVisuals.current && !glass && kotlin.math.abs(appearance.glassOpacityMultiplier - 1f) < 0.03f && atmosphereStrength <= 1.01f) {
        return background(colors.background)
    }
    val clear = glass && tokens.glassStyle == io.github.mangi.nexo.data.model.AppearanceGlassStyle.CLEAR
    val primary = colors.primary
    val secondary = colors.secondary
    val baseBg = colors.background
    val atmosphereMod = remember(dark, glass, clear, atmosphereStrength, primary, secondary, baseBg) {
        Modifier.drawWithCache {
            val topBg = if (dark) lerp(baseBg, Color.Black, 0.14f) else lerp(baseBg, Color.White, if (clear) 0.35f else 0.18f)
            val midBg = if (dark) lerp(baseBg, Color(0xFF1A202C), 0.16f) else lerp(baseBg, Color.White, if (clear) 0.72f else 0.50f)
            val botBg = if (dark) lerp(baseBg, Color.Black, 0.22f) else lerp(baseBg, Color(0xFFE2E8F0), 0.16f)
            val base = Brush.verticalGradient(listOf(topBg, midBg, botBg))
            val safeW = size.width.coerceAtLeast(1f)
            val safeH = size.height.coerceAtLeast(1f)
            val safeMin = size.minDimension.coerceAtLeast(1f)
            val firstCenter = Offset(safeW * 0.84f, safeH * 0.14f)
            val firstRadius = (safeMin * 0.72f).coerceAtLeast(1f)
            val firstAlpha = when {
                !glass -> (if (dark) 0.065f else 0.045f) * atmosphereStrength
                clear -> (if (dark) 0.105f else 0.068f) * atmosphereStrength
                else -> (if (dark) 0.095f else 0.060f) * atmosphereStrength
            }.coerceIn(0f, 0.26f)
            val firstGlow = Brush.radialGradient(
                listOf(primary.copy(alpha = firstAlpha), Color.Transparent),
                center = firstCenter,
                radius = firstRadius,
            )
            val secondCenter = Offset(safeW * 0.16f, safeH * 0.80f)
            val secondRadius = (safeMin * 0.70f).coerceAtLeast(1f)
            val secondColor = secondary
            val secondAlpha = when {
                !glass -> (if (dark) 0.055f else 0.038f) * atmosphereStrength
                clear -> (if (dark) 0.085f else 0.054f) * atmosphereStrength
                else -> (if (dark) 0.075f else 0.064f) * atmosphereStrength
            }.coerceIn(0f, 0.24f)
            val secondGlow = Brush.radialGradient(
                listOf(secondColor.copy(alpha = secondAlpha), Color.Transparent),
                center = secondCenter,
                radius = secondRadius,
            )
            onDrawWithContent {
                drawRect(base)
                if (firstAlpha > 0.004f) {
                    drawCircle(firstGlow, radius = firstRadius, center = firstCenter)
                }
                if (secondAlpha > 0.004f) {
                    drawCircle(secondGlow, radius = secondRadius, center = secondCenter)
                }
                drawContent()
            }
        }
    }
    return this.then(atmosphereMod)
}
