package io.github.mangi.nexo.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Pets
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.AppearanceDividerInset
import io.github.mangi.nexo.data.model.AppearanceFontFamily
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearancePerformanceMode
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.appearance.AppearanceStudioTab
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.app.NexoThemeTokens
import io.github.mangi.nexo.ui.components.ChatWallpaperLayer
import io.github.mangi.nexo.ui.components.LocalNexoSettingsVisuals
import io.github.mangi.nexo.ui.components.NexoCleanSquareSans
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoDengXianSc
import io.github.mangi.nexo.ui.components.NexoGeometricSans
import io.github.mangi.nexo.ui.components.NexoHarmonySansSc
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoMonospace
import io.github.mangi.nexo.ui.components.NexoNotoSansSc
import io.github.mangi.nexo.ui.components.NexoOppoSans
import io.github.mangi.nexo.ui.components.NexoPetMascot
import io.github.mangi.nexo.ui.components.NexoPetMood
import io.github.mangi.nexo.ui.components.hasActiveChatWallpaper
import io.github.mangi.nexo.ui.components.nexoPageAtmosphere
import io.github.mangi.nexo.ui.components.scaledNexoCorner
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoLocalThemePreview
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoButtonCornerRadius
import io.github.zhh_lgtm.nexo.ui.foundation.resolveNexoFieldCornerRadius
import java.util.Calendar
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 局部作用域 100% 实时同步预览舞台：
 * 通过 [NexoLocalThemePreview] 基于 [appearance] 独立实时计算主题色板、皮肤材质、字阶、圆角与设计 Token，
 * 不改动宿主 Activity 状态栏且零延迟同步壁纸、时钟、小宠物、气泡、卡片边距/分割线与控件几何参数。
 */
@Composable
internal fun AppearanceLivePreviewStage(
    appearance: AppearanceSettings,
    activeTab: AppearanceStudioTab,
    lastAdjustedHint: String,
    compact: Boolean,
    onToggleCompact: () -> Unit,
    onResetAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    NexoLocalThemePreview(
        appearance = appearance,
        resolveFontFamily = ::previewFontFamilyForAppearance,
        applyInterfaceScale = false,
    ) {
        val colors = MiuixTheme.colorScheme
        val designTokens = LocalNexoDesignTokens.current
        val themeTokens = LocalNexoThemeTokens.current
        val dark = themeTokens.isDark
        val accent = colors.primary
        val stageRadius = 20.dp.scaledNexoCorner(designTokens.cornerRadiusScale)
        val stageShape = remember(stageRadius) { smoothShape(stageRadius) }
        val hasRealWallpaper = hasActiveChatWallpaper(appearance)
        val awaitingImagePick = !hasRealWallpaper &&
            (appearance.wallpaperKind == "IMAGE" || appearance.wallpaperKind == "ANIMATED")

        val stageBorderColor = if (themeTokens.isGlass) {
            themeTokens.border.specularTop.copy(alpha = (themeTokens.border.specularTop.alpha * 0.75f).coerceIn(0.10f, 0.72f))
        } else {
            themeTokens.border.hairlineColor.copy(alpha = (themeTokens.border.hairlineColor.alpha * 1.8f).coerceIn(0.08f, 0.45f))
        }
        val sectionGap = (5.5f * appearance.cardSpacingScale.coerceIn(0.6f, 1.6f)).coerceIn(3.5f, 9f).dp
        val sampleGlassBackdrop = themeTokens.isGlass && io.github.mangi.nexo.ui.components.rememberGlassRenderPolicy().sampleBackdrop
        val previewBackdrop = if (sampleGlassBackdrop) rememberLayerBackdrop() else null
        val showDialogFocusPreview = !compact && (
            lastAdjustedHint.contains("弹窗") || lastAdjustedHint.contains("遮罩") || lastAdjustedHint.contains("切边")
        )

        Box(
            modifier = modifier
                .fillMaxWidth()
                .clip(stageShape)
                .border(width = 0.75.dp, color = stageBorderColor, shape = stageShape),
        ) {
            // Capture wallpaper/atmosphere in a live LayerBackdrop so glass blur/opacity/refraction sliders are 100% visible!
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .then(
                        if (hasRealWallpaper) {
                            Modifier.background(themeTokens.surface.canvas)
                        } else {
                            Modifier.nexoPageAtmosphere()
                        },
                    )
                    .then(
                        if (previewBackdrop != null) Modifier.layerBackdrop(previewBackdrop)
                        else Modifier,
                    ),
            ) {
                if (hasRealWallpaper) {
                    ChatWallpaperLayer(
                        isConversationEmpty = true,
                        renderClock = false,
                        appearanceOverride = appearance,
                        modifier = Modifier.matchParentSize(),
                    )
                } else if (awaitingImagePick) {
                    val placeholderBrush = remember(accent, colors.secondary, dark) {
                        Brush.linearGradient(
                            listOf(
                                accent.copy(alpha = if (dark) 0.30f else 0.16f),
                                colors.secondary.copy(alpha = if (dark) 0.24f else 0.14f),
                                Color.Transparent,
                            ),
                        )
                    }
                    Box(modifier = Modifier.matchParentSize().background(placeholderBrush))
                }
            }

            CompositionLocalProvider(
                io.github.mangi.nexo.ui.components.LocalNexoBackdrop provides previewBackdrop,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(sectionGap),
                ) {
                    PreviewStageHeader(
                        activeTab = activeTab,
                        lastAdjustedHint = lastAdjustedHint,
                        compact = compact,
                        hasWallpaper = hasRealWallpaper,
                        dark = dark,
                        onToggleCompact = onToggleCompact,
                        onResetAll = onResetAll,
                    )

                    AnimatedVisibility(visible = !compact) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(sectionGap),
                        ) {
                            MiniChatLivePreviewBody(
                                appearance = appearance,
                                themeTokens = themeTokens,
                                dark = dark,
                            )
                            if (activeTab == AppearanceStudioTab.WALLPAPER_PET) {
                                MiniPetAndWallpaperStrip(
                                    appearance = appearance,
                                    themeTokens = themeTokens,
                                    dark = dark,
                                )
                            } else {
                                MiniUiCraftAndControlsCard(
                                    appearance = appearance,
                                    themeTokens = themeTokens,
                                    dark = dark,
                                )
                            }
                        }
                    }
                }

                // When actively adjusting dialog opacity/corner/dim/border sliders, show a real floating mini dialog + dim scrim!
                if (showDialogFocusPreview) {
                    val dimAlpha = appearance.dialogDimAmount.coerceIn(0.08f, 0.75f)
                    val dlgCorner = (appearance.dialogCornerRadiusDp * 0.62f).coerceIn(10f, 24f).dp
                    val dlgShape = remember(dlgCorner) { smoothShape(dlgCorner) }
                    val dlgOp = appearance.dialogOpacityMultiplier.coerceIn(0.25f, 1.45f)
                    val dlgBorderMul = appearance.dialogBorderIntensity.coerceIn(0f, 1.8f)
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(Color.Black.copy(alpha = if (dark) (dimAlpha * 1.15f).coerceIn(0.10f, 0.85f) else dimAlpha)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.76f)
                                .clip(dlgShape),
                        ) {
                            if (themeTokens.isGlass) {
                                io.github.mangi.nexo.ui.components.NexoGlassBackdrop(
                                    modifier = Modifier.matchParentSize(),
                                    backdrop = previewBackdrop,
                                    cornerRadius = dlgCorner,
                                    selected = true,
                                    refract = true,
                                    intensity = (0.94f * dlgOp).coerceIn(0.18f, 1.45f),
                                    scaleCorner = false,
                                )
                            } else {
                                val baseFill = if (dark) Color(0xFF1C1E26) else Color.White
                                val fillA = if (dlgOp >= 0.99f) 1f else dlgOp.coerceIn(0.25f, 1f)
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .background(baseFill.copy(alpha = fillA), dlgShape)
                                        .then(
                                            if (dlgBorderMul > 0.02f) {
                                                Modifier.border(
                                                    width = (0.7f * dlgBorderMul.coerceIn(0.5f, 1.6f)).dp,
                                                    color = (if (dark) Color.White else Color(0xFF0F172A))
                                                        .copy(alpha = (0.14f * dlgBorderMul).coerceIn(0f, 0.55f)),
                                                    shape = dlgShape,
                                                )
                                            } else Modifier,
                                        ),
                                )
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = "弹窗实时预览",
                                    style = MiuixTheme.textStyles.title4.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = "圆角 ${appearance.dialogCornerRadiusDp.roundToInt()}dp · 透度 ${(dlgOp * 100).roundToInt()}% · 遮罩 ${(dimAlpha * 100).roundToInt()}%",
                                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp),
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewStageHeader(
    activeTab: AppearanceStudioTab,
    lastAdjustedHint: String,
    compact: Boolean,
    hasWallpaper: Boolean,
    dark: Boolean,
    onToggleCompact: () -> Unit,
    onResetAll: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val badgeBg = if (hasWallpaper) {
        if (dark) Color(0xFF0E121B).copy(alpha = 0.64f) else Color.White.copy(alpha = 0.76f)
    } else {
        accent.copy(alpha = if (dark) 0.24f else 0.14f)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(badgeBg)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Text(
                text = "实时预览 · ${activeTab.label}",
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Bold),
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = lastAdjustedHint,
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp),
            color = if (hasWallpaper) colors.onSurface.copy(alpha = 0.86f) else colors.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        NexoCompactAction(text = "重置", onClick = onResetAll)
        NexoCompactAction(
            text = "",
            icon = if (compact) Icons.Rounded.UnfoldMore else Icons.Rounded.UnfoldLess,
            onClick = onToggleCompact,
            modifier = Modifier.semantics { contentDescription = if (compact) "展开主题预览" else "收起主题预览" },
        )
    }
}

@Composable
private fun MiniChatLivePreviewBody(
    appearance: AppearanceSettings,
    themeTokens: NexoThemeTokens,
    dark: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val cardBaseColor = themeTokens.surface.card
    val canvasUnderlay = if (hasActiveChatWallpaper(appearance)) Color.Transparent else themeTokens.canvasUnderlay
    val densityGap = when (appearance.chatDensity) {
        "COMPACT" -> 3.dp
        "AIRY" -> 7.dp
        else -> 5.dp
    }
    val bubblePadV = when (appearance.chatDensity) {
        "COMPACT" -> 3.5.dp
        "AIRY" -> 6.5.dp
        else -> 5.dp
    }
    val bubblePadH = when (appearance.chatDensity) {
        "COMPACT" -> 8.dp
        "AIRY" -> 12.dp
        else -> 10.dp
    }
    val bubbleRadius = when (appearance.chatBubbleStyle) {
        "CARD" -> (13f * appearance.cornerRadiusScale).coerceIn(7f, 20f).dp
        "MINIMAL" -> 7.dp
        else -> (16f * appearance.cornerRadiusScale).coerceIn(9f, 24f).dp
    }
    val bubbleAlpha = appearance.chatBubbleOpacity.coerceIn(0.35f, 1.0f)
    val bodySp = (11.5f * appearance.chatFontScale).coerceIn(9.5f, 14.5f).sp
    val lineSp = (bodySp.value * 1.36f * appearance.chatLineHeightMultiplier * appearance.globalLineHeightScale).sp
    val codeSp = (10f * appearance.chatCodeFontScale).coerceIn(8.5f, 13f).sp

    val userBg = when (appearance.chatBubbleStyle) {
        "MINIMAL" -> colors.primary.copy(alpha = (0.14f * bubbleAlpha).coerceIn(0.06f, 0.30f))
        "CARD" -> cardBaseColor.copy(alpha = (cardBaseColor.alpha * bubbleAlpha).coerceIn(0.22f, 0.98f))
        else -> colors.primary.copy(alpha = (if (dark) 0.30f else 0.16f) * bubbleAlpha)
    }
    val aiBg = when (appearance.chatBubbleStyle) {
        "MINIMAL" -> Color.Transparent
        "CARD" -> cardBaseColor.copy(alpha = (cardBaseColor.alpha * bubbleAlpha).coerceIn(0.24f, 0.98f))
        else -> cardBaseColor.copy(alpha = (cardBaseColor.alpha * bubbleAlpha * 0.90f).coerceIn(0.22f, 0.96f))
    }
    val bubbleShape = remember(bubbleRadius) { smoothShape(bubbleRadius) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(densityGap),
    ) {
        if (appearance.wallpaperClockEnabled) {
            val alignment = when (appearance.wallpaperClockPosition) {
                "TOP_RIGHT" -> Alignment.CenterEnd
                else -> Alignment.Center
            }
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = alignment) {
                MiniClockBadge(
                    style = appearance.wallpaperClockStyle,
                    opacity = appearance.wallpaperClockOpacity,
                    scale = appearance.wallpaperClockScale,
                    color = colors.onSurface,
                    surfaceColor = cardBaseColor,
                )
            }
        }

        // Mini User bubble
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Box(
                modifier = Modifier
                    .widthIn(max = 220.dp)
                    .clip(bubbleShape)
                    .background(userBg.compositeOver(canvasUnderlay))
                    .then(
                        if (appearance.chatBubbleStyle == "CARD") {
                            Modifier.border(0.75.dp, themeTokens.border.hairlineColor, bubbleShape)
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = bubblePadH, vertical = bubblePadV),
            ) {
                Text(
                    text = "实时调整视觉质感 ✨",
                    style = MiuixTheme.textStyles.body2.copy(fontSize = bodySp, lineHeight = lineSp),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Mini AI reply bubble
        Column(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .clip(bubbleShape)
                .background(if (aiBg.alpha == 0f) aiBg else aiBg.compositeOver(canvasUnderlay))
                .then(
                    if (appearance.chatBubbleStyle != "MINIMAL") {
                        Modifier.border(
                            width = if (themeTokens.isGlass) 0.7.dp else 0.6.dp,
                            color = if (themeTokens.isGlass) themeTokens.border.specularTop.copy(alpha = 0.45f) else themeTokens.border.hairlineColor,
                            shape = bubbleShape,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(
                    horizontal = if (appearance.chatBubbleStyle == "MINIMAL") 2.dp else bubblePadH,
                    vertical = if (appearance.chatBubbleStyle == "MINIMAL") 2.dp else bubblePadV,
                ),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = "色差 ${(appearance.surfaceContrastDelta * 100).roundToInt()}% · 气泡与字体实时同步生效",
                style = MiuixTheme.textStyles.body2.copy(fontSize = bodySp, lineHeight = lineSp),
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(colors.onSurface.copy(alpha = if (dark) 0.11f else 0.06f))
                        .padding(horizontal = 5.dp, vertical = 1.5.dp),
                ) {
                    Text(
                        text = "style=\"${appearance.chatBubbleStyle}\"",
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = codeSp,
                        ),
                        color = colors.primary,
                        maxLines = 1,
                    )
                }
                if (appearance.chatShowReplyMetrics) {
                    Text(
                        text = "1.2s · 48 tok/s",
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 9.5.sp,
                            fontFamily = FontFamily.SansSerif,
                            fontFeatureSettings = "tnum",
                            letterSpacing = (-0.25).sp,
                            textGeometricTransform = TextGeometricTransform(scaleX = 0.85f),
                        ),
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniUiCraftAndControlsCard(
    appearance: AppearanceSettings,
    themeTokens: NexoThemeTokens,
    dark: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val cardHorizontalInset = ((appearance.cardHorizontalMarginDp - 8f) * 0.50f).coerceIn(0f, 8f).dp
    val rowPadV = (appearance.rowVerticalPaddingDp * 0.36f).coerceIn(3f, 7.5f).dp
    val cardRadius = (14f * appearance.cornerRadiusScale).coerceIn(7f, 22f).dp
    val cardShape = remember(cardRadius) { smoothShape(cardRadius) }

    val skinLabel = when {
        !themeTokens.isGlass -> "经典"
        appearance.glassStyle == AppearanceGlassStyle.FROSTED -> "柔雾玻璃"
        else -> "液态玻璃"
    }
    val btnRadius = resolveNexoButtonCornerRadius(9.dp, appearance.cornerRadiusScale, appearance.buttonCornerScale)
    val btnHeight = (20f * appearance.buttonHeightScale).coerceIn(16f, 25f).dp
    val fieldRadius = resolveNexoFieldCornerRadius(7.dp, appearance.cornerRadiusScale, appearance.inputCornerScale)
    val fieldBorderW = (0.75f * appearance.inputBorderScale).coerceIn(0.3f, 1.8f).dp
    val dialogRadius = (appearance.dialogCornerRadiusDp * 0.30f).coerceIn(4f, 12f).dp
    val dialogAlpha = (0.76f * appearance.dialogOpacityMultiplier).coerceIn(0.32f, 0.96f)
    val dialogBorderAlpha = (0.28f * appearance.dialogBorderIntensity).coerceIn(0f, 0.75f)
    val iconSlotSize = (appearance.iconSizeDp * 0.92f).coerceIn(18f, 27f).dp

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = cardHorizontalInset)
            .previewMiniCardSurface(appearance, themeTokens, cardShape),
    ) {
        // Row 1: Icon tile + Typography + Accent Button + Switch
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = rowPadV),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            CompositionLocalProvider(LocalNexoSettingsVisuals provides true) {
                NexoIconTile(
                    icon = Icons.Rounded.AutoAwesome,
                    tone = NexoIconTone.MODEL,
                    size = iconSlotSize,
                    glyphSize = (iconSlotSize - 2.dp).coerceAtLeast(15.dp),
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = "$skinLabel · 外观与排版",
                    style = MiuixTheme.textStyles.title4.copy(fontSize = (11.5f * appearance.titleScaleMultiplier).coerceIn(10f, 14f).sp),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "圆角 ${(appearance.cornerRadiusScale * 100).roundToInt()}% · 透度 ${(appearance.glassOpacityMultiplier * 100).roundToInt()}%",
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 9.5.sp),
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // Live secondary accent dot + primary pill button
            Row(
                modifier = Modifier
                    .height(btnHeight)
                    .clip(RoundedCornerShape(btnRadius))
                    .background(colors.primary)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(colors.secondary),
                )
                Text(
                    text = "应用",
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold),
                    color = themeTokens.onAccent,
                    maxLines = 1,
                )
            }
            MiniLiveSwitch(
                checked = true,
                switchScale = appearance.switchScale,
                accent = colors.primary,
            )
        }

        // Live Hairline Divider reflecting inset mode, thickness, and alpha
        if (appearance.dividerInsetMode != AppearanceDividerInset.HIDDEN) {
            val startInset = when (appearance.dividerInsetMode) {
                AppearanceDividerInset.ALIGN_TEXT -> 38.dp
                AppearanceDividerInset.FULL_BLEED -> 9.dp
                AppearanceDividerInset.HIDDEN -> 0.dp
            }
            NexoHairlineDivider(
                startInset = startInset,
                endInset = 9.dp,
                color = themeTokens.border.dividerColor,
                thickness = themeTokens.border.dividerThickness,
            )
        }

        // Row 2: Compact micro-controls (Input field + Slider track/thumb + Dialog/Scale chip)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = (rowPadV * 0.72f).coerceAtLeast(3.dp)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(18.dp)
                    .clip(RoundedCornerShape(fieldRadius))
                    .background(themeTokens.surface.nestedWell)
                    .border(fieldBorderW, colors.primary.copy(alpha = 0.45f), RoundedCornerShape(fieldRadius))
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = "输入框圆角与描边",
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 9.sp),
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // Live mini slider track & thumb preview
            val trackH = (appearance.sliderTrackHeightDp * 0.65f).coerceIn(2f, 9f)
            val thumbD = (appearance.sliderThumbSizeDp * 0.56f).coerceIn(8f, 15f)
            Canvas(
                modifier = Modifier
                    .width(56.dp)
                    .height(16.dp),
            ) {
                val cy = size.height * 0.5f
                val trackStroke = trackH.dp.toPx().coerceAtMost(size.height * 0.6f)
                val thumbR = (thumbD.dp.toPx() * 0.5f).coerceAtMost(size.height * 0.48f)
                val startX = thumbR
                val endX = (size.width - thumbR).coerceAtLeast(startX + 1f)
                val knobX = startX + (endX - startX) * 0.66f
                drawLine(
                    color = colors.onSurface.copy(alpha = if (dark) 0.20f else 0.14f),
                    start = Offset(startX, cy),
                    end = Offset(endX, cy),
                    strokeWidth = trackStroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = colors.primary,
                    start = Offset(startX, cy),
                    end = Offset(knobX, cy),
                    strokeWidth = trackStroke,
                    cap = StrokeCap.Round,
                )
                drawCircle(color = Color.White, radius = thumbR, center = Offset(knobX, cy))
                drawCircle(
                    color = colors.primary.copy(alpha = 0.65f),
                    radius = thumbR,
                    center = Offset(knobX, cy),
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
            // Live dialog corner/opacity + interface scale badge
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(dialogRadius))
                    .background(themeTokens.surface.overlay.copy(alpha = dialogAlpha))
                    .border(0.7.dp, colors.onSurface.copy(alpha = dialogBorderAlpha), RoundedCornerShape(dialogRadius))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "缩放 ${(appearance.interfaceScale * 100).roundToInt()}%",
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 9.sp, fontWeight = FontWeight.Medium),
                    color = colors.onSurface,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun MiniPetAndWallpaperStrip(
    appearance: AppearanceSettings,
    themeTokens: NexoThemeTokens,
    dark: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val cardRadius = (14f * appearance.cornerRadiusScale).coerceIn(7f, 22f).dp
    val cardShape = remember(cardRadius) { smoothShape(cardRadius) }
    val activePlaces = remember(
        appearance.petInCapsule,
        appearance.petInVirtualDisplay,
        appearance.petInNotifications,
        appearance.petInDialogs,
    ) {
        buildList {
            if (appearance.petInCapsule) add("胶囊")
            if (appearance.petInVirtualDisplay) add("虚拟屏")
            if (appearance.petInNotifications) add("通知")
            if (appearance.petInDialogs) add("弹窗")
        }
    }
    val wallpaperBadge = when (appearance.wallpaperKind) {
        "SHADER" -> "Shader · 模糊 ${appearance.wallpaperBlurDp.roundToInt()}dp"
        "IMAGE" -> if (appearance.wallpaperUri.isNotBlank()) "图片 · 遮罩 ${(appearance.wallpaperScrimAlpha * 100).roundToInt()}%" else "待选图片"
        "ANIMATED" -> if (appearance.wallpaperUri.isNotBlank()) "动图 · 遮罩 ${(appearance.wallpaperScrimAlpha * 100).roundToInt()}%" else "待选动图"
        else -> "默认画布"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .previewMiniCardSurface(appearance, themeTokens, cardShape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (appearance.petMascotEnabled) {
            NexoPetMascot(
                mood = NexoPetMood.IDLE,
                size = 30.dp,
                contentDescription = "Nexo 小宠物预览",
            )
        } else {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(colors.onSurface.copy(alpha = if (dark) 0.10f else 0.06f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Pets,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp).alpha(0.45f),
                    tint = colors.onSurfaceVariantSummary,
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = if (appearance.petMascotEnabled) "Nexo 伙伴已启用" else "Nexo 伙伴已关闭",
                style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (!appearance.petMascotEnabled) {
                    "开启后在执行胶囊与弹窗中陪伴"
                } else if (activePlaces.isEmpty()) {
                    "已关闭全部展示位置"
                } else {
                    "展示：${activePlaces.joinToString(" · ")}"
                },
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 9.5.sp),
                color = colors.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(colors.primary.copy(alpha = if (dark) 0.22f else 0.12f))
                .padding(horizontal = 7.dp, vertical = 3.dp),
        ) {
            Text(
                text = wallpaperBadge,
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Medium),
                color = colors.primary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MiniLiveSwitch(
    checked: Boolean,
    switchScale: Float,
    accent: Color,
) {
    val clampedScale = switchScale.coerceIn(0.82f, 1.18f)
    Box(
        modifier = Modifier
            .graphicsLayer {
                scaleX = clampedScale
                scaleY = clampedScale
            }
            .width(30.dp)
            .height(17.dp)
            .clip(CircleShape)
            .background(if (checked) accent else accent.copy(alpha = 0.28f))
            .padding(2.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .size(13.dp)
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

@Composable
private fun Modifier.previewMiniCardSurface(
    appearance: AppearanceSettings,
    themeTokens: NexoThemeTokens,
    shape: Shape,
): Modifier {
    val shadowsActive = appearance.surfaceShadowEnabled &&
        appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH &&
        appearance.shadowIntensity > 0.04f
    val shadowMul = appearance.shadowIntensity.coerceIn(0f, 1.8f)
    val shadowElevation = (themeTokens.elevation.cardShadow.value * shadowMul).coerceIn(0f, 5.5f).dp
    val borderColor = if (themeTokens.isGlass) {
        themeTokens.border.specularTop.copy(alpha = (themeTokens.border.specularTop.alpha * 0.75f).coerceIn(0f, 0.85f))
    } else {
        themeTokens.border.hairlineColor
    }
    return this
        .then(
            if (shadowsActive && shadowElevation > 0.1.dp) {
                Modifier.shadow(
                    elevation = shadowElevation,
                    shape = shape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = (themeTokens.elevation.ambientAlpha * shadowMul).coerceAtMost(0.32f)),
                    spotColor = Color.Black.copy(alpha = (themeTokens.elevation.spotAlpha * shadowMul).coerceAtMost(0.40f)),
                )
            } else {
                Modifier
            },
        )
        .clip(shape)
        .background(
            if (hasActiveChatWallpaper(appearance)) themeTokens.surface.card
            else themeTokens.surface.card.compositeOver(themeTokens.canvasUnderlay),
            shape,
        )
        .then(
            if (borderColor.alpha > 0.004f) {
                Modifier.border(width = 0.65.dp, color = borderColor, shape = shape)
            } else {
                Modifier
            },
        )
}

@Composable
private fun MiniClockBadge(
    style: String,
    opacity: Float,
    scale: Float,
    color: Color,
    surfaceColor: Color,
) {
    val timeText = remember {
        val cal = Calendar.getInstance()
        String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    }
    val clampedAlpha = opacity.coerceIn(0.25f, 1.0f)
    val clampedScale = (0.84f + (scale - 1f) * 0.42f).coerceIn(0.70f, 1.15f)

    when (style) {
        "FLIP_CARD" -> Row(
            modifier = Modifier.scale(clampedScale),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val parts = timeText.split(':')
            parts.forEachIndexed { idx, part ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(surfaceColor.copy(alpha = 0.72f * clampedAlpha))
                        .border(0.5.dp, color.copy(alpha = 0.16f * clampedAlpha), RoundedCornerShape(5.dp))
                        .padding(horizontal = 5.dp, vertical = 1.5.dp),
                ) {
                    Text(
                        text = part,
                        style = MiuixTheme.textStyles.body2.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        ),
                        color = color.copy(alpha = clampedAlpha),
                    )
                }
                if (idx == 0) {
                    Text(":", color = color.copy(alpha = clampedAlpha), fontWeight = FontWeight.Bold)
                }
            }
        }
        "ANALOG_MINIMAL" -> Canvas(
            modifier = Modifier
                .size(24.dp)
                .scale(clampedScale),
        ) {
            val c = center
            val r = size.minDimension * 0.46f
            drawCircle(color.copy(alpha = 0.55f * clampedAlpha), radius = r, center = c, style = Stroke(width = 1.4.dp.toPx()))
            val hourAngle = (-60.0) * PI / 180.0
            val minAngle = (30.0) * PI / 180.0
            drawLine(
                color = color.copy(alpha = clampedAlpha),
                start = c,
                end = Offset(c.x + (r * 0.48f * cos(hourAngle)).toFloat(), c.y + (r * 0.48f * sin(hourAngle)).toFloat()),
                strokeWidth = 1.7.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = color.copy(alpha = clampedAlpha),
                start = c,
                end = Offset(c.x + (r * 0.72f * cos(minAngle)).toFloat(), c.y + (r * 0.72f * sin(minAngle)).toFloat()),
                strokeWidth = 1.1.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
        else -> Text(
            text = timeText,
            modifier = Modifier.scale(clampedScale),
            style = MiuixTheme.textStyles.title3.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Light,
                letterSpacing = 1.4.sp,
            ),
            color = color.copy(alpha = clampedAlpha),
        )
    }
}

private fun previewFontFamilyForAppearance(preset: AppearanceFontFamily): FontFamily =
    when (preset) {
        AppearanceFontFamily.OPPO_SANS, AppearanceFontFamily.SANS_CLEAN_SQUARE -> NexoOppoSans
        AppearanceFontFamily.HARMONYOS_SANS, AppearanceFontFamily.SANS_GEOMETRIC_STD -> NexoHarmonySansSc
        AppearanceFontFamily.SYSTEM -> FontFamily.Default
        AppearanceFontFamily.NOTO_SANS_SC -> NexoNotoSansSc
        AppearanceFontFamily.DENGXIAN -> NexoDengXianSc
        AppearanceFontFamily.MONOSPACE -> NexoMonospace
    }
