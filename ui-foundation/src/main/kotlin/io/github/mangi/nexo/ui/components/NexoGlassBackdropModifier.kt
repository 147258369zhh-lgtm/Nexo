package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.rememberGlassRenderPolicy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.application.api.AppearanceGlassStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import io.github.zhh_lgtm.nexo.ui.foundation.LocalAppearanceSettings
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoDesignTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoLensShader
import io.github.zhh_lgtm.nexo.ui.foundation.computeScaledLensUniforms
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurBlendMode
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.runtimeShaderEffect
import top.yukonga.miuix.kmp.blur.textureBlurEffect

/**
 * Shared live GPU backdrop blur + optical lens refraction modifier used by [nexoGlassSurface]
 * so chat bubbles, meeting cards, panels and popups all render with the same authentic Liquid Glass
 * material when a [LayerBackdrop] is provided.
 */
@Composable
fun Modifier.nexoLiveGlassBackdrop(
    backdrop: LayerBackdrop?,
    shape: Shape,
    scaledCorner: Dp,
    dark: Boolean,
    selected: Boolean,
    elevated: Boolean,
    refract: Boolean,
    intensity: Float = 1f,
): Modifier {
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val policy = rememberGlassRenderPolicy()
    if (!tokens.skin.isGlass || !policy.sampleBackdrop || backdrop == null || tokens.blurRadius <= 0.5.dp) {
        return this
    }
    val clear = tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val maxBlurCap = if (appearance.performanceMode == AppearancePerformanceMode.MAX_FIDELITY) 32f else 20f
    val boost = when {
        selected -> if (clear) 1.18f else 1.08f
        elevated -> if (clear) 1.08f else 1.04f
        else -> 1f
    }
    val effectiveAlpha = (tokens.glassAlpha * boost * intensity).coerceIn(0.03f, 0.90f)
    val blurColors = remember(clear, dark, effectiveAlpha, selected) {
        when {
            clear && !dark -> BlurColors(
                blendColors = listOf(
                    BlendColorEntry(Color.White.copy(alpha = (effectiveAlpha * 0.68f).coerceIn(0.16f, 0.48f)), BlurBlendMode.Screen),
                    BlendColorEntry(Color(0xFFFCFCFE).copy(alpha = (effectiveAlpha * 0.60f).coerceIn(0.28f, 0.64f)), BlurBlendMode.SrcOver),
                ),
                brightness = 0.045f,
                contrast = 0.92f,
                saturation = 1.18f,
            )
            clear && dark -> BlurColors(
                blendColors = listOf(
                    BlendColorEntry(Color(0xFF10131A).copy(alpha = (effectiveAlpha * 0.88f).coerceIn(0.08f, 0.74f)), BlurBlendMode.SrcOver),
                    BlendColorEntry(Color.White.copy(alpha = if (selected) 0.055f else 0.025f), BlurBlendMode.Screen),
                ),
                brightness = 0.012f,
                contrast = 0.98f,
                saturation = 1.18f,
            )
            !clear && !dark -> BlurColors(
                blendColors = listOf(
                    BlendColorEntry(Color.White.copy(alpha = (effectiveAlpha * 0.58f).coerceIn(0.20f, 0.56f)), BlurBlendMode.Screen),
                    BlendColorEntry(Color(0xFFF8F9FB).copy(alpha = (effectiveAlpha * 0.80f).coerceIn(0.38f, 0.84f)), BlurBlendMode.SrcOver),
                ),
                brightness = 0.040f,
                contrast = 0.94f,
                saturation = 1.14f,
            )
            else -> BlurColors(
                blendColors = listOf(
                    BlendColorEntry(Color(0xFF14161D).copy(alpha = (effectiveAlpha * 0.88f).coerceIn(0.10f, 0.84f)), BlurBlendMode.SrcOver),
                    BlendColorEntry(Color(0xFF282C36).copy(alpha = 0.10f), BlurBlendMode.Screen),
                ),
                brightness = 0.014f,
                contrast = 1.02f,
                saturation = 1.15f,
            )
        }
    }
    val quality = io.github.zhh_lgtm.nexo.ui.foundation.rememberGlassQuality()
    val blurMod = remember(
        quality,
        backdrop, shape, scaledCorner, dark, clear, policy.refract, refract,
        tokens.blurRadius, tokens.glassNoiseCoefficient, tokens.glassTint, maxBlurCap, blurColors,
    ) {
        Modifier
            .drawWithContent {
                if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                    drawContent()
                } else {
                    drawRoundRect(
                        tokens.glassTint.copy(alpha = if (dark) 0.84f else 0.88f),
                        cornerRadius = CornerRadius(scaledCorner.toPx()),
                    )
                    drawContent()
                }
            }
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    val strength = quality.value
                    val fullBlur = tokens.blurRadius.value.coerceIn(2f, maxBlurCap)
                    val blur = fullBlur * (0.55f + 0.45f * strength)
                    val noise = if (maxBlurCap <= 20f) tokens.glassNoiseCoefficient * 0.65f else tokens.glassNoiseCoefficient
                    textureBlurEffect(
                        blurRadiusX = blur,
                        blurRadiusY = blur,
                        noiseCoefficient = noise,
                        colors = blurColors,
                    )
                    if (policy.refract && clear && refract && strength > 0f && scaledCorner > 0.dp && size.width > 4f && size.height > 4f) {
                        val scaled = computeScaledLensUniforms(
                            widthPx = size.width,
                            heightPx = size.height,
                            paddingPx = padding,
                            radiusPx = scaledCorner.toPx(),
                            rimPx = 10.dp.toPx(),
                            bendPx = 3.2.dp.toPx() * strength,
                            downscaleFactor = downscaleFactor,
                        )
                        if (scaled != null) {
                            runtimeShaderEffect("nexo-lens-v2", NexoLensShader, "source") {
                                setFloatUniform("extent", scaled.extentWidth, scaled.extentHeight)
                                setFloatUniform("inset", scaled.inset)
                                setFloatUniform("radius", scaled.radius)
                                setFloatUniform("rim", scaled.rim)
                                setFloatUniform("bend", scaled.bend)
                            }
                        }
                    }
                },

            )
    }
    return this.then(blurMod)
}
