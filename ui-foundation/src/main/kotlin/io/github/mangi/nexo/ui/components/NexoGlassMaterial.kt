package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.rememberGlassRenderPolicy
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoBackdrop
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.ui.Alignment
import io.github.zhh_lgtm.nexo.ui.foundation.rememberNexoPressIndication
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import io.github.zhh_lgtm.nexo.application.api.AppearanceGlassStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import io.github.zhh_lgtm.nexo.ui.foundation.LocalAppearanceSettings
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoFieldCornerRadius
import io.github.zhh_lgtm.nexo.ui.foundation.nexoGlassShadow
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.basic.SliderColors
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.SwitchColors
import top.yukonga.miuix.kmp.basic.SwitchDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.unit.dp

fun Dp.scaledNexoCorner(scale: Float): Dp = (this * scale).coerceAtLeast(4.dp)

/** 统一光学表面修饰器：玻璃模式启用实时采样模糊，经典模式为纯实色瓷感表面。 */
@Composable
fun Modifier.nexoGlassSurface(
    cornerRadius: Dp = 18.dp,
    accent: Color = MiuixTheme.colorScheme.primary,
    elevated: Boolean = false,
    selected: Boolean = false,
    shadowElevation: Dp = 3.dp,
    scaleCorner: Boolean = true,
    backdrop: LayerBackdrop? = LocalNexoBackdrop.current,
    refract: Boolean = false,
    canvasUnderlay: Color = Color.Transparent,
): Modifier {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val themeTokens = LocalNexoThemeTokens.current
    val appearance = LocalAppearanceSettings.current
    val glass = tokens.skin.isGlass
    val clear = glass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val dark = colors.surface.luminance() < 0.42f
    val borderMul = tokens.borderIntensity
    val scaledRadius = if (scaleCorner) cornerRadius.scaledNexoCorner(tokens.cornerRadiusScale) else cornerRadius.coerceAtLeast(4.dp)
    val shape = remember(scaledRadius) { androidx.compose.foundation.shape.RoundedCornerShape(scaledRadius) }
    val shadowMul = appearance.shadowIntensity.coerceIn(0f, 1.8f)
    val allowShadow = tokens.surfaceShadowEnabled &&
        shadowMul > 0.02f &&
        appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH &&
        shadowElevation > 0.dp
    val hardwareAccelerated = LocalView.current.isHardwareAccelerated

    if (!glass) {
        val topFill = when {
            selected -> accent.copy(alpha = if (dark) 0.16f else 0.09f)
            dark && appearance.pureBlackEnabled -> if (elevated) Color(0xFF14161D) else Color(0xFF0E1016)
            dark -> if (elevated) themeTokens.surface.cardElevated else themeTokens.surface.card
            else -> themeTokens.surface.card
        }
        val botFill = when {
            selected -> accent.copy(alpha = if (dark) 0.10f else 0.055f)
            dark && appearance.pureBlackEnabled -> if (elevated) Color(0xFF101218) else Color(0xFF0A0C11)
            dark -> if (elevated) Color(0xFF1A1D26) else Color(0xFF14171F)
            elevated -> themeTokens.surface.cardElevated
            else -> Color(0xFFFBFCFE)
        }
        val outerColor = if (selected) {
            accent.copy(alpha = ((if (dark) 0.44f else 0.32f) * borderMul.coerceAtLeast(0.35f)).coerceIn(0f, 0.85f))
        } else {
            themeTokens.border.hairlineColor
        }
        val topBevel = themeTokens.border.specularTop.copy(
            alpha = (themeTokens.border.specularTop.alpha * (if (dark) 0.85f else 0.45f)).coerceIn(0f, 0.50f),
        )
        val classicMod = remember(
            allowShadow, shadowElevation, shadowMul, shape, themeTokens,
            topFill, botFill, scaledRadius, borderMul, outerColor, topBevel, selected,
        ) {
            Modifier
                .then(
                    if (allowShadow) {
                        Modifier.shadow(
                            elevation = (shadowElevation.value * shadowMul).dp.coerceAtMost(5.dp),
                            shape = shape,
                            clip = false,
                            ambientColor = Color.Black.copy(alpha = (themeTokens.elevation.ambientAlpha * shadowMul).coerceAtMost(0.32f)),
                            spotColor = Color.Black.copy(alpha = (themeTokens.elevation.spotAlpha * shadowMul).coerceAtMost(0.40f)),
                        )
                    } else Modifier,
                )
                .clip(shape)
                .drawWithCache {
                    val faceBrush = Brush.verticalGradient(listOf(topFill, botFill))
                    val radiusPx = scaledRadius.toPx().coerceAtMost(size.minDimension * 0.5f)
                    val cr = CornerRadius(radiusPx)
                    val outerPx = (themeTokens.border.hairlineWidth.value * borderMul.coerceIn(0.6f, 1.35f)).dp.toPx()
                    val halfOuter = outerPx * 0.5f
                    val outerCr = CornerRadius((radiusPx - halfOuter).coerceAtLeast(0f))
                    val outerTopLeft = Offset(halfOuter, halfOuter)
                    val outerSize = Size((size.width - outerPx).coerceAtLeast(0f), (size.height - outerPx).coerceAtLeast(0f))
                    val outerStroke = Stroke(width = outerPx)
                    onDrawWithContent {
                        drawRoundRect(faceBrush, cornerRadius = cr)
                        drawContent()
                        if (outerColor.alpha > 0.005f) {
                            drawRoundRect(
                                color = outerColor,
                                topLeft = outerTopLeft,
                                size = outerSize,
                                cornerRadius = outerCr,
                                style = outerStroke,
                            )
                        }
                    }
                }
        }
        return this.then(classicMod)
    }

    val policy = rememberGlassRenderPolicy()
    val hasLiveBackdrop = policy.sampleBackdrop && backdrop != null && tokens.blurRadius > 0.5.dp
    val baseFillAlpha = themeTokens.glass.fillAlpha
    val effectiveAlpha = when {
        hasLiveBackdrop -> (baseFillAlpha * if (clear) 0.18f else 0.24f).coerceIn(0.02f, 0.28f)
        selected -> (baseFillAlpha + if (clear) 0.08f else 0.06f).coerceIn(0.12f, 0.94f)
        elevated -> (baseFillAlpha + if (clear) 0.06f else 0.05f).coerceIn(0.10f, 0.94f)
        else -> baseFillAlpha.coerceIn(0.08f, 0.94f)
    }
    val topAlpha = (effectiveAlpha + if (hasLiveBackdrop) 0.04f else if (clear) 0.05f else 0.07f).coerceIn(0.04f, 0.96f)
    val botAlpha = (effectiveAlpha * 0.85f).coerceIn(0.02f, 0.92f)
    val baseFill = if (selected) accent.copy(alpha = if (dark) 0.20f else 0.10f) else Color.Transparent
    val topFill = (if (dark) (if (clear) Color(0xFF1D2230) else Color(0xFF212635)) else Color.White).copy(alpha = topAlpha)
    val botFill = (if (dark) (if (clear) Color(0xFF131722) else Color(0xFF161A26)) else (if (clear) Color(0xFFF9FAFD) else Color(0xFFF5F7FB))).copy(alpha = botAlpha)

    val outerHairline = if (selected) {
        accent.copy(alpha = ((if (dark) 0.54f else 0.40f) * borderMul.coerceAtLeast(0.4f)).coerceIn(0f, 0.92f))
    } else {
        themeTokens.border.hairlineColor
    }
    val rimTop = if (selected) {
        accent.copy(alpha = ((if (dark) 0.62f else 0.48f) * borderMul.coerceAtLeast(0.4f)).coerceIn(0f, 0.92f))
    } else {
        themeTokens.border.specularTop
    }
    val rimMid = themeTokens.border.specularMid
    val rimBot = themeTokens.border.specularBottom
    val liveBlurMod = if (hasLiveBackdrop) {
        Modifier.nexoLiveGlassBackdrop(backdrop, shape, scaledRadius, dark, selected, elevated, refract)
    } else Modifier

    val shadowQuality = io.github.zhh_lgtm.nexo.ui.foundation.rememberGlassQuality()
    val glassMod = remember(
        shadowQuality, hardwareAccelerated, allowShadow, shadowElevation, shadowMul, shape, selected, accent, themeTokens,
        topFill, botFill, baseFill, canvasUnderlay, borderMul, rimTop, rimMid, rimBot, outerHairline, scaledRadius, liveBlurMod,
    ) {
        Modifier
            .then(
                if (allowShadow) {
                    Modifier.nexoGlassShadow(
                        cornerRadius = scaledRadius,
                        quality = shadowQuality,
                        shadow = top.yukonga.miuix.kmp.material.GlassShadow(
                            color = if (selected) accent.copy(alpha = 0.16f) else Color.Black.copy(alpha = (themeTokens.elevation.spotAlpha * shadowMul).coerceAtMost(0.42f)),
                            offsetX = 0f, offsetY = shadowElevation.value * 0.75f,
                            radius = (shadowElevation.value * 14f).coerceIn(24f, 80f), dispersion = 0.5f,
                        ),
                        hardwareAccelerated = hardwareAccelerated,
                    )
                } else Modifier,
            )
            .then(liveBlurMod)
            .clip(shape)
            .drawWithCache {
                val safeW = size.width.coerceAtLeast(1f)
                val safeH = size.height.coerceAtLeast(1f)
                val diagonalGlass = Brush.linearGradient(
                    listOf(topFill, botFill),
                    start = Offset.Zero,
                    end = Offset(safeW * 0.85f, safeH),
                )
                val sheenAlpha = (themeTokens.border.topSheenAlpha * borderMul.coerceIn(0.35f, 1.35f)).coerceIn(0f, 0.28f)
                val topSheen = Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = sheenAlpha), Color.Transparent),
                    startY = 0f,
                    endY = (safeH * 0.36f).coerceAtLeast(1f),
                )
                val specularStroke = Brush.linearGradient(
                    listOf(rimTop, outerHairline, rimBot),
                    start = Offset.Zero,
                    end = Offset(safeW, safeH),
                )
                val radiusPx = scaledRadius.toPx().coerceAtMost(size.minDimension * 0.5f)
                val cr = CornerRadius(radiusPx)
                val strokeScale = borderMul.coerceIn(0.55f, 1.35f)
                val strokePx = (maxOf(themeTokens.border.hairlineWidth.value, themeTokens.glass.specularWidth.value) * strokeScale)
                    .dp.toPx().coerceAtMost(0.90.dp.toPx())
                val halfStroke = strokePx * 0.5f
                val strokeCr = CornerRadius((radiusPx - halfStroke).coerceAtLeast(0f))
                val strokeTopLeft = Offset(halfStroke, halfStroke)
                val strokeSize = Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f))
                val strokeStyle = Stroke(width = strokePx)
                onDrawWithContent {
                    if (canvasUnderlay.alpha > 0f) drawRoundRect(canvasUnderlay, cornerRadius = cr)
                    drawRoundRect(diagonalGlass, cornerRadius = cr)
                    drawRoundRect(topSheen, cornerRadius = cr)
                    if (selected) drawRoundRect(baseFill, cornerRadius = cr)
                    drawContent()
                    if (borderMul > 0.02f) {
                        drawRoundRect(
                            brush = specularStroke,
                            topLeft = strokeTopLeft,
                            size = strokeSize,
                            cornerRadius = strokeCr,
                            style = strokeStyle,
                        )
                    }
                }
            }
    }
    return this.then(glassMod)
}

/**
 * 交互控件专用光学胶囊层（晶玻锐利边缘透镜 / 柔雾浮起毛玻璃 / 经典微雕瓷键）：
 * 采用 0.60dp 精密切边替代过粗白环，同时联动全局透度、高光锐度与圆角曲率。
 */
@Composable
fun Modifier.nexoControlSurface(
    cornerRadius: Dp = 19.dp,
    accent: Color = MiuixTheme.colorScheme.primary,
    elevated: Boolean = true,
    selected: Boolean = false,
    pressed: Boolean = false,
    shadowElevation: Dp = if (elevated) 1.5.dp else 0.dp,
    scaleCorner: Boolean = true,
): Modifier {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val glass = tokens.skin.isGlass
    val clear = glass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val dark = colors.surface.luminance() < 0.42f
    val opacityMul = appearance.glassOpacityMultiplier
    val borderMul = tokens.borderIntensity
    val scaledRadius = if (scaleCorner) cornerRadius.scaledNexoCorner(tokens.cornerRadiusScale) else cornerRadius.coerceAtLeast(4.dp)
    val shape = remember(scaledRadius) { androidx.compose.foundation.shape.RoundedCornerShape(scaledRadius) }
    val classicAlpha = 1f

    val topFill = when {
        selected && glass -> if (dark) accent.copy(alpha = 0.28f) else accent.copy(alpha = 0.15f)
        selected -> colors.primary.copy(alpha = if (dark) 0.20f else 0.12f)
        !glass && elevated -> (if (dark) Color(0xFF282B36) else Color.White).copy(alpha = classicAlpha)
        !glass -> (if (dark) Color(0xFF21242E) else Color(0xFFF5F6FA)).copy(alpha = classicAlpha)
        elevated -> if (dark) {
            Color(0xFF252833).copy(alpha = ((if (clear) 0.38f else 0.66f) * opacityMul).coerceIn(0.08f, 0.95f))
        } else {
            Color.White.copy(alpha = ((if (clear) 0.52f else 0.80f) * opacityMul).coerceIn(0.10f, 0.96f))
        }
        else -> if (dark) {
            Color(0xFF1F222C).copy(alpha = ((if (clear) 0.32f else 0.58f) * opacityMul).coerceIn(0.08f, 0.92f))
        } else {
            Color(0xFFF9FAFC).copy(alpha = ((if (clear) 0.44f else 0.70f) * opacityMul).coerceIn(0.10f, 0.94f))
        }
    }
    val midFill = when {
        selected || !glass -> topFill
        elevated -> if (dark) {
            Color(0xFF1E212B).copy(alpha = ((if (clear) 0.30f else 0.58f) * opacityMul).coerceIn(0.06f, 0.93f))
        } else {
            Color(0xFFFAFAFC).copy(alpha = ((if (clear) 0.42f else 0.72f) * opacityMul).coerceIn(0.08f, 0.94f))
        }
        else -> if (dark) {
            Color(0xFF1A1D26).copy(alpha = ((if (clear) 0.26f else 0.54f) * opacityMul).coerceIn(0.06f, 0.91f))
        } else {
            Color(0xFFF4F5F8).copy(alpha = ((if (clear) 0.36f else 0.64f) * opacityMul).coerceIn(0.08f, 0.92f))
        }
    }
    val botFill = when {
        selected && glass -> if (dark) accent.copy(alpha = 0.18f) else accent.copy(alpha = 0.09f)
        selected -> colors.primary.copy(alpha = if (dark) 0.14f else 0.08f)
        !glass && elevated -> (if (dark) Color(0xFF21242D) else Color(0xFFF6F7FB)).copy(alpha = classicAlpha)
        !glass -> (if (dark) Color(0xFF1C1E27) else Color(0xFFECEFF4)).copy(alpha = classicAlpha)
        elevated -> if (dark) {
            Color(0xFF181B24).copy(alpha = ((if (clear) 0.32f else 0.60f) * opacityMul).coerceIn(0.06f, 0.93f))
        } else {
            Color(0xFFF4F5F8).copy(alpha = ((if (clear) 0.44f else 0.72f) * opacityMul).coerceIn(0.08f, 0.94f))
        }
        else -> if (dark) {
            Color(0xFF161922).copy(alpha = ((if (clear) 0.28f else 0.56f) * opacityMul).coerceIn(0.06f, 0.91f))
        } else {
            Color(0xFFEEEFF3).copy(alpha = ((if (clear) 0.38f else 0.66f) * opacityMul).coerceIn(0.08f, 0.92f))
        }
    }
    val pressWash = if (pressed) {
        if (dark) Color.White.copy(alpha = 0.12f) else accent.copy(alpha = 0.09f)
    } else {
        Color.Transparent
    }
    val outerHairline = when {
        selected -> accent.copy(alpha = ((if (dark) 0.54f else 0.40f) * borderMul.coerceAtLeast(0.35f)).coerceIn(0f, 1f))
        dark -> Color.White.copy(alpha = ((if (elevated) 0.15f else 0.11f) * borderMul).coerceIn(0f, 0.75f))
        elevated -> Color(0xFF475569).copy(alpha = ((if (clear) 0.14f else 0.11f) * borderMul).coerceIn(0f, 0.65f))
        else -> Color(0xFF64748B).copy(alpha = (0.10f * borderMul).coerceIn(0f, 0.55f))
    }
    val innerRimTop = when {
        selected -> Color.White.copy(alpha = ((if (dark) 0.40f else 0.88f) * borderMul.coerceAtLeast(0.35f)).coerceIn(0f, 1f))
        dark -> Color.White.copy(alpha = ((if (pressed) 0.34f else if (elevated) 0.26f else 0.14f) * borderMul).coerceIn(0f, 0.9f))
        else -> Color.White.copy(alpha = ((if (pressed) 0.96f else 0.82f) * borderMul).coerceIn(0f, 1f))
    }
    val innerRimMid = Color.White.copy(alpha = ((if (dark) 0.04f else (if (clear) 0.14f else 0.18f)) * borderMul).coerceIn(0f, 0.7f))
    val innerRimBot = when {
        selected -> accent.copy(alpha = ((if (dark) 0.24f else 0.18f) * borderMul).coerceIn(0f, 0.8f))
        dark -> Color.White.copy(alpha = ((if (clear) 0.11f else 0.05f) * borderMul).coerceIn(0f, 0.6f))
        else -> Color.White.copy(alpha = ((if (clear) 0.36f else 0.22f) * borderMul).coerceIn(0f, 0.8f))
    }

    val effectiveElevation = when {
        !tokens.surfaceShadowEnabled -> 0.dp
        appearance.performanceMode == AppearancePerformanceMode.ULTRA_SMOOTH -> 0.dp
        pressed -> 0.dp
        !elevated -> 0.dp
        else -> shadowElevation.coerceAtMost(2.5.dp)
    }

    val controlMod = remember(
        effectiveElevation, shape, selected, accent, dark, topFill, midFill, botFill,
        innerRimTop, innerRimMid, innerRimBot, scaledRadius, glass, elevated, pressWash, borderMul, outerHairline,
    ) {
        Modifier
            .then(
                if (effectiveElevation > 0.dp) {
                    Modifier.shadow(
                        elevation = effectiveElevation,
                        shape = shape,
                        clip = false,
                        ambientColor = if (selected) accent.copy(alpha = 0.10f) else Color.Black.copy(alpha = if (dark) 0.20f else 0.032f),
                        spotColor = if (selected) accent.copy(alpha = 0.14f) else Color.Black.copy(alpha = if (dark) 0.24f else 0.046f),
                    )
                } else {
                    Modifier
                },
            )
            .clip(shape)
            .drawWithCache {
                val safeW = size.width.coerceAtLeast(1f)
                val safeH = size.height.coerceAtLeast(1f)
                val face = Brush.linearGradient(
                    listOf(topFill, midFill, botFill),
                    start = Offset.Zero,
                    end = Offset(safeW * 0.85f, safeH),
                )
                val rim = Brush.linearGradient(
                    listOf(
                        if (glass && !selected) innerRimTop else outerHairline,
                        outerHairline,
                        if (glass && !selected) innerRimBot else outerHairline,
                    ),
                    start = Offset.Zero,
                    end = Offset(safeW, safeH),
                )
                val radiusPx = scaledRadius.toPx().coerceAtMost(size.minDimension * 0.5f)
                val cr = CornerRadius(radiusPx)
                val strokePx = (if (selected) 0.75.dp else if (glass && elevated) 0.65.dp else 0.55.dp).toPx()
                val halfStroke = strokePx * 0.5f
                val strokeCr = CornerRadius((radiusPx - halfStroke).coerceAtLeast(0f))
                val strokeTopLeft = Offset(halfStroke, halfStroke)
                val strokeSize = Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f))
                val strokeStyle = Stroke(width = strokePx)
                onDrawWithContent {
                    drawRoundRect(face, cornerRadius = cr)
                    if (pressWash != Color.Transparent) {
                        drawRoundRect(pressWash, cornerRadius = cr)
                    }
                    drawContent()
                    if (borderMul > 0.02f || selected) {
                        // 按钮单层精确贴合描边，消除双环细线分层与圆角处无法吻合的问题。
                        drawRoundRect(
                            brush = rim,
                            topLeft = strokeTopLeft,
                            size = strokeSize,
                            cornerRadius = strokeCr,
                            style = strokeStyle,
                        )
                    }
                }
            }
    }
    return this.then(controlMod)
}

/**
 * 内嵌小图标按钮的轻盈光晕表面：
 * 常态下完全通透无框（杜绝在卡片和输入栏上打出一排灰色镂空洞），
 * 仅在选中（selected）或手指按下（pressed）瞬间浮现柔和液态圆晕。
 */
@Composable
fun Modifier.nexoEmbeddedIconSurface(
    cornerRadius: Dp,
    accent: Color = MiuixTheme.colorScheme.primary,
    selected: Boolean = false,
    pressed: Boolean = false,
): Modifier {
    if (!selected && !pressed) return this
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    val shape = remember(cornerRadius) { androidx.compose.foundation.shape.RoundedCornerShape(cornerRadius) }
    val fill = when {
        selected && pressed -> accent.copy(alpha = if (dark) 0.30f else 0.18f)
        selected -> accent.copy(alpha = if (dark) 0.22f else 0.12f)
        dark -> Color.White.copy(alpha = 0.11f)
        else -> accent.copy(alpha = 0.09f)
    }
    val border = when {
        selected -> accent.copy(alpha = if (dark) 0.42f else 0.28f)
        dark -> Color.White.copy(alpha = 0.14f)
        else -> accent.copy(alpha = 0.16f)
    }
    return this
        .clip(shape)
        .background(fill, shape)
        .border(width = 0.5.dp, color = border, shape = shape)
}

/**
 * 全软件统一的输入域内凹材质（SearchBar、单行/多行文本域、下拉槽、密码框等）：
 * 与浮起卡片形成清晰「外凸 / 内凹」正负空间对比：顶缘带细微内暗影线，底缘带清晰镜面高光唇线。
 */
@Composable
fun Modifier.nexoFieldSurface(
    cornerRadius: Dp = 14.dp,
    focused: Boolean = false,
    accent: Color = MiuixTheme.colorScheme.primary,
    scaleCorner: Boolean = true,
    fillColorOverride: Color = Color.Unspecified,
): Modifier {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val glass = tokens.skin.isGlass
    val clear = glass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val dark = colors.surface.luminance() < 0.42f
    val opacityMul = appearance.glassOpacityMultiplier
    val borderMul = tokens.borderIntensity
    val scaledRadius = if (scaleCorner) {
        resolveNexoFieldCornerRadius(cornerRadius, tokens.cornerRadiusScale, appearance.inputCornerScale)
    } else {
        cornerRadius.coerceAtLeast(4.dp)
    }
    val shape = remember(scaledRadius) { androidx.compose.foundation.shape.RoundedCornerShape(scaledRadius) }
    val classicAlpha = 1f
    val fill = when {
        !glass && fillColorOverride != Color.Unspecified -> fillColorOverride.copy(alpha = classicAlpha)
        !glass -> (if (dark) Color(0xFF12141B) else Color(0xFFF6F7FA)).copy(alpha = classicAlpha)
        clear -> if (dark) {
            Color(0xFF0E1016).copy(alpha = (0.38f * opacityMul).coerceIn(0.10f, 0.84f))
        } else {
            Color.White.copy(alpha = (0.48f * opacityMul).coerceIn(0.12f, 0.90f))
        }
        else -> if (dark) {
            Color(0xFF0C0E14).copy(alpha = (0.50f * opacityMul).coerceIn(0.14f, 0.88f))
        } else {
            Color(0xFFEDF0F5).copy(alpha = (0.52f * opacityMul).coerceIn(0.14f, 0.90f))
        }
    }
    val topBorder = when {
        focused -> accent.copy(alpha = 0.88f)
        !glass -> if (dark) Color.Black.copy(alpha = 0.36f) else Color(0xFF0F172A).copy(alpha = (0.09f * borderMul.coerceAtLeast(0.4f)).coerceIn(0f, 0.35f))
        clear -> if (dark) Color.Black.copy(alpha = 0.32f) else Color(0xFF334155).copy(alpha = (0.14f * borderMul.coerceAtLeast(0.35f)).coerceIn(0f, 0.45f))
        else -> if (dark) Color.Black.copy(alpha = 0.38f) else Color(0xFF334155).copy(alpha = (0.12f * borderMul.coerceAtLeast(0.35f)).coerceIn(0f, 0.42f))
    }
    val botBorder = when {
        focused -> accent.copy(alpha = 0.88f)
        !glass -> if (dark) Color.White.copy(alpha = (0.11f * borderMul).coerceIn(0f, 0.4f)) else Color.White.copy(alpha = (0.90f * borderMul).coerceIn(0f, 1f))
        clear -> if (dark) Color.White.copy(alpha = (0.18f * borderMul).coerceIn(0f, 0.6f)) else Color.White.copy(alpha = (0.76f * borderMul).coerceIn(0f, 1f))
        else -> if (dark) Color.White.copy(alpha = (0.13f * borderMul).coerceIn(0f, 0.5f)) else Color.White.copy(alpha = (0.68f * borderMul).coerceIn(0f, 1f))
    }
    val strokeW = ((if (focused) 1.35f else 0.75f) * appearance.inputBorderScale.coerceIn(0.45f, 1.75f)).dp
    val fieldMod = remember(shape, scaledRadius, strokeW, topBorder, botBorder, fill, focused, borderMul) {
        Modifier
            .clip(shape)
            .drawWithCache {
                val radiusPx = scaledRadius.toPx().coerceAtMost(size.minDimension * 0.5f)
                val cr = CornerRadius(radiusPx)
                val sw = strokeW.toPx()
                val inset = sw * 0.5f
                val innerCr = CornerRadius((radiusPx - inset).coerceAtLeast(0f))
                val rimBrush = Brush.verticalGradient(listOf(topBorder, botBorder))
                val rimTopLeft = Offset(inset, inset)
                val rimSize = Size(
                    (size.width - sw).coerceAtLeast(0f),
                    (size.height - sw).coerceAtLeast(0f),
                )
                val rimStroke = Stroke(width = sw)
                onDrawWithContent {
                    drawRoundRect(fill, cornerRadius = cr)
                    drawContent()
                    if (focused || borderMul > 0.02f) {
                        drawRoundRect(
                            brush = rimBrush,
                            topLeft = rimTopLeft,
                            size = rimSize,
                            cornerRadius = innerCr,
                            style = rimStroke,
                        )
                    }
                }
            }
    }
    return this.then(fieldMod)
}

/**
 * 全软件统一的玻璃 Switch 质感配置（内凹半透明滑槽 + 晶莹浮起白球）。
 */
@Composable
fun nexoGlassSwitchColors(
    accent: Color = MiuixTheme.colorScheme.primary,
): SwitchColors {
    val tokens = LocalNexoDesignTokens.current
    if (!tokens.skin.isGlass) return SwitchDefaults.switchColors()
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    val clear = tokens.glassStyle == AppearanceGlassStyle.CLEAR
    return SwitchDefaults.switchColors(
        checkedThumbColor = Color.White,
        uncheckedThumbColor = Color.White.copy(alpha = if (dark) 0.90f else 0.98f),
        disabledCheckedThumbColor = Color.White.copy(alpha = 0.65f),
        disabledUncheckedThumbColor = Color.White.copy(alpha = 0.45f),
        checkedTrackColor = accent.copy(alpha = when { clear && dark -> 0.68f; clear -> 0.72f; dark -> 0.76f; else -> 0.80f }),
        uncheckedTrackColor = when {
            clear && dark -> Color.White.copy(alpha = 0.16f)
            clear -> Color(0xFF64748B).copy(alpha = 0.22f)
            dark -> Color.White.copy(alpha = 0.18f)
            else -> Color(0xFF64748B).copy(alpha = 0.24f)
        },
    )
}

/**
 * 全软件统一的玻璃 Slider 质感配置（半透明凹槽 + 高亮填充轨 + 浮起白球滑块）。
 */
@Composable
fun nexoGlassSliderColors(
    accent: Color = MiuixTheme.colorScheme.primary,
): SliderColors {
    val tokens = LocalNexoDesignTokens.current
    if (!tokens.skin.isGlass) return SliderDefaults.sliderColors()
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.42f
    val clear = tokens.glassStyle == AppearanceGlassStyle.CLEAR
    return SliderDefaults.sliderColors(
        foregroundColor = accent.copy(alpha = if (clear) 0.82f else 0.86f),
        disabledForegroundColor = accent.copy(alpha = 0.36f),
        backgroundColor = when {
            clear && dark -> Color.White.copy(alpha = 0.16f)
            clear -> Color(0xFF64748B).copy(alpha = 0.18f)
            dark -> Color.White.copy(alpha = 0.18f)
            else -> Color(0xFF64748B).copy(alpha = 0.20f)
        },
        disabledBackgroundColor = Color(0xFF64748B).copy(alpha = 0.10f),
        thumbColor = Color.White,
        disabledThumbColor = Color.White.copy(alpha = 0.56f),
    )
}

@Composable
fun GlassIconSurface(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    size: Dp,
    cornerRadius: Dp,
    selected: Boolean,
    elevated: Boolean,
    accent: Color,
    shadowElevation: Dp,
    interaction: MutableInteractionSource,
    feedback: Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    // 顶栏/底栏本身已通过实时采样或大气渲染提供透底，小圆形图标按钮直接采用光学透镜表层即可，
    // 既能避免在 38dp 小尺寸下触发多重 GPU 模糊 FBO 与降采样错位，又与记事本按钮视觉完全一致。
    val surfaceMod = if (elevated) {
        Modifier.nexoControlSurface(
            cornerRadius = cornerRadius, accent = accent, elevated = true,
            selected = selected, pressed = false,
            shadowElevation = if (enabled) shadowElevation else 0.dp,
            scaleCorner = false,
        )
    } else {
        Modifier.nexoEmbeddedIconSurface(
            cornerRadius = cornerRadius, accent = accent, selected = selected, pressed = false,
        )
    }
    Box(
        modifier = modifier
            .size(size)
            .then(feedback)
            .then(surfaceMod)
            .clickable(
                interactionSource = interaction, indication = rememberNexoPressIndication(), enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Button, onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) { content() }
}
