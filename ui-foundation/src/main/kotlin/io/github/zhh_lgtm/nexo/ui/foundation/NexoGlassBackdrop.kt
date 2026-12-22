package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Dp
import io.github.zhh_lgtm.nexo.application.api.AppearanceGlassStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurBlendMode
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.ProgressiveBlur
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.progressiveTextureBlurEffect
import top.yukonga.miuix.kmp.blur.runtimeShaderEffect
import top.yukonga.miuix.kmp.blur.textureBlurEffect
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.unit.dp

/** 光学实时采样玻璃背景层（CLEAR 全透晶玻 / FROSTED 柔雾毛玻璃）。 */
@Composable
fun NexoGlassBackdrop(
    modifier: Modifier = Modifier,
    backdrop: LayerBackdrop? = LocalNexoBackdrop.current,
    cornerRadius: Dp = 20.dp,
    selected: Boolean = false,
    refract: Boolean = true,
    progressive: Boolean = false,
    intensity: Float = 1f,
    scaleCorner: Boolean = true,
    frostedDialog: Boolean = false,
) {
    val tokens = LocalNexoDesignTokens.current
    val appearance = LocalAppearanceSettings.current
    val policy = rememberGlassRenderPolicy()
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val clear = tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val scaledCorner = if (cornerRadius > 0.dp) {
        if (scaleCorner) (cornerRadius.value * tokens.cornerRadiusScale).dp else cornerRadius
    } else {
        0.dp
    }
    val borderScale = tokens.borderIntensity
    val maxBlurCap = if (appearance.performanceMode == AppearancePerformanceMode.MAX_FIDELITY) 32f else 20f
    val effectiveAlpha = when {
        selected -> (tokens.glassAlpha * if (clear) 1.24f else 1.10f).coerceIn(0.03f, 0.92f)
        else -> tokens.glassAlpha.coerceIn(0.02f, 0.92f)
    }
    val shape = remember(scaledCorner) { androidx.compose.foundation.shape.RoundedCornerShape(scaledCorner) }
    val blurColors = remember(clear, dark, effectiveAlpha, selected, intensity) {
        when {
            clear && !dark -> BlurColors(
                blendColors = listOf(
                    BlendColorEntry(
                        Color.White.copy(alpha = (effectiveAlpha * 0.72f * intensity).coerceIn(0.16f, 0.50f)),
                        BlurBlendMode.Screen,
                    ),
                    BlendColorEntry(
                        Color(0xFFFCFCFE).copy(alpha = (effectiveAlpha * 0.64f * intensity).coerceIn(0.28f, 0.66f)),
                        BlurBlendMode.SrcOver,
                    ),
                ),
                brightness = 0.045f,
                contrast = 0.92f,
                saturation = 1.18f,
            )
            clear && dark -> BlurColors(
                blendColors = listOf(
                    BlendColorEntry(
                        Color(0xFF101218).copy(alpha = (effectiveAlpha * 0.92f * intensity).coerceIn(0.08f, 0.74f)),
                        BlurBlendMode.SrcOver,
                    ),
                    BlendColorEntry(
                        Color.White.copy(alpha = (if (selected) 0.06f else 0.028f) * intensity.coerceAtMost(1.05f)),
                        BlurBlendMode.Screen,
                    ),
                ),
                brightness = 0.012f,
                contrast = 0.98f,
                saturation = 1.20f,
            )
            !clear && !dark -> BlurColors(
                blendColors = listOf(
                    BlendColorEntry(
                        Color.White.copy(alpha = (effectiveAlpha * 0.60f * intensity).coerceIn(0.20f, 0.58f)),
                        BlurBlendMode.Screen,
                    ),
                    BlendColorEntry(
                        Color(0xFFF8F9FB).copy(alpha = (effectiveAlpha * 0.82f * intensity).coerceIn(0.38f, 0.84f)),
                        BlurBlendMode.SrcOver,
                    ),
                ),
                brightness = 0.040f,
                contrast = 0.94f,
                saturation = 1.14f,
            )
            else -> BlurColors(
                blendColors = listOf(
                    BlendColorEntry(
                        Color(0xFF14161D).copy(alpha = (effectiveAlpha * 0.90f * intensity).coerceIn(0.10f, 0.86f)),
                        BlurBlendMode.SrcOver,
                    ),
                    BlendColorEntry(
                        Color(0xFF282C36).copy(alpha = 0.11f * intensity.coerceAtMost(1.05f)),
                        BlurBlendMode.Screen,
                    ),
                ),
                brightness = 0.016f,
                contrast = 1.02f,
                saturation = 1.16f,
            )
        }
    }

    val quality = io.github.zhh_lgtm.nexo.ui.foundation.rememberGlassQuality()
    val mask = if (frostedDialog) {
        val sampling = policy.sampleBackdrop && backdrop != null && tokens.blurRadius > 0.5.dp
        colors.surface.copy(alpha = frostedSurfaceMaskAlpha(sampling, appearance.dialogOpacityMultiplier))
    } else null
    val material = remember(
        quality,
        policy, backdrop, shape, scaledCorner, clear, dark, effectiveAlpha, selected,
        tokens.glassTint, tokens.blurRadius, tokens.glassNoiseCoefficient, borderScale, maxBlurCap,
        colors.primary, blurColors, progressive, refract, mask,
    ) {
        val rimLightTop = Color.White.copy(
            alpha = (when { clear && !dark -> 0.82f; clear && dark -> 0.36f; !dark -> 0.68f; else -> 0.22f } * borderScale).coerceIn(0f, 1f),
        )
        val rimLightMid = Color.White.copy(alpha = ((if (dark) 0.03f else 0.10f) * borderScale).coerceIn(0f, 0.45f))
        val rimLightBottom = Color.White.copy(
            alpha = (when { clear && !dark -> 0.36f; clear && dark -> 0.14f; !dark -> 0.20f; else -> 0.07f } * borderScale).coerceIn(0f, 0.85f),
        )
        val outerHairline = when {
            selected -> colors.primary.copy(alpha = ((if (dark) 0.42f else 0.28f) * borderScale.coerceAtLeast(0.35f)).coerceIn(0f, 0.85f))
            dark -> Color.White.copy(alpha = ((if (clear) 0.11f else 0.08f) * borderScale).coerceIn(0f, 0.40f))
            else -> Color(0xFF0F172A).copy(alpha = ((if (clear) 0.08f else 0.065f) * borderScale).coerceIn(0f, 0.30f))
        }
        val topSheenAlpha = when { dark && clear -> 0.065f; dark -> 0.038f; clear -> 0.14f; else -> 0.11f }

        if (policy.sampleBackdrop && backdrop != null && tokens.blurRadius > 0.5.dp) {
            Modifier.drawWithContent {
                if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                    drawContent()
                } else {
                    drawRoundRect(
                        tokens.glassTint.copy(alpha = if (dark) 0.84f else 0.88f),
                        cornerRadius = CornerRadius(scaledCorner.toPx()),
                    )
                }
            }.drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                progressiveGradient = if (progressive) ProgressiveBlur.Top.copy(curve = 2.0f) else null,
                effects = {
                    val strength = quality.value
                    val fullBlur = tokens.blurRadius.value.coerceIn(2f, maxBlurCap)
                    val blur = fullBlur * (0.55f + 0.45f * strength)
                    val noise = if (maxBlurCap <= 20f) tokens.glassNoiseCoefficient * 0.65f else tokens.glassNoiseCoefficient
                    if (progressive) {
                        progressiveTextureBlurEffect(
                            blurRadiusX = blur,
                            blurRadiusY = blur,
                            gradient = ProgressiveBlur.Top.copy(curve = 2.0f),
                            noiseCoefficient = noise,
                            colors = blurColors,
                        )
                    } else {
                        textureBlurEffect(
                            blurRadiusX = blur,
                            blurRadiusY = blur,
                            noiseCoefficient = noise,
                            colors = blurColors,
                        )
                    }
                    if (policy.refract && clear && refract && strength > 0f && scaledCorner > 0.dp && size.width > 4f && size.height > 4f) {
                        val scaled = computeScaledLensUniforms(
                            widthPx = size.width,
                            heightPx = size.height,
                            paddingPx = padding,
                            radiusPx = scaledCorner.toPx(),
                            rimPx = 10.5.dp.toPx(),
                            bendPx = 3.6.dp.toPx() * strength,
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
            ).drawWithCache {
                val safeW = size.width.coerceAtLeast(1f)
                val safeH = size.height.coerceAtLeast(1f)
                val radiusPx = scaledCorner.toPx().coerceAtMost(size.minDimension * 0.5f)
                val cr = CornerRadius(radiusPx)
                val sheenBrush = Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = topSheenAlpha), Color.Transparent),
                    startY = 0f,
                    endY = (safeH * 0.38f).coerceAtLeast(1f),
                )
                val strokeW = ((if (clear) 0.72f else 0.65f) * borderScale.coerceIn(0.6f, 1.35f)).dp.toPx()
                val halfStroke = strokeW * 0.5f
                val strokeCr = CornerRadius((radiusPx - halfStroke).coerceAtLeast(0f))
                val rimBrush = if (scaledCorner > 0.dp && borderScale > 0.02f) {
                    Brush.linearGradient(
                        listOf(rimLightTop, outerHairline, rimLightBottom),
                        start = Offset.Zero,
                        end = Offset(safeW, safeH),
                    )
                } else {
                    null
                }
                val strokeTopLeft = Offset(halfStroke, halfStroke)
                val strokeSize = Size((size.width - strokeW).coerceAtLeast(0f), (size.height - strokeW).coerceAtLeast(0f))
                val strokeStyle = Stroke(width = strokeW)
                onDrawWithContent {
                    drawContent()
                    // 遮罩位于采样层和镜面高光之间，保持边缘光泽并减轻底图对文字的干扰。
                    if (mask != null) drawRoundRect(mask, cornerRadius = cr)
                    drawRoundRect(sheenBrush, cornerRadius = cr)
                    if (rimBrush != null) {
                        // 单层精确内缩圆角描边：外沿严格贴合 clip 曲线，消除双层细线分离错位。
                        drawRoundRect(
                            brush = rimBrush,
                            topLeft = strokeTopLeft,
                            size = strokeSize,
                            cornerRadius = strokeCr,
                            style = strokeStyle,
                        )
                    }
                }
            }
        } else {
            val fallbackBase = (effectiveAlpha + if (clear) 0.10f else 0.12f).coerceIn(0.14f, 0.88f)
            val staticTop = (if (dark) Color(0xFF1D2028) else Color.White).copy(alpha = (fallbackBase + if (dark) 0.05f else 0.06f).coerceAtMost(0.92f))
            val staticBot = (if (dark) Color(0xFF12141B) else Color(0xFFF4F5F8)).copy(alpha = fallbackBase)
            Modifier
                .clip(shape)
                .drawWithCache {
                    val safeW = size.width.coerceAtLeast(1f)
                    val safeH = size.height.coerceAtLeast(1f)
                    val fillBrush = Brush.verticalGradient(listOf(staticTop, staticBot))
                    val rimBrush = Brush.linearGradient(
                        listOf(rimLightTop, rimLightMid, rimLightBottom),
                        start = Offset.Zero,
                        end = Offset(safeW, safeH),
                    )
                    val radiusPx = scaledCorner.toPx().coerceAtMost(size.minDimension * 0.5f)
                    val cr = CornerRadius(radiusPx)
                    val strokeW = (0.68f * borderScale.coerceIn(0.6f, 1.35f)).dp.toPx()
                    val halfStroke = strokeW * 0.5f
                    val strokeCr = CornerRadius((radiusPx - halfStroke).coerceAtLeast(0f))
                    val strokeTopLeft = Offset(halfStroke, halfStroke)
                    val strokeSize = Size((size.width - strokeW).coerceAtLeast(0f), (size.height - strokeW).coerceAtLeast(0f))
                    val strokeStyle = Stroke(width = strokeW)
                    val unifiedRimBrush = Brush.linearGradient(
                        listOf(rimLightTop, outerHairline, rimLightBottom),
                        start = Offset.Zero,
                        end = Offset(safeW, safeH),
                    )
                    onDrawWithContent {
                        drawRoundRect(fillBrush, cornerRadius = cr)
                        drawContent()
                        if (mask != null) drawRoundRect(mask, cornerRadius = cr)
                        if (scaledCorner > 0.dp && borderScale > 0.02f) {
                            drawRoundRect(
                                brush = unifiedRimBrush,
                                topLeft = strokeTopLeft,
                                size = strokeSize,
                                cornerRadius = strokeCr,
                                style = strokeStyle,
                            )
                        }
                    }
                }
        }
    }
    Box(modifier.then(material))
}
