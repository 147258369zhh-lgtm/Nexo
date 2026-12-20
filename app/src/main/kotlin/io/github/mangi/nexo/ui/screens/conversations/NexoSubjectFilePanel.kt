package io.github.mangi.nexo.ui.screens.conversations

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import io.github.mangi.nexo.data.repository.SubjectInsightFile
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoSegmentedTabs
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class NexoSubjectFileCategory(val label: String) {
    IMAGE("图片"), VIDEO("视频"), AUDIO("音频"), DOCUMENT("文档"), CODE("代码网页"), OTHER("其他");

    companion object {
        fun of(file: SubjectInsightFile): NexoSubjectFileCategory {
            if (file.directory) return OTHER
            val record = file.artifact
            val mime = NexoArtifactMedia.mimeType(record.mediaType, record.label, record.path)
            val extension = record.label.substringAfterLast('.', "").lowercase()
            return when {
                mime.startsWith("image/") -> IMAGE
                mime.startsWith("video/") -> VIDEO
                mime.startsWith("audio/") -> AUDIO
                mime in setOf(
                    "text/html", "application/xhtml+xml", "application/json", "application/javascript",
                    "text/javascript", "text/css", "application/xml", "text/xml",
                ) || extension in setOf(
                    "kt", "kts", "java", "py", "js", "jsx", "ts", "tsx", "html", "htm", "css", "json",
                    "xml", "yaml", "yml", "toml", "sh", "bash", "c", "h", "cpp", "rs", "go", "sql",
                    "swift", "vue", "dart", "ini", "conf",
                ) -> CODE
                mime.startsWith("text/") || mime == "application/pdf" ||
                    mime.contains("officedocument") || mime.contains("msword") ||
                    mime.contains("ms-excel") || mime.contains("ms-powerpoint") ||
                    extension in setOf(
                        "pdf", "txt", "md", "rtf", "doc", "docx", "xls", "xlsx",
                        "ppt", "pptx", "csv", "odt", "ods", "odp", "epub",
                    ) -> DOCUMENT
                else -> OTHER
            }
        }
    }
}

@Composable
internal fun NexoSubjectFilePanel(
    ownerKey: String,
    inputs: List<SubjectInsightFile>,
    outputs: List<SubjectInsightFile>,
    busy: Boolean,
    loading: Boolean,
    importEnabled: Boolean,
    onImport: () -> Unit,
    onRefresh: () -> Unit,
    onPreview: (SubjectInsightFile) -> Unit,
    onExport: (SubjectInsightFile) -> Unit,
    onShare: (SubjectInsightFile) -> Unit,
    onBatchShare: ((List<SubjectInsightFile>) -> Unit)? = null,
) {
    var sourceTab by rememberSaveable(ownerKey) { mutableIntStateOf(0) }
    var selectedCategory by rememberSaveable(ownerKey) { mutableStateOf<String?>(null) }
    var multiSelect by remember(ownerKey) { mutableStateOf(false) }
    var selectedIds by remember(ownerKey) { mutableStateOf(emptySet<String>()) }
    var menuTarget by remember { mutableStateOf<SubjectInsightFile?>(null) }
    var detailTarget by remember { mutableStateOf<SubjectInsightFile?>(null) }

    val allFiles = remember(inputs, outputs) { inputs + outputs }
    val sourceFiles = when (sourceTab) {
        1 -> inputs
        2 -> outputs
        else -> allFiles
    }
    val grouped = remember(sourceFiles) { sourceFiles.groupBy(NexoSubjectFileCategory::of) }
    val nonEmptyCategories = remember(grouped) {
        NexoSubjectFileCategory.entries.filter { grouped[it].orEmpty().isNotEmpty() }
    }
    val activeCategory = selectedCategory?.let { name ->
        nonEmptyCategories.firstOrNull { it.name == name }
    }
    val visibleFiles = remember(sourceFiles, activeCategory, grouped) {
        if (activeCategory == null) sourceFiles else grouped[activeCategory].orEmpty()
    }
    val selectableMap = remember(allFiles) { allFiles.associateBy { it.artifact.id } }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Compact header workbench bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "共 ${allFiles.size} 个文件 · ${inputs.size} 导入 / ${outputs.size} 生成",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.weight(1f),
            )
            if (importEnabled) {
                NexoCompactAction(
                    text = "导入",
                    onClick = onImport,
                    enabled = !busy,
                    icon = NexoIcons.Add,
                )
            }
            if (visibleFiles.any { !it.directory && it.readable }) {
                NexoCompactAction(
                    text = if (multiSelect) "完成" else "多选",
                    onClick = {
                        multiSelect = !multiSelect
                        if (!multiSelect) selectedIds = emptySet()
                    },
                    selected = multiSelect,
                    icon = NexoIcons.Checklist,
                )
            }
            NexoIconButton(
                onClick = onRefresh,
                enabled = !busy && !loading,
            ) {
                Icon(
                    NexoIcons.Refresh,
                    contentDescription = "刷新文件",
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        NexoSegmentedTabs(
            tabs = listOf("全部 · ${allFiles.size}", "导入 · ${inputs.size}", "生成 · ${outputs.size}"),
            selectedTabIndex = sourceTab,
            onTabSelected = {
                sourceTab = it
                selectedCategory = null
            },
            modifier = Modifier.padding(horizontal = 16.dp),
        )

        // Omit category chips unless more than one non-empty category exists.
        if (nonEmptyCategories.size > 1) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item(key = "cat_all") {
                    NexoCompactAction(
                        text = "全部分类 ${sourceFiles.size}",
                        onClick = { selectedCategory = null },
                        selected = activeCategory == null,
                    )
                }
                items(nonEmptyCategories, key = { it.name }) { category ->
                    val count = grouped[category].orEmpty().size
                    NexoCompactAction(
                        text = "${category.label} $count",
                        onClick = { selectedCategory = category.name },
                        selected = activeCategory == category,
                    )
                }
            }
        }

        if (multiSelect && selectedIds.isNotEmpty()) {
            val chosen = selectedIds.mapNotNull { selectableMap[it] }.filter { !it.directory && it.readable }
            Card(Modifier.padding(horizontal = 16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "已选 ${chosen.size} 项",
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    NexoCompactAction(
                        text = "批量分享",
                        selected = true,
                        enabled = !busy && chosen.isNotEmpty(),
                        icon = NexoIcons.Share,
                        onClick = {
                            if (chosen.isNotEmpty()) {
                                onBatchShare?.invoke(chosen) ?: onShare(chosen.first())
                            }
                        },
                    )
                    NexoCompactAction(
                        text = "取消",
                        onClick = {
                            multiSelect = false
                            selectedIds = emptySet()
                        },
                    )
                }
            }
        }

        if (loading && visibleFiles.isEmpty()) {
            Text(
                "正在读取当前会话文件…",
                Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        } else if (visibleFiles.isEmpty()) {
            Card(Modifier.padding(horizontal = 16.dp)) {
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    ListEmptyState(
                        title = when (sourceTab) {
                            1 -> "暂无导入文件"
                            2 -> "暂无生成文件"
                            else -> "当前会话暂无文件"
                        },
                        summary = if (sourceTab == 2) "模型生成或工具落盘的文件会出现在这里" else "可从设备导入文档、图片或代码作为上下文",
                        icon = NexoIcons.Description,
                    )
                    if (importEnabled && sourceTab != 2) {
                        NexoCompactAction(
                            text = "导入文件",
                            onClick = onImport,
                            enabled = !busy,
                            selected = true,
                            icon = NexoIcons.Add,
                        )
                    }
                }
            }
        } else {
            // Flat rows inside a Miuix Card avoid nested scrolling containers.
            Card(Modifier.padding(horizontal = 16.dp)) {
                visibleFiles.forEachIndexed { index, file ->
                    val category = NexoSubjectFileCategory.of(file)
                    val checked = file.artifact.id in selectedIds
                    SubjectFileFlatRow(
                        file = file,
                        category = category,
                        multiSelect = multiSelect,
                        checked = checked,
                        busy = busy,
                        onRowClick = {
                            if (multiSelect && !file.directory && file.readable) {
                                selectedIds = if (checked) selectedIds - file.artifact.id else selectedIds + file.artifact.id
                            } else if (!file.directory && file.readable && !busy) {
                                onPreview(file)
                            } else {
                                detailTarget = file
                            }
                        },
                        onMoreClick = { menuTarget = file },
                    )
                    if (index < visibleFiles.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 70.dp, end = 14.dp),
                            thickness = 0.5.dp,
                            color = MiuixTheme.colorScheme.outline.copy(alpha = 0.14f),
                        )
                    }
                }
            }
        }
    }

    menuTarget?.let { target ->
        WindowDialog(
            show = true,
            title = target.artifact.label,
            summary = if (target.directory) target.artifact.path else "${subjectFileSize(target.artifact.sizeBytes)} · ${target.source}",
            onDismissRequest = { menuTarget = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (!target.directory && target.readable) {
                    NexoSettingsArrowPreference(
                        title = "预览文件",
                        enabled = !busy,
                        onClick = { menuTarget = null; onPreview(target) },
                    )
                    NexoSettingsArrowPreference(
                        title = "导出到本地",
                        enabled = !busy,
                        onClick = { menuTarget = null; onExport(target) },
                    )
                    NexoSettingsArrowPreference(
                        title = "分享文件",
                        enabled = !busy,
                        onClick = { menuTarget = null; onShare(target) },
                    )
                }
                NexoSettingsArrowPreference(
                    title = "查看详情",
                    onClick = {
                        menuTarget = null
                        detailTarget = target
                    },
                )
            }
        }
    }

    detailTarget?.let { detail ->
        WindowDialog(
            show = true,
            title = "文件详情",
            summary = detail.artifact.label,
            onDismissRequest = { detailTarget = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("来源：${detail.source}", style = MiuixTheme.textStyles.footnote1)
                Text("大小：${subjectFileSize(detail.artifact.sizeBytes)}", style = MiuixTheme.textStyles.footnote1)
                Text("状态：${detail.availability}", style = MiuixTheme.textStyles.footnote1)
                Text(
                    "路径：${detail.artifact.path}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun SubjectFileFlatRow(
    file: SubjectInsightFile,
    category: NexoSubjectFileCategory,
    multiSelect: Boolean,
    checked: Boolean,
    busy: Boolean,
    onRowClick: () -> Unit,
    onMoreClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !busy, onClick = onRowClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NexoSubjectFileMedia(file, category, Modifier.size(44.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = file.artifact.label,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = if (file.directory) {
                "${file.source} · 目录"
            } else {
                val tag = if (file.input) "导入" else "生成"
                val avail = if (file.readable) tag else "$tag · ${file.availability}"
                "${subjectFileSize(file.artifact.sizeBytes)} · $avail"
            }
            Text(
                text = meta,
                style = MiuixTheme.textStyles.footnote2,
                color = if (!file.readable && !file.directory) colors.error else colors.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (multiSelect && !file.directory && file.readable) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (checked) colors.primary else colors.outline.copy(alpha = 0.22f)),
                contentAlignment = Alignment.Center,
            ) {
                if (checked) {
                    Icon(
                        NexoIcons.Check,
                        contentDescription = null,
                        tint = colors.onPrimary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        } else {
            NexoIconButton(onClick = onMoreClick, enabled = !busy) {
                Icon(
                    NexoIcons.MoreVert,
                    contentDescription = "更多操作",
                    modifier = Modifier.size(18.dp),
                    tint = colors.onSurfaceVariantActions,
                )
            }
        }
    }
}

private fun subjectFileSize(bytes: Long?): String = when {
    bytes == null -> "大小未记录"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    else -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}
