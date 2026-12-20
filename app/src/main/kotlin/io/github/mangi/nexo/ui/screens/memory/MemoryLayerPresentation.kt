package io.github.mangi.nexo.ui.screens.memory

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.text.selection.SelectionContainer
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.MiuixScaffold
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.scaledNexoCorner
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.layout.horizontalCutoutPadding
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal enum class MemoryLayerTab(val label: String) {
    Markdown("Markdown"), Timeline("变更时间线"),
}

internal data class MemoryLayerFilter(val key: String?, val label: String)

@Composable
internal fun MemoryLayerPresentation(
    title: String,
    filters: List<MemoryLayerFilter>,
    selectedScope: String?,
    onSelectScope: (String?) -> Unit,
    pager: PagerState,
    documentState: LazyListState,
    timelineState: LazyListState,
    notes: List<MemoryEntry>,
    changes: List<MemoryLayerChange>,
    timelineLoading: Boolean,
    timelineReadFailed: Boolean,
    names: Map<String, String>,
    notesStatus: LazyListScope.() -> Unit,
    draft: String?,
    busy: Boolean,
    message: String?,
    canSave: Boolean,
    onBack: () -> Unit,
    onEditDocument: () -> Unit,
    onDraftChange: (String) -> Unit,
    onCancelEdit: () -> Unit,
    onSave: () -> Unit,
    onExport: () -> Unit,
    onImport: (() -> Unit)?,
    onEditEntry: (String) -> Unit,
    onManageEntry: (String) -> Unit,
    trailingFilterAction: Pair<String, () -> Unit>? = null,
) {
    val coroutine = rememberCoroutineScope()
    val tabLabels = remember { MemoryLayerTab.entries.map { it.label } }
    val documentSelected = pager.currentPage == MemoryLayerTab.Markdown.ordinal
    val canNavigate = !busy && draft == null
    val controlsEnabled = !busy && !pager.isScrollInProgress && documentSelected
    var previewDraft by remember(draft != null) { mutableStateOf(false) }
    val zone = ZoneId.systemDefault()
    val days = remember(changes, zone) { memoryTimelineDays(changes, zone) }

    MiuixScaffold(
        title = title,
        onBack = onBack,
        compactTitle = true,
        actions = {
            if (draft != null) {
                NexoCompactAction("取消", onClick = onCancelEdit, enabled = !busy)
                NexoCompactAction("保存", onClick = onSave, enabled = !busy && canSave, selected = true)
            } else {
                if (documentSelected && notes.isNotEmpty()) {
                    MemoryTopBarAction(
                        icon = NexoIcons.Edit,
                        label = "编辑笔记",
                        enabled = controlsEnabled,
                        onClick = onEditDocument,
                    )
                    MemoryTopBarAction(
                        icon = NexoIcons.IosShare,
                        label = "导出 Markdown",
                        enabled = controlsEnabled,
                        onClick = onExport,
                    )
                }
                if (onImport != null) {
                    MemoryTopBarAction(
                        icon = NexoIcons.UploadFile,
                        label = "导入笔记",
                        enabled = canNavigate && !pager.isScrollInProgress,
                        onClick = onImport,
                    )
                }
            }
        },
    ) { insets, scrollBehavior, sidePadding ->
        Column(
            Modifier
                .fillMaxSize()
                .horizontalCutoutPadding()
                .padding(top = insets.calculateTopPadding())
                .navigationBarsPadding()
                .imePadding(),
        ) {
            NexoSettingsTabs(
                tabs = tabLabels,
                selectedTab = pager.currentPage,
                onTabSelected = { index ->
                    if (canNavigate) coroutine.launch { pager.animateScrollToPage(index) }
                },
                modifier = Modifier.padding(horizontal = sidePadding),
            )
            if (filters.isNotEmpty() || trailingFilterAction != null) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = sidePadding + 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(filters, key = { it.key.orEmpty() }) { filter ->
                        NexoChoiceChip(
                            text = filter.label,
                            selected = filter.key == selectedScope,
                            enabled = canNavigate && !pager.isScrollInProgress,
                            onClick = { onSelectScope(filter.key) },
                        )
                    }
                    if (trailingFilterAction != null) {
                        item(key = "trailing_action") {
                            NexoCompactAction(
                                text = trailingFilterAction.first,
                                enabled = canNavigate && !pager.isScrollInProgress,
                                onClick = trailingFilterAction.second,
                            )
                        }
                    }
                }
            }
            if (message != null) Box(Modifier.padding(horizontal = sidePadding)) { MemoryWorkspaceCaption(message) }
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxWidth().weight(1f),
                userScrollEnabled = canNavigate,
                verticalAlignment = Alignment.Top,
            ) { index ->
                val tab = MemoryLayerTab.entries[index]
                val pageScroll = Modifier
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                val pagePadding = Modifier.padding(horizontal = sidePadding)
                if (tab == MemoryLayerTab.Markdown && (notes.isNotEmpty() || draft != null)) {
                    MemoryNotebookPage(
                        title = title,
                        notes = notes,
                        draft = draft,
                        editing = draft != null && !previewDraft,
                        enabled = controlsEnabled,
                        documentState = documentState,
                        onPreview = { previewDraft = true },
                        onEdit = { if (draft == null) onEditDocument() else previewDraft = false },
                        onDraftChange = onDraftChange,
                        modifier = pagePadding,
                        scrollModifier = pageScroll,
                    )
                } else {
                    LazyColumn(
                        state = if (tab == MemoryLayerTab.Markdown) documentState else timelineState,
                        modifier = Modifier.fillMaxSize().then(pageScroll),
                        contentPadding = PaddingValues(start = sidePadding, top = 4.dp, end = sidePadding, bottom = 24.dp),
                    ) {
                        if (tab == MemoryLayerTab.Markdown) notesStatus()
                        else {
                            memoryTimeline(days, zone, names, canNavigate, onEditEntry, onManageEntry)
                            if (changes.isEmpty() || timelineReadFailed) item("memory-timeline-status") {
                                MemoryWorkspaceCaption(
                                    when {
                                        timelineReadFailed -> "部分变更记录未能读取"
                                        timelineLoading -> "正在读取变更…"
                                        else -> "暂无变更记录"
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryTopBarAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val content: @Composable () -> Unit = {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(19.dp),
            tint = if (enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSurface,
        )
    }
    if (glass) {
        NexoGlassIconButton(
            onClick = onClick,
            enabled = enabled,
            size = 40.dp,
            elevated = false,
            modifier = Modifier.padding(end = 4.dp),
        ) {
            content()
        }
    } else {
        NexoIconButton(
            onClick = onClick,
            enabled = enabled,
            minWidth = 40.dp,
            minHeight = 40.dp,
            content = content,
        )
    }
}

@Composable
private fun MemoryLayerAction(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    NexoIconButton(onClick = onClick, enabled = enabled, minWidth = 38.dp, minHeight = 38.dp) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(18.dp),
            tint = if (enabled) MiuixTheme.colorScheme.onSurfaceVariantActions else MiuixTheme.colorScheme.disabledOnSurface,
        )
    }
}

internal data class MemoryLayerChange(val entry: MemoryEntry, val at: Long, val kind: Kind) {
    enum class Kind(val label: String) {
        Created("新增版本"), Revised("修订版本"), Archived("归档"),
    }

    val key: String get() = "${kind.name}:${entry.id}"
}

/** Build only events supported by retained memory records; last update is not a complete audit trail. */
internal fun memoryLayerChanges(entries: Sequence<MemoryEntry>): List<MemoryLayerChange> = entries
    .filter { it.status == "active" || it.status == "superseded" || it.status == "archived" }
    .flatMap { entry ->
        sequence {
            if (entry.createdAt > 0L) {
                val kind = if (entry.supersedes.isBlank()) MemoryLayerChange.Kind.Created else MemoryLayerChange.Kind.Revised
                yield(MemoryLayerChange(entry, entry.createdAt, kind))
            }
            if (entry.status == "archived" && entry.updatedAt > 0L) {
                yield(MemoryLayerChange(entry, entry.updatedAt, MemoryLayerChange.Kind.Archived))
            }
        }
    }
    .sortedWith(compareByDescending<MemoryLayerChange> { it.at }.thenBy { it.key })
    .toList()

internal data class MemoryTimelineDay(val date: LocalDate, val changes: List<MemoryLayerChange>)

internal fun memoryTimelineDays(changes: List<MemoryLayerChange>, zone: ZoneId): List<MemoryTimelineDay> =
    changes.groupBy { Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() }
        .toSortedMap(compareByDescending { it })
        .map { (date, events) -> MemoryTimelineDay(date, events) }

private fun LazyListScope.memoryTimeline(
    days: List<MemoryTimelineDay>,
    zone: ZoneId,
    names: Map<String, String>,
    enabled: Boolean,
    onEdit: (String) -> Unit,
    onManage: (String) -> Unit,
) {
    days.forEachIndexed { dayIndex, day ->
        item("memory-day:${day.date}") {
            val label = day.date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG))
            Text(
                text = label,
                modifier = Modifier
                    .fillMaxWidth()
                    .memoryTimelineRail(node = false, above = dayIndex > 0, below = true)
                    .padding(start = 42.dp, top = 14.dp, end = 16.dp, bottom = 6.dp)
                    .semantics { heading() },
                style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        items(day.changes.size, key = { day.changes[it].key }) { eventIndex ->
            val change = day.changes[eventIndex]
            MemoryTimelineEvent(
                change = change,
                zone = zone,
                names = names,
                enabled = enabled,
                above = true,
                below = dayIndex < days.lastIndex || eventIndex < day.changes.lastIndex,
                onEdit = { onEdit(change.entry.id) },
                onManage = { onManage(change.entry.id) },
            )
        }
    }
}

@Composable
private fun Modifier.memoryTimelineRail(node: Boolean, above: Boolean, below: Boolean): Modifier {
    val colors = MiuixTheme.colorScheme
    val line = colors.onSurfaceVariantSummary.copy(alpha = 0.24f)
    return drawBehind {
        val inset = 24.dp.toPx()
        val x = if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
        val y = 22.dp.toPx()
        if (above) drawLine(line, Offset(x, 0f), Offset(x, y), 1.2.dp.toPx())
        if (below) drawLine(line, Offset(x, y), Offset(x, size.height), 1.2.dp.toPx())
        if (node) {
            drawCircle(colors.primary.copy(alpha = 0.20f), radius = 7.dp.toPx(), center = Offset(x, y))
            drawCircle(colors.primary, radius = 4.2.dp.toPx(), center = Offset(x, y))
            drawCircle(colors.surfaceContainer, radius = 1.8.dp.toPx(), center = Offset(x, y))
        }
    }
}

@Composable
private fun MemoryTimelineEvent(
    change: MemoryLayerChange,
    zone: ZoneId,
    names: Map<String, String>,
    enabled: Boolean,
    above: Boolean,
    below: Boolean,
    onEdit: () -> Unit,
    onManage: () -> Unit,
) {
    val entry = change.entry
    val editable = entry.status == "active" && entry.expiresAt?.let { it <= System.currentTimeMillis() } != true
    val time = remember(change.at, zone) {
        Instant.ofEpochMilli(change.at).atZone(zone).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    }
    val tokens = LocalNexoDesignTokens.current
    val glass = tokens.skin.isGlass
    val colors = MiuixTheme.colorScheme
    val cardShape = smoothShape((if (glass) 18.dp else 12.dp).scaledNexoCorner(tokens.cornerRadiusScale))

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .memoryTimelineRail(node = true, above = above, below = below)
            .padding(start = 42.dp, top = 5.dp, end = 16.dp, bottom = 9.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (glass) {
                        Modifier.nexoGlassSurface(cornerRadius = 18.dp, shadowElevation = 1.dp)
                    } else {
                        Modifier.clip(cardShape).background(colors.surfaceContainer, cardShape)
                    },
                )
                .padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "${change.kind.label} · $time · ${memoryScopeName(entry.scope, names)}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (editable) MemoryLayerAction(NexoIcons.Edit, "编辑记忆", enabled, onEdit)
                    MemoryLayerAction(NexoIcons.MoreHoriz, "历史与管理", enabled, onManage)
                }
            }
            SelectionContainer(Modifier.fillMaxWidth().padding(end = 4.dp, bottom = 4.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = entry.topic,
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = entry.content,
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurface.copy(alpha = 0.88f),
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
