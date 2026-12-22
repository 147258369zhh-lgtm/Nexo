package io.github.mangi.nexo.ui.appearance

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSliderPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import io.github.zhh_lgtm.nexo.ui.settings.MaterialLabels
import io.github.zhh_lgtm.nexo.ui.settings.MaterialSlots

private object AppMaterialSlots : MaterialSlots {
    @Composable override fun Section(title: String, badge: String, expanded: Boolean, onToggle: () -> Unit, headerAction: @Composable () -> Unit, content: @Composable () -> Unit) {
        DiyCollapsibleSection(title, badge, NexoIcons.Palette, NexoIconTone.TOOL, expanded, onToggle, headerAction) { content() }
    }
    @Composable override fun Action(text: String, onClick: () -> Unit) {
        NexoCompactAction(text = text, icon = NexoIcons.RestartAlt, onClick = onClick)
    }
    @Composable override fun Dropdown(title: String, items: List<String>, selectedIndex: Int, onSelectedIndexChange: (Int) -> Unit) {
        NexoSettingsDropdownPreference(title = title, items = items, selectedIndex = selectedIndex, onSelectedIndexChange = onSelectedIndexChange)
    }
    @Composable override fun Slider(title: String, value: Float, valueRange: ClosedFloatingPointRange<Float>, onValueChange: (Float) -> Unit, onValueChangeFinished: () -> Unit, valueText: String, showKeyPoints: Boolean, keyPoints: List<Float>?) {
        NexoSettingsSliderPreference(title = title, value = value, valueRange = valueRange, onValueChange = onValueChange, onValueChangeFinished = onValueChangeFinished, valueText = valueText, showKeyPoints = showKeyPoints, keyPoints = keyPoints)
    }
    @Composable override fun Switch(title: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
        NexoSettingsSwitchPreference(title = title, checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun DiyMaterialOpticsSection(appearance: AppearanceSettings, callbacks: AppearanceStudioCallbacks) {
    io.github.zhh_lgtm.nexo.ui.settings.DiyMaterialOpticsSection(
        appearance = appearance,
        previewLive = callbacks.previewLive,
        update = callbacks.update,
        labels = MaterialLabels(
            gaussian = stringResource(R.string.appearance_blur_style_gaussian),
            progressive = stringResource(R.string.appearance_blur_style_progressive),
            blur = stringResource(R.string.appearance_blur),
            blurStyle = stringResource(R.string.appearance_blur_style),
            glassSoftness = stringResource(R.string.appearance_glass_softness),
            glassRefraction = stringResource(R.string.appearance_glass_refraction),
        ),
        slots = AppMaterialSlots,
    )
}
