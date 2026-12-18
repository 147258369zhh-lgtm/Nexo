package io.github.mangi.nexo.ui.components

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.LibraryBooks
import androidx.compose.material.icons.rounded.Link
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferenceKind
import io.github.mangi.nexo.data.repository.McpServerRepository
import kotlinx.coroutines.flow.catch
import io.github.mangi.nexo.ui.model.PendingFileReferenceUi
import io.github.mangi.nexo.ui.model.SkillChoiceUi
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.layout.DialogDefaults
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.dp

internal val ChatInputPopupMargin = 8.dp
internal val ChatInputActionSize = 48.dp
internal val ChatInputActionIconSize = 24.dp
internal val ChatInputPopupWidth = 192.dp

private enum class AttachmentPopupSection { MCP, SKILLS, KNOWLEDGE_BASE, DIRECT_MEDIA }

@Composable
internal fun AgentAttachmentPickerButton(
    popupAnchorTopPx: Int,
    popupMaxHeight: Dp,
    onAttachImage: (String) -> Unit,
    onAttachFiles: (List<String>) -> Unit,
    onAttachFolder: (String) -> Unit,
    onAttachFilePath: (String) -> Unit,
    onPasteClipboard: (() -> Unit)? = null,
    onInsertText: (String) -> Unit = {},
    onRemoveReference: (String, String) -> Unit = { _, _ -> },
    onOpenMcp: (() -> Unit)? = null,
    onOpenTools: (() -> Unit)? = null,
    availableSkills: List<SkillChoiceUi> = emptyList(),
    selectedSkillIds: List<String> = emptyList(),
    onSelectedSkillIdsChange: (List<String>) -> Unit = {},
    skillChoicesLoading: Boolean = false,
    skillChoicesLoadFailed: Boolean = false,
    onRetrySkillChoices: () -> Unit = {},
    showSkillPicker: Boolean = true,
    anchorTopPxProvider: (() -> Int)? = null,
    maxHeightProvider: (() -> Dp)? = null,
    modifier: Modifier = Modifier,
    directMediaContent: (@Composable (() -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    var showPopup by remember { mutableStateOf(false) }
    var popupSection by remember { mutableStateOf<AttachmentPopupSection?>(null) }
    var showPathDialog by remember { mutableStateOf(false) }
    var pathInput by remember { mutableStateOf("") }
    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris ->
        uris.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            onAttachImage(uri.toString())
        }
    }
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) onAttachFiles(uris.map { it.toString() })
    }
    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) onAttachFolder(uri.toString())
    }

    val iconRotation by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (showPopup) 45f else 0f,
        animationSpec = NexoMotion.jellyBounceSpring(),
        label = "attach-plus-rotate",
    )
    Box(modifier = modifier) {
        NexoGlassIconButton(
            onClick = { popupSection = null; showPopup = !showPopup },
            size = ComposerActionButtonSize,
            selected = showPopup,
            elevated = false,
        ) {
            NexoSculptedIcon(
                icon = ConversationActionIcons.AttachAndTools,
                contentDescription = "附件与工具",
                size = ComposerActionGlyphSize,
                tint = if (showPopup) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                modifier = Modifier.graphicsLayer { rotationZ = iconRotation },
            )
        }
        ComposerPopup(
            show = showPopup,
            anchorTopPx = popupAnchorTopPx,
            onDismiss = { showPopup = false },
            maxHeight = popupMaxHeight,
            width = ComposerAttachmentPopupWidth,
            anchorTopPxProvider = anchorTopPxProvider,
            maxHeightProvider = maxHeightProvider,
        ) {
            val backState = rememberNavigationEventState(currentInfo = NavigationEventInfo.None)
            NavigationBackHandler(
                state = backState,
                isBackEnabled = popupSection != null,
                onBackCompleted = { popupSection = null },
            )
            when (popupSection) {
                null -> AttachmentPopupMain(
                    onClose = { showPopup = false },
                    onImage = {
                        showPopup = false
                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onFile = { showPopup = false; filePicker.launch(arrayOf("*/*")) },
                    onFolder = { showPopup = false; folderPicker.launch(null) },
                    onPath = { showPopup = false; pathInput = ""; showPathDialog = true },
                    onPasteClipboard = onPasteClipboard?.let { paste -> { showPopup = false; paste() } },
                    onMcp = if (onOpenMcp != null) ({ popupSection = AttachmentPopupSection.MCP }) else null,
                    onTools = onOpenTools?.let { open -> { showPopup = false; open() } },
                    onSkills = if (showSkillPicker) ({ popupSection = AttachmentPopupSection.SKILLS }) else null,
                    onKnowledgeBase = { popupSection = AttachmentPopupSection.KNOWLEDGE_BASE },
                    onDirectMedia = if (directMediaContent != null) ({ popupSection = AttachmentPopupSection.DIRECT_MEDIA }) else null,
                )
                AttachmentPopupSection.KNOWLEDGE_BASE -> {
                    val appCtx = context.applicationContext
                    val kbDocs by remember(appCtx) {
                        KnowledgeBaseRepository.observeDocuments(appCtx).catch { emit(emptyList()) }
                    }.collectAsStateWithLifecycle(initialValue = emptyList())
                    val kbTables by remember(appCtx) {
                        KnowledgeBaseRepository.observeTables(appCtx).catch { emit(emptyList()) }
                    }.collectAsStateWithLifecycle(initialValue = emptyList())
                    val kbEntries = buildList {
                        kbDocs.take(24).forEach { doc ->
                            add(
                                DropdownItem(
                                    text = "文档 · ${doc.title}（${doc.chunkCount}块）",
                                    onClick = {
                                        onInsertText("[引用知识库文档:${doc.title} | document_id=${doc.id}] ")
                                        showPopup = false
                                    },
                                ),
                            )
                        }
                        kbTables.take(24).forEach { table ->
                            add(
                                DropdownItem(
                                    text = "微表 · ${table.name}",
                                    onClick = {
                                        onInsertText("[引用知识库微表:${table.name} | table=${table.id}] ")
                                        showPopup = false
                                    },
                                ),
                            )
                        }
                        if (isEmpty()) {
                            add(
                                DropdownItem(
                                    text = "知识库暂无文档或微表（可在「记忆与自学习」导入）",
                                    enabled = false,
                                ),
                            )
                        }
                    }
                    AttachmentPopupChildren(
                        title = "本地知识库",
                        entries = kbEntries,
                        onBack = { popupSection = null },
                    )
                }
                AttachmentPopupSection.DIRECT_MEDIA -> Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    AttachmentPopupSubHeader(title = "直接媒体", onBack = { popupSection = null })
                    directMediaContent?.invoke { showPopup = false }
                }
                AttachmentPopupSection.MCP -> {
                    val mcpServers by remember { McpServerRepository.serversFlow() }
                        .collectAsStateWithLifecycle(initialValue = emptyList())
                    val activeMcpServers = remember(mcpServers) { mcpServers.filter { it.enabled } }
                    val mcpEntries = activeMcpServers.map { server ->
                        DropdownItem(text = server.name, onClick = {
                            onInsertText(io.github.mangi.nexo.agent.model.AgentInvocationReferences.token("MCP", server.id, server.name) + " ")
                            showPopup = false
                        })
                    } + listOfNotNull(onOpenMcp?.let { manage ->
                        DropdownItem(text = "管理 MCP", onClick = { showPopup = false; manage() })
                    })
                    AttachmentPopupChildren(
                        title = "MCP",
                        entries = mcpEntries,
                        onBack = { popupSection = null },
                    )
                }
                AttachmentPopupSection.SKILLS -> {
                    val skillEntries = when {
                        skillChoicesLoading -> listOf(DropdownItem(text = stringResource(R.string.chat_skill_choices_loading), enabled = false))
                        skillChoicesLoadFailed -> listOf(DropdownItem(text = stringResource(R.string.action_retry), onClick = onRetrySkillChoices))
                        availableSkills.isEmpty() -> listOf(DropdownItem(text = stringResource(R.string.chat_no_available_skills), enabled = false))
                        else -> availableSkills.map { skill ->
                            DropdownItem(
                                text = skill.name,
                                selected = skill.id in selectedSkillIds,
                                enabled = skill.id in selectedSkillIds || selectedSkillIds.size < 3,
                                onClick = {
                                    val next = if (skill.id in selectedSkillIds) selectedSkillIds - skill.id else selectedSkillIds + skill.id
                                    onSelectedSkillIdsChange(availableSkills.map { it.id }.filter(next::contains))
                                    if (skill.id in selectedSkillIds) onRemoveReference("Skill", skill.id)
                                    else onInsertText(io.github.mangi.nexo.agent.model.AgentInvocationReferences.token("Skill", skill.id, skill.name) + " ")
                                },
                            )
                        }
                    }
                    AttachmentPopupChildren(
                        title = "技能",
                        entries = skillEntries,
                        onBack = { popupSection = null },
                    )
                }
            }
        }
    }

    WindowDialog(
        show = showPathDialog,
        cornerRadius = DialogDefaults.CornerRadius,
        title = stringResource(R.string.ui_input_file_path_36d474),
        summary = stringResource(R.string.ui_supports_files_and_folders_under_internal_storage_or_520786),
        onDismissRequest = { showPathDialog = false },
    ) {
        Column {
            TextField(
                value = pathInput,
                onValueChange = { pathInput = it },
                label = stringResource(R.string.ui_absolute_path_9ac6fc),
                useLabelAsPlaceholder = true,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            MiuixDialogActions(
                confirmText = stringResource(R.string.attachment_add),
                confirmEnabled = pathInput.trim().startsWith('/'),
                onCancel = { showPathDialog = false },
                onConfirm = {
                    val path = pathInput.trim()
                    showPathDialog = false
                    onAttachFilePath(path)
                },
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }
}

@Composable
private fun AttachmentPopupMain(
    onClose: () -> Unit,
    onImage: () -> Unit,
    onFile: () -> Unit,
    onFolder: () -> Unit,
    onPath: () -> Unit,
    onPasteClipboard: (() -> Unit)?,
    onMcp: (() -> Unit)?,
    onTools: (() -> Unit)?,
    onSkills: (() -> Unit)?,
    onKnowledgeBase: (() -> Unit)?,
    onDirectMedia: (() -> Unit)?,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        ComposerPopupHeader(
            title = stringResource(R.string.ui_add_attachment_dba9e8),
            onClose = onClose,
        )
        // Compact 2×2 quick-action tile grid tailored for the narrowed 200dp attachment popup
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                AttachmentQuickTile("图片", Icons.Rounded.Image, NexoIconTone.DATA.accent, onImage, Modifier.weight(1f))
                AttachmentQuickTile("文件", Icons.Rounded.Description, NexoIconTone.MODEL.accent, onFile, Modifier.weight(1f))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                AttachmentQuickTile("文件夹", Icons.Rounded.FolderOpen, NexoIconTone.MEMORY.accent, onFolder, Modifier.weight(1f))
                AttachmentQuickTile("路径", Icons.Rounded.Link, NexoIconTone.SYSTEM.accent, onPath, Modifier.weight(1f))
            }
            if (onPasteClipboard != null) {
                AttachmentQuickTile("粘贴剪贴板", Icons.Rounded.ContentPaste, NexoIconTone.AUTOMATION.accent, onPasteClipboard, Modifier.fillMaxWidth())
            }
        }
        val hasExtensions = onDirectMedia != null || onKnowledgeBase != null || onMcp != null || onSkills != null
        if (hasExtensions) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                thickness = 0.5.dp,
                color = colors.onSurface.copy(alpha = 0.08f),
            )
            Column(verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
                if (onDirectMedia != null) AttachmentPopupOption("直接媒体", Icons.Rounded.Image, NexoIconTone.DATA.accent, true, onDirectMedia)
                if (onKnowledgeBase != null) AttachmentPopupOption("知识库", Icons.Rounded.LibraryBooks, NexoIconTone.MEMORY.accent, true, onKnowledgeBase)
                if (onMcp != null) AttachmentPopupOption("MCP", Icons.Rounded.Hub, NexoIconTone.AUTOMATION.accent, true, onMcp)
                if (onSkills != null) AttachmentPopupOption("技能", Icons.Rounded.Extension, NexoIconTone.SYSTEM.accent, true, onSkills)
            }
        }
    }
}

@Composable
private fun AttachmentQuickTile(
    label: String,
    icon: ImageVector,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val tileShape = remember { smoothShape(11.dp) }
    val iconShape = remember { smoothShape(8.dp) }
    val tileBg = if (pressed) {
        accent.copy(alpha = if (dark) 0.18f else 0.12f)
    } else {
        colors.onSurface.copy(alpha = if (dark) 0.065f else 0.042f)
    }
    Row(
        modifier = modifier
            .heightIn(min = 40.dp)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.94f, label = "attach-tile-$label")
            .clip(tileShape)
            .background(tileBg, tileShape)
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                onClick = onClick,
            )
            .padding(horizontal = 7.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(iconShape)
                .background(accent.copy(alpha = if (dark) 0.20f else 0.13f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                modifier = Modifier.size(15.dp),
                tint = accent,
            )
        }
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun AttachmentPopupSubHeader(title: String, onBack: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val backShape = remember { smoothShape(9.dp) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .clip(backShape)
            .clickable(onClick = onBack)
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            Icons.Rounded.ChevronLeft,
            contentDescription = stringResource(R.string.action_back),
            modifier = Modifier.size(18.dp),
            tint = colors.onSurfaceVariantSummary,
        )
        Text(
            text = title,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
            color = colors.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun AttachmentPopupOption(
    title: String,
    icon: ImageVector,
    accent: Color,
    hasChildren: Boolean = false,
    onClick: () -> Unit,
) {
    ComposerPopupOptionRow(
        title = title,
        accent = accent,
        hasChildren = hasChildren,
        leading = {
            ComposerPopupIconBadge(
                icon = icon,
                accent = accent,
                selected = false,
            )
        },
        onClick = onClick,
    )
}

@Composable
private fun AttachmentPopupChildren(title: String, entries: List<DropdownItem>, onBack: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.42f
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        AttachmentPopupSubHeader(title = title, onBack = onBack)
        entries.forEach { item ->
            val childInteraction = remember { MutableInteractionSource() }
            val childPressed by childInteraction.collectIsPressedAsState()
            val rowShape = remember { smoothShape(11.dp) }
            val rowBg = when {
                item.selected -> colors.primary.copy(alpha = if (dark) 0.18f else 0.11f)
                childPressed && item.enabled && item.onClick != null ->
                    colors.onSurface.copy(alpha = if (dark) 0.09f else 0.055f)
                else -> Color.Transparent
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 36.dp)
                    .nexoPressScale(childInteraction, enabled = item.enabled && item.onClick != null, pressedScale = 0.975f, label = "attach-child-${item.text}")
                    .clip(rowShape)
                    .background(rowBg, rowShape)
                    .semantics { selected = item.selected }
                    .clickable(
                        interactionSource = childInteraction,
                        indication = nexoRippleIndication(),
                        enabled = item.enabled && item.onClick != null,
                    ) { item.onClick?.invoke() }
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = item.text,
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontSize = 12.5.sp,
                        fontWeight = if (item.selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = colors.onSurface.copy(alpha = if (item.enabled) 1f else 0.45f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.selected) {
                    Icon(
                        Icons.Rounded.Check,
                        contentDescription = "已选择",
                        modifier = Modifier.size(15.dp),
                        tint = colors.primary,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PendingFileReferenceStrip(
    references: List<PendingFileReferenceUi>,
    onRemoveReference: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    var previousCount by remember { mutableIntStateOf(references.size) }
    LaunchedEffect(references.size) {
        if (references.size > previousCount && references.isNotEmpty()) {
            listState.animateScrollToItem(references.lastIndex)
        }
        previousCount = references.size
    }
    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(
            items = references,
            key = { it.id },
        ) { pending ->
            val reference = pending.reference
            Row(
                modifier = Modifier
                    .animateItem(
                        fadeInSpec = null,
                        placementSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                        fadeOutSpec = tween(durationMillis = 120),
                    )
                    .attachmentItemEntrance()
                    .height(42.dp)
                    .widthIn(max = 250.dp)
                    .squircleSurface(
                        color = MiuixTheme.colorScheme.surfaceContainerHigh,
                        cornerRadius = 12.dp,
                    )
                    .squircleBorder(
                        width = 0.5.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.5f),
                        cornerRadius = 12.dp,
                    )
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (reference.kind == AgentFileReferenceKind.Directory) {
                        Icons.Rounded.FolderOpen
                    } else {
                        Icons.Rounded.Description
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
                Text(
                    text = reference.displayName +
                        if (reference.kind == AgentFileReferenceKind.Directory) "/" else "",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable { onRemoveReference(pending.id) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.ui_remove_file_reference_04bbfc),
                        modifier = Modifier.size(15.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    )
                }
            }
        }
    }
}

/**
 * 附件胶囊与缩略图的入场动效：通过 Modifier.Node 在 graphicsLayer 阶段驱动缩放、纵向微移与透明度，零 composed 与零组合期重组。
 */
internal fun Modifier.attachmentItemEntrance(): Modifier = this.then(AttachmentItemEntranceElement)

private data object AttachmentItemEntranceElement : ModifierNodeElement<AttachmentItemEntranceNode>() {
    override fun create(): AttachmentItemEntranceNode = AttachmentItemEntranceNode()
    override fun update(node: AttachmentItemEntranceNode) = Unit
    override fun InspectorInfo.inspectableProperties() {
        name = "attachmentItemEntrance"
    }
}

private class AttachmentItemEntranceNode : Modifier.Node(), LayoutModifierNode {
    private val progress = Animatable(0f)

    override fun onAttach() {
        coroutineScope.launch {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = 420f,
                ),
            )
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                val p = progress.value
                alpha = p
                val scale = 0.9f + 0.1f * p
                scaleX = scale
                scaleY = scale
                translationY = (1f - p) * 6.dp.toPx()
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SentFileReferenceFlow(
    references: List<AgentFileReference>,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        references.forEach { reference ->
            Row(
                modifier = Modifier
                    .height(38.dp)
                    .widthIn(max = 280.dp)
                    .squircleSurface(
                        color = MiuixTheme.colorScheme.surface,
                        cornerRadius = 12.dp,
                    )
                    .squircleBorder(
                        width = 0.5.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.45f),
                        cornerRadius = 12.dp,
                    )
                    .padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (reference.kind == AgentFileReferenceKind.Directory) {
                        Icons.Rounded.FolderOpen
                    } else {
                        Icons.Rounded.Description
                    },
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
                Text(
                    text = reference.displayName +
                        if (reference.kind == AgentFileReferenceKind.Directory) "/" else "",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal class InputPopupPositionProvider(
    private val inputContainerTopPxProvider: () -> Int,
    private val windowHorizontalInsetPx: Int? = null,
    private val anchorLeftPx: Int? = null,
) : PopupPositionProvider {
    constructor(
        inputContainerTopPx: Int,
        windowHorizontalInsetPx: Int? = null,
    ) : this(
        inputContainerTopPxProvider = { inputContainerTopPx },
        windowHorizontalInsetPx = windowHorizontalInsetPx,
    )

    override fun calculatePosition(
        anchorBounds: IntRect,
        windowBounds: IntRect,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
        popupMargin: IntRect,
        alignment: PopupPositionProvider.Align,
    ): IntOffset {
        val alignToEnd = when (alignment) {
            PopupPositionProvider.Align.End,
            PopupPositionProvider.Align.TopEnd,
            PopupPositionProvider.Align.BottomEnd,
            -> true

            else -> false
        }
        val physicalEnd = if (layoutDirection == LayoutDirection.Ltr) alignToEnd else !alignToEnd
        val requestedX = when {
            anchorLeftPx != null -> anchorLeftPx
            windowHorizontalInsetPx != null && physicalEnd ->
                windowBounds.right - popupContentSize.width - popupMargin.right - windowHorizontalInsetPx

            windowHorizontalInsetPx != null ->
                windowBounds.left + popupMargin.left + windowHorizontalInsetPx

            physicalEnd -> anchorBounds.right - popupContentSize.width - popupMargin.right
            else -> anchorBounds.left + popupMargin.left
        }
        val maxX = (windowBounds.right - popupContentSize.width - popupMargin.right)
            .coerceAtLeast(windowBounds.left + popupMargin.left)
        val minX = (windowBounds.left + popupMargin.left).coerceAtMost(maxX)
        val requestedY = inputContainerTopPxProvider() - popupContentSize.height - popupMargin.bottom
        val maxY = windowBounds.bottom - popupContentSize.height - popupMargin.bottom
        val minY = (windowBounds.top + popupMargin.top).coerceAtMost(maxY)
        return IntOffset(
            x = requestedX.coerceIn(minX, maxX),
            y = requestedY.coerceIn(minY, maxY),
        )
    }

    override fun getMargins(): PaddingValues = PaddingValues(
        horizontal = 14.dp,
        vertical = ChatInputPopupMargin,
    )
}
