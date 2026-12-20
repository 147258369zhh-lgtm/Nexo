package io.github.mangi.nexo.ui.appearance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceAccentColor
import io.github.mangi.nexo.data.model.AppearanceFontFamily
import io.github.mangi.nexo.data.model.AppearanceGlassStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceSkin
import io.github.mangi.nexo.data.model.AppearanceThemeMode
import io.github.mangi.nexo.data.model.MAX_INTERFACE_SCALE
import io.github.mangi.nexo.data.model.MIN_INTERFACE_SCALE
import io.github.mangi.nexo.data.model.normalizeInterfaceScale
import io.github.mangi.nexo.ui.components.LanguagePreference
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSliderPreference as SliderPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun LazyListScope.appearanceTabBasicsItems(
    appearance: AppearanceSettings,
    showScaleDialog: Boolean,
    callbacks: AppearanceStudioCallbacks,
) {
    item(key = "basics_skin_mode_contrast") {
        BasicsSkinModeAndContrastGroup(appearance = appearance, callbacks = callbacks)
    }
    item(key = "basics_accent_swatches_hex") {
        BasicsAccentColorSection(appearance = appearance, callbacks = callbacks)
    }
    item(key = "basics_font_and_scale") {
        BasicsFontAndScaleGroup(
            appearance = appearance,
            showScaleDialog = showScaleDialog,
            callbacks = callbacks,
        )
    }
    item(key = "basics_language_gestures") {
        BasicsLanguageAndGesturesGroup(appearance = appearance, callbacks = callbacks)
    }
}

@Composable
private fun BasicsSkinModeAndContrastGroup(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    val skins = remember { listOf(AppearanceSkin.CLASSIC, AppearanceSkin.LIQUID_GLASS) }
    val skinLabels = listOf(
        stringResource(R.string.appearance_skin_classic),
        stringResource(R.string.appearance_skin_liquid_glass),
    )
    val glassStyles = AppearanceGlassStyle.entries
    val glassStyleLabels = listOf(
        stringResource(R.string.appearance_glass_style_clear),
        stringResource(R.string.appearance_glass_style_frosted),
    )
    val themeModes = AppearanceThemeMode.entries
    val themeModeLabels = listOf(
        stringResource(R.string.appearance_theme_system),
        stringResource(R.string.appearance_theme_light),
        stringResource(R.string.appearance_theme_dark),
    )

    var contrastDraft by remember { mutableFloatStateOf(appearance.surfaceContrastDelta * 100f) }
    LaunchedEffect(appearance.surfaceContrastDelta) {
        contrastDraft = appearance.surfaceContrastDelta * 100f
    }

    NexoSettingsSectionTitle("主题皮肤、明暗与界面色差")
    NexoSettingsGroup {
        OverlayDropdownPreference(
            title = stringResource(R.string.appearance_skin),
            items = skinLabels,
            selectedIndex = if (appearance.skin.isGlass) 1 else 0,
            onSelectedIndexChange = { index ->
                skins.getOrNull(index)?.let { skin ->
                    callbacks.update("皮肤材质 → ${skinLabels[index]}") { it.copy(skin = skin) }
                }
            },
        )
        AnimatedVisibility(
            visible = appearance.skin.isGlass,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            OverlayDropdownPreference(
                title = stringResource(R.string.appearance_glass_style),
                items = glassStyleLabels,
                selectedIndex = appearance.glassStyle.ordinal,
                onSelectedIndexChange = { index ->
                    glassStyles.getOrNull(index)?.let { style ->
                        callbacks.update("玻璃风格 → ${glassStyleLabels[index]}") { it.copy(glassStyle = style) }
                    }
                },
            )
        }
        OverlayDropdownPreference(
            title = stringResource(R.string.appearance_theme_mode),
            items = themeModeLabels,
            selectedIndex = appearance.themeMode.ordinal,
            onSelectedIndexChange = { index ->
                themeModes.getOrNull(index)?.let { mode ->
                    callbacks.update("深浅模式 → ${themeModeLabels[index]}") { it.copy(themeMode = mode) }
                }
            },
        )
        SwitchPreference(
            title = stringResource(R.string.appearance_pure_black),
            checked = appearance.pureBlackEnabled,
            onCheckedChange = { enabled ->
                callbacks.update("OLED 纯黑底色 → ${if (enabled) "开启" else "关闭"}") {
                    it.copy(pureBlackEnabled = enabled)
                }
            },
        )
        val deltaInt = contrastDraft.roundToInt()
        val deltaLabel = when {
            deltaInt > 0 -> "+$deltaInt%"
            deltaInt < 0 -> "$deltaInt%"
            else -> "0% (标准)"
        }
        SliderPreference(
            title = "界面与底色色差",
            summary = "保持卡片与按钮纯净原色，仅把底层画布调灰/调暗或调淡",
            value = contrastDraft.coerceIn(-100f, 100f),
            valueRange = -100f..100f,
            onValueChange = { value ->
                contrastDraft = value
                val pct = value.roundToInt()
                callbacks.previewLive("界面与底色色差 → ${if (pct > 0) "+$pct%" else "$pct%"}") {
                    it.copy(surfaceContrastDelta = (value / 100f).coerceIn(-1f, 1f))
                }
            },
            onValueChangeFinished = {
                val pct = contrastDraft.roundToInt()
                callbacks.update("界面与底色色差 → ${if (pct > 0) "+$pct%" else "$pct%"}") {
                    it.copy(surfaceContrastDelta = (contrastDraft / 100f).coerceIn(-1f, 1f))
                }
            },
            valueText = deltaLabel,
            showKeyPoints = true,
            keyPoints = listOf(-60f, 0f, 60f),
        )
    }
}

@Composable
private fun BasicsAccentColorSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    val colors = MiuixTheme.colorScheme
    val accentColors = AppearanceAccentColor.entries
    val accentLabels = listOf(
        stringResource(R.string.appearance_accent_system),
        stringResource(R.string.appearance_accent_blue),
        stringResource(R.string.appearance_accent_purple),
        stringResource(R.string.appearance_accent_pink),
        stringResource(R.string.appearance_accent_red),
        stringResource(R.string.appearance_accent_orange),
        stringResource(R.string.appearance_accent_yellow),
        stringResource(R.string.appearance_accent_green),
        stringResource(R.string.appearance_accent_teal),
    )
    val activeAccentColor = remember(
        appearance.customAccentEnabled,
        appearance.customAccentHue,
        appearance.customAccentSaturation,
        appearance.customAccentLightness,
        appearance.accentColor,
        colors.primary,
    ) {
        if (appearance.customAccentEnabled) {
            Color.hsl(
                hue = appearance.customAccentHue.coerceIn(0f, 360f),
                saturation = appearance.customAccentSaturation.coerceIn(0.15f, 1f),
                lightness = appearance.customAccentLightness.coerceIn(0.25f, 0.80f),
            )
        } else {
            accentSwatchColor(appearance.accentColor, colors.primary)
        }
    }
    val activeHex = remember(activeAccentColor) { colorToHexRgb(activeAccentColor) }

    NexoSettingsSectionTitle("主题强调色与自定义 HEX")
    NexoSettingsGroup {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (appearance.customAccentEnabled) "自定义强调色" else accentLabels[appearance.accentColor.ordinal],
                    style = MiuixTheme.textStyles.main.copy(fontWeight = FontWeight.Medium),
                    color = colors.onSurface,
                )
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.primary.copy(alpha = 0.12f))
                        .border(0.75.dp, colors.primary.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                        .clickable { callbacks.onOpenHexDialog(activeHex) }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = NexoIcons.Colorize,
                        contentDescription = "编辑 HEX 色值",
                        modifier = Modifier.size(14.dp),
                        tint = colors.primary,
                    )
                    Text(
                        text = "HEX $activeHex",
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = colors.primary,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                accentColors.forEachIndexed { index, accent ->
                    val swatchColor = accentSwatchColor(accent, colors.primary)
                    val selected = !appearance.customAccentEnabled && appearance.accentColor == accent
                    val checkTint = if (swatchColor.luminance() > 0.56f) Color(0xFF0F172A) else Color.White
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.clickable {
                            callbacks.update("强调色 → ${accentLabels[index]}") { current ->
                                current.copy(
                                    accentColor = accent,
                                    customAccentEnabled = false,
                                    monetEnabled = accent != AppearanceAccentColor.SYSTEM || current.monetEnabled,
                                )
                            }
                        },
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(swatchColor)
                                .border(
                                    width = if (selected) 2.2.dp else 1.dp,
                                    color = if (selected) colors.onSurface else Color.White.copy(alpha = 0.55f),
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) {
                                Icon(
                                    imageVector = NexoIcons.Check,
                                    contentDescription = accentLabels[index],
                                    modifier = Modifier.size(16.dp),
                                    tint = checkTint,
                                )
                            }
                        }
                        Text(
                            text = accentLabels[index].take(3),
                            style = MiuixTheme.textStyles.footnote2,
                            color = if (selected) colors.primary else colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BasicsFontAndScaleGroup(
    appearance: AppearanceSettings,
    showScaleDialog: Boolean,
    callbacks: AppearanceStudioCallbacks,
) {
    val fontFamilies = remember {
        listOf(
            AppearanceFontFamily.OPPO_SANS,
            AppearanceFontFamily.HARMONYOS_SANS,
            AppearanceFontFamily.SYSTEM,
            AppearanceFontFamily.NOTO_SANS_SC,
            AppearanceFontFamily.DENGXIAN,
            AppearanceFontFamily.MONOSPACE,
        )
    }
    val fontFamilyLabels = listOf(
        "OPPO Sans 4.0（大厂精选·推荐）",
        "HarmonyOS Sans SC（华为鸿蒙黑体）",
        "跟随手机系统字体（本机原生）",
        "思源黑体（Noto Sans SC）",
        "标准现代等线黑体（DengXian）",
        "标准方正等宽体（JetBrains Mono）",
    )
    var scaleDraft by remember { mutableFloatStateOf(appearance.interfaceScale * 100f) }
    LaunchedEffect(appearance.interfaceScale) {
        val target = appearance.interfaceScale * 100f
        if (kotlin.math.abs(scaleDraft - target) > 0.5f) {
            scaleDraft = target
        }
    }
    val canonicalFont = when (appearance.fontFamily) {
        AppearanceFontFamily.SANS_CLEAN_SQUARE -> AppearanceFontFamily.OPPO_SANS
        AppearanceFontFamily.SANS_GEOMETRIC_STD -> AppearanceFontFamily.HARMONYOS_SANS
        else -> appearance.fontFamily
    }
    val safeFontIndex = fontFamilies.indexOf(canonicalFont).takeIf { it >= 0 } ?: 0

    NexoSettingsSectionTitle("字体与界面缩放")
    NexoSettingsGroup {
        OverlayDropdownPreference(
            title = stringResource(R.string.appearance_font_family),
            summary = "已合法内置正版免费商用字体：OPPO Sans 4.0、HarmonyOS Sans SC",
            items = fontFamilyLabels,
            selectedIndex = safeFontIndex,
            onSelectedIndexChange = { index ->
                fontFamilies.getOrNull(index)?.let { family ->
                    callbacks.update("系统字体 → ${fontFamilyLabels[index].substringBefore('（')}") {
                        it.copy(fontFamily = family)
                    }
                }
            },
        )
        SliderPreference(
            title = stringResource(R.string.appearance_interface_scale),
            value = scaleDraft.coerceIn(MIN_INTERFACE_SCALE * 100f, MAX_INTERFACE_SCALE * 100f),
            onValueChange = { value ->
                scaleDraft = value
                val scale = normalizeInterfaceScale(value / 100f)
                callbacks.previewLive("界面整体缩放 → ${(scale * 100).roundToInt()}%") {
                    it.copy(interfaceScale = scale)
                }
            },
            valueRange = (MIN_INTERFACE_SCALE * 100f)..(MAX_INTERFACE_SCALE * 100f),
            onValueChangeFinished = {
                val scale = normalizeInterfaceScale(scaleDraft.roundToInt() / 100f)
                scaleDraft = scale * 100f
                callbacks.update("界面整体缩放 → ${(scale * 100).roundToInt()}%") { it.copy(interfaceScale = scale) }
            },
            valueText = "${scaleDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(80f, 90f, 100f, 110f),
            magnetThreshold = 0.01f,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
            onClick = { callbacks.onOpenScaleDialog(scaleDraft) },
            holdDownState = showScaleDialog,
        )
        NexoSettingsArrowPreference(
            title = stringResource(R.string.message_typography_title),
            startAction = { NexoIconTile(NexoIcons.TextFields, tone = NexoIconTone.TOOL) },
            onClick = callbacks.onOpenMessageTypography,
        )
    }
}

@Composable
private fun BasicsLanguageAndGesturesGroup(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    NexoSettingsSectionTitle("语言与导航手势")
    NexoSettingsGroup {
        LanguagePreference(
            startAction = { NexoIconTile(NexoIcons.Language, tone = NexoIconTone.MODEL) },
        )
        SwitchPreference(
            title = stringResource(R.string.appearance_swipe_dismiss),
            checked = appearance.swipeDismissEnabled,
            startAction = { NexoIconTile(NexoIcons.SwipeUp, tone = NexoIconTone.TOOL) },
            onCheckedChange = { enabled ->
                callbacks.update("边缘返回 → ${if (enabled) "开启" else "关闭"}") {
                    it.copy(swipeDismissEnabled = enabled)
                }
            },
        )
        SwitchPreference(
            title = stringResource(R.string.appearance_predictive_back),
            checked = appearance.predictiveBackEnabled,
            startAction = { NexoIconTile(NexoIcons.SwipeUp, tone = NexoIconTone.AUTOMATION) },
            onCheckedChange = { enabled ->
                callbacks.update("预测返回 → ${if (enabled) "开启" else "关闭"}") {
                    it.copy(predictiveBackEnabled = enabled)
                }
            },
        )
    }
}
