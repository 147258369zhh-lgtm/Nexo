package io.github.zhh_lgtm.nexo.ui.settings

import androidx.compose.runtime.Composable

data class MaterialLabels(
    val gaussian: String,
    val progressive: String,
    val blur: String,
    val blurStyle: String,
    val glassSoftness: String,
    val glassRefraction: String,
)

interface MaterialSlots {
    @Composable fun Section(title: String, badge: String, expanded: Boolean, onToggle: () -> Unit, headerAction: @Composable () -> Unit, content: @Composable () -> Unit)
    @Composable fun Action(text: String, onClick: () -> Unit)
    @Composable fun Dropdown(title: String, items: List<String>, selectedIndex: Int, onSelectedIndexChange: (Int) -> Unit)
    @Composable fun Slider(title: String, value: Float, valueRange: ClosedFloatingPointRange<Float>, onValueChange: (Float) -> Unit, onValueChangeFinished: () -> Unit, valueText: String, showKeyPoints: Boolean = false, keyPoints: List<Float>? = null)
    @Composable fun Switch(title: String, checked: Boolean, enabled: Boolean = true, onCheckedChange: (Boolean) -> Unit)
}
