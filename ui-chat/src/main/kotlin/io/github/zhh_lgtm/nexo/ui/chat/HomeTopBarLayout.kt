package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

/**
 * Measure all three slots in the same pass. The scaffold receives the complete height, including
 * any extra row, so a changing pending count cannot leave the chat underneath the mode switch.
 */
@Composable
fun HomeTopBarLayout(
    navigation: @Composable () -> Unit,
    mode: @Composable () -> Unit,
    actions: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Layout(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp),
        content = {
            Row(verticalAlignment = Alignment.CenterVertically) { navigation() }
            Box { mode() }
            // Even a large-font badge must leave the overflow menu accessible in split screen.
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) { actions() }
        },
    ) { slots, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val gap = 4.dp.roundToPx()
        val row = 48.dp.roundToPx()
        val end = slots[2].measure(loose)
        val center = slots[1].measure(loose)
        // Let a long character name scroll in its existing viewport before splitting the sides.
        val available = constraints.maxWidth - end.width - gap
        val start = slots[0].measure(
            if (available >= 96.dp.roundToPx()) loose.copy(maxWidth = available) else loose,
        )
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth
            else start.width + center.width + end.width + 2 * gap
        val preferred = (width - center.width) / 2
        val first = start.width + gap
        val last = width - end.width - gap - center.width
        val wrapMode = first > last
        val wrapEnd = first + end.width > width
        val startHeight = maxOf(row, start.height, if (wrapEnd) 0 else end.height, if (wrapMode) 0 else center.height)
        val endHeight = if (wrapEnd) maxOf(row, end.height) else startHeight
        val endTop = if (wrapEnd) startHeight else 0
        val modeTop = if (wrapMode) endTop + endHeight else 0
        val modeHeight = if (wrapMode) maxOf(row, center.height) else startHeight
        val modeX = if (wrapMode) preferred else preferred.coerceIn(first, last)
        layout(width, constraints.constrainHeight(modeTop + modeHeight)) {
            start.placeRelative(0, (startHeight - start.height) / 2)
            center.placeRelative(modeX, modeTop + (modeHeight - center.height) / 2)
            end.placeRelative(width - end.width, endTop + (endHeight - end.height) / 2)
        }
    }
}
