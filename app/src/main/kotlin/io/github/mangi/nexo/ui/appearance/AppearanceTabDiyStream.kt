package io.github.mangi.nexo.ui.appearance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceCanvasTint
import io.github.mangi.nexo.data.model.AppearancePaletteStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSliderPreference as SliderPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun LazyListScope.appearanceTabDiyStreamItems(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    item(key = "diy_chat_stream") {
        DiyChatStreamSection(appearance = appearance, callbacks = callbacks)
    }
    item(key = "diy_color_hsl") {
        DiyColorPaletteSection(appearance = appearance, callbacks = callbacks)
    }
    item(key = "diy_material_optics") {
        DiyMaterialOpticsSection(appearance = appearance, callbacks = callbacks)
    }
}

@Composable
private fun DiyChatStreamSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var opacityDraft by remember { mutableFloatStateOf(appearance.chatBubbleOpacity * 100f) }
    var fontScaleDraft by remember { mutableFloatStateOf(appearance.chatFontScale * 100f) }
    var lineHeightDraft by remember { mutableFloatStateOf(appearance.chatLineHeightMultiplier * 100f) }
    var codeScaleDraft by remember { mutableFloatStateOf(appearance.chatCodeFontScale * 100f) }

    LaunchedEffect(
        appearance.chatBubbleOpacity,
        appearance.chatFontScale,
        appearance.chatLineHeightMultiplier,
        appearance.chatCodeFontScale,
    ) {
        opacityDraft = appearance.chatBubbleOpacity * 100f
        fontScaleDraft = appearance.chatFontScale * 100f
        lineHeightDraft = appearance.chatLineHeightMultiplier * 100f
        codeScaleDraft = appearance.chatCodeFontScale * 100f
    }

    val bubbleStyles = remember {
        listOf("SOFT" to "柔和胶囊", "CARD" to "精致卡片", "MINIMAL" to "极简无框")
    }
    val densities = remember {
        listOf("COMPACT" to "紧凑", "COMFORTABLE" to "默认", "AIRY" to "舒展")
    }
    val styleLabel = bubbleStyles.firstOrNull { it.first == appearance.chatBubbleStyle }?.second ?: "柔和胶囊"
    val densityLabel = densities.firstOrNull { it.first == appearance.chatDensity }?.second ?: "默认"

    DiyCollapsibleSection(
        title = "会话与会议室消息流定制",
        badge = "$styleLabel · 气泡 ${opacityDraft.roundToInt()}% · 间距 $densityLabel",
        icon = NexoIcons.ChatBubbleOutline,
        tone = NexoIconTone.MODEL,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        headerAction = {
            NexoCompactAction(
                text = "重置",
                icon = NexoIcons.RestartAlt,
                onClick = {
                    callbacks.update("已重置消息流样式") { current ->
                        current.copy(
                            chatBubbleStyle = "SOFT",
                            chatBubbleOpacity = 1.0f,
                            chatFontScale = 1.0f,
                            chatLineHeightMultiplier = 1.0f,
                            chatCodeFontScale = 1.0f,
                            chatDensity = "COMFORTABLE",
                            chatShowReplyMetrics = true,
                        )
                    }
                },
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "气泡外观风格",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                bubbleStyles.forEach { (id, label) ->
                    NexoChoiceChip(
                        text = label,
                        selected = appearance.chatBubbleStyle == id,
                        onClick = {
                            callbacks.update("气泡风格 → $label") { it.copy(chatBubbleStyle = id) }
                        },
                    )
                }
            }
            Text(
                text = "消息排版密度",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                densities.forEach { (id, label) ->
                    NexoChoiceChip(
                        text = label,
                        selected = appearance.chatDensity == id,
                        onClick = {
                            callbacks.update("消息间距密度 → $label") { it.copy(chatDensity = id) }
                        },
                    )
                }
            }
        }
        SliderPreference(
            title = "消息气泡不透明度",
            value = opacityDraft.coerceIn(35f, 100f),
            valueRange = 35f..100f,
            onValueChange = { value ->
                opacityDraft = value
                callbacks.previewLive("气泡不透明度 → ${value.roundToInt()}%") { it.copy(chatBubbleOpacity = value / 100f) }
            },
            onValueChangeFinished = {
                callbacks.update("气泡不透明度 → ${opacityDraft.roundToInt()}%") { it.copy(chatBubbleOpacity = opacityDraft / 100f) }
            },
            valueText = "${opacityDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(45f, 75f, 100f),
        )
        SliderPreference(
            title = "正文文字缩放",
            value = fontScaleDraft.coerceIn(85f, 125f),
            valueRange = 85f..125f,
            onValueChange = { value ->
                fontScaleDraft = value
                callbacks.previewLive("消息正文字号 → ${value.roundToInt()}%") { it.copy(chatFontScale = value / 100f) }
            },
            onValueChangeFinished = {
                callbacks.update("消息正文字号 → ${fontScaleDraft.roundToInt()}%") { it.copy(chatFontScale = fontScaleDraft / 100f) }
            },
            valueText = "${fontScaleDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(90f, 100f, 115f),
        )
        SliderPreference(
            title = "正文行距倍率",
            value = lineHeightDraft.coerceIn(90f, 130f),
            valueRange = 90f..130f,
            onValueChange = { value ->
                lineHeightDraft = value
                callbacks.previewLive("消息行距 → ${value.roundToInt()}%") { it.copy(chatLineHeightMultiplier = value / 100f) }
            },
            onValueChangeFinished = {
                callbacks.update("消息行距 → ${lineHeightDraft.roundToInt()}%") { it.copy(chatLineHeightMultiplier = lineHeightDraft / 100f) }
            },
            valueText = "${lineHeightDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(95f, 100f, 115f),
        )
        SliderPreference(
            title = "代码块文字缩放",
            value = codeScaleDraft.coerceIn(85f, 120f),
            valueRange = 85f..120f,
            onValueChange = { value ->
                codeScaleDraft = value
                callbacks.previewLive("代码字号 → ${value.roundToInt()}%") { it.copy(chatCodeFontScale = value / 100f) }
            },
            onValueChangeFinished = {
                callbacks.update("代码字号 → ${codeScaleDraft.roundToInt()}%") { it.copy(chatCodeFontScale = codeScaleDraft / 100f) }
            },
            valueText = "${codeScaleDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(90f, 100f, 110f),
        )
        SwitchPreference(
            title = "显示回复耗时与 tok/s 速率",
            checked = appearance.chatShowReplyMetrics,
            onCheckedChange = { enabled ->
                callbacks.update("回复耗时/速率 → ${if (enabled) "显示" else "隐藏"}") {
                    it.copy(chatShowReplyMetrics = enabled)
                }
            },
        )
    }
}

@Composable
private fun DiyColorPaletteSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var hueDraft by remember { mutableFloatStateOf(appearance.customAccentHue) }
    var satDraft by remember { mutableFloatStateOf(appearance.customAccentSaturation * 100f) }
    var lightDraft by remember { mutableFloatStateOf(appearance.customAccentLightness * 100f) }
    var secShiftDraft by remember { mutableFloatStateOf(appearance.secondaryHueShift) }

    LaunchedEffect(
        appearance.customAccentHue,
        appearance.customAccentSaturation,
        appearance.customAccentLightness,
        appearance.secondaryHueShift,
    ) {
        hueDraft = appearance.customAccentHue
        satDraft = appearance.customAccentSaturation * 100f
        lightDraft = appearance.customAccentLightness * 100f
        secShiftDraft = appearance.secondaryHueShift
    }

    val paletteStyles = AppearancePaletteStyle.entries
    val paletteLabels = listOf(
        stringResource(R.string.appearance_palette_tonal_spot),
        stringResource(R.string.appearance_palette_neutral),
        stringResource(R.string.appearance_palette_vibrant),
        stringResource(R.string.appearance_palette_expressive),
        stringResource(R.string.appearance_palette_rainbow),
        stringResource(R.string.appearance_palette_fruit_salad),
        stringResource(R.string.appearance_palette_monochrome),
        stringResource(R.string.appearance_palette_fidelity),
        stringResource(R.string.appearance_palette_content),
    )
    val canvasTints = AppearanceCanvasTint.entries
    val canvasTintLabels = listOf(
        "标准纯净底（默认）",
        "温润丝绸暖瓷",
        "清冷极地雾白",
        "护眼羊皮米黄",
        "深邃冷岩灰底",
    )
    val liveCustomColor = remember(hueDraft, satDraft, lightDraft) {
        Color.hsl(hueDraft.coerceIn(0f, 360f), (satDraft / 100f).coerceIn(0.15f, 1f), (lightDraft / 100f).coerceIn(0.25f, 0.80f))
    }

    DiyCollapsibleSection(
        title = "色彩、HSL/HEX 与画布色调",
        badge = if (appearance.customAccentEnabled) "HEX ${colorToHexRgb(liveCustomColor)}" else canvasTintLabels[appearance.canvasTintPreset.ordinal].substringBefore('（'),
        icon = NexoIcons.AutoAwesome,
        tone = NexoIconTone.DATA,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        headerAction = {
            NexoCompactAction(
                text = "HEX",
                icon = NexoIcons.Colorize,
                onClick = { callbacks.onOpenHexDialog(colorToHexRgb(liveCustomColor)) },
            )
        },
    ) {
        OverlayDropdownPreference(
            title = "页面画布底色冷暖色调",
            items = canvasTintLabels,
            selectedIndex = appearance.canvasTintPreset.ordinal,
            onSelectedIndexChange = { index ->
                canvasTints.getOrNull(index)?.let { preset ->
                    callbacks.update("画布底色 → ${canvasTintLabels[index]}") { it.copy(canvasTintPreset = preset) }
                }
            },
        )
        SwitchPreference(
            title = stringResource(R.string.appearance_monet),
            checked = appearance.monetEnabled,
            onCheckedChange = { enabled ->
                callbacks.update("动态取色 → ${if (enabled) "开启" else "关闭"}") { it.copy(monetEnabled = enabled) }
            },
        )
        OverlayDropdownPreference(
            title = stringResource(R.string.appearance_palette_style),
            items = paletteLabels,
            selectedIndex = appearance.paletteStyle.ordinal,
            onSelectedIndexChange = { index ->
                paletteStyles.getOrNull(index)?.let { style ->
                    callbacks.update("调色盘风格 → ${paletteLabels[index]}") { it.copy(paletteStyle = style, monetEnabled = true) }
                }
            },
        )
        SwitchPreference(
            title = "启用 HSL / HEX 自定义主色",
            checked = appearance.customAccentEnabled,
            onCheckedChange = { enabled ->
                callbacks.update("自定义主色 → ${if (enabled) "开启" else "关闭"}") {
                    it.copy(customAccentEnabled = enabled, monetEnabled = if (enabled) true else it.monetEnabled)
                }
            },
        )
        AnimatedVisibility(
            visible = appearance.customAccentEnabled,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(liveCustomColor)
                            .border(1.dp, Color.White.copy(alpha = 0.7f), CircleShape),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(10.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.horizontalGradient(
                                    listOf(
                                        Color.hsl(0f, 0.85f, 0.55f),
                                        Color.hsl(60f, 0.85f, 0.55f),
                                        Color.hsl(120f, 0.85f, 0.55f),
                                        Color.hsl(180f, 0.85f, 0.55f),
                                        Color.hsl(240f, 0.85f, 0.55f),
                                        Color.hsl(300f, 0.85f, 0.55f),
                                        Color.hsl(360f, 0.85f, 0.55f),
                                    ),
                                ),
                            ),
                    )
                    Text(
                        text = colorToHexRgb(liveCustomColor),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                SliderPreference(
                    title = "主色色相 (Hue)",
                    value = hueDraft.coerceIn(0f, 360f),
                    valueRange = 0f..360f,
                    onValueChange = { v ->
                        hueDraft = v
                        callbacks.previewLive("主色色相 → ${v.roundToInt()}°") { it.copy(customAccentHue = v, customAccentEnabled = true) }
                    },
                    onValueChangeFinished = {
                        callbacks.update("主色色相 → ${hueDraft.roundToInt()}°") { it.copy(customAccentHue = hueDraft, customAccentEnabled = true) }
                    },
                    valueText = "${hueDraft.roundToInt()}°",
                )
                SliderPreference(
                    title = "主色饱和度 (Saturation)",
                    value = satDraft.coerceIn(15f, 100f),
                    valueRange = 15f..100f,
                    onValueChange = { v ->
                        satDraft = v
                        callbacks.previewLive("主色饱和度 → ${v.roundToInt()}%") { it.copy(customAccentSaturation = v / 100f, customAccentEnabled = true) }
                    },
                    onValueChangeFinished = {
                        callbacks.update("主色饱和度 → ${satDraft.roundToInt()}%") { it.copy(customAccentSaturation = satDraft / 100f, customAccentEnabled = true) }
                    },
                    valueText = "${satDraft.roundToInt()}%",
                )
                SliderPreference(
                    title = "主色明度 (Lightness)",
                    value = lightDraft.coerceIn(25f, 80f),
                    valueRange = 25f..80f,
                    onValueChange = { v ->
                        lightDraft = v
                        callbacks.previewLive("主色明度 → ${v.roundToInt()}%") { it.copy(customAccentLightness = v / 100f, customAccentEnabled = true) }
                    },
                    onValueChangeFinished = {
                        callbacks.update("主色明度 → ${lightDraft.roundToInt()}%") { it.copy(customAccentLightness = lightDraft / 100f, customAccentEnabled = true) }
                    },
                    valueText = "${lightDraft.roundToInt()}%",
                )
            }
        }
        SliderPreference(
            title = "次级强调色色相偏移",
            value = secShiftDraft.coerceIn(-120f, 120f),
            valueRange = -120f..120f,
            onValueChange = { v ->
                secShiftDraft = v
                callbacks.previewLive("次级色相偏移 → ${v.roundToInt()}°") { it.copy(secondaryHueShift = v) }
            },
            onValueChangeFinished = {
                callbacks.update("次级色相偏移 → ${secShiftDraft.roundToInt()}°") { it.copy(secondaryHueShift = secShiftDraft) }
            },
            valueText = "${if (secShiftDraft > 0) "+" else ""}${secShiftDraft.roundToInt()}°",
            showKeyPoints = true,
            keyPoints = listOf(-60f, 0f, 60f),
        )
    }
}
