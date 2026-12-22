package io.github.zhh_lgtm.nexo.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens

internal data class SettingsCardBounds(val top: Int, val height: Int)

/**
 * LazyList offsets exclude the before-content padding. Keep the edge of a partially visible
 * group outside the viewport, without creating a screen-sized layer for every search result.
 */
internal fun settingsCardBounds(
    firstIndex: Int,
    lastIndex: Int,
    rowCount: Int,
    firstTop: Int,
    lastBottom: Int,
    gap: Int,
    viewportHeight: Int,
): SettingsCardBounds {
    val hiddenBelow = rowCount - lastIndex - 1
    val bottom = lastBottom - if (hiddenBelow == 0) gap else 0
    val rowHeight = ((bottom - firstTop) / (lastIndex - firstIndex + 1)).coerceAtLeast(1)
    // Offscreen rows have no measured size. Estimate at most one viewport in either direction.
    val start = firstTop - (firstIndex * rowHeight).coerceAtMost(viewportHeight)
    val end = bottom + (hiddenBelow * rowHeight).coerceAtMost(viewportHeight)
    return SettingsCardBounds(start, (end - start).coerceAtLeast(1))
}

/** One continuous material per group. Scroll offsets are only observed during layout. */
@Composable
internal fun SettingsGroupBackgrounds(
    state: LazyListState,
    groups: List<SettingsGroup>,
    sidePadding: Dp,
    slots: SettingsSlots,
) {
    val spacing = LocalNexoThemeTokens.current.spacing
    Layout(
        modifier = Modifier.fillMaxSize().padding(horizontal = sidePadding).padding(horizontal = spacing.pageHorizontal),
        content = {
            groups.forEach { group -> key(group.key) { slots.Surface() } }
        },
    ) { children, constraints ->
        val info = state.layoutInfo
        val visible = info.visibleItemsInfo
        val placements = groups.mapIndexedNotNull { index, group ->
            val first = visible.firstOrNull { it.key in group.rowIndices } ?: return@mapIndexedNotNull null
            val last = visible.last { it.key in group.rowIndices }
            val bounds = settingsCardBounds(
                firstIndex = group.rowIndices.getValue(first.key),
                lastIndex = group.rowIndices.getValue(last.key),
                rowCount = group.rows.size,
                firstTop = first.offset - info.viewportStartOffset,
                lastBottom = last.offset + last.size - info.viewportStartOffset,
                gap = spacing.groupGap.roundToPx(),
                viewportHeight = constraints.maxHeight,
            )
            children[index].measure(Constraints.fixed(constraints.maxWidth, bounds.height)) to bounds.top
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            placements.forEach { (card, top) -> card.placeRelative(0, top) }
        }
    }
}

@Composable
internal fun SettingsGroupRow(
    index: Int,
    lastIndex: Int,
    hasIcon: Boolean,
    slots: SettingsSlots,
    content: @Composable () -> Unit,
) {
    val tokens = LocalNexoThemeTokens.current
    val first = index == 0
    val last = index == lastIndex
    val radius = tokens.radius.card
    val clip = remember(first, last, radius) {
        val top = if (first) radius else 0.dp
        val bottom = if (last) radius else 0.dp
        if (first || last) Modifier.clip(RoundedCornerShape(top, top, bottom, bottom)) else Modifier
    }
    val inset = if (first) null else slots.DividerInset(hasIcon)
    val border = tokens.border
    Box(
        Modifier.fillMaxWidth()
            .padding(horizontal = tokens.spacing.pageHorizontal)
            .padding(bottom = if (last) tokens.spacing.groupGap else 0.dp)
            .then(clip)
            .drawBehind {
                if (inset != null && border.dividerColor.alpha > 0.002f) {
                    drawLine(
                        border.dividerColor,
                        Offset(inset.toPx(), 0f),
                        Offset((size.width - 16.dp.toPx()).coerceAtLeast(0f), 0f),
                        border.dividerThickness.toPx(),
                    )
                }
            },
    ) { content() }
}
