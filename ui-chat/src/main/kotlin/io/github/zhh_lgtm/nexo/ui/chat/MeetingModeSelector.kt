package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun MeetingModeSelector(blindComparison: Boolean, enabled: Boolean, onSelect: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        listOf(false to "任务分工模式", true to "多模型平行盲出方案对比模式").forEach { (blind, label) ->
            val selected = blindComparison == blind
            val color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(blind) })
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Canvas(Modifier.size(20.dp)) {
                    drawCircle(color, style = Stroke(width = 2.dp.toPx()))
                    if (selected) drawCircle(color, radius = size.minDimension * 0.25f)
                }
                Text(label, color = MiuixTheme.colorScheme.onSurface, style = MiuixTheme.textStyles.body2)
            }
        }
    }
}
