package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFloatingDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.SearchBar
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun ConversationProjectDialog(show: Boolean, title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    if (show) NexoFloatingDialog(onDismissRequest = onDismiss, cornerRadius = 20.dp, contentPadding = 16.dp) {
        val colors = MiuixTheme.colorScheme
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = NexoIcons.OutlineFolder,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.title3,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            content()
        }
    }
}

@Composable
fun ProjectHeaderTag(name: String, summary: String, onClick: () -> Unit) {
    NexoSingleLineText(
        "$name · $summary",
        Modifier.fillMaxWidth().height(28.dp).clickable(onClick = onClick).padding(horizontal = 12.dp),
        active = true,
        style = MiuixTheme.textStyles.footnote1,
    )
}

@Composable
fun ConversationDrawerActionBar(
    archiveViewOpen: Boolean,
    archiveLabel: String,
    folderLabel: String,
    onCreateFolder: () -> Unit,
    onCreateProject: () -> Unit,
    onToggleArchive: () -> Unit,
    inputField: @Composable () -> Unit,
    actionButton: @Composable (ImageVector, String, Boolean, () -> Unit) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        SearchBar(
            modifier = Modifier.weight(1f).height(38.dp),
            insideMargin = DpSize.Zero,
            expanded = false,
            onExpandedChange = {},
            inputField = { inputField() },
            content = {},
        )
        Spacer(Modifier.width(8.dp))
        actionButton(NexoIcons.OutlineFolder, "新建项目", false, onCreateProject)
        Spacer(Modifier.width(6.dp))
        val archiveIcon = if (archiveViewOpen) NexoIcons.OutlineRefresh else NexoIcons.OutlineArchive
        actionButton(archiveIcon, archiveLabel, archiveViewOpen, onToggleArchive)
        Spacer(Modifier.width(6.dp))
        actionButton(NexoIcons.OutlineAdd, folderLabel, false, onCreateFolder)
    }
}

private data class ConversationMenuAction(
    val label: String,
    val icon: ImageVector?,
    val select: () -> Unit,
    val destructive: Boolean = false,
)

@Composable
fun ConversationProjectMenuItems(
    archived: Boolean,
    bound: Boolean,
    pinText: String,
    renameText: String,
    moveText: String,
    exportText: String,
    archiveText: String,
    restoreText: String,
    deleteText: String,
    onDismiss: () -> Unit,
    onManage: () -> Unit,
    onUnbind: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onMoveToFolder: () -> Unit,
    onExport: () -> Unit,
    onArchive: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    val actions = buildList {
        if (archived) {
            add(ConversationMenuAction(restoreText, NexoIcons.OutlineRefresh, onRestore))
        } else {
            add(ConversationMenuAction(if (bound) "更换项目" else "关联项目", null, onManage))
            if (bound) add(ConversationMenuAction("解除关联", null, onUnbind))
            add(ConversationMenuAction(pinText, NexoIcons.OutlinePushPin, onTogglePin))
            add(ConversationMenuAction(renameText, NexoIcons.OutlineEdit, onRename))
            add(ConversationMenuAction(moveText, NexoIcons.OutlineFolder, onMoveToFolder))
        }
        add(ConversationMenuAction(exportText, NexoIcons.OutlineDownload, onExport))
        if (!archived) add(ConversationMenuAction(archiveText, NexoIcons.OutlineArchive, onArchive))
        add(ConversationMenuAction(deleteText, NexoIcons.OutlineDelete, onDelete, destructive = true))
    }
    ListPopupColumn {
        actions.forEachIndexed { index, action ->
            ConversationMenuItem(action, index, actions.size, onDismiss)
        }
    }
}

@Composable
private fun ConversationMenuItem(action: ConversationMenuAction, index: Int, count: Int, onDismiss: () -> Unit) {
    val icon = action.icon
    val destructive = action.destructive
    val item = remember(action.label, icon, destructive) {
        if (icon == null) DropdownItem(text = action.label)
        else DropdownItem(
            text = action.label,
            icon = { modifier ->
                if (destructive) {
                    Icon(icon, null, modifier.size(18.dp), tint = MiuixTheme.colorScheme.error)
                } else {
                    Icon(icon, null, modifier.size(18.dp))
                }
            },
        )
    }
    val colors = if (destructive) DropdownDefaults.dropdownColors(
        contentColor = MiuixTheme.colorScheme.error,
        selectedContentColor = MiuixTheme.colorScheme.error,
        selectedIndicatorColor = MiuixTheme.colorScheme.error,
    ) else DropdownDefaults.dropdownColors()
    DropdownImpl(
        item = item,
        optionSize = count,
        isSelected = false,
        index = index,
        dropdownColors = colors,
        onSelectedIndexChange = {
            onDismiss()
            action.select()
        },
    )
}

data class ConversationProjectChoice(val id: String, val name: String, val path: String, val source: String)

@Composable
fun ConversationProjectChoices(
    title: String,
    subjectTitle: String?,
    busy: Boolean,
    loading: Boolean,
    error: String?,
    emptyMessage: String,
    projects: List<ConversationProjectChoice>,
    selectedId: String?,
    onCreate: () -> Unit,
    onSelect: (String) -> Unit,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConversationProjectDialog(show = true, title = title, onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            subjectTitle?.let {
                Text("当前会话 · $it", style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            WorkflowHeadline("已有项目")
            when {
                error != null -> {
                    Text(error, color = MiuixTheme.colorScheme.error)
                    WorkflowButton("重试", primary = false, onClick = onRetry)
                }
                loading -> WorkflowDetail("正在加载项目…")
                projects.isEmpty() -> WorkflowDetail(emptyMessage)
                else -> LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(projects, key = { it.id }) { project ->
                        val selected = project.id == selectedId
                        ProjectOptionRow(
                            label = project.name,
                            detail = project.path,
                            icon = when (project.source) {
                                "GITHUB" -> NexoIcons.Public
                                "SAF" -> NexoIcons.PhoneAndroid
                                else -> NexoIcons.OutlineFolder
                            },
                            selected = selected,
                            modifier = Modifier.selectable(selected, enabled = !busy, role = Role.RadioButton) {
                                onSelect(project.id)
                            },
                        )
                    }
                }
            }
            ProjectOptionRow(
                label = "新建或导入项目",
                modifier = Modifier.clickable(enabled = !busy, role = Role.Button, onClick = onCreate),
                detail = "从工作区、手机目录或 GitHub 创建",
                icon = NexoIcons.OutlineAdd,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                WorkflowButton("取消", Modifier.weight(1f), primary = false, enabled = !busy, onClick = onDismiss)
                WorkflowButton(
                    label = if (busy) "正在关联…" else "关联到此会话",
                    modifier = Modifier.weight(1f),
                    enabled = !busy && !loading && error == null && projects.any { it.id == selectedId },
                    onClick = onConfirm,
                )
            }
        }
    }
}

@Composable
fun ConversationProjectConfirmation(
    show: Boolean,
    title: String,
    message: String,
    isSaf: Boolean,
    needsCopy: Boolean,
    busy: Boolean,
    error: String?,
    confirmEnabled: Boolean,
    onChooseCopy: () -> Unit,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    confirmLabel: String = "关联",
    extra: @Composable () -> Unit,
) {
    ConversationProjectDialog(show = show, title = title, onDismiss = onCancel) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(message)
            if (isSaf) Text("共享本地工作副本，原目录只在确认发布后写入。")
            if (needsCopy) {
                Text("该项目有多个旧工作副本，请选择共享副本。")
                WorkflowButton("选择工作副本", primary = false, enabled = !busy, onClick = onChooseCopy)
            }
            extra()
            if (busy) Text("准备项目中…")
            error?.let { Text(it, color = MiuixTheme.colorScheme.error) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                WorkflowButton("取消", Modifier.weight(1f), primary = false, enabled = !busy, onClick = onCancel)
                WorkflowButton(confirmLabel, Modifier.weight(1f), enabled = confirmEnabled, onClick = onConfirm)
            }
        }
    }
}
