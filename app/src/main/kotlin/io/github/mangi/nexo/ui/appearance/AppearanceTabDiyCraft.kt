package io.github.mangi.nexo.ui.appearance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceDividerInset
import io.github.mangi.nexo.data.model.AppearanceFontFamily
import io.github.mangi.nexo.data.model.AppearanceHapticStrength
import io.github.mangi.nexo.data.model.AppearanceIconStyle
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoHapticEvent
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSliderPreference as SliderPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.performNexoHaptic
import java.util.Locale
import kotlin.math.roundToInt

internal fun LazyListScope.appearanceTabDiyCraftItems(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    item(key = "diy_icons_layout") {
        DiyIconsAndLayoutSection(appearance = appearance, callbacks = callbacks)
    }
    item(key = "diy_controls_dialogs") {
        DiyControlsAndDialogsSection(appearance = appearance, callbacks = callbacks)
    }
    item(key = "diy_typography_motion_haptics") {
        DiyTypographyMotionAndHapticsSection(appearance = appearance, callbacks = callbacks)
    }
}

@Composable
private fun DiyIconsAndLayoutSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    var iconSizeDraft by remember { mutableFloatStateOf(appearance.iconSizeDp) }
    var iconSecAlphaDraft by remember { mutableFloatStateOf(appearance.iconSecondaryAlpha * 100f) }
    var iconVibrancyDraft by remember { mutableFloatStateOf(appearance.iconVibrancy * 100f) }
    var cardMarginDraft by remember { mutableFloatStateOf(appearance.cardHorizontalMarginDp) }
    var rowPaddingDraft by remember { mutableFloatStateOf(appearance.rowVerticalPaddingDp) }
    var spacingDraft by remember { mutableFloatStateOf(appearance.cardSpacingScale * 100f) }
    var dividerThickDraft by remember { mutableFloatStateOf(appearance.dividerThicknessDp) }
    var dividerAlphaDraft by remember { mutableFloatStateOf(appearance.dividerAlphaScale * 100f) }

    LaunchedEffect(
        appearance.iconSizeDp,
        appearance.iconSecondaryAlpha,
        appearance.iconVibrancy,
        appearance.cardHorizontalMarginDp,
        appearance.rowVerticalPaddingDp,
        appearance.cardSpacingScale,
        appearance.dividerThicknessDp,
        appearance.dividerAlphaScale,
    ) {
        iconSizeDraft = appearance.iconSizeDp
        iconSecAlphaDraft = appearance.iconSecondaryAlpha * 100f
        iconVibrancyDraft = appearance.iconVibrancy * 100f
        cardMarginDraft = appearance.cardHorizontalMarginDp
        rowPaddingDraft = appearance.rowVerticalPaddingDp
        spacingDraft = appearance.cardSpacingScale * 100f
        dividerThickDraft = appearance.dividerThicknessDp
        dividerAlphaDraft = appearance.dividerAlphaScale * 100f
    }

    val iconStyles = AppearanceIconStyle.entries
    val iconStyleLabels = listOf(
        "经典高对比双色（原厂鲜明推荐）",
        "经典冷暖雅致双色（iOS 经典搭配）",
        "经典琉璃浮雕双色（ColorOS 立体层次）",
    )
    val dividerInsets = AppearanceDividerInset.entries
    val dividerInsetLabels = listOf("对齐文字左缘（推荐）", "通栏延伸（左右留白 16dp）", "完全隐藏分割线")
    val safeStyleOrdinal = appearance.iconStyle.ordinal.coerceIn(0, iconStyleLabels.lastIndex)

    DiyCollapsibleSection(
        title = "图标风格、间距与分割线",
        badge = "图标 ${iconSizeDraft.roundToInt()}dp · 边距 ${cardMarginDraft.roundToInt()}dp · 行高 ${rowPaddingDraft.roundToInt()}dp",
        icon = NexoIcons.Apps,
        tone = NexoIconTone.SYSTEM,
        expanded = expanded,
        onToggle = { expanded = !expanded },
    ) {
        OverlayDropdownPreference(
            title = "图标双色层次风格",
            items = iconStyleLabels,
            selectedIndex = safeStyleOrdinal,
            onSelectedIndexChange = { index ->
                iconStyles.getOrNull(index)?.let { style ->
                    callbacks.update("图标风格 → ${iconStyleLabels[index].substringBefore('（')}") { it.copy(iconStyle = style) }
                }
            },
        )
        SliderPreference(
            title = "图标视觉尺寸",
            value = iconSizeDraft.coerceIn(18f, 30f),
            valueRange = 18f..30f,
            onValueChange = { v -> iconSizeDraft = v; callbacks.previewLive("图标尺寸 → ${v.roundToInt()}dp") { it.copy(iconSizeDp = v) } },
            onValueChangeFinished = { callbacks.update("图标尺寸 → ${iconSizeDraft.roundToInt()}dp") { it.copy(iconSizeDp = iconSizeDraft) } },
            valueText = "${iconSizeDraft.roundToInt()} dp",
        )
        SliderPreference(
            title = "双色图标副层浓度",
            value = iconSecAlphaDraft.coerceIn(18f, 85f),
            valueRange = 18f..85f,
            onValueChange = { v -> iconSecAlphaDraft = v; callbacks.previewLive("图标副层 → ${v.roundToInt()}%") { it.copy(iconSecondaryAlpha = v / 100f) } },
            onValueChangeFinished = { callbacks.update("图标副层 → ${iconSecAlphaDraft.roundToInt()}%") { it.copy(iconSecondaryAlpha = iconSecAlphaDraft / 100f) } },
            valueText = "${iconSecAlphaDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "图标色彩鲜艳度",
            value = iconVibrancyDraft.coerceIn(50f, 250f),
            valueRange = 50f..250f,
            onValueChange = { v -> iconVibrancyDraft = v; callbacks.previewLive("图标鲜艳度 → ${v.roundToInt()}%") { it.copy(iconVibrancy = v / 100f) } },
            onValueChangeFinished = { callbacks.update("图标鲜艳度 → ${iconVibrancyDraft.roundToInt()}%") { it.copy(iconVibrancy = iconVibrancyDraft / 100f) } },
            valueText = "${iconVibrancyDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "卡片左右页面外边距",
            value = cardMarginDraft.coerceIn(8f, 24f),
            valueRange = 8f..24f,
            onValueChange = { v -> cardMarginDraft = v; callbacks.previewLive("页面边距 → ${v.roundToInt()}dp") { it.copy(cardHorizontalMarginDp = v) } },
            onValueChangeFinished = { callbacks.update("页面边距 → ${cardMarginDraft.roundToInt()}dp") { it.copy(cardHorizontalMarginDp = cardMarginDraft) } },
            valueText = "${cardMarginDraft.roundToInt()} dp",
        )
        SliderPreference(
            title = "列表行上下内边距",
            value = rowPaddingDraft.coerceIn(8f, 20f),
            valueRange = 8f..20f,
            onValueChange = { v -> rowPaddingDraft = v; callbacks.previewLive("列表行高 → ${v.roundToInt()}dp") { it.copy(rowVerticalPaddingDp = v) } },
            onValueChangeFinished = { callbacks.update("列表行高 → ${rowPaddingDraft.roundToInt()}dp") { it.copy(rowVerticalPaddingDp = rowPaddingDraft) } },
            valueText = "${rowPaddingDraft.roundToInt()} dp",
        )
        SliderPreference(
            title = "分组与卡片垂直间距",
            value = spacingDraft.coerceIn(60f, 160f),
            valueRange = 60f..160f,
            onValueChange = { v -> spacingDraft = v; callbacks.previewLive("卡片间距 → ${v.roundToInt()}%") { it.copy(cardSpacingScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("卡片间距 → ${spacingDraft.roundToInt()}%") { it.copy(cardSpacingScale = spacingDraft / 100f) } },
            valueText = "${spacingDraft.roundToInt()}%",
        )
        OverlayDropdownPreference(
            title = "列表分割线缩进模式",
            items = dividerInsetLabels,
            selectedIndex = appearance.dividerInsetMode.ordinal,
            onSelectedIndexChange = { index ->
                dividerInsets.getOrNull(index)?.let { mode ->
                    callbacks.update("分割线模式 → ${dividerInsetLabels[index]}") { it.copy(dividerInsetMode = mode) }
                }
            },
        )
        AnimatedVisibility(visible = appearance.dividerInsetMode != AppearanceDividerInset.HIDDEN) {
            Column {
                SliderPreference(
                    title = "列表分割线粗细",
                    value = dividerThickDraft.coerceIn(0.3f, 1.5f),
                    valueRange = 0.3f..1.5f,
                    onValueChange = { v -> dividerThickDraft = v; callbacks.previewLive("分割线粗细 → ${String.format(Locale.US, "%.1f", v)}dp") { it.copy(dividerThicknessDp = v) } },
                    onValueChangeFinished = { callbacks.update("分割线粗细 → ${String.format(Locale.US, "%.1f", dividerThickDraft)}dp") { it.copy(dividerThicknessDp = dividerThickDraft) } },
                    valueText = "${String.format(Locale.US, "%.1f", dividerThickDraft)} dp",
                )
                SliderPreference(
                    title = "列表分割线浓度",
                    value = dividerAlphaDraft.coerceIn(0f, 180f),
                    valueRange = 0f..180f,
                    onValueChange = { v -> dividerAlphaDraft = v; callbacks.previewLive("分割线浓度 → ${v.roundToInt()}%") { it.copy(dividerAlphaScale = v / 100f) } },
                    onValueChangeFinished = { callbacks.update("分割线浓度 → ${dividerAlphaDraft.roundToInt()}%") { it.copy(dividerAlphaScale = dividerAlphaDraft / 100f) } },
                    valueText = "${dividerAlphaDraft.roundToInt()}%",
                )
            }
        }
    }
}

@Composable
private fun DiyControlsAndDialogsSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    var btnCornerDraft by remember { mutableFloatStateOf(appearance.buttonCornerScale * 100f) }
    var btnHeightDraft by remember { mutableFloatStateOf(appearance.buttonHeightScale * 100f) }
    var sliderTrackDraft by remember { mutableFloatStateOf(appearance.sliderTrackHeightDp) }
    var sliderThumbDraft by remember { mutableFloatStateOf(appearance.sliderThumbSizeDp) }
    var switchScaleDraft by remember { mutableFloatStateOf(appearance.switchScale * 100f) }
    var inputCornerDraft by remember { mutableFloatStateOf(appearance.inputCornerScale * 100f) }
    var inputBorderDraft by remember { mutableFloatStateOf(appearance.inputBorderScale * 100f) }
    var dialogCornerDraft by remember { mutableFloatStateOf(appearance.dialogCornerRadiusDp) }
    var dialogOpacityDraft by remember { mutableFloatStateOf(appearance.dialogOpacityMultiplier * 100f) }
    var dialogDimDraft by remember { mutableFloatStateOf(appearance.dialogDimAmount * 100f) }
    var dialogBorderDraft by remember { mutableFloatStateOf(appearance.dialogBorderIntensity * 100f) }

    LaunchedEffect(
        appearance.buttonCornerScale,
        appearance.buttonHeightScale,
        appearance.sliderTrackHeightDp,
        appearance.sliderThumbSizeDp,
        appearance.switchScale,
        appearance.inputCornerScale,
        appearance.inputBorderScale,
        appearance.dialogCornerRadiusDp,
        appearance.dialogOpacityMultiplier,
        appearance.dialogDimAmount,
        appearance.dialogBorderIntensity,
    ) {
        btnCornerDraft = appearance.buttonCornerScale * 100f
        btnHeightDraft = appearance.buttonHeightScale * 100f
        sliderTrackDraft = appearance.sliderTrackHeightDp
        sliderThumbDraft = appearance.sliderThumbSizeDp
        switchScaleDraft = appearance.switchScale * 100f
        inputCornerDraft = appearance.inputCornerScale * 100f
        inputBorderDraft = appearance.inputBorderScale * 100f
        dialogCornerDraft = appearance.dialogCornerRadiusDp
        dialogOpacityDraft = appearance.dialogOpacityMultiplier * 100f
        dialogDimDraft = appearance.dialogDimAmount * 100f
        dialogBorderDraft = appearance.dialogBorderIntensity * 100f
    }

    DiyCollapsibleSection(
        title = "控件与弹窗几何微雕",
        badge = "按钮圆角 ${btnCornerDraft.roundToInt()}% · 弹窗 ${dialogCornerDraft.roundToInt()}dp",
        icon = NexoIcons.Tune,
        tone = NexoIconTone.AUTOMATION,
        expanded = expanded,
        onToggle = { expanded = !expanded },
    ) {
        SliderPreference(
            title = "按钮圆角比例",
            value = btnCornerDraft.coerceIn(40f, 160f),
            valueRange = 40f..160f,
            onValueChange = { v -> btnCornerDraft = v; callbacks.previewLive("按钮圆角 → ${v.roundToInt()}%") { it.copy(buttonCornerScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("按钮圆角 → ${btnCornerDraft.roundToInt()}%") { it.copy(buttonCornerScale = btnCornerDraft / 100f) } },
            valueText = "${btnCornerDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "按钮高度饱满度",
            value = btnHeightDraft.coerceIn(82f, 122f),
            valueRange = 82f..122f,
            onValueChange = { v -> btnHeightDraft = v; callbacks.previewLive("按钮高度 → ${v.roundToInt()}%") { it.copy(buttonHeightScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("按钮高度 → ${btnHeightDraft.roundToInt()}%") { it.copy(buttonHeightScale = btnHeightDraft / 100f) } },
            valueText = "${btnHeightDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "滑杆轨道粗细",
            value = sliderTrackDraft.coerceIn(3f, 14f),
            valueRange = 3f..14f,
            onValueChange = { v -> sliderTrackDraft = v; callbacks.previewLive("滑杆轨道 → ${String.format(Locale.US, "%.1f", v)}dp") { it.copy(sliderTrackHeightDp = v) } },
            onValueChangeFinished = { callbacks.update("滑杆轨道 → ${String.format(Locale.US, "%.1f", sliderTrackDraft)}dp") { it.copy(sliderTrackHeightDp = sliderTrackDraft) } },
            valueText = "${String.format(Locale.US, "%.1f", sliderTrackDraft)} dp",
        )
        SliderPreference(
            title = "滑杆圆球滑块大小",
            value = sliderThumbDraft.coerceIn(14f, 26f),
            valueRange = 14f..26f,
            onValueChange = { v -> sliderThumbDraft = v; callbacks.previewLive("滑块大小 → ${v.roundToInt()}dp") { it.copy(sliderThumbSizeDp = v) } },
            onValueChangeFinished = { callbacks.update("滑块大小 → ${sliderThumbDraft.roundToInt()}dp") { it.copy(sliderThumbSizeDp = sliderThumbDraft) } },
            valueText = "${sliderThumbDraft.roundToInt()} dp",
        )
        SliderPreference(
            title = "开关视觉比例",
            value = switchScaleDraft.coerceIn(82f, 118f),
            valueRange = 82f..118f,
            onValueChange = { v -> switchScaleDraft = v; callbacks.previewLive("开关比例 → ${v.roundToInt()}%") { it.copy(switchScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("开关比例 → ${switchScaleDraft.roundToInt()}%") { it.copy(switchScale = switchScaleDraft / 100f) } },
            valueText = "${switchScaleDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "输入框圆角比例",
            value = inputCornerDraft.coerceIn(50f, 150f),
            valueRange = 50f..150f,
            onValueChange = { v -> inputCornerDraft = v; callbacks.previewLive("输入框圆角 → ${v.roundToInt()}%") { it.copy(inputCornerScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("输入框圆角 → ${inputCornerDraft.roundToInt()}%") { it.copy(inputCornerScale = inputCornerDraft / 100f) } },
            valueText = "${inputCornerDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "输入框边框粗细",
            value = inputBorderDraft.coerceIn(30f, 180f),
            valueRange = 30f..180f,
            onValueChange = { v -> inputBorderDraft = v; callbacks.previewLive("输入框边框 → ${v.roundToInt()}%") { it.copy(inputBorderScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("输入框边框 → ${inputBorderDraft.roundToInt()}%") { it.copy(inputBorderScale = inputBorderDraft / 100f) } },
            valueText = "${inputBorderDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "弹窗与底部抽屉圆角",
            value = dialogCornerDraft.coerceIn(14f, 38f),
            valueRange = 14f..38f,
            onValueChange = { v -> dialogCornerDraft = v; callbacks.previewLive("弹窗圆角 → ${v.roundToInt()}dp") { it.copy(dialogCornerRadiusDp = v) } },
            onValueChangeFinished = { callbacks.update("弹窗圆角 → ${dialogCornerDraft.roundToInt()}dp") { it.copy(dialogCornerRadiusDp = dialogCornerDraft) } },
            valueText = "${dialogCornerDraft.roundToInt()} dp",
        )
        SliderPreference(
            title = "弹窗透度/实度",
            value = dialogOpacityDraft.coerceIn(25f, 145f),
            valueRange = 25f..145f,
            onValueChange = { v -> dialogOpacityDraft = v; callbacks.previewLive("弹窗透度 → ${v.roundToInt()}%") { it.copy(dialogOpacityMultiplier = v / 100f) } },
            onValueChangeFinished = { callbacks.update("弹窗透度 → ${dialogOpacityDraft.roundToInt()}%") { it.copy(dialogOpacityMultiplier = dialogOpacityDraft / 100f) } },
            valueText = "${dialogOpacityDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "弹窗遮罩压暗浓度",
            value = dialogDimDraft.coerceIn(8f, 75f),
            valueRange = 8f..75f,
            onValueChange = { v -> dialogDimDraft = v; callbacks.previewLive("弹窗遮罩 → ${v.roundToInt()}%") { it.copy(dialogDimAmount = v / 100f) } },
            onValueChangeFinished = { callbacks.update("弹窗遮罩 → ${dialogDimDraft.roundToInt()}%") { it.copy(dialogDimAmount = dialogDimDraft / 100f) } },
            valueText = "${dialogDimDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "弹窗切边高光强度",
            value = dialogBorderDraft.coerceIn(0f, 180f),
            valueRange = 0f..180f,
            onValueChange = { v -> dialogBorderDraft = v; callbacks.previewLive("弹窗切边 → ${v.roundToInt()}%") { it.copy(dialogBorderIntensity = v / 100f) } },
            onValueChangeFinished = { callbacks.update("弹窗切边 → ${dialogBorderDraft.roundToInt()}%") { it.copy(dialogBorderIntensity = dialogBorderDraft / 100f) } },
            valueText = "${dialogBorderDraft.roundToInt()}%",
        )
    }
}

@Composable
private fun DiyTypographyMotionAndHapticsSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    val view = LocalView.current
    var expandedFont by rememberSaveable { mutableStateOf(false) }
    var expandedMotion by rememberSaveable { mutableStateOf(false) }

    var fontWeightDraft by remember { mutableFloatStateOf(appearance.fontWeightOffset.toFloat()) }
    var letterSpacingDraft by remember { mutableFloatStateOf(appearance.globalLetterSpacingSp) }
    var lineHeightDraft by remember { mutableFloatStateOf(appearance.globalLineHeightScale * 100f) }
    var titleScaleDraft by remember { mutableFloatStateOf(appearance.titleScaleMultiplier * 100f) }
    var bounceDraft by remember { mutableFloatStateOf(appearance.bounceIntensity * 100f) }
    var dampingDraft by remember { mutableFloatStateOf(appearance.springDamping * 100f) }
    var stiffnessDraft by remember { mutableFloatStateOf(appearance.springStiffness) }
    var animSpeedDraft by remember { mutableFloatStateOf(appearance.animationSpeedScale * 100f) }

    LaunchedEffect(
        appearance.fontWeightOffset,
        appearance.globalLetterSpacingSp,
        appearance.globalLineHeightScale,
        appearance.titleScaleMultiplier,
        appearance.bounceIntensity,
        appearance.springDamping,
        appearance.springStiffness,
        appearance.animationSpeedScale,
    ) {
        fontWeightDraft = appearance.fontWeightOffset.toFloat()
        letterSpacingDraft = appearance.globalLetterSpacingSp
        lineHeightDraft = appearance.globalLineHeightScale * 100f
        titleScaleDraft = appearance.titleScaleMultiplier * 100f
        bounceDraft = appearance.bounceIntensity * 100f
        dampingDraft = appearance.springDamping * 100f
        stiffnessDraft = appearance.springStiffness
        animSpeedDraft = appearance.animationSpeedScale * 100f
    }

    val hapticStrengths = AppearanceHapticStrength.entries
    val hapticLabels = listOf(
        "关闭触觉振动",
        "轻柔微振（Light Tick）",
        "清脆微动（Crisp Tick · 默认）",
        "扎实机械按键（Mechanical Click）",
        "强力重锤确认（Heavy Impact）",
    )

    DiyCollapsibleSection(
        title = "全局字重、字距与字阶精调",
        badge = "字重 ${if (fontWeightDraft > 0) "+" else ""}${fontWeightDraft.roundToInt()} · 行高 ${lineHeightDraft.roundToInt()}%",
        icon = NexoIcons.TextFields,
        tone = NexoIconTone.MEMORY,
        expanded = expandedFont,
        onToggle = { expandedFont = !expandedFont },
        headerAction = {
            NexoCompactAction(
                text = "重置字阶",
                icon = NexoIcons.RestartAlt,
                onClick = {
                    callbacks.update("已重置全局字阶") { current ->
                        current.copy(
                            fontFamily = AppearanceFontFamily.OPPO_SANS,
                            fontWeightOffset = 0,
                            globalLetterSpacingSp = 0f,
                            globalLineHeightScale = 1f,
                            titleScaleMultiplier = 1f,
                        )
                    }
                },
            )
        },
    ) {
        SliderPreference(
            title = "全局字体粗细偏移",
            value = fontWeightDraft.coerceIn(-150f, 250f),
            valueRange = -150f..250f,
            onValueChange = { v -> fontWeightDraft = v; callbacks.previewLive("字重偏移 → ${v.roundToInt()}") { it.copy(fontWeightOffset = v.roundToInt()) } },
            onValueChangeFinished = { callbacks.update("字重偏移 → ${fontWeightDraft.roundToInt()}") { it.copy(fontWeightOffset = fontWeightDraft.roundToInt()) } },
            valueText = "${if (fontWeightDraft > 0) "+" else ""}${fontWeightDraft.roundToInt()}",
        )
        SliderPreference(
            title = "全局字符间距",
            value = letterSpacingDraft.coerceIn(-0.4f, 1.8f),
            valueRange = -0.4f..1.8f,
            onValueChange = { v -> letterSpacingDraft = v; callbacks.previewLive("字距 → ${String.format(Locale.US, "%.1f", v)}sp") { it.copy(globalLetterSpacingSp = v) } },
            onValueChangeFinished = { callbacks.update("字距 → ${String.format(Locale.US, "%.1f", letterSpacingDraft)}sp") { it.copy(globalLetterSpacingSp = letterSpacingDraft) } },
            valueText = "${String.format(Locale.US, "%.1f", letterSpacingDraft)} sp",
        )
        SliderPreference(
            title = "全局行高倍率",
            value = lineHeightDraft.coerceIn(85f, 128f),
            valueRange = 85f..128f,
            onValueChange = { v -> lineHeightDraft = v; callbacks.previewLive("全局行高 → ${v.roundToInt()}%") { it.copy(globalLineHeightScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("全局行高 → ${lineHeightDraft.roundToInt()}%") { it.copy(globalLineHeightScale = lineHeightDraft / 100f) } },
            valueText = "${lineHeightDraft.roundToInt()}%",
        )
        SliderPreference(
            title = "标题字阶对比度",
            value = titleScaleDraft.coerceIn(88f, 125f),
            valueRange = 88f..125f,
            onValueChange = { v -> titleScaleDraft = v; callbacks.previewLive("标题对比度 → ${v.roundToInt()}%") { it.copy(titleScaleMultiplier = v / 100f) } },
            onValueChangeFinished = { callbacks.update("标题对比度 → ${titleScaleDraft.roundToInt()}%") { it.copy(titleScaleMultiplier = titleScaleDraft / 100f) } },
            valueText = "${titleScaleDraft.roundToInt()}%",
        )
    }

    DiyCollapsibleSection(
        title = "物理弹簧动效与触觉振感",
        badge = "回弹 ${bounceDraft.roundToInt()}% · ${hapticLabels[appearance.hapticStrength.ordinal].substringBefore('（')}",
        icon = NexoIcons.Bolt,
        tone = NexoIconTone.AUTOMATION,
        expanded = expandedMotion,
        onToggle = { expandedMotion = !expandedMotion },
        headerAction = {
            NexoCompactAction(
                text = "试振",
                icon = NexoIcons.Vibration,
                onClick = { performNexoHaptic(view, appearance.copy(pressFeedbackEnabled = true), NexoHapticEvent.TAP) },
            )
        },
    ) {
        SwitchPreference(
            title = stringResource(R.string.appearance_press_feedback),
            checked = appearance.pressFeedbackEnabled,
            onCheckedChange = { enabled -> callbacks.update("按压果冻回弹 → ${if (enabled) "开启" else "关闭"}") { it.copy(pressFeedbackEnabled = enabled) } },
        )
        AnimatedVisibility(visible = appearance.pressFeedbackEnabled) {
            Column {
                SliderPreference(
                    title = "果冻按压回弹幅度",
                    value = bounceDraft.coerceIn(0f, 160f),
                    valueRange = 0f..160f,
                    onValueChange = { v -> bounceDraft = v; callbacks.previewLive("回弹幅度 → ${v.roundToInt()}%") { it.copy(bounceIntensity = v / 100f) } },
                    onValueChangeFinished = { callbacks.update("回弹幅度 → ${bounceDraft.roundToInt()}%") { it.copy(bounceIntensity = bounceDraft / 100f) } },
                    valueText = "${bounceDraft.roundToInt()}%",
                )
                SliderPreference(
                    title = "弹簧阻尼比",
                    value = dampingDraft.coerceIn(28f, 88f),
                    valueRange = 28f..88f,
                    onValueChange = { v -> dampingDraft = v; callbacks.previewLive("弹簧阻尼 → ${v.roundToInt()}%") { it.copy(springDamping = v / 100f) } },
                    onValueChangeFinished = { callbacks.update("弹簧阻尼 → ${dampingDraft.roundToInt()}%") { it.copy(springDamping = dampingDraft / 100f) } },
                    valueText = "${dampingDraft.roundToInt()}%",
                )
                SliderPreference(
                    title = "弹簧刚度",
                    value = stiffnessDraft.coerceIn(220f, 850f),
                    valueRange = 220f..850f,
                    onValueChange = { v -> stiffnessDraft = v; callbacks.previewLive("弹簧刚度 → ${v.roundToInt()}") { it.copy(springStiffness = v) } },
                    onValueChangeFinished = { callbacks.update("弹簧刚度 → ${stiffnessDraft.roundToInt()}") { it.copy(springStiffness = stiffnessDraft) } },
                    valueText = "${stiffnessDraft.roundToInt()}",
                )
            }
        }
        SliderPreference(
            title = "全局动效速度倍率",
            value = animSpeedDraft.coerceIn(50f, 150f),
            valueRange = 50f..150f,
            onValueChange = { v -> animSpeedDraft = v; callbacks.previewLive("动效速度 → ${v.roundToInt()}%") { it.copy(animationSpeedScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("动效速度 → ${animSpeedDraft.roundToInt()}%") { it.copy(animationSpeedScale = animSpeedDraft / 100f) } },
            valueText = "${animSpeedDraft.roundToInt()}%",
        )
        OverlayDropdownPreference(
            title = "触觉振感波形档位",
            items = hapticLabels,
            selectedIndex = appearance.hapticStrength.ordinal,
            onSelectedIndexChange = { index ->
                hapticStrengths.getOrNull(index)?.let { strength ->
                    performNexoHaptic(view, appearance.copy(hapticStrength = strength, pressFeedbackEnabled = true), NexoHapticEvent.TAP)
                    callbacks.update("触觉振感 → ${hapticLabels[index].substringBefore('（')}") { it.copy(hapticStrength = strength) }
                }
            },
        )
        AnimatedVisibility(visible = appearance.hapticStrength != AppearanceHapticStrength.OFF) {
            Column {
                SwitchPreference(
                    title = "按钮与列表点按振感",
                    checked = appearance.hapticOnTap,
                    onCheckedChange = { enabled -> callbacks.update("") { it.copy(hapticOnTap = enabled) } },
                )
                SwitchPreference(
                    title = "开关切换段落振感",
                    checked = appearance.hapticOnSwitch,
                    onCheckedChange = { enabled -> callbacks.update("") { it.copy(hapticOnSwitch = enabled) } },
                )
                SwitchPreference(
                    title = "滑杆拖动齿轮刻度振感",
                    checked = appearance.hapticOnSliderStep,
                    onCheckedChange = { enabled -> callbacks.update("") { it.copy(hapticOnSliderStep = enabled) } },
                )
                SwitchPreference(
                    title = "长按与浮层呼出振感",
                    checked = appearance.hapticOnLongPress,
                    onCheckedChange = { enabled -> callbacks.update("") { it.copy(hapticOnLongPress = enabled) } },
                )
            }
        }
    }
}
