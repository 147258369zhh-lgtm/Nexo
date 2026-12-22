package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import io.github.zhh_lgtm.nexo.application.api.AppearanceGlassStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import io.github.zhh_lgtm.nexo.ui.foundation.LocalAppearanceSettings
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoDesignTokens
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 光学画布氛围底色：
 * - 全透晶玻：在单次 `drawWithCache` 内绘制柔和流体光带与清澈明暗梯度，让透镜边缘产生真实折光感；
 * - 柔雾毛玻璃：在单次 `drawWithCache` 内布置温暖/主题柔光晕源，令前景磨砂卡片与弹窗真实透出背后漫射色彩。
 */
@Composable
fun Modifier.nexoPageAtmosphere(): Modifier {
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
        appearance.performanceMode == io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode.ULTRA_SMOOTH
    ) {
        return background(colors.background)
    }
    if (LocalNexoSettingsVisuals.current && !glass && kotlin.math.abs(appearance.glassOpacityMultiplier - 1f) < 0.03f && atmosphereStrength <= 1.01f) {
        return background(colors.background)
    }
    val clear = glass && tokens.glassStyle == io.github.zhh_lgtm.nexo.application.api.AppearanceGlassStyle.CLEAR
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
