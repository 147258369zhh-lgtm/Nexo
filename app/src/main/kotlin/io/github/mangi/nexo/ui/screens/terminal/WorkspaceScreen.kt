package io.github.mangi.nexo.ui.screens.terminal

import android.content.ClipData
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Settings as SettingsIcon
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.ui.archiveRecordsContent
import io.github.mangi.nexo.ui.archiveSettingsContent
import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceSearchResult
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.app.WorkspaceEntry
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import io.github.mangi.nexo.data.repository.NexoArtifactLedger
import io.github.mangi.nexo.data.repository.GeneratedFilesArchive
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettings
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore
import io.github.mangi.nexo.ui.app.WorkspaceFileStore
import io.github.mangi.nexo.ui.app.WorkspacePreview
import io.github.mangi.nexo.ui.components.NexoMonospace
import io.github.mangi.nexo.ui.components.NexoPreferenceGroupItem
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoCompactAction
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import kotlinx.coroutines.job

private class ArchiveWorkspaceNavigation(
    val openConversation: (String) -> Unit,
    val openMeeting: (String) -> Unit,
    val startInArchive: Boolean,
)

@Composable
internal fun FilesAndArchiveScreen(
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onOpenMeeting: (String) -> Unit,
    startInArchive: Boolean = false,
) = WorkspaceScreenContent(
    onBack = onBack,
    pageTitle = "文件与文件夹",
    archiveNavigation = ArchiveWorkspaceNavigation(onOpenConversation, onOpenMeeting, startInArchive),
)

@Composable
internal fun WorkspaceScreen(
    onBack: () -> Unit,
    initialPath: String = "",
    pageTitle: String? = null,
    aboveContent: @Composable () -> Unit = {},
    projectId: String? = null,
) = WorkspaceScreenContent(onBack, initialPath, pageTitle, aboveContent, projectId)

@Composable
private fun WorkspaceScreenContent(
    onBack: () -> Unit,
    initialPath: String = "",
    pageTitle: String? = null,
    aboveContent: @Composable () -> Unit = {},
    projectId: String? = null,
    archiveNavigation: ArchiveWorkspaceNavigation? = null,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val context = LocalContext.current
    val resources = LocalResources.current
    val store = remember(context.applicationContext, initialPath) { WorkspaceFileStore(context, boundaryPath = initialPath) }
    val artifactStore = remember(context.applicationContext) { NexoArtifactLedger(context) }
    val scope = rememberCoroutineScope()
    val showFileTabs = initialPath.isEmpty()
    val combined = archiveNavigation != null
    val startInArchive = archiveNavigation?.startInArchive == true
    var fileTab by rememberSaveable { mutableIntStateOf(if (startInArchive) 1 else 0) }
    var showingSettings by rememberSaveable { mutableStateOf(false) }
    var archiveVisited by rememberSaveable { mutableStateOf(startInArchive) }
    val filesSelected = if (combined) fileTab == 0 else !showFileTabs || fileTab == 1
    val browsingFiles = filesSelected && !showingSettings
    val settingsListState = rememberLazyListState()
    val workspaceListState = rememberLazyListState()
    val archiveListState = rememberLazyListState()
    val archivedRecords = if (archiveNavigation != null && archiveVisited) {
        archiveRecordsContent(archiveNavigation.openConversation, archiveNavigation.openMeeting)
    } else null
    val conversationArchiveSettings = if (combined) archiveSettingsContent() else null
    var path by rememberSaveable(initialPath) { mutableStateOf(initialPath) }
    var pendingExport by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingFolderExport by rememberSaveable { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf<List<WorkspaceEntry>?>(null) }
    var listingFailed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<WorkspaceMessage?>(null) }
    var searchText by rememberSaveable { mutableStateOf("") }
    var searchSubfolders by rememberSaveable { mutableStateOf(false) }
    var searchContents by rememberSaveable { mutableStateOf(false) }
    val deepSearch = searchSubfolders && searchText.isNotBlank()
    var searchState by remember(path, searchText, searchSubfolders, searchContents, revision) {
        mutableStateOf<WorkspaceSearchState>(WorkspaceSearchState.Loading)
    }
    var searchJob by remember(path, searchText, searchSubfolders, searchContents, revision) { mutableStateOf<Job?>(null) }
    var sortField by rememberSaveable { mutableStateOf(WorkspaceSortField.NAME) }
    var descending by rememberSaveable { mutableStateOf(false) }
    var showSort by remember { mutableStateOf(false) }
    var showSearchOptions by rememberSaveable { mutableStateOf(false) }
    var showCreateFolder by remember { mutableStateOf(false) }
    var createFolderName by remember { mutableStateOf("") }
    var selectedEntry by remember { mutableStateOf<WorkspaceEntry?>(null) }
    var renameTarget by remember { mutableStateOf<WorkspaceEntry?>(null) }
    var deleteTarget by remember { mutableStateOf<WorkspaceEntry?>(null) }
    var previewTarget by remember { mutableStateOf<WorkspaceEntry?>(null) }
    var clipboard by remember { mutableStateOf<WorkspaceClipboard?>(null) }
    var publicAccess by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    val initialArchiveSettings = remember(context.applicationContext) {
        GeneratedFilesArchiveSettingsStore.read(context.applicationContext)
    }
    val archiveSettings by remember(context.applicationContext) {
        GeneratedFilesArchiveSettingsStore.observe(context.applicationContext)
    }.collectAsStateWithLifecycle(initialValue = initialArchiveSettings)
    var artifacts by remember { mutableStateOf<List<ArtifactRecord>>(emptyList()) }

    fun reportError(error: Throwable) {
        if (error is CancellationException) throw error
        message = WorkspaceMessage(workspaceErrorMessage(resources, error), isError = true)
    }

    fun perform(success: String, clearClipboard: Boolean = false, operation: suspend () -> Unit) {
        scope.launch {
            busy = true
            try {
                operation()
                if (clearClipboard) clipboard = null
                message = WorkspaceMessage(success, isError = false)
                revision++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                reportError(error)
            } finally {
                busy = false
            }
        }
    }

    val accessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        publicAccess = Environment.isExternalStorageManager()
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            busy = true
            try {
                var succeeded = 0
                uris.forEach { if (store.importFile(it)) succeeded++ }
                message = if (succeeded == uris.size) {
                    WorkspaceMessage(resources.getString(R.string.capability_workspace_imported), isError = false)
                } else {
                    WorkspaceMessage(
                        resources.getQuantityString(
                            R.plurals.capability_workspace_partial_import,
                            succeeded,
                            succeeded,
                            io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore.current().fileAttachmentMaxMb,
                        ),
                        isError = true,
                    )
                }
                if (succeeded > 0) path = "imports"
                revision++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                reportError(error)
            } finally {
                busy = false
            }
        }
    }
    val archiveRootLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                GeneratedFilesArchiveSettingsStore.selectTree(
                    context.applicationContext,
                    uri,
                    uri.lastPathSegment ?: uri.toString(),
                )
                message = WorkspaceMessage("生成文件目录已更新", isError = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                reportError(error)
            } finally {
                busy = false
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val source = pendingExport
        pendingExport = null
        if (uri != null && source != null) {
            perform(resources.getString(R.string.capability_workspace_exported)) {
                store.exportFile(source, uri)
            }
        }
    }
    val folderExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val source = pendingFolderExport
        pendingFolderExport = null
        if (uri != null && source != null) perform(resources.getString(R.string.capability_workspace_exported)) {
            store.exportFolder(source, uri)
        }
    }

    LaunchedEffect(filesSelected, path, revision) {
        if (!filesSelected) return@LaunchedEffect
        entries = null
        listingFailed = false
        try {
            entries = store.list(path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            entries = emptyList()
            listingFailed = true
            reportError(error)
        }
    }

    LaunchedEffect(filesSelected, revision, initialPath, projectId) {
        if (!filesSelected) return@LaunchedEffect
        try {
            artifacts = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { artifactStore.list().filter {
                it.location == "workspace" && (projectId == null || it.projectId == projectId) &&
                    (initialPath.isEmpty() || it.path.startsWith("$initialPath/"))
            } }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { reportError(error) }
    }

    LaunchedEffect(filesSelected, path, searchText, searchSubfolders, searchContents, revision) {
        if (!filesSelected || !deepSearch || searchState == WorkspaceSearchState.Cancelled) return@LaunchedEffect
        searchJob = currentCoroutineContext().job
        try {
            delay(300)
            searchState = WorkspaceSearchState.Complete(store.search(path, searchText, searchContents))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            searchState = WorkspaceSearchState.Failed
            reportError(error)
        }
    }

    val searchResult = (searchState as? WorkspaceSearchState.Complete)?.result.takeIf { deepSearch }
    val currentEntries = if (deepSearch) searchResult?.hits?.map {
        WorkspaceEntry(it.path, it.path.substringAfterLast('/'), it.directory, it.size)
    } else entries
    val searchHits = remember(searchResult) { searchResult?.hits?.associateBy { it.path }.orEmpty() }
    val visibleEntries = remember(currentEntries, searchText, deepSearch, sortField, descending) {
        val terms = searchText.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter(String::isNotBlank)
        val filtered = currentEntries.orEmpty().filter { entry ->
            deepSearch || terms.isEmpty() || terms.all { term ->
                entry.name.lowercase(Locale.ROOT).contains(term) || entry.path.lowercase(Locale.ROOT).contains(term)
            }
        }
        val fieldComparator = when (sortField) {
            WorkspaceSortField.NAME -> compareBy<WorkspaceEntry> { it.name.lowercase(Locale.ROOT) }
            WorkspaceSortField.SIZE -> compareBy<WorkspaceEntry> { it.size }
            WorkspaceSortField.KIND -> compareBy<WorkspaceEntry> { if (it.directory) 0 else 1 }
        }.thenBy { it.name.lowercase(Locale.ROOT) }
        val directed = if (descending) fieldComparator.reversed() else fieldComparator
        filtered.sortedWith(compareByDescending<WorkspaceEntry> { it.directory }.then(directed))
    }

    fun navigateBack() {
        if (showingSettings) {
            showingSettings = false
            message = null
            return
        }
        if (!browsingFiles || path.isBlank() || path == initialPath) onBack()
        else {
            searchText = ""
            path = path.substringBeforeLast('/', "").takeIf { initialPath.isEmpty() || it == initialPath || it.startsWith("$initialPath/") } ?: initialPath
        }
    }
    EntryBackHandler(enabled = showingSettings || (browsingFiles && path.isNotBlank() && path != initialPath)) {
        navigateBack()
    }
    MiuixScaffoldPage(
        title = if (showingSettings) stringResource(R.string.action_settings)
        else pageTitle ?: if (initialPath.isNotEmpty()) "文件" else stringResource(R.string.capability_workspace),
        onBack = ::navigateBack,
        listState = when {
            browsingFiles -> workspaceListState
            combined && !showingSettings -> archiveListState
            else -> settingsListState
        },
        aboveContent = {
            aboveContent()
            if (showFileTabs && !showingSettings) {
                NexoSettingsTabs(
                    tabs = if (combined) listOf("文件夹", "归档") else listOf("文件管理", "工作区文件"),
                    selectedTab = fileTab,
                    onTabSelected = { tab ->
                        if (tab != fileTab) {
                            if (combined && tab == 1) archiveVisited = true
                            fileTab = tab
                            message = null
                        }
                    },
                )
            }
        },
        actions = {
            if (browsingFiles) {
                if (initialPath.isNotEmpty()) NexoCompactAction(stringResource(R.string.capability_workspace_new_folder), onClick = { createFolderName = ""; showCreateFolder = true }, enabled = !busy, icon = Icons.Rounded.Add)
                NexoCompactAction(stringResource(R.string.capability_workspace_sort), onClick = { showSort = true }, icon = Icons.Rounded.Sort,
                    modifier = Modifier.padding(start = 6.dp, end = 12.dp))
            }
            if (combined && !showingSettings) {
                IconButton(onClick = { showingSettings = true; message = null }, modifier = Modifier.padding(end = 12.dp)) {
                    Icon(
                        Icons.Rounded.SettingsIcon,
                        contentDescription = stringResource(R.string.action_settings),
                        modifier = Modifier.size(24.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    )
                }
            }
        },
    ) {
        if (combined && !filesSelected && !showingSettings) {
            archivedRecords?.invoke(this)
            return@MiuixScaffoldPage
        }
        if (!browsingFiles) item(key = "workspace-home") {
            WorkspaceConfigurationCard(
                settings = archiveSettings,
                busy = busy,
                publicAccess = publicAccess,
                onChooseRoot = { archiveRootLauncher.launch(null) },
                onArchiveEnabled = { enabled ->
                    scope.launch {
                        busy = true
                        try {
                            GeneratedFilesArchiveSettingsStore.setEnabled(context.applicationContext, enabled)
                        } catch (error: Throwable) { reportError(error) }
                        finally { busy = false }
                    }
                },
                onPublicAccess = {
                    try {
                        accessLauncher.launch(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:${context.packageName}")))
                    } catch (error: android.content.ActivityNotFoundException) { reportError(error) }
                },
                onUpdateCategory = { transform ->
                    scope.launch {
                        busy = true
                        try {
                            GeneratedFilesArchiveSettingsStore.updateCategoryToggles(context.applicationContext, transform)
                        } catch (error: Throwable) { reportError(error) }
                        finally { busy = false }
                    }
                },
                onSyncExisting = {
                    scope.launch {
                        busy = true
                        try {
                            val count = withContext(Dispatchers.IO) {
                                GeneratedFilesArchive.syncExistingArtifacts(context.applicationContext)
                            }
                            message = WorkspaceMessage("已同步整理 $count 个已有成果文件到总目录", isError = false)
                        } catch (error: Throwable) { reportError(error) }
                        finally { busy = false }
                    }
                },
            )
        }
        message?.let { current ->
            item(key = "message") {
                Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
                    BasicComponent(
                        title = current.text,
                        titleColor = BasicComponentDefaults.titleColor(
                            color = if (current.isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onBackground,
                        ),
                        endActions = {
                            IconButton(onClick = { message = null }) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.action_close),
                                    modifier = Modifier.size(18.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                )
                            }
                        },
                    )
                }
            }
        }
        if (!browsingFiles) {
            if (showingSettings) conversationArchiveSettings?.invoke(this)
            return@MiuixScaffoldPage
        }
        if (showFileTabs) item(key = "unified-storage-root") {
            UnifiedStorageRootSummaryCard(
                settings = archiveSettings,
                busy = busy,
                onChooseRoot = { archiveRootLauncher.launch(null) },
                onArchiveEnabled = { enabled ->
                    scope.launch {
                        busy = true
                        try {
                            GeneratedFilesArchiveSettingsStore.setEnabled(context.applicationContext, enabled)
                        } catch (error: Throwable) { reportError(error) }
                        finally { busy = false }
                    }
                },
                onSyncExisting = {
                    scope.launch {
                        busy = true
                        try {
                            val count = withContext(Dispatchers.IO) {
                                GeneratedFilesArchive.syncExistingArtifacts(context.applicationContext)
                            }
                            message = WorkspaceMessage("已同步整理 $count 个已有成果文件到总目录", isError = false)
                        } catch (error: Throwable) { reportError(error) }
                        finally { busy = false }
                    }
                },
                onOpenSettings = if (combined) ({ showingSettings = true; message = null }) else null,
            )
        }
        if (showFileTabs) item(key = "location") {
            SmallTitle("当前位置")
            Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
                BasicComponent(
                    title = if (path.isBlank()) "工作区根目录" else path.substringAfterLast('/'),
                    summary = path.takeIf { '/' in it },
                    startAction = {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null,
                            modifier = Modifier.padding(end = 10.dp).size(22.dp), tint = MiuixTheme.colorScheme.primary)
                    },
                )
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NexoCompactAction(stringResource(R.string.capability_workspace_import),
                        onClick = { importLauncher.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.weight(1f))
                    NexoCompactAction(stringResource(R.string.capability_workspace_new_folder),
                        onClick = { createFolderName = ""; showCreateFolder = true }, enabled = !busy, modifier = Modifier.weight(1f))
                }
            }
        }
        item(key = "search") {
            Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .background(
                                color = MiuixTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(14.dp),
                            )
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchText.isEmpty()) {
                                Text(
                                    text = if (searchSubfolders) "搜索当前及子文件夹文件名…" else "搜索当前文件夹文件名…",
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
                                )
                            }
                            BasicTextField(
                                value = searchText,
                                onValueChange = { searchText = it.take(MAX_SEARCH_CHARS) },
                                enabled = !busy,
                                singleLine = true,
                                textStyle = MiuixTheme.textStyles.body2.copy(
                                    color = MiuixTheme.colorScheme.onSurface,
                                ),
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(MiuixTheme.colorScheme.primary),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (searchText.isNotEmpty()) {
                            IconButton(
                                onClick = { searchText = "" },
                                enabled = !busy,
                                modifier = Modifier.size(22.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "清空搜索",
                                    modifier = Modifier.size(16.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = { showSearchOptions = !showSearchOptions },
                        enabled = !busy,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = "搜索筛选选项",
                            modifier = Modifier.size(20.dp),
                            tint = if (showSearchOptions || searchSubfolders || searchContents) {
                                MiuixTheme.colorScheme.primary
                            } else {
                                MiuixTheme.colorScheme.onSurfaceVariantActions
                            },
                        )
                    }
                }
                if (showSearchOptions) SwitchPreference(
                    title = stringResource(R.string.capability_workspace_search_subfolders),
                    summary = stringResource(R.string.capability_workspace_search_scope),
                    checked = searchSubfolders,
                    onCheckedChange = { searchSubfolders = it },
                    enabled = !busy,
                )
                if (showSearchOptions && searchSubfolders) {
                    SwitchPreference(
                        title = stringResource(R.string.capability_workspace_search_contents),
                        summary = stringResource(R.string.capability_workspace_search_contents_summary),
                        checked = searchContents,
                        onCheckedChange = { searchContents = it },
                        enabled = !busy,
                    )
                }
                if (deepSearch) {
                    BasicComponent(
                        title = when (val state = searchState) {
                            WorkspaceSearchState.Loading -> stringResource(R.string.capability_workspace_search_running)
                            WorkspaceSearchState.Cancelled -> stringResource(R.string.capability_workspace_search_cancelled)
                            WorkspaceSearchState.Failed -> stringResource(R.string.capability_workspace_failed)
                            is WorkspaceSearchState.Complete -> stringResource(
                                R.string.capability_workspace_search_count, state.result.hits.size, state.result.visited,
                            )
                        },
                        summary = searchResult?.let { result ->
                            when {
                                result.limited -> stringResource(R.string.capability_workspace_search_limited, result.skipped)
                                result.skipped > 0 -> stringResource(R.string.capability_workspace_search_skipped, result.skipped)
                                else -> null
                            }
                        },
                        endActions = {
                            if (searchState == WorkspaceSearchState.Loading) IconButton(onClick = {
                                searchState = WorkspaceSearchState.Cancelled
                                searchJob?.cancel()
                            }) {
                                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_cancel))
                            }
                        },
                    )
                }
            }
        }
        clipboard?.let { pending ->
            item(key = "clipboard") {
                Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
                    ArrowPreference(
                        title = stringResource(
                            if (pending.move) R.string.capability_workspace_move_pending else R.string.capability_workspace_copy_pending,
                            pending.entry.name,
                        ),
                        summary = stringResource(R.string.capability_workspace_paste_here),
                        enabled = !busy,
                        startAction = {
                            Icon(
                                if (pending.move) Icons.Rounded.DriveFileMove else Icons.Rounded.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.padding(end = 8.dp).size(24.dp),
                                tint = MiuixTheme.colorScheme.primary,
                            )
                        },
                        endActions = {
                            IconButton(onClick = { clipboard = null }) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.action_cancel),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                        onClick = {
                            perform(
                                resources.getString(
                                    if (pending.move) R.string.capability_workspace_moved else R.string.capability_workspace_copied,
                                ),
                                clearClipboard = true,
                            ) {
                                if (pending.move) store.moveInto(pending.entry.path, path)
                                else store.copyInto(pending.entry.path, path)
                            }
                        },
                    )
                }
            }
        }
        item(key = "path") {
            SmallTitle(when { showFileTabs -> if (deepSearch || searchText.isNotBlank()) "搜索结果" else "目录内容"; initialPath.isNotEmpty() && path == initialPath -> "工作副本"; initialPath.isNotEmpty() -> path.removePrefix("$initialPath/")
                path.isBlank() -> stringResource(R.string.capability_workspace_files); else -> path })
        }
        val hasParent = path.isNotBlank() && path != initialPath
        if (hasParent) {
            item(key = "parent") {
                NexoPreferenceGroupItem(isFirst = true, isLast = visibleEntries.isEmpty()) {
                    ArrowPreference(
                        title = stringResource(R.string.capability_workspace_parent),
                        startAction = {
                            Icon(
                                Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.padding(end = 8.dp).size(24.dp),
                                tint = MiuixTheme.colorScheme.primary,
                            )
                        },
                        onClick = {
                            searchText = ""
                            path = path.substringBeforeLast('/', "").takeIf { initialPath.isEmpty() || it == initialPath || it.startsWith("$initialPath/") } ?: initialPath
                        },
                    )
                }
            }
        }
        when {
            deepSearch && (searchState == WorkspaceSearchState.Cancelled || searchState == WorkspaceSearchState.Failed) ->
                item(key = "search-stopped") {
                    ListEmptyState(
                        title = stringResource(
                            if (searchState == WorkspaceSearchState.Cancelled) R.string.capability_workspace_search_cancelled
                            else R.string.capability_workspace_failed,
                        ),
                        summary = stringResource(R.string.capability_workspace_search_restart),
                        icon = Icons.Rounded.SearchOff,
                    )
                }
            currentEntries == null -> item(key = "loading") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center,
                ) { InfiniteProgressIndicator(size = 24.dp) }
            }
            !deepSearch && listingFailed -> item(key = "list-error") {
                Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ListEmptyState(
                        title = stringResource(R.string.capability_workspace_list_failed),
                        summary = stringResource(R.string.capability_workspace_list_retry_summary),
                        icon = Icons.Rounded.FolderOpen,
                    )
                    top.yukonga.miuix.kmp.basic.TextButton(
                        text = stringResource(R.string.action_retry),
                        onClick = { revision++ },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            workspaceEmptyStateVisible(visibleEntries.isEmpty(), listingFailed && !deepSearch) -> item(key = "empty") {
                ListEmptyState(
                    title = stringResource(
                        if (searchText.isBlank()) R.string.capability_workspace_empty else R.string.capability_workspace_no_results,
                    ),
                    summary = stringResource(
                        if (searchText.isBlank()) R.string.capability_workspace_empty_summary else R.string.capability_workspace_search_summary,
                    ),
                    icon = if (searchText.isBlank()) Icons.Rounded.FolderOpen else Icons.Rounded.SearchOff,
                )
            }
            else -> itemsIndexed(visibleEntries, key = { _, entry -> entry.path }) { index, entry ->
                NexoPreferenceGroupItem(
                    isFirst = index == 0 && !hasParent,
                    isLast = index == visibleEntries.lastIndex,
                ) {
                    ArrowPreference(
                        title = entry.name,
                        summary = if (deepSearch) {
                            val hit = searchHits[entry.path]
                            val snippet = hit?.snippet
                            if (snippet != null) stringResource(
                                R.string.capability_workspace_search_hit, entry.path, hit.line ?: 1, snippet,
                            ) else entry.path
                        } else if (entry.directory) {
                            stringResource(R.string.capability_workspace_directory)
                        } else {
                            stringResource(
                                R.string.capability_workspace_file_summary,
                                Formatter.formatShortFileSize(context, entry.size),
                            )
                        },
                        startAction = {
                            Icon(
                                if (entry.directory) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                                contentDescription = null,
                                modifier = Modifier.padding(end = 8.dp).size(24.dp),
                                tint = if (entry.directory) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantActions,
                            )
                        },
                        endActions = {
                            IconButton(onClick = { selectedEntry = entry }, enabled = !busy) {
                                Icon(
                                    Icons.Rounded.MoreVert,
                                    contentDescription = stringResource(R.string.capability_workspace_more_actions),
                                    modifier = Modifier.size(20.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                )
                            }
                        },
                        enabled = !busy,
                        onClick = {
                            if (entry.directory) {
                                searchText = ""
                                path = entry.path
                            } else {
                                previewTarget = entry
                            }
                        },
                    )
                }
            }
        }
        if (artifacts.isNotEmpty()) {
            item(key = "workspace-artifacts") {
                SmallTitle("最近成果")
                Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
                    artifacts.take(5).forEach { artifact ->
                        val status = when (artifact.status) {
                            ArtifactStatus.VERIFIED -> stringResource(R.string.capability_workspace_artifact_verified)
                            ArtifactStatus.FAILED -> stringResource(R.string.capability_workspace_artifact_failed)
                            else -> stringResource(R.string.capability_workspace_artifact_pending)
                        }
                        ArrowPreference(
                            title = artifact.label,
                            summary = "${artifact.path} · $status",
                            onClick = {
                                previewTarget = WorkspaceEntry(
                                    path = artifact.path,
                                    name = artifact.label.ifBlank { artifact.path.substringAfterLast('/') },
                                    directory = false,
                                    size = 0L,
                                )
                            },
                        )
                    }
                }
            }
        }
        if (initialPath.isEmpty()) item(key = "artifact-bus") {
            WorkspaceArtifactBusSection(
                onOpenWorkspaceFolder = { folder -> path = folder; searchText = "" },
                onFeedback = { text, isError -> message = WorkspaceMessage(text, isError) },
            )
        }
    }

    selectedEntry?.let { entry ->
        WorkspaceActionDialog(
            entry = entry,
            onDismiss = { selectedEntry = null },
            onPreview = { previewTarget = entry },
            onOpenParent = if (deepSearch) ({
                searchText = ""
                path = entry.path.substringBeforeLast('/', "")
            }) else null,
            onExport = {
                if (entry.directory) {
                    pendingFolderExport = entry.path
                    folderExportLauncher.launch("${entry.name}.zip")
                } else {
                    pendingExport = entry.path
                    exportLauncher.launch(entry.name)
                }
            },
            onShare = {
                scope.launch {
                    busy = true
                    try {
                        val uri = store.prepareShare(entry.path)
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = store.mimeType(entry.path)
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newRawUri(entry.name, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(
                            Intent.createChooser(send, resources.getString(R.string.capability_workspace_share_chooser)),
                        )
                    } catch (error: Throwable) {
                        reportError(error)
                    } finally {
                        busy = false
                    }
                }
            },
            onRename = { renameTarget = entry },
            onCopy = {
                clipboard = WorkspaceClipboard(entry, move = false)
                message = WorkspaceMessage(resources.getString(R.string.capability_workspace_copy_ready), isError = false)
            },
            onMove = {
                clipboard = WorkspaceClipboard(entry, move = true)
                message = WorkspaceMessage(resources.getString(R.string.capability_workspace_move_ready), isError = false)
            },
            onDelete = { deleteTarget = entry },
        )
    }

    renameTarget?.let { entry ->
        WorkspaceNameDialog(
            title = stringResource(R.string.action_rename),
            label = stringResource(R.string.capability_workspace_name),
            initial = entry.name,
            confirm = stringResource(R.string.action_rename),
            onDismiss = { renameTarget = null },
            onConfirm = { name ->
                renameTarget = null
                perform(resources.getString(R.string.capability_workspace_renamed)) {
                    store.rename(entry.path, name)
                }
            },
        )
    }

    if (showCreateFolder) {
        WorkspaceNameDialog(
            title = stringResource(R.string.capability_workspace_new_folder),
            label = stringResource(R.string.capability_workspace_name),
            initial = createFolderName,
            confirm = stringResource(R.string.capability_workspace_create),
            onDismiss = { showCreateFolder = false },
            onConfirm = { name ->
                showCreateFolder = false
                perform(resources.getString(R.string.capability_workspace_folder_created)) {
                    store.createDirectory(path, name)
                }
            },
        )
    }

    deleteTarget?.let { entry ->
        WindowDialog(
            show = true,
            title = stringResource(R.string.capability_workspace_delete_title, entry.name),
            summary = stringResource(
                if (entry.directory) R.string.capability_workspace_delete_folder_summary
                else R.string.capability_workspace_delete_file_summary,
            ),
            onDismissRequest = { deleteTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.action_delete),
                destructive = true,
                onCancel = { deleteTarget = null },
                onConfirm = {
                    deleteTarget = null
                    perform(resources.getString(R.string.capability_workspace_deleted)) {
                        store.delete(entry.path)
                    }
                },
            )
        }
    }

    previewTarget?.let { entry ->
        WorkspacePreviewDialog(
            entry = entry,
            store = store,
            onDismiss = { previewTarget = null },
        )
    }

    if (showSort) {
        WorkspaceSortDialog(
            field = sortField,
            descending = descending,
            onField = { sortField = it },
            onDirection = { descending = !descending },
            onDismiss = { showSort = false },
        )
    }
}

/** Archive configuration does not depend on the private workspace or its current folder. */
@Composable
private fun UnifiedStorageRootSummaryCard(
    settings: GeneratedFilesArchiveSettings,
    busy: Boolean,
    onChooseRoot: () -> Unit,
    onArchiveEnabled: (Boolean) -> Unit,
    onSyncExisting: () -> Unit,
    onOpenSettings: (() -> Unit)?,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    SmallTitle("Nexo 统一存储总目录")
    Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
        val rootDisplay = settings.displayName.removePrefix("primary:").ifBlank { settings.tree }
        ArrowPreference(
            title = if (settings.configured) "已指定总目录：$rootDisplay" else "一键指定软件总目录",
            summary = when {
                !settings.configured -> "指定后，对话文件 / 会议室 / 定时任务 / 插件导出 / 自动备份 / 应用成果将全部在此分目录存放"
                settings.enabled -> "自动分类同步中 · 已累计同步 ${settings.syncedCount} 个文件"
                else -> "总目录已绑定但自动归档已暂停 · 点击切换目录"
            },
            startAction = {
                Icon(
                    Icons.Rounded.Folder,
                    contentDescription = null,
                    modifier = Modifier.padding(end = 10.dp).size(22.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
            },
            enabled = !busy,
            onClick = onChooseRoot,
        )
        if (settings.configured) {
            SwitchPreference(
                title = "启用统一自动归档",
                summary = "所有新产出自动按子目录落盘（外部文件上限 256MB）",
                checked = settings.enabled,
                enabled = !busy,
                onCheckedChange = onArchiveEnabled,
            )
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction(
                    "整理同步已有",
                    onClick = onSyncExisting,
                    enabled = !busy && settings.enabled,
                    modifier = Modifier.weight(1f),
                )
                if (onOpenSettings != null) {
                    NexoCompactAction(
                        "子目录规则",
                        onClick = onOpenSettings,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    NexoCompactAction(
                        "更换目录",
                        onClick = onChooseRoot,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoCompactAction(
                    "一键指定外部总目录",
                    onClick = onChooseRoot,
                    enabled = !busy,
                    selected = true,
                    modifier = Modifier.weight(1f),
                )
                if (onOpenSettings != null) {
                    NexoCompactAction(
                        "归档设置",
                        onClick = onOpenSettings,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspaceConfigurationCard(
    settings: GeneratedFilesArchiveSettings,
    busy: Boolean,
    publicAccess: Boolean,
    onChooseRoot: () -> Unit,
    onArchiveEnabled: (Boolean) -> Unit,
    onPublicAccess: () -> Unit,
    onUpdateCategory: ((GeneratedFilesArchiveSettings) -> GeneratedFilesArchiveSettings) -> Unit = {},
    onSyncExisting: () -> Unit = {},
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    SmallTitle("Nexo 统一存储总目录")
    Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
        ArrowPreference(
            title = "软件统一总目录",
            summary = settings.displayName.removePrefix("primary:").takeIf(String::isNotBlank) ?: "尚未指定 · 点此一键选择外部文件夹",
            startAction = {
                Icon(Icons.Rounded.Folder, contentDescription = null,
                    modifier = Modifier.padding(end = 10.dp).size(22.dp), tint = MiuixTheme.colorScheme.primary)
            },
            enabled = !busy,
            onClick = onChooseRoot,
        )
        SwitchPreference(
            title = "启用统一自动归档",
            summary = when {
                !settings.configured -> "指定总目录后自动接管全软件输出文件"
                settings.enabled -> "已开启 · 新成果按功能自动建子目录"
                else -> "已暂停 · 新成果仍保留在应用内私有区"
            },
            checked = settings.enabled,
            enabled = !busy,
            onCheckedChange = { if (it && !settings.configured) onChooseRoot() else onArchiveEnabled(it) },
        )
        if (settings.configured && settings.enabled) {
            ArrowPreference(
                title = "立即整理并同步已有成果文件",
                summary = if (settings.lastSyncAtMs > 0L) "已同步 ${settings.syncedCount} 个成果文件" else "把之前已生成的文件补齐到总目录",
                enabled = !busy,
                onClick = onSyncExisting,
            )
        }
    }
    SmallTitle("子目录自动分类开关")
    Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
        BasicComponent(
            title = "按业务来源自动建子文件夹",
            summary = "在总目录下自动创建：对话文件 / 会议室 / 定时任务 / 插件导出 / 自动备份 / 应用成果（单文件上限 256MB）",
        )
        SwitchPreference(
            title = "对话文件（会话产出与下载）",
            checked = settings.syncConversations,
            enabled = !busy,
            onCheckedChange = { checked -> onUpdateCategory { it.copy(syncConversations = checked) } },
        )
        SwitchPreference(
            title = "会议室文件",
            checked = settings.syncMeetings,
            enabled = !busy,
            onCheckedChange = { checked -> onUpdateCategory { it.copy(syncMeetings = checked) } },
        )
        SwitchPreference(
            title = "定时任务产出",
            checked = settings.syncTasks,
            enabled = !busy,
            onCheckedChange = { checked -> onUpdateCategory { it.copy(syncTasks = checked) } },
        )
        SwitchPreference(
            title = "插件与 Mini App 导出（.nexusapp）",
            checked = settings.syncPluginExports,
            enabled = !busy,
            onCheckedChange = { checked -> onUpdateCategory { it.copy(syncPluginExports = checked) } },
        )
        SwitchPreference(
            title = "自动备份兜底（未单独指定备份目录时生效）",
            checked = settings.syncBackups,
            enabled = !busy,
            onCheckedChange = { checked -> onUpdateCategory { it.copy(syncBackups = checked) } },
        )
        SwitchPreference(
            title = "应用成果与奖励图片",
            checked = settings.syncRewards,
            enabled = !busy,
            onCheckedChange = { checked -> onUpdateCategory { it.copy(syncRewards = checked) } },
        )
    }
    SmallTitle("设备存储")
    Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp)) {
        ArrowPreference(
            title = stringResource(R.string.capability_workspace_public),
            summary = if (publicAccess) stringResource(R.string.capability_workspace_public_granted)
                else "用于访问设备的公共文件。归档只需授权上方的总目录。",
            enabled = !busy,
            onClick = onPublicAccess,
        )
    }
}

@Composable
private fun LegacyWorkspaceConfigurationCard(
    settings: GeneratedFilesArchiveSettings,
    busy: Boolean,
    publicAccess: Boolean,
    onChooseRoot: () -> Unit,
    onArchiveEnabled: (Boolean) -> Unit,
    onPublicAccess: () -> Unit,
    actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(Modifier.padding(horizontal = pageHorizontal, vertical = 8.dp)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("文件工作区", style = MiuixTheme.textStyles.body1)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), content = actions)
        }
        ArrowPreference(title = "生成文件归档目录",
            summary = settings.displayName.takeIf(String::isNotBlank) ?: "选择文件夹",
            enabled = !busy, onClick = onChooseRoot)
        SwitchPreference(title = "自动归档生成文件",
            summary = if (settings.enabled) "按会话、会议室或功能分别归档" else if (settings.configured) "已暂停" else null,
            checked = settings.enabled, enabled = !busy,
            onCheckedChange = { if (it && !settings.configured) onChooseRoot() else onArchiveEnabled(it) })
        ArrowPreference(title = stringResource(R.string.capability_workspace_public),
            summary = if (publicAccess) stringResource(R.string.capability_workspace_public_granted)
                else stringResource(R.string.capability_workspace_public_summary),
            enabled = !busy, onClick = onPublicAccess)
    }
}

@Composable
internal fun WorkspaceHomePanel(onOpenFiles: () -> Unit) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val store = remember(context.applicationContext) { WorkspaceFileStore(context) }
    val initialArchiveSettings = remember(context.applicationContext) {
        GeneratedFilesArchiveSettingsStore.read(context.applicationContext)
    }
    val archiveSettings by remember(context.applicationContext) {
        GeneratedFilesArchiveSettingsStore.observe(context.applicationContext)
    }.collectAsStateWithLifecycle(initialValue = initialArchiveSettings)
    var publicAccess by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<WorkspaceMessage?>(null) }
    fun perform(operation: suspend () -> Unit) {
        scope.launch {
            busy = true
            try { operation() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { message = WorkspaceMessage(workspaceErrorMessage(resources, error), true) }
            finally { busy = false }
        }
    }
    val archiveRootLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) perform {
            GeneratedFilesArchiveSettingsStore.selectTree(context.applicationContext, uri,
                uri.lastPathSegment ?: uri.toString())
            message = WorkspaceMessage("生成文件目录已更新", false)
        }
    }
    val accessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        publicAccess = Environment.isExternalStorageManager()
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) perform {
            var succeeded = 0
            uris.forEach { if (store.importFile(it)) succeeded++ }
            message = if (succeeded == uris.size) WorkspaceMessage(resources.getString(R.string.capability_workspace_imported), false)
                else WorkspaceMessage(
                    resources.getQuantityString(
                        R.plurals.capability_workspace_partial_import,
                        succeeded,
                        succeeded,
                        io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore.current().fileAttachmentMaxMb,
                    ),
                    true,
                )
        }
    }
    Column(Modifier.fillMaxWidth()) {
        LegacyWorkspaceConfigurationCard(settings = archiveSettings, busy = busy, publicAccess = publicAccess,
            onChooseRoot = { archiveRootLauncher.launch(null) },
            onArchiveEnabled = { enabled -> perform {
                GeneratedFilesArchiveSettingsStore.setEnabled(context.applicationContext, enabled)
            } },
            onPublicAccess = {
                try {
                    accessLauncher.launch(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}")))
                } catch (error: android.content.ActivityNotFoundException) {
                    message = WorkspaceMessage(workspaceErrorMessage(resources, error), true)
                }
            },
            actions = {
                NexoCompactAction(stringResource(R.string.capability_workspace_import),
                    onClick = { importLauncher.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.weight(1f))
                NexoCompactAction("浏览文件", onClick = onOpenFiles, enabled = !busy,
                    icon = Icons.Rounded.FolderOpen, modifier = Modifier.weight(1f))
            })
        message?.let { current ->
            val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
            Row(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(current.text, modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1,
                    color = if (current.isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary)
                NexoCompactAction(stringResource(R.string.action_close), onClick = { message = null })
            }
        }
    }
}

@Composable
private fun WorkspaceActionDialog(
    entry: WorkspaceEntry,
    onDismiss: () -> Unit,
    onPreview: () -> Unit,
    onOpenParent: (() -> Unit)?,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
) {
    WindowDialog(
        show = true,
        title = entry.name,
        summary = entry.path,
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (onOpenParent != null) WorkspaceActionRow(
                stringResource(R.string.capability_workspace_open_parent), Icons.Rounded.FolderOpen, onDismiss, onOpenParent,
            )
            if (!entry.directory) {
                WorkspaceActionRow(stringResource(R.string.capability_workspace_preview), Icons.Rounded.Visibility, onDismiss, onPreview)
                WorkspaceActionRow(stringResource(R.string.capability_workspace_export), Icons.AutoMirrored.Rounded.InsertDriveFile, onDismiss, onExport)
                WorkspaceActionRow(stringResource(R.string.capability_workspace_share), Icons.Rounded.Share, onDismiss, onShare)
            } else {
                WorkspaceActionRow(stringResource(R.string.capability_workspace_export_folder), Icons.Rounded.FolderOpen, onDismiss, onExport)
                Text(
                    stringResource(R.string.capability_workspace_export_folder_summary),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            WorkspaceActionRow(stringResource(R.string.action_rename), Icons.Rounded.Edit, onDismiss, onRename)
            WorkspaceActionRow(stringResource(R.string.capability_workspace_copy), Icons.Rounded.ContentCopy, onDismiss, onCopy)
            WorkspaceActionRow(stringResource(R.string.capability_workspace_move), Icons.Rounded.DriveFileMove, onDismiss, onMove)
            WorkspaceActionRow(
                stringResource(R.string.action_delete),
                Icons.Rounded.DeleteOutline,
                onDismiss,
                onDelete,
                destructive = true,
            )
        }
    }
}

@Composable
private fun WorkspaceActionRow(
    title: String,
    icon: ImageVector,
    dismiss: () -> Unit,
    action: () -> Unit,
    destructive: Boolean = false,
) {
    ArrowPreference(
        title = title,
        startAction = {
            Icon(
                icon,
                contentDescription = null,
                modifier = Modifier.padding(end = 10.dp).size(22.dp),
                tint = if (destructive) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary,
            )
        },
        titleColor = BasicComponentDefaults.titleColor(
            color = if (destructive) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onBackground,
        ),
        onClick = {
            dismiss()
            action()
        },
    )
}

@Composable
private fun WorkspaceNameDialog(
    title: String,
    label: String,
    initial: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by rememberSaveable(initial) { mutableStateOf(initial) }
    WindowDialog(show = true, title = title, onDismissRequest = onDismiss) {
        Column {
            TextField(
                value = value,
                onValueChange = { value = it.take(MAX_NAME_CHARS) },
                label = label,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            MiuixDialogActions(
                confirmText = confirm,
                confirmEnabled = value.trim().isNotEmpty(),
                onCancel = onDismiss,
                onConfirm = { onConfirm(value) },
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }
}

@Composable
private fun WorkspacePreviewDialog(
    entry: WorkspaceEntry,
    store: WorkspaceFileStore,
    onDismiss: () -> Unit,
) = WorkspaceRichPreviewDialog(entry = entry, store = store, onDismiss = onDismiss)

@Composable
private fun WorkspaceSortDialog(
    field: WorkspaceSortField,
    descending: Boolean,
    onField: (WorkspaceSortField) -> Unit,
    onDirection: () -> Unit,
    onDismiss: () -> Unit,
) {
    WindowDialog(
        show = true,
        title = stringResource(R.string.capability_workspace_sort),
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            WorkspaceSortRow(stringResource(R.string.capability_workspace_sort_name), field == WorkspaceSortField.NAME) {
                onField(WorkspaceSortField.NAME)
            }
            WorkspaceSortRow(stringResource(R.string.capability_workspace_sort_size), field == WorkspaceSortField.SIZE) {
                onField(WorkspaceSortField.SIZE)
            }
            WorkspaceSortRow(stringResource(R.string.capability_workspace_sort_kind), field == WorkspaceSortField.KIND) {
                onField(WorkspaceSortField.KIND)
            }
            ArrowPreference(
                title = stringResource(
                    if (descending) R.string.capability_workspace_sort_descending
                    else R.string.capability_workspace_sort_ascending,
                ),
                onClick = onDirection,
            )
        }
    }
}

@Composable
private fun WorkspaceSortRow(label: String, selected: Boolean, onClick: () -> Unit) {
    ArrowPreference(
        title = label,
        summary = if (selected) stringResource(R.string.capability_workspace_sort_selected) else null,
        titleColor = BasicComponentDefaults.titleColor(
            color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground,
        ),
        onClick = onClick,
    )
}

private fun workspaceErrorMessage(resources: Resources, error: Throwable): String = when {
    error is SecurityException || error.message == "GENERATED_FILES_ROOT_WRITE_PERMISSION_REQUIRED" ->
        "没有文件夹的读写授权，请检查所选目录的权限"
    error.message == "GENERATED_FILES_ROOT_INVALID" -> "所选位置不是可用的文件夹"
    error.message == "WORKSPACE_ARCHIVE_LIMIT" -> resources.getString(R.string.capability_workspace_export_folder_limit)
    error.message == "WORKSPACE_LINK_UNSUPPORTED" -> resources.getString(R.string.capability_workspace_export_folder_link)
    error.message == "WORKSPACE_FILE_CHANGED" -> resources.getString(R.string.capability_workspace_file_changed)
    error is FileToolException && error.code == "DESTINATION_EXISTS" ->
        resources.getString(R.string.capability_workspace_conflict)
    error.message == "WORKSPACE_ROOT_PROTECTED" ->
        resources.getString(R.string.capability_workspace_root_protected)
    error.message == "WORKSPACE_NAME_INVALID" || error.message == "WORKSPACE_NAME_TOO_LONG" ->
        resources.getString(R.string.capability_workspace_invalid_name)
    error is FileToolException && error.code in setOf("COPY_LIMIT", "SYMLINK_UNSUPPORTED", "UNSUPPORTED_FILE_TYPE") ->
        resources.getString(R.string.capability_workspace_operation_limited)
    error is IOException -> resources.getString(R.string.capability_workspace_failed)
    else -> resources.getString(R.string.capability_workspace_failed)
}

private data class WorkspaceMessage(val text: String, val isError: Boolean)

internal fun workspaceEmptyStateVisible(entriesEmpty: Boolean, listingFailed: Boolean): Boolean =
    entriesEmpty && !listingFailed
private sealed interface WorkspaceSearchState {
    data object Loading : WorkspaceSearchState
    data object Cancelled : WorkspaceSearchState
    data object Failed : WorkspaceSearchState
    data class Complete(val result: WorkspaceSearchResult) : WorkspaceSearchState
}
private data class WorkspaceClipboard(val entry: WorkspaceEntry, val move: Boolean)
private enum class WorkspaceSortField { NAME, SIZE, KIND }

private const val MAX_NAME_CHARS = 255
private const val MAX_SEARCH_CHARS = 512
