package io.github.mangi.nexo.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.AppearancePerformanceMode
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2UiStyle
import io.github.mangi.nexo.ui.screens.plugin2.parsePlugin2Color
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val ComposerActionButtonSize = 36.dp
internal val ComposerActionGlyphSize = 19.dp
internal val ComposerContextRingSize = 22.dp
internal val ComposerContextRingStroke = 2.4.dp
internal val ComposerSendButtonSize = 38.dp
internal val ComposerSendIconSize = 18.dp
internal val ComposerStopSquareSize = 11.dp
internal val ComposerActionGap = 4.dp

/**
 * 主会话与会议室共用的焦点输入底座：
 * 玻璃皮肤下启用真实背景采样与物理曲面折射，经典皮肤下采用微雕瓷面，
 * 投影、圆角曲率与透度均响应全局主题精调参数。
 */
@Composable
internal fun ConversationComposerSurface(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tokens = LocalNexoDesignTokens.current
    val themeTokens = LocalNexoThemeTokens.current
    val p2Style = LocalPlugin2UiStyle.current
    val appearance = LocalAppearanceSettings.current.normalized()
    val glass = tokens.skin.isGlass
    val baseRadius = p2Style?.chatInputRadius?.dp ?: themeTokens.radius.composer
    val scaledRadius = (baseRadius * tokens.cornerRadiusScale.coerceIn(0.80f, 1.20f)).coerceAtLeast(12.dp)
    val containerShape = remember(scaledRadius) { smoothShape(scaledRadius) }
    val shadowMul = appearance.shadowIntensity.coerceIn(0f, 1.8f)
    val customSurfaceBg = parsePlugin2Color(
        p2Style?.chatInputColor,
        MiuixTheme.colorScheme.primary,
        MiuixTheme.colorScheme.surface,
        MiuixTheme.colorScheme.onSurface,
    )
    val minHeightDp = p2Style?.chatInputMinHeight?.dp ?: 0.dp
    val surfaceModifier = if (customSurfaceBg != null) {
        val customShadowDp = p2Style?.chatInputShadow?.dp ?: if (glass) 3.dp else 2.dp
        val showCustomShadow = (p2Style?.chatInputShadow != null) ||
            (tokens.surfaceShadowEnabled && shadowMul > 0.02f && appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH)
        Modifier
            .then(
                if (showCustomShadow && customShadowDp > 0.dp) {
                    Modifier.shadow(
                        elevation = (customShadowDp.value * shadowMul).dp.coerceAtMost(5.dp),
                        shape = containerShape,
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = (themeTokens.elevation.ambientAlpha * shadowMul).coerceAtMost(0.32f)),
                        spotColor = Color.Black.copy(alpha = (themeTokens.elevation.spotAlpha * shadowMul).coerceAtMost(0.40f)),
                    )
                } else {
                    Modifier
                },
            )
            .clip(containerShape)
            .background(customSurfaceBg, containerShape)
    } else {
        Modifier.nexoGlassSurface(
            cornerRadius = scaledRadius,
            elevated = false,
            shadowElevation = p2Style?.chatInputShadow?.dp ?: if (glass) 3.dp else 2.dp,
            scaleCorner = false,
            refract = glass,
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(if (minHeightDp > 0.dp) Modifier.defaultMinSize(minHeight = minHeightDp) else Modifier)
            .then(surfaceModifier)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        content = content,
    )
}

@Composable
internal fun ComposerStopButton(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    NexoGlassIconButton(
        onClick = onClick,
        modifier = modifier,
        size = ComposerActionButtonSize,
        elevated = false,
    ) {
        NexoSculptedIcon(
            icon = Icons.Rounded.Stop,
            contentDescription = contentDescription,
            size = 18.dp,
            tint = MiuixTheme.colorScheme.onSurface,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ComposerSendButton(
    canSend: Boolean,
    isStreaming: Boolean,
    showPrimaryStop: Boolean,
    sendContentDescription: String,
    stopContentDescription: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val sendReadyPop = remember { Animatable(1f) }
    var prevCanSend by remember { mutableStateOf(canSend) }
    LaunchedEffect(canSend) {
        if (canSend && !prevCanSend) {
            sendReadyPop.snapTo(0.82f)
            sendReadyPop.animateTo(1f, NexoMotion.jellyBounceSpring())
        }
        prevCanSend = canSend
    }
    val fillColor = when {
        showPrimaryStop -> colors.onSurface
        canSend -> colors.primary
        dark -> colors.onSurface.copy(alpha = 0.13f)
        else -> colors.onSurface.copy(alpha = 0.08f)
    }
    val themeTokens = LocalNexoThemeTokens.current
    val borderColor = when {
        showPrimaryStop || canSend -> Color.Transparent
        else -> themeTokens.border.hairlineColor
    }
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(ComposerSendButtonSize)
            .nexoPressScale(
                interactionSource = interaction,
                enabled = isStreaming || canSend,
                pressedScale = 0.88f,
                label = "composer-send",
            )
            .graphicsLayer {
                val pop = sendReadyPop.value
                scaleX = pop
                scaleY = pop
            }
            .then(
                if (canSend || showPrimaryStop) {
                    Modifier.dropShadow(
                        shape = CircleShape,
                        shadow = Shadow(
                            radius = if (canSend && !showPrimaryStop) 6.dp else 5.dp,
                            color = if (canSend && !showPrimaryStop) colors.primary else Color.Black,
                            alpha = if (canSend && !showPrimaryStop) 0.22f else 0.15f,
                        ),
                    )
                } else Modifier,
            )
            .clip(CircleShape)
            .background(fillColor)
            .then(
                if (borderColor != Color.Transparent) {
                    Modifier.border(themeTokens.border.hairlineWidth, borderColor, CircleShape)
                } else Modifier,
            )
            .semantics { role = Role.Button }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                enabled = isStreaming || canSend,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = showPrimaryStop,
            transitionSpec = {
                (fadeIn(tween(130)) + scaleIn(NexoMotion.jellyBounceSpring(), initialScale = 0.65f))
                    .togetherWith(
                        fadeOut(tween(90)) +
                            scaleOut(tween(110), targetScale = 0.70f),
                    )
            },
            label = "send_stop_icon",
        ) { stopIcon ->
            if (stopIcon) {
                Box(
                    modifier = Modifier
                        .size(ComposerStopSquareSize)
                        .clip(smoothShape(3.dp))
                        .background(colors.surface)
                        .semantics { contentDescription = stopContentDescription },
                )
            } else {
                Icon(
                    imageVector = ConversationActionIcons.SendArrow,
                    contentDescription = sendContentDescription,
                    modifier = Modifier.size(ComposerSendIconSize),
                    tint = if (canSend) colors.onPrimary else colors.onSurfaceVariantSummary.copy(alpha = 0.48f),
                )
            }
        }
    }
}
