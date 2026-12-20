package io.github.zhh_lgtm.nexo.ui.providers

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.ModelSearchQuery
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class RemoteModelCandidate(val modelId: String, val displayName: String)

data class RemoteModelImportLabels(
    val summary: String,
    val selectAll: String,
    val selectNone: String,
    val search: String,
    val noResults: String,
    val pickHint: String,
    val confirm: @Composable (Int) -> String,
)

/** The host renders its existing themed controls, preserving the dimensions specified by the picker. */
data class RemoteModelImportButton(
    val text: String,
    val enabled: Boolean,
    val modifier: Modifier = Modifier,
    val minWidth: Dp = ButtonDefaults.MinWidth,
    val minHeight: Dp = ButtonDefaults.MinHeight,
    val insideMargin: PaddingValues = ButtonDefaults.InsideMargin,
)

@Composable
fun RemoteModelImportContent(
    candidates: List<RemoteModelCandidate>,
    labels: RemoteModelImportLabels,
    onConfirm: (Set<String>) -> Unit,
    searchField: @Composable (String, (String) -> Unit, String, Modifier) -> Unit,
    primaryButton: @Composable (RemoteModelImportButton, () -> Unit) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val visible = remember(candidates, query) {
        val search = ModelSearchQuery(query)
        candidates.filter { search.matches(it.displayName, it.modelId) }
    }
    val allVisibleSelected = visible.isNotEmpty() && visible.all { it.modelId in selected }
    val themeTokens = LocalNexoThemeTokens.current
    val pageH = themeTokens.spacing.pageHorizontal
    val density = LocalDensity.current
    // 高度固定，搜索结果变化时面板不跳动；键盘弹出时由面板约束压缩列表区域。
    val sheetHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.72f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(sheetHeight)
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = pageH + 8.dp, end = pageH - 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = labels.summary,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.weight(1f),
            )
            primaryButton(
                RemoteModelImportButton(
                    text = if (allVisibleSelected) labels.selectNone else labels.selectAll,
                    enabled = visible.isNotEmpty(),
                    minWidth = 0.dp,
                    minHeight = 36.dp,
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ),
            ) {
                val ids = visible.mapTo(mutableSetOf()) { it.modelId }
                selected = if (allVisibleSelected) selected - ids else selected + ids
            }
        }
        searchField(
            query,
            { query = it },
            labels.search,
            Modifier
                .fillMaxWidth()
                .padding(horizontal = pageH)
                .padding(top = 4.dp, bottom = 6.dp),
        )
        LazyColumn(
            contentPadding = PaddingValues(vertical = 4.dp),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (visible.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = labels.noResults,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = pageH, vertical = 48.dp),
                    )
                }
            }
            items(visible, key = { it.modelId }) { model ->
                val checked = model.modelId in selected
                RemoteModelRow(
                    model = model,
                    checked = checked,
                    onToggle = {
                        selected = if (checked) selected - model.modelId else selected + model.modelId
                    },
                )
            }
        }
        primaryButton(
            RemoteModelImportButton(
                text = if (selected.isNotEmpty()) labels.confirm(selected.size) else labels.pickHint,
                enabled = selected.isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageH)
                    .padding(top = 8.dp, bottom = 12.dp),
            ),
        ) { onConfirm(selected) }
    }
}

@Composable
private fun RemoteModelRow(
    model: RemoteModelCandidate,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val name = model.displayName.ifBlank { model.modelId }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = themeTokens.spacing.pageHorizontal)
            .squircleSurface(color = Color.Transparent, cornerRadius = themeTokens.radius.sm)
            .clickable(onClick = onToggle)
            .padding(horizontal = themeTokens.spacing.rowHorizontal, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            NexoSingleLineText(
                text = name,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
            )
            // 远端返回的展示名常常就是 Model ID，相同时不重复显示。
            if (!name.equals(model.modelId, ignoreCase = true)) {
                NexoSingleLineText(
                    text = model.modelId,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Checkbox(
            state = if (checked) ToggleableState.On else ToggleableState.Off,
            onClick = onToggle,
        )
    }
}
