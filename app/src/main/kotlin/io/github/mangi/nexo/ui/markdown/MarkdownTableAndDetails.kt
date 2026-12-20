package io.github.mangi.nexo.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.ui.components.smoothShape
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Immutable
private data class TableGrid(val columnWidths: List<Int>, val rowHeights: List<Int>) {
    companion object {
        val Empty = TableGrid(emptyList(), emptyList())
    }
}

private val MarkdownColumnAlign.textAlign: TextAlign
    get() = when (this) {
        MarkdownColumnAlign.Start -> TextAlign.Start
        MarkdownColumnAlign.Center -> TextAlign.Center
        MarkdownColumnAlign.End -> TextAlign.End
    }

private val TableMinColumnWidth = 72.dp
private val TableMaxColumnWidth = 260.dp

/**
 * 列宽按内容自适应：每列取最宽单元格的自然宽度并限制在合理区间；总宽不足时按比例
 * 撑满可用宽度，超出时整体横向滚动。网格线与表头底色在绘制阶段按非状态 holder 画出，零测量期状态写。
 */
@Composable
internal fun MarkdownTableBlock(block: MarkdownTable, scope: MarkdownRenderScope) {
    val style = scope.style
    val bodyStyles = remember(style, block.alignments) {
        block.alignments.map { align -> style.table.copy(textAlign = align.textAlign) }
    }
    val headerStyles = remember(bodyStyles) {
        bodyStyles.map { it.copy(fontWeight = FontWeight.SemiBold) }
    }
    val gridRef = remember { arrayOf(TableGrid.Empty) }
    val lineColor = style.dividerColor
    val headerColor = style.tableHeaderBackground
    val columns = block.header.size
    val rows = remember(block) { listOf(block.header) + block.rows }
    val tableShape = remember(style.tableCornerRadiusDp) { smoothShape(style.tableCornerRadiusDp.dp) }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val availableWidth = constraints.maxWidth
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            Layout(
                modifier = Modifier
                    .clip(tableShape)
                    .border(width = 0.5.dp, color = lineColor, shape = tableShape)
                    .drawBehind {
                        val current = gridRef[0]
                        val headerHeight = current.rowHeights.firstOrNull() ?: return@drawBehind
                        drawRect(headerColor, size = Size(size.width, headerHeight.toFloat()))
                        val stroke = 0.5.dp.toPx()
                        var y = 0f
                        current.rowHeights.dropLast(1).forEach { height ->
                            y += height
                            drawLine(lineColor, Offset(0f, y), Offset(size.width, y), stroke)
                        }
                        var x = 0f
                        current.columnWidths.dropLast(1).forEach { width ->
                            x += width
                            drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), stroke)
                        }
                    },
                content = {
                    rows.forEachIndexed { rowIndex, row ->
                        row.forEachIndexed { column, cell ->
                            MarkdownText(
                                block = cell,
                                style = if (rowIndex == 0) headerStyles[column] else bodyStyles[column],
                                scope = scope,
                                inTableCell = true,
                                modifier = Modifier.padding(
                                    horizontal = 12.dp * (style.tableDensity * style.tableColumnPaddingScale),
                                    vertical = 8.dp * style.tableDensity,
                                ),
                            )
                        }
                    }
                },
            ) { measurables, _ ->
                val rowCount = measurables.size / columns
                val minWidth = TableMinColumnWidth.roundToPx()
                val maxWidth = TableMaxColumnWidth.roundToPx()
                val widths = IntArray(columns) { column ->
                    (0 until rowCount).maxOf { row ->
                        measurables[row * columns + column].maxIntrinsicWidth(Constraints.Infinity)
                    }.coerceIn(minWidth, maxWidth)
                }
                val natural = widths.sum()
                if (natural in 1 until availableWidth) {
                    val extra = availableWidth - natural
                    var assigned = 0
                    for (column in 0 until columns) {
                        val share = if (column == columns - 1) {
                            extra - assigned
                        } else {
                            (extra.toLong() * widths[column] / natural).toInt()
                        }
                        widths[column] += share
                        assigned += share
                    }
                }
                val placeables = measurables.mapIndexed { index, measurable ->
                    measurable.measure(Constraints.fixedWidth(widths[index % columns]))
                }
                val heights = IntArray(rowCount) { row ->
                    (0 until columns).maxOf { column -> placeables[row * columns + column].height }
                }
                gridRef[0] = TableGrid(widths.toList(), heights.toList())
                layout(widths.sum(), heights.sum()) {
                    var y = 0
                    for (row in 0 until rowCount) {
                        var x = 0
                        for (column in 0 until columns) {
                            placeables[row * columns + column].place(x, y)
                            x += widths[column]
                        }
                        y += heights[row]
                    }
                }
            }
        }
    }
}

@Composable
internal fun MarkdownDetailsBlock(block: MarkdownDetails, scope: MarkdownRenderScope) {
    var expanded by remember(block.offset, block.openByDefault) { mutableStateOf(block.openByDefault) }
    val shape = remember { smoothShape(12.dp) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scope.style.codeBackground.copy(alpha = 0.65f))
            .border(0.5.dp, scope.style.dividerColor.copy(alpha = 0.42f), shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (expanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MiuixTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = block.summary,
                style = scope.style.body.copy(fontWeight = FontWeight.Medium),
                color = MiuixTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        if (expanded && block.blocks.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().height(0.5.dp).background(scope.style.dividerColor.copy(alpha = 0.30f)))
            MarkdownBlockColumn(
                blocks = block.blocks,
                scope = scope,
                compact = false,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}

/** Safe HTML table cells are measured natively; no scripts, style sheets or browser are involved. */
@Composable
internal fun MarkdownMergedTableBlock(block: MarkdownMergedTable, style: MarkdownStyle) {
    val border = style.dividerColor
    val rectRef = remember(block) { arrayOf(emptyList<Rect>()) }
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        Layout(modifier = Modifier.drawBehind {
            rectRef[0].forEach { rect -> drawRect(border, rect.topLeft, rect.size, style = Stroke(.5.dp.toPx())) }
        }, content = {
            block.cells.forEach { cell ->
                Text(
                    cell.text,
                    Modifier.padding(
                        horizontal = 8.dp * (style.tableDensity * style.tableColumnPaddingScale),
                        vertical = 8.dp * style.tableDensity,
                    ),
                    style = style.table.copy(fontWeight = if (cell.header) FontWeight.SemiBold else FontWeight.Normal),
                )
            }
        }) { measurables, _ ->
            val columnWidth = 144.dp.roundToPx()
            val heights = IntArray(block.rows) { (36.dp * style.tableDensity).roundToPx() }
            val placeables = measurables.mapIndexed { index, measurable ->
                measurable.measure(Constraints.fixedWidth(columnWidth * block.cells[index].columnSpan))
            }
            block.cells.forEachIndexed { index, cell ->
                val allocated = (cell.row until cell.row + cell.rowSpan).sumOf { heights[it] }
                if (placeables[index].height > allocated) heights[cell.row + cell.rowSpan - 1] += placeables[index].height - allocated
            }
            val boxes = block.cells.map { cell ->
                val top = heights.take(cell.row).sum()
                Rect(
                    (cell.column * columnWidth).toFloat(),
                    top.toFloat(),
                    ((cell.column + cell.columnSpan) * columnWidth).toFloat(),
                    (top + heights.sliceArray(cell.row until cell.row + cell.rowSpan).sum()).toFloat(),
                )
            }
            rectRef[0] = boxes
            layout(columnWidth * block.columns, heights.sum()) {
                placeables.forEachIndexed { index, placeable ->
                    placeable.place(boxes[index].left.toInt(), boxes[index].top.toInt())
                }
            }
        }
    }
}
