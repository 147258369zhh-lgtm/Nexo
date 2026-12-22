package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.rememberGlassRenderPolicy
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoBackdrop
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Immutable
internal data class ChatStreamMetrics(
    val bubbleStyle: String,
    val bubbleOpacity: Float,
    val itemVerticalPadding: Dp,
    val bubbleHorizontalPadding: Dp,
    val bubbleVerticalPadding: Dp,
    val showReplyMetrics: Boolean,
    val hasWallpaper: Boolean,
)

internal fun resolveChatStreamMetrics(
    appearance: AppearanceSettings,
    assistantOverlay: Boolean,
): ChatStreamMetrics {
    val normalized = appearance.normalized()
    val (itemV, padH, padV) = when (normalized.chatDensity) {
        "COMPACT" -> Triple(if (assistantOverlay) 2.dp else 4.dp, if (assistantOverlay) 10.dp else 13.dp, if (assistantOverlay) 6.dp else 8.dp)
        "AIRY" -> Triple(if (assistantOverlay) 6.dp else 12.dp, if (assistantOverlay) 14.dp else 19.dp, if (assistantOverlay) 10.dp else 15.dp)
        else -> Triple(if (assistantOverlay) 4.dp else 8.dp, if (assistantOverlay) 12.dp else 16.dp, if (assistantOverlay) 8.dp else 12.dp)
    }
    return ChatStreamMetrics(
        bubbleStyle = normalized.chatBubbleStyle,
        bubbleOpacity = normalized.chatBubbleOpacity,
        itemVerticalPadding = itemV,
        bubbleHorizontalPadding = padH,
        bubbleVerticalPadding = padV,
        showReplyMetrics = normalized.chatShowReplyMetrics,
        hasWallpaper = normalized.wallpaperKind != "NONE",
    )
}

@Composable
internal fun rememberUserBubbleShape(
    bubbleStyle: String,
    isEditing: Boolean,
    cornerRadiusScale: Float,
    pluginBubbleRadius: Float?,
): Shape = remember(bubbleStyle, isEditing, cornerRadiusScale, pluginBubbleRadius) {
    if (pluginBubbleRadius != null) {
        smoothShape(pluginBubbleRadius.dp)
    } else when (bubbleStyle) {
        "CARD" -> smoothShape(14.dp.scaledNexoCorner(cornerRadiusScale))
        "MINIMAL" -> smoothShape(11.dp.scaledNexoCorner(cornerRadiusScale))
        else -> if (kotlin.math.abs(cornerRadiusScale - 1f) < 0.01f) {
            NexoSmoothShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = if (isEditing) 20.dp else 7.dp, bottomStart = 20.dp)
        } else {
            smoothShape(20.dp.scaledNexoCorner(cornerRadiusScale))
        }
    }
}

@Composable
internal fun Modifier.chatUserBubbleSurface(
    metrics: ChatStreamMetrics,
    shape: Shape,
    assistantOverlay: Boolean,
    overlayBubbleColor: Color,
    customBubbleBg: Color?,
    opacityMul: Float,
): Modifier {
    val tokens = LocalNexoDesignTokens.current
    val themeTokens = LocalNexoThemeTokens.current
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val glass = tokens.skin.isGlass
    val clear = glass && tokens.glassStyle == AppearanceGlassStyle.CLEAR
    val borderMul = tokens.borderIntensity
    val bubbleAlpha = metrics.bubbleOpacity

    if (assistantOverlay) {
        val overlayShape = remember(tokens.cornerRadiusScale) {
            smoothShape(14.dp.scaledNexoCorner(tokens.cornerRadiusScale))
        }
        return this
            .clip(overlayShape)
            .background(overlayBubbleColor.copy(alpha = bubbleAlpha))
    }
    if (customBubbleBg != null) {
        return this
            .clip(shape)
            .background(customBubbleBg.copy(alpha = (customBubbleBg.alpha * bubbleAlpha).coerceIn(0.20f, 1f)), shape)
    }
    val userCorner = when (metrics.bubbleStyle) {
        "CARD" -> 14.dp
        "MINIMAL" -> 11.dp
        else -> 20.dp
    }
    return when (metrics.bubbleStyle) {
        "MINIMAL" -> if (glass) {
            this.nexoGlassSurface(cornerRadius = userCorner, accent = colors.primary, elevated = false, selected = true, shadowElevation = 1.dp, refract = true)
        } else {
            this.clip(shape).background(colors.primary.copy(alpha = if (dark) 0.22f else 0.12f), shape)
        }
        "CARD" -> if (glass) {
            this.nexoGlassSurface(cornerRadius = userCorner, elevated = true, shadowElevation = 2.dp, refract = true)
        } else {
            this
                .clip(shape)
                .background(colors.surfaceContainer, shape)
                .border(
                    width = themeTokens.border.hairlineWidth.coerceAtLeast(0.75.dp),
                    color = themeTokens.border.hairlineColor.copy(alpha = (themeTokens.border.hairlineColor.alpha * 1.45f).coerceIn(0.10f, 0.45f)),
                    shape = shape,
                )
        }
        else -> if (glass) {
            val stageBackdrop = LocalNexoBackdrop.current
            val policy = rememberGlassRenderPolicy()
            val hasLiveBackdrop = policy.sampleBackdrop && stageBackdrop != null && tokens.blurRadius > 0.5.dp
            val scaledCorner = userCorner.scaledNexoCorner(tokens.cornerRadiusScale)
            val liveBlurMod = if (hasLiveBackdrop) {
                Modifier.nexoLiveGlassBackdrop(
                    backdrop = stageBackdrop,
                    shape = shape,
                    scaledCorner = scaledCorner,
                    dark = dark,
                    selected = false,
                    elevated = true,
                    refract = true,
                    intensity = bubbleAlpha,
                )
            } else Modifier
            val bubbleBrush = remember(dark, clear, opacityMul, bubbleAlpha, colors.primary, hasLiveBackdrop) {
                val liveScale = if (hasLiveBackdrop) 0.26f else 1f
                if (dark) {
                    Brush.linearGradient(
                        listOf(
                            Color(0xFF202533).copy(alpha = ((if (clear) 0.42f else 0.64f) * opacityMul * bubbleAlpha * liveScale).coerceIn(0.05f, 0.94f)),
                            colors.primary.copy(alpha = ((if (clear) 0.16f else 0.22f) * opacityMul * bubbleAlpha * liveScale).coerceIn(0.04f, 0.45f)),
                        ),
                    )
                } else {
                    Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = ((if (clear) 0.56f else 0.76f) * opacityMul * bubbleAlpha * liveScale).coerceIn(0.06f, 0.96f)),
                            Color(0xFFF6F7FB).copy(alpha = ((if (clear) 0.42f else 0.66f) * opacityMul * bubbleAlpha * liveScale).coerceIn(0.05f, 0.94f)),
                        ),
                    )
                }
            }
            val specularBrush = remember(themeTokens.border.specularTop, themeTokens.border.hairlineColor) {
                Brush.verticalGradient(listOf(themeTokens.border.specularTop, themeTokens.border.hairlineColor))
            }
            this
                .then(liveBlurMod)
                .clip(shape)
                .background(bubbleBrush, shape)
                .then(if (borderMul > 0.02f) Modifier.border(themeTokens.glass.specularWidth, specularBrush, shape) else Modifier)
        } else {
            // Classic mode: pure solid bubble surface (zero fake half-transparency).
            this
                .clip(shape)
                .background(colors.surfaceContainerHigh, shape)
                .then(if (borderMul > 0.02f) Modifier.border(themeTokens.border.hairlineWidth, themeTokens.border.hairlineColor, shape) else Modifier)
        }
    }
}

@Composable
internal fun Modifier.chatAgentReplyContainer(
    metrics: ChatStreamMetrics,
    assistantOverlay: Boolean,
): Modifier {
    if (assistantOverlay) return this
    val themeTokens = LocalNexoThemeTokens.current
    val designTokens = LocalNexoDesignTokens.current
    val colors = MiuixTheme.colorScheme
    val isGlass = designTokens.skin.isGlass
    return when (metrics.bubbleStyle) {
        "CARD" -> if (isGlass) {
            this
                .nexoGlassSurface(cornerRadius = 16.dp, elevated = false, shadowElevation = 2.dp, refract = false)
                .padding(horizontal = metrics.bubbleHorizontalPadding, vertical = metrics.bubbleVerticalPadding)
        } else {
            val cardShape = remember(designTokens.cornerRadiusScale) {
                smoothShape(16.dp.scaledNexoCorner(designTokens.cornerRadiusScale))
            }
            this
                .clip(cardShape)
                .background(colors.surfaceContainer, cardShape)
                .border(themeTokens.border.hairlineWidth.coerceAtLeast(0.6.dp), themeTokens.border.hairlineColor, cardShape)
                .padding(horizontal = metrics.bubbleHorizontalPadding, vertical = metrics.bubbleVerticalPadding)
        }
        "SOFT" -> if (metrics.hasWallpaper) {
            if (isGlass) {
                this
                    .nexoGlassSurface(cornerRadius = 18.dp, elevated = false, shadowElevation = 1.5.dp, refract = false)
                    .padding(horizontal = metrics.bubbleHorizontalPadding, vertical = metrics.bubbleVerticalPadding)
            } else {
                val softShape = remember(designTokens.cornerRadiusScale) {
                    smoothShape(18.dp.scaledNexoCorner(designTokens.cornerRadiusScale))
                }
                this
                    .clip(softShape)
                    .background(colors.surfaceContainer, softShape)
                    .border(themeTokens.border.hairlineWidth, themeTokens.border.hairlineColor, softShape)
                    .padding(horizontal = metrics.bubbleHorizontalPadding, vertical = metrics.bubbleVerticalPadding)
            }
        } else {
            this
        }
        else -> this // "MINIMAL": frameless editorial stream
    }
}
