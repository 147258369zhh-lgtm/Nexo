package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.application.api.AppearanceAccentColor
import io.github.zhh_lgtm.nexo.application.api.AppearanceCanvasTint
import io.github.zhh_lgtm.nexo.application.api.AppearanceFontFamily
import io.github.zhh_lgtm.nexo.application.api.AppearanceGlassStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePaletteStyle
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import io.github.zhh_lgtm.nexo.application.api.AppearanceSettings
import io.github.zhh_lgtm.nexo.application.api.AppearanceSkin
import io.github.zhh_lgtm.nexo.application.api.AppearanceThemeMode
import io.github.zhh_lgtm.nexo.application.api.PresentationProfileResolver
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
import top.yukonga.miuix.kmp.theme.TextStyles
import top.yukonga.miuix.kmp.theme.platformDynamicColors

@Composable
fun NexoTheme(
    appearance: AppearanceSettings,
    applyInterfaceScale: Boolean,
    resolveFontFamily: (AppearanceFontFamily) -> FontFamily,
    onResolvedDarkModeChange: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    var livePreviewOverride by remember { mutableStateOf<AppearanceSettings?>(null) }
    LaunchedEffect(appearance) {
        // 持久化快照追上后自动解除内存预览覆盖，保证单一真实数据源
        if (livePreviewOverride?.normalized() == appearance.normalized()) {
            livePreviewOverride = null
        }
    }
    val activeAppearance = remember(livePreviewOverride, appearance) {
        (livePreviewOverride ?: appearance).normalized()
    }
    val previewSetter: (AppearanceSettings?) -> Unit = remember {
        { next -> livePreviewOverride = next?.normalized() }
    }
    NexoThemeCore(
        activeAppearance = activeAppearance,
        applyInterfaceScale = applyInterfaceScale,
        resolveFontFamily = resolveFontFamily,
        previewSetter = previewSetter,
        onResolvedDarkModeChange = onResolvedDarkModeChange,
        preserveOuterPlatformDensity = false,
        content = content,
    )
}

/**
 * Pure local theme scope derived directly from [appearance] using the exact same color, typography,
 * and token resolution as [NexoTheme], without mutating Activity system bars or global preview state.
 */
@Composable
fun NexoLocalThemePreview(
    appearance: AppearanceSettings,
    resolveFontFamily: (AppearanceFontFamily) -> FontFamily,
    applyInterfaceScale: Boolean = false,
    content: @Composable () -> Unit,
) {
    val activeAppearance = remember(appearance) { appearance.normalized() }
    NexoThemeCore(
        activeAppearance = activeAppearance,
        applyInterfaceScale = applyInterfaceScale,
        resolveFontFamily = resolveFontFamily,
        previewSetter = LocalAppearanceLivePreviewSetter.current,
        onResolvedDarkModeChange = null,
        preserveOuterPlatformDensity = true,
        content = content,
    )
}

@Composable
private fun NexoThemeCore(
    activeAppearance: AppearanceSettings,
    applyInterfaceScale: Boolean,
    resolveFontFamily: (AppearanceFontFamily) -> FontFamily,
    previewSetter: ((AppearanceSettings?) -> Unit)?,
    onResolvedDarkModeChange: ((Boolean) -> Unit)?,
    preserveOuterPlatformDensity: Boolean,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val isDark = when (activeAppearance.themeMode) {
        AppearanceThemeMode.SYSTEM -> systemDark
        AppearanceThemeMode.LIGHT -> false
        AppearanceThemeMode.DARK -> true
    }
    val useMonetEngine = activeAppearance.monetEnabled ||
        activeAppearance.customAccentEnabled ||
        activeAppearance.accentColor != AppearanceAccentColor.SYSTEM
    val colorSchemeMode = when {
        !useMonetEngine && activeAppearance.themeMode == AppearanceThemeMode.LIGHT -> ColorSchemeMode.Light
        !useMonetEngine && activeAppearance.themeMode == AppearanceThemeMode.DARK -> ColorSchemeMode.Dark
        !useMonetEngine -> ColorSchemeMode.System
        activeAppearance.themeMode == AppearanceThemeMode.LIGHT -> ColorSchemeMode.MonetLight
        activeAppearance.themeMode == AppearanceThemeMode.DARK -> ColorSchemeMode.MonetDark
        else -> ColorSchemeMode.MonetSystem
    }
    val systemSeedColor = if (
        activeAppearance.monetEnabled &&
        !activeAppearance.customAccentEnabled &&
        activeAppearance.accentColor == AppearanceAccentColor.SYSTEM &&
        activeAppearance.paletteStyle != AppearancePaletteStyle.TONAL_SPOT
    ) {
        platformDynamicColors(isDark).primary
    } else {
        null
    }
    val customSeedColor = remember(
        activeAppearance.customAccentEnabled,
        activeAppearance.customAccentHue,
        activeAppearance.customAccentSaturation,
        activeAppearance.customAccentLightness,
    ) {
        if (activeAppearance.customAccentEnabled) {
            Color.hsl(
                hue = activeAppearance.customAccentHue.coerceIn(0f, 360f),
                saturation = activeAppearance.customAccentSaturation.coerceIn(0.15f, 1f),
                lightness = activeAppearance.customAccentLightness.coerceIn(0.25f, 0.80f),
            )
        } else {
            null
        }
    }
    val keyColor = when {
        customSeedColor != null -> customSeedColor
        !useMonetEngine -> null
        activeAppearance.accentColor == AppearanceAccentColor.SYSTEM -> systemSeedColor
        else -> activeAppearance.accentColor.seedColor()
    }
    val controller = remember(colorSchemeMode, keyColor, activeAppearance.paletteStyle, isDark) {
        ThemeController(
            colorSchemeMode = colorSchemeMode,
            keyColor = keyColor,
            colorSpec = ThemeColorSpec.Spec2025,
            paletteStyle = activeAppearance.paletteStyle.toMiuixPaletteStyle(),
            isDark = isDark,
        )
    }

    if (onResolvedDarkModeChange != null) {
        LaunchedEffect(isDark) { onResolvedDarkModeChange(isDark) }
    }

    MiuixTheme(controller = controller) {
        val baseColors = MiuixTheme.colorScheme
        val pureBlack = activeAppearance.pureBlackEnabled && isDark
        val neutralColors = remember(
            baseColors,
            pureBlack,
            isDark,
            activeAppearance.canvasTintPreset,
            activeAppearance.secondaryHueShift,
            activeAppearance.customAccentEnabled,
            activeAppearance.customAccentHue,
            activeAppearance.skin,
            activeAppearance.glassStyle,
            activeAppearance.glassOpacityMultiplier,
        ) {
            val palette = if (pureBlack) {
                baseColors.copy(
                    background = Color.Black,
                    surface = Color.Black,
                )
            } else {
                baseColors
            }
            val canvasBgLight = when (activeAppearance.canvasTintPreset) {
                AppearanceCanvasTint.DEFAULT -> Color(0xFFF5F6F8)
                AppearanceCanvasTint.WARM_PORCELAIN -> Color(0xFFF5F2ED)
                AppearanceCanvasTint.COOL_MIST -> Color(0xFFEEF3F8)
                AppearanceCanvasTint.EYE_CARE_CREAM -> Color(0xFFF6F1E3)
                AppearanceCanvasTint.DEEP_SLATE -> Color(0xFFE9ECF2)
            }
            val canvasBgDark = when (activeAppearance.canvasTintPreset) {
                AppearanceCanvasTint.DEFAULT -> Color(0xFF0F1115)
                AppearanceCanvasTint.WARM_PORCELAIN -> Color(0xFF141210)
                AppearanceCanvasTint.COOL_MIST -> Color(0xFF0A1018)
                AppearanceCanvasTint.EYE_CARE_CREAM -> Color(0xFF13120E)
                AppearanceCanvasTint.DEEP_SLATE -> Color(0xFF080B11)
            }
            val secondaryCustom = if (kotlin.math.abs(activeAppearance.secondaryHueShift) > 1f) {
                val baseHue = if (activeAppearance.customAccentEnabled) activeAppearance.customAccentHue else 215f
                val shiftedHue = ((baseHue + activeAppearance.secondaryHueShift) % 360f + 360f) % 360f
                Color.hsl(shiftedHue, 0.72f, if (isDark) 0.62f else 0.48f)
            } else {
                null
            }
            val canonicalSkin = canonicalAppearanceSkin(activeAppearance.skin)
            val summaryColor = if (isDark) Color(0xFFA8B0BE) else Color(0xFF5B6270)
            val actionsColor = if (isDark) Color(0xFF9AA3B2) else Color(0xFF5A6373)
            val skinPalette = when (canonicalSkin) {
                AppearanceSkin.CLASSIC -> if (isDark) {
                    val classicDarkBg = if (pureBlack) Color.Black else canvasBgDark
                    palette.copy(
                        background = classicDarkBg,
                        surface = classicDarkBg,
                        surfaceContainer = Color(0xFF1A1D24),
                        surfaceContainerHigh = Color(0xFF222630),
                        surfaceContainerHighest = Color(0xFF2B303D),
                        secondaryContainer = Color(0xFF242833),
                        secondary = secondaryCustom ?: palette.secondary,
                        onBackgroundVariant = summaryColor,
                        onSurfaceVariantSummary = summaryColor,
                        onSurfaceVariantActions = actionsColor,
                    )
                } else {
                    val classicLightBg = canvasBgLight
                    palette.copy(
                        // 清爽 ColorOS 16 冷浅灰底 (#F5F6F8) 衬托纯白无框卡片 (#FFFFFF)，层次纯净通透。
                        background = classicLightBg,
                        surface = Color.White,
                        surfaceContainer = Color.White,
                        surfaceContainerHigh = Color(0xFFF8F9FB),
                        surfaceContainerHighest = Color(0xFFEBECEF),
                        secondaryContainer = Color(0xFFECEEF3),
                        secondary = secondaryCustom ?: palette.secondary,
                        onBackgroundVariant = summaryColor,
                        onSurfaceVariantSummary = summaryColor,
                        onSurfaceVariantActions = actionsColor,
                    )
                }
                else -> {
                    val clear = activeAppearance.glassStyle == AppearanceGlassStyle.CLEAR
                    val opMul = activeAppearance.glassOpacityMultiplier
                    val alphaShift = 0f
                    if (isDark) {
                        val darkBase = if (pureBlack) palette.background else canvasBgDark
                        palette.copy(
                            background = darkBase,
                            surface = darkBase,
                            surfaceContainer = Color(0xFF171920).copy(alpha = (((if (clear) 0.44f else 0.68f) * opMul) + alphaShift).coerceIn(0.12f, 0.94f)),
                            surfaceContainerHigh = Color(0xFF20232C).copy(alpha = (((if (clear) 0.52f else 0.74f) * opMul) + alphaShift).coerceIn(0.16f, 0.96f)),
                            surfaceContainerHighest = Color(0xFF282C37).copy(alpha = (((if (clear) 0.60f else 0.80f) * opMul) + alphaShift).coerceIn(0.20f, 0.96f)),
                            secondaryContainer = Color(0xFF22252F).copy(alpha = (((if (clear) 0.46f else 0.66f) * opMul) + alphaShift).coerceIn(0.14f, 0.94f)),
                            secondary = secondaryCustom ?: palette.secondary,
                            onBackgroundVariant = summaryColor,
                            onSurfaceVariantSummary = summaryColor,
                            onSurfaceVariantActions = actionsColor,
                        )
                    } else {
                        val lightBase = if (activeAppearance.canvasTintPreset != AppearanceCanvasTint.DEFAULT) canvasBgLight else if (clear) Color(0xFFF5F6F8) else Color(0xFFF2F3F6)
                        palette.copy(
                            background = lightBase,
                            surface = lightBase,
                            surfaceContainer = Color.White.copy(alpha = (((if (clear) 0.48f else 0.72f) * opMul) + alphaShift).coerceIn(0.14f, 0.96f)),
                            surfaceContainerHigh = Color(0xFFFAFAFC).copy(alpha = (((if (clear) 0.60f else 0.80f) * opMul) + alphaShift).coerceIn(0.18f, 0.96f)),
                            surfaceContainerHighest = Color(0xFFEEEFF3).copy(alpha = (((if (clear) 0.66f else 0.82f) * opMul) + alphaShift).coerceIn(0.20f, 0.96f)),
                            secondaryContainer = Color(0xFFEAECEF).copy(alpha = (((if (clear) 0.54f else 0.74f) * opMul) + alphaShift).coerceIn(0.16f, 0.94f)),
                            secondary = secondaryCustom ?: palette.secondary,
                            onBackgroundVariant = summaryColor,
                            onSurfaceVariantSummary = summaryColor,
                            onSurfaceVariantActions = actionsColor,
                        )
                    }
                }
            }
            if (isDark) {
                skinPalette
            } else {
                val controlSurface = when (activeAppearance.skin) {
                    AppearanceSkin.FROST_GLASS -> Color.White.copy(alpha = 0.96f)
                    AppearanceSkin.LIQUID_GLASS -> Color.White.copy(alpha = 0.92f)
                    else -> Color.White
                }
                skinPalette.copy(
                    secondaryVariant = controlSurface,
                    disabledSecondaryVariant = controlSurface.copy(alpha = 0.68f),
                )
            }
        }
        val themedColors = remember(neutralColors, activeAppearance.surfaceContrastDelta, isDark, pureBlack) {
            neutralColors.copy(
                background = adjustCanvasSurfaceForContrast(
                    neutralColors.background, isDark, activeAppearance.surfaceContrastDelta, pureBlack,
                ),
            )
        }
        val baseTextStyles = MiuixTheme.textStyles
        val themedTextStyles = remember(
            baseTextStyles,
            activeAppearance.fontFamily,
            resolveFontFamily,
            activeAppearance.skin,
            activeAppearance.fontWeightOffset,
            activeAppearance.globalLetterSpacingSp,
            activeAppearance.globalLineHeightScale,
            activeAppearance.titleScaleMultiplier,
        ) {
            baseTextStyles
                .withUnifiedScale(
                    letterSpacingSp = activeAppearance.globalLetterSpacingSp,
                    lineHeightScale = activeAppearance.globalLineHeightScale,
                    titleScale = activeAppearance.titleScaleMultiplier,
                )
                .withFontFamily(resolveFontFamily(activeAppearance.fontFamily))
                .withWeightForSkin(activeAppearance.skin, activeAppearance.fontWeightOffset)
        }
        MiuixTheme(colors = themedColors, textStyles = themedTextStyles) {
            val shadowsActive = activeAppearance.surfaceShadowEnabled &&
                activeAppearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH
            val themeTokens = remember(
                activeAppearance.skin,
                activeAppearance.glassStyle,
                activeAppearance.glassOpacityMultiplier,
                activeAppearance.glassBlurMultiplier,
                activeAppearance.glassBorderIntensity,
                activeAppearance.glassRefractionEnabled,
                activeAppearance.cornerRadiusScale,
                activeAppearance.cardSpacingScale,
                activeAppearance.cardHorizontalMarginDp,
                activeAppearance.rowVerticalPaddingDp,
                activeAppearance.dividerThicknessDp,
                activeAppearance.dividerAlphaScale,
                activeAppearance.surfaceContrastDelta,
                shadowsActive,
                pureBlack,
                isDark,
                themedColors.primary,
                themedColors.background,
                neutralColors.background,
                themedColors.onSurface,
                themedColors.onSurfaceVariantSummary,
            ) {
                resolveNexoThemeTokens(
                    skin = activeAppearance.skin,
                    isDark = isDark,
                    glassStyle = activeAppearance.glassStyle,
                    pureBlack = pureBlack,
                    accent = themedColors.primary,
                    onSurface = themedColors.onSurface,
                    onSurfaceMuted = themedColors.onSurfaceVariantSummary,
                    canvasOverride = themedColors.background,
                    referenceCanvas = neutralColors.background,
                    cornerRadiusScale = activeAppearance.cornerRadiusScale,
                    spacingScale = activeAppearance.cardSpacingScale,
                    pageHorizontalMargin = activeAppearance.cardHorizontalMarginDp.dp,
                    rowVerticalPadding = activeAppearance.rowVerticalPaddingDp.dp,
                    glassOpacityMultiplier = activeAppearance.glassOpacityMultiplier,
                    glassBlurMultiplier = activeAppearance.glassBlurMultiplier,
                    borderIntensity = activeAppearance.glassBorderIntensity,
                    refractionEnabled = activeAppearance.glassRefractionEnabled,
                    surfaceShadowEnabled = shadowsActive,
                    dividerThickness = activeAppearance.dividerThicknessDp.dp,
                    dividerAlphaScale = activeAppearance.dividerAlphaScale,
                    surfaceContrastDelta = activeAppearance.surfaceContrastDelta,
                )
            }
            val designTokens = remember(
                themeTokens,
                activeAppearance.atmosphereIntensity,
                activeAppearance.glassBorderIntensity,
                activeAppearance.cornerRadiusScale,
                shadowsActive,
            ) {
                themeTokens.toDesignTokens(
                    atmosphereIntensity = activeAppearance.atmosphereIntensity,
                    borderIntensity = activeAppearance.glassBorderIntensity,
                    cornerRadiusScale = activeAppearance.cornerRadiusScale,
                    surfaceShadowEnabled = shadowsActive,
                )
            }
            val currentDensity = LocalDensity.current
            val platformDensity = if (preserveOuterPlatformDensity) {
                LocalPlatformDensity.current ?: currentDensity
            } else {
                currentDensity
            }
            val appDensity = remember(currentDensity, activeAppearance.interfaceScale, applyInterfaceScale) {
                if (applyInterfaceScale) {
                    Density(
                        density = currentDensity.density * activeAppearance.interfaceScale,
                        fontScale = currentDensity.fontScale,
                    )
                } else {
                    currentDensity
                }
            }
            val presentationProfile = remember(themeTokens.skin) {
                PresentationProfileResolver.forSkin(themeTokens.skin.persistedValue)
            }
            val effectiveBlurEnabled = activeAppearance.blurEnabled &&
                activeAppearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH &&
                activeAppearance.glassBlurMultiplier > 0.05f
            CompositionLocalProvider(
                LocalSquircleEnabled provides false,
                LocalContentColor provides themedColors.onBackground,
                LocalAppearanceSettings provides activeAppearance,
                LocalAppearanceLivePreviewSetter provides previewSetter,
                LocalNexoDesignTokens provides designTokens,
                LocalNexoThemeTokens provides themeTokens,
                LocalBlurEnabled provides effectiveBlurEnabled,
                LocalTopBarBlurStyle provides activeAppearance.topBarBlurStyle,
                LocalPlatformDensity provides platformDensity,
                LocalDensity provides appDensity,
                LocalNexoPresentationProfile provides presentationProfile,
            ) {
                val unifiedIndication = rememberNexoPressIndication(
                    cornerRadiusDp = themeTokens.radius.innerFor(themeTokens.radius.card, 4.dp).value.coerceIn(10f, 20f),
                    rowInsetHorizontalDp = 4f,
                    rowInsetVerticalDp = 2f,
                )
                CompositionLocalProvider(LocalIndication provides unifiedIndication, content = content)
            }
        }
    }
}

private fun AppearancePaletteStyle.toMiuixPaletteStyle(): ThemePaletteStyle = when (this) {
    AppearancePaletteStyle.TONAL_SPOT -> ThemePaletteStyle.TonalSpot
    AppearancePaletteStyle.NEUTRAL -> ThemePaletteStyle.Neutral
    AppearancePaletteStyle.VIBRANT -> ThemePaletteStyle.Vibrant
    AppearancePaletteStyle.EXPRESSIVE -> ThemePaletteStyle.Expressive
    AppearancePaletteStyle.RAINBOW -> ThemePaletteStyle.Rainbow
    AppearancePaletteStyle.FRUIT_SALAD -> ThemePaletteStyle.FruitSalad
    AppearancePaletteStyle.MONOCHROME -> ThemePaletteStyle.Monochrome
    AppearancePaletteStyle.FIDELITY -> ThemePaletteStyle.Fidelity
    AppearancePaletteStyle.CONTENT -> ThemePaletteStyle.Content
}

private fun AppearanceAccentColor.seedColor(): Color = when (this) {
    AppearanceAccentColor.SYSTEM, AppearanceAccentColor.BLUE -> Color(0xFF4285F4)
    AppearanceAccentColor.PURPLE -> Color(0xFF7C4DFF)
    AppearanceAccentColor.PINK -> Color(0xFFE91E63)
    AppearanceAccentColor.RED -> Color(0xFFEA4335)
    AppearanceAccentColor.ORANGE -> Color(0xFFFF5722)
    AppearanceAccentColor.YELLOW -> Color(0xFFFBBC04)
    AppearanceAccentColor.GREEN -> Color(0xFF34A853)
    AppearanceAccentColor.TEAL -> Color(0xFF00BCD4)
}

private fun TextStyles.withUnifiedScale(
    letterSpacingSp: Float = 0f,
    lineHeightScale: Float = 1f,
    titleScale: Float = 1f,
): TextStyles {
    val ls = letterSpacingSp.sp
    val lh = lineHeightScale.coerceIn(0.85f, 1.28f)
    val ts = titleScale.coerceIn(0.88f, 1.25f)
    return copy(
        // Level 1: Page Title (20sp / 26sp * titleScale)
        title1 = title1.copy(fontFeatureSettings = "tnum", fontSize = (20f * ts).sp, lineHeight = (26f * ts * lh).sp, letterSpacing = ls, fontWeight = FontWeight.SemiBold),
        // Level 2: Section / Dialog Title (17sp / 23sp * titleScale)
        title2 = title2.copy(fontFeatureSettings = "tnum", fontSize = (17f * ts).sp, lineHeight = (23f * ts * lh).sp, letterSpacing = ls, fontWeight = FontWeight.SemiBold),
        title3 = title3.copy(fontFeatureSettings = "tnum", fontSize = (17f * ts).sp, lineHeight = (23f * ts * lh).sp, letterSpacing = ls, fontWeight = FontWeight.SemiBold),
        // Level 3: Card / Row Title (15.5sp / 21sp)
        title4 = title4.copy(fontFeatureSettings = "tnum", fontSize = 15.5.sp, lineHeight = (21f * lh).sp, letterSpacing = ls, fontWeight = FontWeight.Medium),
        main = main.copy(fontFeatureSettings = "tnum", fontSize = 15.5.sp, lineHeight = (21f * lh).sp, letterSpacing = ls, fontWeight = FontWeight.Medium),
        headline1 = headline1.copy(fontFeatureSettings = "tnum", fontSize = 15.5.sp, lineHeight = (21f * lh).sp, letterSpacing = ls, fontWeight = FontWeight.Medium),
        // Level 4: Primary Body & Button (14.5sp / 20sp)
        headline2 = headline2.copy(fontFeatureSettings = "tnum", fontSize = 14.5.sp, lineHeight = (20f * lh).sp, letterSpacing = ls, fontWeight = FontWeight.Medium),
        body1 = body1.copy(fontFeatureSettings = "tnum", fontSize = 14.5.sp, lineHeight = (20f * lh).sp, letterSpacing = ls),
        paragraph = paragraph.copy(fontFeatureSettings = "tnum", fontSize = 14.5.sp, lineHeight = (20f * lh).sp, letterSpacing = ls),
        button = button.copy(fontFeatureSettings = "tnum", fontSize = 14.5.sp, lineHeight = (20f * lh).sp, letterSpacing = ls, fontWeight = FontWeight.Medium),
        // Level 5: Supporting Value & Subtitle (13sp / 18sp)
        body2 = body2.copy(fontFeatureSettings = "tnum", fontSize = 13.sp, lineHeight = (18f * lh).sp, letterSpacing = ls),
        subtitle = subtitle.copy(fontFeatureSettings = "tnum", fontSize = 13.sp, lineHeight = (18f * lh).sp, letterSpacing = ls),
        // Level 6: Caption & Footnote (12sp / 17sp)
        footnote1 = footnote1.copy(fontFeatureSettings = "tnum", fontSize = 12.sp, lineHeight = (17f * lh).sp, letterSpacing = ls),
        footnote2 = footnote2.copy(fontFeatureSettings = "tnum", fontSize = 11.5.sp, lineHeight = (16f * lh).sp, letterSpacing = ls),
    )
}

private fun TextStyles.withFontFamily(bodyFamily: FontFamily): TextStyles {
    val displayFamily = bodyFamily
    return copy(
        main = main.copy(fontFamily = displayFamily),
        paragraph = paragraph.copy(fontFamily = bodyFamily),
        body1 = body1.copy(fontFamily = bodyFamily),
        body2 = body2.copy(fontFamily = bodyFamily),
        button = button.copy(fontFamily = bodyFamily),
        footnote1 = footnote1.copy(fontFamily = bodyFamily),
        footnote2 = footnote2.copy(fontFamily = bodyFamily),
        headline1 = headline1.copy(fontFamily = displayFamily),
        headline2 = headline2.copy(fontFamily = displayFamily),
        subtitle = subtitle.copy(fontFamily = displayFamily),
        title1 = title1.copy(fontFamily = displayFamily),
        title2 = title2.copy(fontFamily = displayFamily),
        title3 = title3.copy(fontFamily = displayFamily),
        title4 = title4.copy(fontFamily = displayFamily),
    )
}

private fun FontWeight.shifted(offset: Int): FontWeight =
    FontWeight((this.weight + offset).coerceIn(300, 800))

private fun TextStyles.withWeightForSkin(skin: AppearanceSkin, weightOffset: Int): TextStyles {
    val skinAdjusted = if (skin.isGlass) {
        copy(
            main = main.copy(fontWeight = FontWeight.Medium),
            paragraph = paragraph.copy(fontWeight = FontWeight.Normal),
            body1 = body1.copy(fontWeight = FontWeight.Normal),
            body2 = body2.copy(fontWeight = FontWeight.Normal),
            headline1 = headline1.copy(fontWeight = FontWeight.SemiBold),
            headline2 = headline2.copy(fontWeight = FontWeight.Medium),
            title1 = title1.copy(fontWeight = FontWeight.SemiBold),
            title2 = title2.copy(fontWeight = FontWeight.SemiBold),
            title3 = title3.copy(fontWeight = FontWeight.SemiBold),
            title4 = title4.copy(fontWeight = FontWeight.Medium),
        )
    } else {
        this
    }
    if (weightOffset == 0) return skinAdjusted
    return skinAdjusted.copy(
        main = skinAdjusted.main.copy(fontWeight = (skinAdjusted.main.fontWeight ?: FontWeight.Medium).shifted(weightOffset)),
        paragraph = skinAdjusted.paragraph.copy(fontWeight = (skinAdjusted.paragraph.fontWeight ?: FontWeight.Normal).shifted(weightOffset)),
        body1 = skinAdjusted.body1.copy(fontWeight = (skinAdjusted.body1.fontWeight ?: FontWeight.Normal).shifted(weightOffset)),
        body2 = skinAdjusted.body2.copy(fontWeight = (skinAdjusted.body2.fontWeight ?: FontWeight.Normal).shifted(weightOffset)),
        button = skinAdjusted.button.copy(fontWeight = (skinAdjusted.button.fontWeight ?: FontWeight.Medium).shifted(weightOffset)),
        footnote1 = skinAdjusted.footnote1.copy(fontWeight = (skinAdjusted.footnote1.fontWeight ?: FontWeight.Normal).shifted(weightOffset)),
        footnote2 = skinAdjusted.footnote2.copy(fontWeight = (skinAdjusted.footnote2.fontWeight ?: FontWeight.Normal).shifted(weightOffset)),
        headline1 = skinAdjusted.headline1.copy(fontWeight = (skinAdjusted.headline1.fontWeight ?: FontWeight.Medium).shifted(weightOffset)),
        headline2 = skinAdjusted.headline2.copy(fontWeight = (skinAdjusted.headline2.fontWeight ?: FontWeight.Medium).shifted(weightOffset)),
        subtitle = skinAdjusted.subtitle.copy(fontWeight = (skinAdjusted.subtitle.fontWeight ?: FontWeight.Normal).shifted(weightOffset)),
        title1 = skinAdjusted.title1.copy(fontWeight = (skinAdjusted.title1.fontWeight ?: FontWeight.SemiBold).shifted(weightOffset)),
        title2 = skinAdjusted.title2.copy(fontWeight = (skinAdjusted.title2.fontWeight ?: FontWeight.SemiBold).shifted(weightOffset)),
        title3 = skinAdjusted.title3.copy(fontWeight = (skinAdjusted.title3.fontWeight ?: FontWeight.SemiBold).shifted(weightOffset)),
        title4 = skinAdjusted.title4.copy(fontWeight = (skinAdjusted.title4.fontWeight ?: FontWeight.Medium).shifted(weightOffset)),
    )
}
