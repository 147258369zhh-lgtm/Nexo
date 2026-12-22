package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.background
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun MeetingModeSelector(blindComparison: Boolean, enabled: Boolean, onSelect: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
        listOf(false to "任务分工", true to "平行盲出对比").forEach { (blind, label) ->
            val selected = blindComparison == blind
            Text(
                text = label,
                color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                style = MiuixTheme.textStyles.body2,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(blind) })
                    .background(if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f) else androidx.compose.ui.graphics.Color.Transparent, RoundedCornerShape(24.dp))
                    .padding(vertical = 12.dp),
            )
        }
    }
}

@Composable
fun MeetingInlineStatus(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier
            .fillMaxWidth()
            .background(LocalNexoThemeTokens.current.surface.nestedWell, RoundedCornerShape(15.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    )
}
