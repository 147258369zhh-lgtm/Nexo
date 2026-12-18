package io.github.mangi.nexo.ui.screens.memory

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.application.memory.MemorySkillSuggestion
import io.github.mangi.nexo.ui.components.MiuixBackButton
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.nexoGlassSwitchColors
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNode
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNodeKind
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.NexoTokenSwitch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.min

internal enum class GraphFilter(val label: String, val dotColor: Color?) {
    ALL("全部", null),
    CORE("核心", Color(0xFFF59E0B)),
    PROJECT("项目", Color(0xFF60A5FA)),
    KNOWLEDGE("知识", Color(0xFF34D399)),
    DOCUMENTS("知识库", Color(0xFF34D399)),
    EXPERIENCE("经验", Color(0xFFA78BFA)),
    CROSS("跨项目", Color(0xFF2DD4BF)),
}

internal data class GraphNeighborChip(
    val node: MemoryGraphNode,
    val relation: String,
    val crossScope: Boolean,
)

internal data class GraphHudState(
    val visibleNodeCount: Int,
    val visibleEdgeCount: Int,
    val filter: GraphFilter,
    val searchOpen: Boolean,
    val searchQuery: String,
    val showSettingsBar: Boolean,
    val showLabels: Boolean,
    val elasticPhysics: Boolean,
    val hopDepth: Int,
    val localOnly: Boolean,
    val hasSelectedNode: Boolean,
    val rebuilding: Boolean,
)

@Composable
internal fun MemoryGraphTopHud(
    state: GraphHudState,
    glass: Boolean,
    onBack: () -> Unit,
    onSelectFilter: (GraphFilter) -> Unit,
    onOpenSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleSettingsBar: () -> Unit,
    onToggleLabels: (Boolean) -> Unit,
    onToggleElastic: (Boolean) -> Unit,
    onSelectHopDepth: (Int) -> Unit,
    onToggleLocalOnly: (Boolean) -> Unit,
    onResetLayout: () -> Unit,
    onRebuildGraph: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Layer 1: Single crisp header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(smoothShape(22.dp))
                .then(if (glass) Modifier.nexoGlassSurface(22.dp) else Modifier.background(scheme.surfaceContainer.copy(alpha = 0.90f)))
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MiuixBackButton(onClick = onBack)
            if (state.searchOpen) {
                BasicTextField(
                    value = state.searchQuery,
                    onValueChange = onSearchQueryChange,
                    singleLine = true,
                    textStyle = MiuixTheme.textStyles.body1.copy(color = scheme.onSurface),
                    cursorBrush = SolidColor(scheme.primary),
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (state.searchQuery.isEmpty()) {
                                Text("定位节点、实体或项目…", style = MiuixTheme.textStyles.body2, color = scheme.onSurfaceVariantSummary)
                            }
                            inner()
                        }
                    },
                )
                GraphHudIconButton(Icons.Rounded.Close, "关闭搜索", glass, onClick = onCloseSearch)
            } else {
                Row(
                    modifier = Modifier.weight(1f).padding(start = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("记忆关系图谱", style = MiuixTheme.textStyles.title4, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text("${state.visibleNodeCount}·${state.visibleEdgeCount}", style = MiuixTheme.textStyles.footnote2, color = scheme.onSurfaceVariantSummary, maxLines = 1)
                }
                GraphHudIconButton(Icons.Rounded.Search, "搜索图谱", glass, onClick = onOpenSearch)
                GraphHudIconButton(Icons.Rounded.Tune, "显示与物理设置", glass, selected = state.showSettingsBar, onClick = onToggleSettingsBar)
            }
        }

        // Layer 2: Uniform-height (32dp) horizontal filter strip with consistent 16dp pill radius
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GraphFilter.entries.forEach { entry ->
                val active = state.filter == entry
                val chipShape = smoothShape(16.dp)
                Row(
                    modifier = Modifier
                        .height(32.dp)
                        .clip(chipShape)
                        .background(if (active) scheme.primary.copy(alpha = 0.16f) else scheme.surfaceContainer.copy(alpha = 0.84f))
                        .border(0.8.dp, if (active) scheme.primary.copy(alpha = 0.52f) else scheme.dividerLine.copy(alpha = 0.42f), chipShape)
                        .clickable { onSelectFilter(entry) }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (entry.dotColor != null) Box(Modifier.size(6.dp).clip(CircleShape).background(entry.dotColor))
                    Text(
                        text = entry.label,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (active) scheme.primary else scheme.onSurface,
                        maxLines = 1,
                    )
                }
            }
        }

        // ColorOS Settings Overlay Card (replaces ragged mixed-height FlowRow)
        AnimatedVisibility(
            visible = state.showSettingsBar,
            enter = slideInVertically { -it / 4 } + fadeIn(),
            exit = slideOutVertically { -it / 4 } + fadeOut(),
        ) {
            val cardShape = smoothShape(20.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .then(if (glass) Modifier.nexoGlassSurface(20.dp) else Modifier.background(scheme.surfaceContainer.copy(alpha = 0.96f)))
                    .border(0.8.dp, scheme.dividerLine.copy(alpha = 0.45f), cardShape),
            ) {
                GraphSettingsSwitchRow("显示标签", state.showLabels, onCheckedChange = onToggleLabels)
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                GraphSettingsSwitchRow("弹性力学", state.elasticPhysics, onCheckedChange = onToggleElastic)
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                GraphSettingsSwitchRow("仅看 ${state.hopDepth} 跳局部", state.localOnly, enabled = state.hasSelectedNode, onCheckedChange = onToggleLocalOnly)
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                GraphHopDepthRow(state.hopDepth, onSelectHopDepth)
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                NexoEqualButtonRow(
                    actions = listOf(
                        NexoDialogActionSpec("复位布局", onResetLayout),
                        NexoDialogActionSpec(if (state.rebuilding) "重建中…" else "重建索引", onRebuildGraph, enabled = !state.rebuilding, primary = true),
                    ),
                    buttonHeight = 42.dp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun GraphSettingsSwitchRow(
    title: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium, color = if (enabled) scheme.onSurface else scheme.disabledOnSecondaryVariant, maxLines = 1)
        NexoTokenSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled, colors = nexoGlassSwitchColors())
    }
}

@Composable
private fun GraphHopDepthRow(hopDepth: Int, onSelectHopDepth: (Int) -> Unit) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("展开深度", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium, color = scheme.onSurface)
        Row(
            modifier = Modifier.clip(smoothShape(14.dp)).background(scheme.surfaceContainerHigh.copy(alpha = 0.72f)).padding(2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            listOf(1, 2).forEach { depth ->
                val active = hopDepth == depth
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(smoothShape(12.dp))
                        .background(if (active) scheme.primary else Color.Transparent)
                        .clickable { onSelectHopDepth(depth) }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("${depth} 跳", fontSize = 12.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium, color = if (active) scheme.onPrimary else scheme.onSurfaceVariantSummary)
                }
            }
        }
    }
}

@Composable
internal fun MemoryGraphMicroDock(
    skillSuggestions: List<MemorySkillSuggestion>,
    glass: Boolean,
    onFitToScreen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = modifier.navigationBarsPadding().padding(end = 14.dp, bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (skillSuggestions.isNotEmpty()) GraphPill("${skillSuggestions.size} 条经验可进化为 Skill", Color(0xFFA78BFA))
        val pillShape = smoothShape(16.dp)
        Row(
            modifier = Modifier
                .height(36.dp)
                .clip(pillShape)
                .then(if (glass) Modifier.nexoGlassSurface(16.dp) else Modifier.background(scheme.surfaceContainer.copy(alpha = 0.90f)))
                .border(0.8.dp, scheme.dividerLine.copy(alpha = 0.42f), pillShape)
                .clickable(onClick = onFitToScreen)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Rounded.CenterFocusStrong, contentDescription = "适应视野", tint = scheme.onSurface, modifier = Modifier.size(16.dp))
            Text("适应屏幕", fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MemoryGraphInspectorSheet(
    node: MemoryGraphNode,
    neighbors: List<GraphNeighborChip>,
    names: Map<String, String>,
    localOnly: Boolean,
    glass: Boolean,
    onDismiss: () -> Unit,
    onFocusNeighbor: (String) -> Unit,
    onOpenEntry: (String) -> Unit,
    onOpenKnowledgeDocument: (String) -> Unit,
    onToggleLocalOnly: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    val accent = nodeColor(node, scheme.primary)
    var summaryExpanded by remember(node.id) { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(smoothShape(24.dp))
            .then(if (glass) Modifier.nexoGlassSurface(24.dp) else Modifier.background(scheme.surfaceContainer.copy(alpha = 0.96f)))
            .border(1.dp, accent.copy(alpha = 0.28f), smoothShape(24.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                NexoIconTile(icon = nodeIcon(node), accentColor = accent, size = 36.dp, glyphSize = 19.dp)
                Text(node.label, style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            GraphHudIconButton(Icons.Rounded.Close, "取消选中", glass, onClick = onDismiss)
        }

        // Concise 2-3 non-overlapping badges (Node Type + Scope + accurate neighbor count)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            GraphPill(nodeKindLabel(node), accent)
            if (node.scope.isNotBlank() && !isScopeHub(node)) GraphPill(memoryScopeName(node.scope, names), scheme.onSurfaceVariantSummary)
            GraphPill("${neighbors.size} 个关联", scheme.primary)
        }

        if (node.summary.isNotBlank()) {
            Text(
                text = node.summary,
                style = MiuixTheme.textStyles.body2,
                color = scheme.onSurface,
                maxLines = if (summaryExpanded) 8 else 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(smoothShape(10.dp))
                    .clickable { summaryExpanded = !summaryExpanded }
                    .padding(vertical = 2.dp),
            )
        }

        if (neighbors.isNotEmpty()) {
            Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                neighbors.take(12).forEach { neighbor ->
                    val chipAccent = nodeColor(neighbor.node, scheme.primary)
                    val chipShape = smoothShape(14.dp)
                    Row(
                        modifier = Modifier
                            .widthIn(max = 180.dp)
                            .height(30.dp)
                            .clip(chipShape)
                            .background(chipAccent.copy(alpha = if (neighbor.crossScope) 0.16f else 0.10f))
                            .border(0.8.dp, chipAccent.copy(alpha = 0.34f), chipShape)
                            .clickable { onFocusNeighbor(neighbor.node.id) }
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(chipAccent))
                        Text("${neighbor.relation} · ${neighbor.node.label}", style = MiuixTheme.textStyles.footnote1, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        val entryId = node.entryId
        val actions = if (node.id.startsWith("doc:")) {
            listOf(
                NexoDialogActionSpec("打开文档", { onOpenKnowledgeDocument(node.id.removePrefix("doc:")) }, primary = true),
                NexoDialogActionSpec(if (localOnly) "查看全图" else "仅看局部", onToggleLocalOnly),
            )
        } else if (entryId != null) {
            listOf(
                NexoDialogActionSpec("查看记忆详情", { onOpenEntry(entryId) }, primary = true),
                NexoDialogActionSpec(if (localOnly) "查看全图" else "仅看局部", onToggleLocalOnly),
            )
        } else {
            listOf(NexoDialogActionSpec(if (localOnly) "查看全图" else "仅看局部", onToggleLocalOnly, primary = true))
        }
        NexoEqualButtonRow(actions = actions, buttonHeight = 42.dp)
    }
}

@Composable
internal fun MemoryGraphEmptyState(
    isFiltered: Boolean,
    documents: Boolean,
    rebuilding: Boolean,
    glass: Boolean,
    onResetFilter: () -> Unit,
    onRebuild: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .clip(smoothShape(24.dp))
                .then(if (glass) Modifier.nexoGlassSurface(24.dp) else Modifier.nexoControlSurface(24.dp))
                .padding(horizontal = 24.dp, vertical = 22.dp),
        ) {
            NexoIconTile(icon = Icons.Rounded.Hub, accentColor = scheme.primary, size = 44.dp, glyphSize = 24.dp)
            val title = when {
                isFiltered -> "当前筛选下暂无关联节点"
                documents -> "本地知识库为空"
                else -> "图谱正在等待第一条记忆"
            }
            Text(title, style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.SemiBold)
            if (!documents) Text("对话中沉淀偏好、项目结论或因果链路（如 A -> B -> C）后，会自动生成可交互的知识星座。", style = MiuixTheme.textStyles.footnote1, color = scheme.onSurfaceVariantSummary)
            val actions = buildList {
                if (isFiltered) add(NexoDialogActionSpec("显示全部", onResetFilter))
                add(NexoDialogActionSpec(if (rebuilding) "重建中…" else "重建索引", onRebuild, enabled = !rebuilding, primary = true))
            }
            NexoEqualButtonRow(actions = actions, buttonHeight = 42.dp)
        }
    }
}

@Composable
internal fun GraphPill(text: String, color: Color) {
    Box(Modifier.clip(smoothShape(10.dp)).background(color.copy(alpha = 0.14f)).padding(horizontal = 8.dp, vertical = 3.dp)) {
        Text(text = text, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = color, maxLines = 1)
    }
}

@Composable
internal fun GraphHudIconButton(
    icon: ImageVector,
    contentDescription: String,
    glass: Boolean,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    if (glass) {
        NexoGlassIconButton(onClick = onClick, selected = selected, size = 38.dp) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(19.dp))
        }
    } else {
        NexoIconButton(onClick = onClick, holdDownState = selected, minWidth = 38.dp, minHeight = 38.dp) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(19.dp))
        }
    }
}

internal fun isScopeHub(node: MemoryGraphNode): Boolean =
    node.kind == MemoryGraphNodeKind.PROJECT || node.kind == MemoryGraphNodeKind.CORE || node.kind == MemoryGraphNodeKind.SESSION

internal fun nodeKindLabel(node: MemoryGraphNode): String = when (node.kind) {
    MemoryGraphNodeKind.PROJECT -> "项目枢纽"
    MemoryGraphNodeKind.CORE -> "核心枢纽"
    MemoryGraphNodeKind.SESSION -> when {
        node.scope.startsWith("meeting:") -> "会议枢纽"
        node.scope.startsWith("task:") -> "任务枢纽"
        else -> "会话枢纽"
    }
    MemoryGraphNodeKind.ENTITY -> if (node.id.startsWith("tag:")) "标签" else "知识实体"
    MemoryGraphNodeKind.MEMORY -> if (node.id.startsWith("doc:")) "知识库文档" else node.domain?.label ?: "记忆节点"
}

internal fun nodeIcon(node: MemoryGraphNode): ImageVector = when (node.kind) {
    MemoryGraphNodeKind.PROJECT -> Icons.Rounded.Folder
    MemoryGraphNodeKind.CORE -> Icons.Rounded.Hub
    MemoryGraphNodeKind.SESSION -> Icons.Rounded.Event
    MemoryGraphNodeKind.ENTITY -> Icons.Rounded.Lightbulb
    MemoryGraphNodeKind.MEMORY -> when (node.domain) {
        MemoryDomain.USER -> Icons.Rounded.Person
        MemoryDomain.PROJECT -> Icons.Rounded.Folder
        MemoryDomain.EVENT, MemoryDomain.TASK -> Icons.Rounded.Event
        MemoryDomain.EXPERIENCE -> Icons.Rounded.Lightbulb
        MemoryDomain.KNOWLEDGE, null -> Icons.Rounded.Hub
    }
}

internal fun nodeColor(node: MemoryGraphNode, primaryColor: Color): Color = when (node.kind) {
    MemoryGraphNodeKind.PROJECT -> Color(0xFF60A5FA)
    MemoryGraphNodeKind.CORE -> Color(0xFFF59E0B)
    MemoryGraphNodeKind.SESSION -> Color(0xFFF472B6)
    MemoryGraphNodeKind.ENTITY -> Color(0xFF34D399)
    MemoryGraphNodeKind.MEMORY -> when (node.domain) {
        MemoryDomain.USER -> Color(0xFFF59E0B)
        MemoryDomain.KNOWLEDGE -> Color(0xFF34D399)
        MemoryDomain.EXPERIENCE -> Color(0xFFA78BFA)
        MemoryDomain.PROJECT -> Color(0xFF60A5FA)
        MemoryDomain.EVENT, MemoryDomain.TASK -> Color(0xFFF472B6)
        null -> primaryColor
    }
}

internal fun nodeRadiusPx(node: MemoryGraphNode, zoom: Float): Float {
    val base = when (node.kind) {
        MemoryGraphNodeKind.PROJECT, MemoryGraphNodeKind.CORE -> 13.5f
        MemoryGraphNodeKind.SESSION -> 12.0f
        MemoryGraphNodeKind.ENTITY -> 8.5f + min(8, node.degree) * 1.15f
        MemoryGraphNodeKind.MEMORY -> 8.0f + (node.importance.toFloat() * 4.5f) + min(5, node.degree) * 0.7f
    }
    return (base * zoom.coerceIn(0.55f, 1.85f)).coerceIn(5.5f, 36f)
}
