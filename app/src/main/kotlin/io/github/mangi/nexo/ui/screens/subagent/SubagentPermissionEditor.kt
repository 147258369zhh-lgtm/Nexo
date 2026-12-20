package io.github.mangi.nexo.ui.screens.subagent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.subagent.SubagentPermissionCatalog
import io.github.mangi.nexo.agent.subagent.SubagentPermissionCategory
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoUiMetrics
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.rememberNexoInteractionSource
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubagentPermissionEditor(
    selectedTools: Set<String>,
    onSelectedToolsChange: (Set<String>) -> Unit,
    maxHeight: Dp,
    modifier: Modifier = Modifier,
    fitAvailableHeight: Boolean = false,
) {
    var expandedCategory by remember { mutableStateOf<String?>(null) }
    val categories = remember { SubagentPermissionCatalog.categories.toList() }
    val readOnlyTools = remember {
        SubagentPermissionCatalog.categories
            .filter { it.risk == SubagentPermissionCategory.Risk.READ }
            .flatMapTo(linkedSetOf()) { it.tools }
    }
    val selectedCategories = remember(selectedTools) {
        SubagentPermissionCatalog.selectedCategoryIds(selectedTools)
    }
    val partialCategories = remember(selectedTools) {
        SubagentPermissionCatalog.partialCategoryIds(selectedTools)
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SubagentPermissionPresetRow(
            selectedTools = selectedTools,
            readOnlyTools = readOnlyTools,
            onSelectedToolsChange = onSelectedToolsChange,
        )
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (fitAvailableHeight) Modifier.weight(1f, fill = false) else Modifier),
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight),
            ) {
                itemsIndexed(
                    items = categories,
                    key = { _, category -> "dialog_perm_cat:${category.id}" },
                ) { index, category ->
                    if (index > 0) {
                        NexoHairlineDivider(startInset = 52.dp, endInset = 16.dp)
                    }
                    SubagentPermissionCategoryRow(
                        category = category,
                        selectedTools = selectedTools,
                        allSelected = category.id in selectedCategories,
                        partial = category.id in partialCategories,
                        expanded = expandedCategory == category.id,
                        onToggleExpand = {
                            expandedCategory = if (expandedCategory == category.id) null else category.id
                        },
                        onSelectedToolsChange = onSelectedToolsChange,
                    )
                }
            }
        }
        Text(
            text = "系统始终禁止递归派发、修改子 Agent 自身和独占屏幕操作。",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
internal fun LazyListScope.subagentPermissionEditorItems(
    categories: List<SubagentPermissionCategory>,
    readOnlyTools: Set<String>,
    selectedTools: Set<String>,
    selectedCategories: Set<String>,
    partialCategories: Set<String>,
    expandedCategory: String?,
    onExpandedCategoryChange: (String?) -> Unit,
    onSelectedToolsChange: (Set<String>) -> Unit,
    horizontalPadding: Dp = 16.dp,
) {
    item(key = "permission_presets") {
        SmallTitle("快捷预设")
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding)
                .padding(bottom = NexoUiMetrics.groupGap),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SubagentPermissionPresetRow(
                    selectedTools = selectedTools,
                    readOnlyTools = readOnlyTools,
                    onSelectedToolsChange = onSelectedToolsChange,
                )
                Text(
                    text = if (selectedTools.isEmpty()) {
                        "当前未授权任何工具"
                    } else {
                        "已授权 ${selectedTools.size} 项工具"
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
    item(key = "permission_categories") {
        SmallTitle("按类别授权")
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding)
                .padding(bottom = NexoUiMetrics.groupGap),
        ) {
            categories.forEachIndexed { index, category ->
                if (index > 0) {
                    NexoHairlineDivider(startInset = 52.dp, endInset = 16.dp)
                }
                SubagentPermissionCategoryRow(
                    category = category,
                    selectedTools = selectedTools,
                    allSelected = category.id in selectedCategories,
                    partial = category.id in partialCategories,
                    expanded = expandedCategory == category.id,
                    onToggleExpand = {
                        onExpandedCategoryChange(if (expandedCategory == category.id) null else category.id)
                    },
                    onSelectedToolsChange = onSelectedToolsChange,
                )
            }
        }
    }
    item(key = "permission_footer") {
        Text(
            text = "系统始终禁止递归派发、修改子 Agent 自身和独占屏幕操作。勾选类别仅决定模型可调用的具体工具范围。",
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = horizontalPadding + 4.dp, vertical = 2.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentPermissionPresetRow(
    selectedTools: Set<String>,
    readOnlyTools: Set<String>,
    onSelectedToolsChange: (Set<String>) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        NexoChoiceChip(
            text = "推荐只读",
            selected = selectedTools == readOnlyTools,
            onClick = { onSelectedToolsChange(readOnlyTools) },
        )
        NexoChoiceChip(
            text = "全部权限",
            selected = selectedTools.containsAll(SubagentPermissionCatalog.allTools),
            onClick = { onSelectedToolsChange(SubagentPermissionCatalog.allTools) },
        )
        NexoChoiceChip(
            text = "清空",
            selected = selectedTools.isEmpty(),
            onClick = { onSelectedToolsChange(emptySet()) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentPermissionCategoryRow(
    category: SubagentPermissionCategory,
    selectedTools: Set<String>,
    allSelected: Boolean,
    partial: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onSelectedToolsChange: (Set<String>) -> Unit,
) {
    val rowInteraction = rememberNexoInteractionSource()
    val toggleCategory = {
        val next = if (allSelected) selectedTools - category.tools else selectedTools + category.tools
        onSelectedToolsChange(next)
    }
    val riskLabel = when (category.risk) {
        SubagentPermissionCategory.Risk.READ -> "只读 · ${category.tools.size} 项"
        SubagentPermissionCategory.Risk.WRITE -> "写入 · ${category.tools.size} 项"
        SubagentPermissionCategory.Risk.DESTRUCTIVE -> "高影响 · ${category.tools.size} 项"
    }
    val riskColor = when (category.risk) {
        SubagentPermissionCategory.Risk.READ -> MiuixTheme.colorScheme.primary
        SubagentPermissionCategory.Risk.WRITE -> StatusError.copy(alpha = 0.85f)
        SubagentPermissionCategory.Risk.DESTRUCTIVE -> StatusError
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = rowInteraction,
                    indication = nexoRippleIndication(),
                    onClick = toggleCategory,
                )
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                state = when {
                    allSelected -> ToggleableState.On
                    partial -> ToggleableState.Indeterminate
                    else -> ToggleableState.Off
                },
                onClick = toggleCategory,
            )
            Spacer(Modifier.width(10.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = category.title,
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 15.sp, lineHeight = 20.sp),
                        fontWeight = if (allSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (allSelected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = riskLabel,
                        style = MiuixTheme.textStyles.footnote2,
                        color = riskColor,
                    )
                }
                Text(
                    text = category.summary,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Row(
                modifier = Modifier
                    .clickable(onClick = onToggleExpand)
                    .padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = if (expanded) "收起" else "明细",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Icon(
                    imageVector = if (expanded) NexoIcons.ExpandLess else NexoIcons.ExpandMore,
                    contentDescription = if (expanded) "收起工具明细" else "展开工具明细",
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        AnimatedVisibility(visible = expanded) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 52.dp, end = 16.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                category.tools.sorted().forEach { tool ->
                    NexoChoiceChip(
                        text = tool,
                        selected = tool in selectedTools,
                        onClick = {
                            onSelectedToolsChange(
                                if (tool in selectedTools) selectedTools - tool else selectedTools + tool,
                            )
                        },
                    )
                }
            }
        }
    }
}
