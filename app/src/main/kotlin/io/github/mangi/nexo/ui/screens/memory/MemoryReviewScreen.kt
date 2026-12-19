package io.github.mangi.nexo.ui.screens.memory

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.nexo.agent.memory.*
import io.github.mangi.nexo.application.memory.MemoryConflictItem
import io.github.mangi.nexo.application.memory.MemoryVectorIndexStatus
import io.github.mangi.nexo.application.memory.MemoryWorkspaceFacade
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.model.AgentMemoryAction
import io.github.mangi.nexo.ui.model.AgentMemoryUiState
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.screens.plugin2.LocalPlugin2Navigator
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.DateFormat
import java.time.LocalDate
import java.time.YearMonth
import java.util.Date

private const val DRAWING_DOMAIN = "drawing-domain"
private const val EXPERIENCE_DOMAIN = "experience-domain"
private enum class MemoryPage { Home, Layer, Scope, Entry, Edit, Graph, KnowledgeGraph, KnowledgeBase, Conflicts, Persona, Skills, Activity, Settings, Import }

@Composable
internal fun AgentMemoryScreen(
    state: AgentMemoryUiState,
    onAction: (AgentMemoryAction) -> Unit,
    initialScope: String? = null,
    onOpenCharacterMemory: (String) -> Unit = {},
    onOpenLocalModels: (() -> Unit)? = null,
    onOpenSystemEnhance: (() -> Unit)? = null,
    onOpenProjects: (() -> Unit)? = null,
    onOpenModelSettings: (() -> Unit)? = null,
) {
    val context = LocalContext.current.applicationContext
    val navigator = LocalPlugin2Navigator.current
    val openLocalModels = onOpenLocalModels ?: { navigator?.invoke(AppRoute.LocalModels); Unit }
    val openSystemEnhance = onOpenSystemEnhance ?: { navigator?.invoke(AppRoute.SystemEnhance); Unit }
    val openProjects = onOpenProjects ?: { navigator?.invoke(AppRoute.Projects); Unit }
    val openModelSettings = onOpenModelSettings ?: { navigator?.invoke(AppRoute.ModelProviders); Unit }
    val openLinuxEnvironment = { navigator?.invoke(AppRoute.LinuxEnvironment); Unit }
    val repository = remember(context) { MemoryReviewRepository.open(context) }
    val workspaceFacade = remember(context) { MemoryWorkspaceFacade(context) }
    val scope = rememberCoroutineScope()
    val rows by remember(repository) { repository.observeEntries().map { Result.success(it) }.catch { emit(Result.failure(it)) } }
        .collectAsStateWithLifecycle(initialValue = null)
    val conflicts by remember(workspaceFacade) { workspaceFacade.observeConflicts().catch { emit(emptyList()) } }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val initialLayer = when (initialScope?.substringBefore(':')) {
        "project" -> MemoryWorkspaceLayer.Project
        "meeting", "task", "conversation" -> MemoryWorkspaceLayer.Working
        else -> MemoryWorkspaceLayer.Personal
    }
    var layer by rememberSaveable(initialScope) { mutableStateOf(initialLayer) }
    var subject by rememberSaveable(initialScope) { mutableStateOf(initialScope) }
    var path by rememberSaveable(initialScope) { mutableStateOf(arrayListOf(MemoryPage.Home.name).apply {
        if (initialScope != null) add(if (initialLayer == MemoryWorkspaceLayer.Personal) MemoryPage.Layer.name else MemoryPage.Scope.name)
    }) }
    val page = MemoryPage.valueOf(path.last())
    var activityDate by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    var activityMonth by rememberSaveable { mutableStateOf(YearMonth.from(LocalDate.parse(activityDate)).toString()) }
    var entryId by rememberSaveable { mutableStateOf<String?>(null) }
    var editBase by rememberSaveable { mutableStateOf<String?>(null) }
    var noteOrigin by remember { mutableStateOf<List<MemoryEntry>?>(null) }
    var noteDraft by remember { mutableStateOf<String?>(null) }
    var exportNotes by remember { mutableStateOf<List<MemoryEntry>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var showForget by remember { mutableStateOf(false) }
    var personaRefresh by remember { mutableIntStateOf(0) }
    var layerRefresh by remember { mutableIntStateOf(0) }
    var vectorRefresh by remember { mutableIntStateOf(0) }
    var vectorBackfilling by remember { mutableStateOf(false) }
    var vectorStatusOverride by remember { mutableStateOf<MemoryVectorIndexStatus?>(null) }
    val persona by produceState<Result<String>?>(null, context, personaRefresh) {
        value = readMemoryWorkspace { NexoMemoryWorkspace.persona(context) }
    }
    val personaProfile by produceState<Result<PersonaProfile>?>(null, context, personaRefresh) {
        value = readMemoryWorkspace { NexoMemoryWorkspace.personaProfile(context) }
    }
    val personaMarkdown by produceState<Result<PersonaMarkdownSnapshot>?>(null, workspaceFacade, personaRefresh) {
        value = readMemoryWorkspace { workspaceFacade.readPersonaMarkdown() }
    }
    val modelRoles by remember(context) { RuntimeConfigRepository.modelRoleSettingsFlow() }
        .collectAsStateWithLifecycle(initialValue = ModelRoleSettings())
    val providers by remember(context) { ProviderRepository.providersFlow() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val optimizationModels = remember(providers) {
        io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
            .filterUsableGroups(providers)
            .flatMap { group ->
                group.models.map { item ->
                    PromptOptimizationModelOption(item.providerId, item.id, "${group.providerName} · ${item.displayName}")
                }
            }
    }
    val projects by remember(context) {
        ProjectRepository.projects(context)
            .map { list -> list.filter { it.archivedAt == null }.associate { "project:${it.id}" to it.name } }
            .catch { emit(emptyMap()) }
    }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val localProjects by produceState(emptyMap<String, String>(), context, page) {
        value = readMemoryWorkspace { NexoMemoryWorkspace.memoryProjectNames(context) }.getOrDefault(emptyMap())
    }
    val names = state.scopeNames + projects + localProjects
    val entries = rows?.getOrNull().orEmpty()
    val active = remember(entries) { entries.filter { it.status == "active" && it.expiresAt?.let { end -> end > System.currentTimeMillis() } != false } }
    val skillRecommendationCount by produceState(0, context, active.size) {
        value = readMemoryWorkspace { MemorySkillBridge.recommendations(context).size }.getOrDefault(0)
    }
    val loadedVectorStatus by produceState<Result<MemoryVectorIndexStatus>?>(null, workspaceFacade, active.size, vectorRefresh) {
        value = readMemoryWorkspace { workspaceFacade.readVectorIndexStatus() }
    }
    val vectorStatus = vectorStatusOverride ?: loadedVectorStatus?.getOrNull()
    val vectorLoadFailed = vectorStatus == null && loadedVectorStatus?.isFailure == true
    val byLayer = remember(active) { active.groupBy(MemoryEntry::workspaceLayer) }
    val drawing = subject == DRAWING_DOMAIN
    val browsingLayer = MemoryPage.Layer.name in path || MemoryPage.Scope.name in path
    // Only the layer reader needs the unbounded active list. Leave the recent activity feed capped.
    val layerRows = if (browsingLayer) key(layerRefresh) {
        val result by remember(repository) {
            repository.observeActiveEntries().map { Result.success(it) }.catch { emit(Result.failure(it)) }
        }.collectAsStateWithLifecycle(initialValue = null)
        result
    } else null
    val allLayerRows = remember(layerRows, layer) {
        layerRows?.getOrNull().orEmpty().filter { it.workspaceLayer() == layer }
    }
    val notes = remember(allLayerRows, layer, subject, drawing) {
        allLayerRows.filter { it.inMemoryLayerSelection(layer, subject, drawing) }
            .sortedWith(compareByDescending<MemoryEntry> { it.layer == "core" }.thenByDescending { it.updatedAt }.thenBy { it.id })
    }
    val changes = remember(browsingLayer, entries, notes, layer, subject, drawing) {
        if (!browsingLayer) emptyList() else memoryLayerChanges(
            (entries.asSequence().filter { it.inMemoryLayerSelection(layer, subject, drawing) } + notes.asSequence())
                .distinctBy { it.id },
        )
    }
    val selected = if (page == MemoryPage.Entry || page == MemoryPage.Edit) {
        entries.firstOrNull { it.id == entryId } ?: notes.firstOrNull { it.id == entryId }
    } else null
    val canEditEntry = selected?.let { it.status == "active" && it.expiresAt?.let { end -> end <= System.currentTimeMillis() } != true } == true
    val homeState = rememberLazyListState()
    // Keep the current tab while returning from import or entry management; a new layer starts at Markdown.
    val layerPager = if (browsingLayer) key(layer) {
        rememberPagerState(initialPage = MemoryLayerTab.Markdown.ordinal) { MemoryLayerTab.entries.size }
    } else null
    val documentState = key(layer, subject, browsingLayer) { rememberLazyListState() }
    val timelineState = key(layer, subject, browsingLayer) { rememberLazyListState() }
    val activityState = rememberLazyListState()
    val activity = if (MemoryPage.Activity.name in path) rememberMemoryActivity(context, rows, activityMonth) else null
    val detailState = key(page, entryId, subject) { rememberLazyListState() }

    fun open(next: MemoryPage) {
        if (!busy && page != next) { path = ArrayList(path + next.name); message = null }
    }
    val onLayerPage = page == MemoryPage.Layer || page == MemoryPage.Scope
    fun closeNotebookEditor() {
        if (busy) return
        noteOrigin = null
        noteDraft = null
        message = null
    }
    fun back() {
        if (busy) return
        if (onLayerPage && noteDraft != null) { closeNotebookEditor(); return }
        if (page == MemoryPage.Edit) editBase = null
        if (onLayerPage) subject = null
        if (path.size > 1) path = ArrayList(path.dropLast(1)) else onAction(AgentMemoryAction.NavigateBack)
        message = null
    }
    fun openEntry(id: String) { if (!busy) { entryId = id; open(MemoryPage.Entry) } }
    fun editEntry(id: String) {
        if (!busy) { entryId = id; editBase = id; open(MemoryPage.Edit) }
    }
    fun mutate(block: suspend () -> String?, onSuccess: () -> Unit) {
        if (busy) return
        busy = true; message = null
        scope.launch {
            try {
                val error = readMemoryWorkspace(block).fold({ it }, { "操作未完成，请重试" })
                busy = false
                if (error == null) onSuccess() else message = error
            } finally { busy = false }
        }
    }
    val documentExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val snapshot = exportNotes
        exportNotes = null
        if (uri != null && snapshot != null) mutate({
            val text = MemoryNotebookDocument.render(snapshot)
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8).use { it.write(text) }; null
        }, { message = "已导出 Markdown" })
    }
    EntryBackHandler(enabled = page != MemoryPage.Home) { back() }
    if (page == MemoryPage.Graph || page == MemoryPage.KnowledgeGraph) {
        var readingId by rememberSaveable { mutableStateOf<String?>(null) }
        val graphState = rememberSaveableStateHolder()
        val openId = readingId
        if (openId == null) {
            val knowledgeGraph = page == MemoryPage.KnowledgeGraph
            graphState.SaveableStateProvider(if (knowledgeGraph) "knowledge_graph" else "graph") {
                MemoryGraphScreen(
                    names = names,
                    onBack = ::back,
                    onOpenEntry = ::openEntry,
                    onOpenKnowledgeDocument = { readingId = it },
                    initialFilter = if (knowledgeGraph) GraphFilter.DOCUMENTS else GraphFilter.ALL,
                )
            }
        } else {
            KnowledgeDocumentReader(openId, onBack = { readingId = null })
        }
        return
    }
    if (page == MemoryPage.KnowledgeBase) {
        MemoryKnowledgeBaseScreen(onBack = ::back, onOpenLinuxPlugins = openLinuxEnvironment)
        return
    }
    if (page == MemoryPage.Skills) {
        io.github.mangi.nexo.ui.screens.skills.MemorySkillEvolutionScreen(onBack = ::back)
        return
    }
    val scopeTitle = when {
        drawing -> "绘画经验"
        subject == EXPERIENCE_DOMAIN -> "经验教训"
        layer == MemoryWorkspaceLayer.Project && subject == "global" -> "未绑定项目"
        layer == MemoryWorkspaceLayer.Personal || layer == MemoryWorkspaceLayer.Episodic -> layer.title
        else -> subject?.let { memoryScopeName(it, names) } ?: layer.title
    }
    if (onLayerPage) {
        val filters = remember(layer, allLayerRows, projects, localProjects, names, subject) {
            when (layer) {
                MemoryWorkspaceLayer.Personal, MemoryWorkspaceLayer.Episodic -> emptyList()
                MemoryWorkspaceLayer.Project -> {
                    val known = projects.keys + localProjects.keys
                    val keys = (allLayerRows.map { it.scope } + known + listOfNotNull(subject)).distinct()
                    if (keys.isEmpty()) emptyList() else listOf(MemoryLayerFilter(null, "全部")) + keys
                        .map { key ->
                            val label = if (key == "global") "未绑定项目" else memoryScopeName(key, names)
                            MemoryLayerFilter(key, label)
                        }
                        .sortedBy { it.label }
                }
                MemoryWorkspaceLayer.Working -> {
                    val scopeKeys = (allLayerRows.map { it.scope } + listOfNotNull(subject))
                        .filter { it != "global" && it != DRAWING_DOMAIN && it != EXPERIENCE_DOMAIN }
                        .distinct()
                    val base = mutableListOf(
                        MemoryLayerFilter(null, "全部"),
                        MemoryLayerFilter(EXPERIENCE_DOMAIN, "经验教训"),
                    )
                    if (allLayerRows.any { it.topic.startsWith("绘画 · ") } || subject == DRAWING_DOMAIN) {
                        base += MemoryLayerFilter(DRAWING_DOMAIN, "绘画经验")
                    }
                    base + scopeKeys.map { MemoryLayerFilter(it, memoryScopeName(it, names)) }.sortedBy { it.label }
                }
            }
        }
        val draft = noteDraft
        val original = noteOrigin
        val originalMarkdown = remember(original) { original?.let(MemoryNotebookDocument::render) }
        MemoryLayerPresentation(
            title = scopeTitle,
            filters = filters,
            selectedScope = subject,
            onSelectScope = { if (!busy && noteDraft == null) { subject = it; message = null } },
            pager = checkNotNull(layerPager),
            documentState = documentState,
            timelineState = timelineState,
            notes = notes,
            changes = changes,
            timelineLoading = rows == null || layerRows == null,
            timelineReadFailed = rows?.isFailure == true || layerRows?.isFailure == true,
            names = names,
            notesStatus = { memoryNotesStatus(layerRows, layer, onRetry = { layerRefresh++ }) },
            draft = draft,
            busy = busy,
            message = message,
            canSave = draft != null && original != null && draft.isNotBlank() && draft != originalMarkdown,
            onBack = ::back,
            onEditDocument = {
                if (!busy && notes.isNotEmpty()) {
                    message = null
                    noteOrigin = notes
                    noteDraft = MemoryNotebookDocument.render(notes)
                }
            },
            onDraftChange = { noteDraft = it; message = null },
            onCancelEdit = ::closeNotebookEditor,
            onSave = {
                if (draft != null && original != null) mutate({ repository.saveNotebook(original, draft) }) {
                    closeNotebookEditor()
                    message = "已保存"
                }
            },
            onExport = {
                if (!busy && noteDraft == null && notes.isNotEmpty() && exportNotes == null) {
                    exportNotes = notes
                    try {
                        documentExport.launch("Nexo-$scopeTitle.md")
                    } catch (_: android.content.ActivityNotFoundException) {
                        exportNotes = null
                        message = "找不到可用的文件选择器"
                    }
                }
            },
            onImport = if (layer != MemoryWorkspaceLayer.Working && layer != MemoryWorkspaceLayer.Episodic) ({ open(MemoryPage.Import) }) else null,
            onEditEntry = ::editEntry,
            onManageEntry = ::openEntry,
            trailingFilterAction = if (layer == MemoryWorkspaceLayer.Project) ("新建/管理项目" to openProjects) else null,
        )
        return
    }
    val title = when (page) {
        MemoryPage.Home -> "记忆与知识库"
        MemoryPage.Layer, MemoryPage.Scope -> scopeTitle
        MemoryPage.Entry -> "记忆详情"
        MemoryPage.Edit -> "编辑记忆"
        MemoryPage.Graph -> "记忆关系图谱"
        MemoryPage.KnowledgeGraph -> "知识库图谱"
        MemoryPage.KnowledgeBase -> "本地知识库"
        MemoryPage.Conflicts -> "冲突收件箱"
        MemoryPage.Persona -> "人格设定"
        MemoryPage.Skills -> "Skill 进化与版本"
        MemoryPage.Activity -> "记忆活动"
        MemoryPage.Settings -> "自动记忆与学习设置"
        MemoryPage.Import -> "导入记忆"
    }
    MiuixScaffoldPage(title, onBack = ::back, compactTitle = true,
        modifier = if (page == MemoryPage.Edit) Modifier.imePadding() else Modifier,
        listState = when (page) {
            MemoryPage.Home -> homeState
            MemoryPage.Activity -> activityState
            else -> detailState
        }, actions = {
        when (page) {
            MemoryPage.Home -> {
                MemoryWorkspaceSettingsMenu(
                    enabled = !busy, onSettings = { open(MemoryPage.Settings) }, onActivity = { open(MemoryPage.Activity) },
                )
            }
            MemoryPage.Entry -> if (selected != null && canEditEntry) {
                NexoIconButton(enabled = !busy, onClick = { editEntry(selected.id) }) { Icon(Icons.Rounded.Edit, "编辑记忆") }
            }
            else -> Unit
        }
    }, overlay = {
        NexoWindowDialog(show = showForget, title = "忘记这条记忆？", onDismissRequest = { showForget = false }) {
            MiuixDialogActions("忘记", cancelText = "取消", destructive = true, onCancel = { showForget = false }, onConfirm = {
                val entry = selected ?: return@MiuixDialogActions
                showForget = false
                mutate({ NexoBackupOperations.exclusive { repository.forgetVersion(entry.id, entry.updatedAt) } }) { back() }
            })
        }
    }) {
        when (page) {
            MemoryPage.Home -> memoryHome(
                layers = byLayer,
                conflictCount = conflicts.size,
                skillRecommendationCount = skillRecommendationCount,
                persona = persona,
                vectorStatus = vectorStatus,
                vectorLoadFailed = vectorLoadFailed,
                vectorBackfilling = vectorBackfilling,
                onBackfillVectors = {
                    if (vectorBackfilling || busy) return@memoryHome
                    vectorBackfilling = true
                    message = null
                    scope.launch {
                        try {
                            val result = readMemoryWorkspace { workspaceFacade.backfillVectorEmbeddings() }
                            result.fold(
                                onSuccess = { (indexed, nextStatus) ->
                                    vectorStatusOverride = nextStatus
                                    vectorRefresh++
                                    message = when {
                                        !nextStatus.active -> "尚未就绪本地 Embedding 模型，无法补全向量索引"
                                        indexed > 0 -> "已补全 $indexed 条向量索引（${nextStatus.indexedCount}/${nextStatus.totalActiveCount}）"
                                        nextStatus.missingCount == 0 -> "所有活跃记忆均已建立向量索引"
                                        else -> "当前批次未能写入新的向量索引，请检查本地模型状态"
                                    }
                                },
                                onFailure = { message = "补全向量索引失败，请重试" },
                            )
                        } finally {
                            vectorBackfilling = false
                        }
                    }
                },
                onRetryVectorStatus = {
                    vectorStatusOverride = null
                    vectorRefresh++
                },
                onOpenLocalModels = openLocalModels,
                open = ::open,
                selectLayer = {
                    layer = it; subject = null; open(MemoryPage.Layer)
                },
            )
            MemoryPage.Layer, MemoryPage.Scope, MemoryPage.Graph, MemoryPage.KnowledgeGraph, MemoryPage.KnowledgeBase, MemoryPage.Skills -> Unit
            MemoryPage.Conflicts -> item {
                MemoryConflictInboxPage(
                    conflicts = conflicts,
                    scopeNames = names,
                    busy = busy,
                    onResolve = { candidateId, resolution, mergedTopic, mergedContent ->
                        mutate({
                            workspaceFacade.resolveConflict(
                                candidateId = candidateId,
                                resolution = resolution,
                                mergedContent = mergedContent,
                                mergedTopic = mergedTopic,
                            )
                        }) {
                            message = "已处理：${resolution.labelZh}"
                        }
                    },
                )
            }
            MemoryPage.Entry -> item {
                if (selected != null && selected.status != "forgotten") {
                    val isPinned = workspaceFacade.isPinned(selected)
                    MemoryNoteDetail(
                        entry = selected,
                        names = names,
                        repository = repository,
                        isPinned = isPinned,
                        onTogglePin = {
                            mutate({ workspaceFacade.setPinned(selected.id, !isPinned) }) {
                                message = if (isPinned) "已取消核心置顶" else "已置顶为核心记忆 (L0)"
                            }
                        },
                        onForget = { showForget = true },
                        editable = canEditEntry,
                    )
                } else MemoryNotebookEmpty(layer, if (rows == null) "正在读取" else "这条记忆已不可用")
            }
            MemoryPage.Edit -> item {
                val entry = selected
                if (entry != null && entry.id == editBase) {
                    MemoryNoteEdit(entry, busy) { topic, content ->
                        val document = MemoryNotebookDocument.render(listOf(entry.copy(topic = topic, content = content)))
                        mutate({ repository.saveNotebook(listOf(entry), document) }) {
                            // Return to the originating tab or activity, not to an archived detail.
                            val fromDetail = path.getOrNull(path.lastIndex - 1) == MemoryPage.Entry.name
                            editBase = null
                            path = ArrayList(path.dropLast(if (fromDetail) 2 else 1))
                            message = "已保存"
                        }
                    }
                } else {
                    MemoryNotebookEmpty(layer, if ((if (browsingLayer) layerRows else rows) == null) "正在读取" else "这条记忆已不可用")
                }
            }
            MemoryPage.Persona -> item {
                MemoryPersonaPage(
                    persona = persona,
                    profile = personaProfile,
                    markdownSnapshot = personaMarkdown,
                    modelRoles = modelRoles,
                    optimizationModels = optimizationModels,
                    retry = { personaRefresh++ },
                    save = { value ->
                        readMemoryWorkspace { NexoMemoryWorkspace.savePersona(context, value) }
                            .also { if (it.getOrDefault(false)) personaRefresh++ }
                    },
                    saveProfile = { nextProfile ->
                        readMemoryWorkspace { NexoMemoryWorkspace.savePersonaProfile(context, nextProfile) }
                            .also { if (it.getOrDefault(false)) personaRefresh++ }
                    },
                    saveMarkdown = { rawMarkdown ->
                        workspaceFacade.savePersonaMarkdown(rawMarkdown)
                            .also { if (it.isSuccess) personaRefresh++ }
                    },
                    saveModelRoles = { settings ->
                        readMemoryWorkspace {
                            RuntimeConfigRepository.setModelRoleSettings(settings)
                            true
                        }
                    },
                )
            }
            MemoryPage.Settings -> item {
                MemoryAutomationSettingsPanel(
                    memoryEnabled = state.enabled,
                    onMemoryEnabledChange = { onAction(AgentMemoryAction.ToggleEnabled(it)) },
                    onOpenSystemEnhance = openSystemEnhance,
                    onOpenModelSettings = openModelSettings,
                )
            }
            MemoryPage.Activity -> if (activity != null) {
                memoryActivityContent(activity, names, LocalDate.parse(activityDate),
                    onDay = { activityDate = it.toString() },
                    onMonth = {
                        activityDate = memoryActivityDateInMonth(LocalDate.parse(activityDate), it).toString()
                        activityMonth = it.toString()
                    },
                    onOpen = ::openEntry,
                )
            }
            MemoryPage.Import -> item { MemoryImportPanel(context, onDone = { back() }) }
        }
        if (rows?.isFailure == true && page == MemoryPage.Home) item("load_error") {
            MemoryWorkspaceCaption("读取记忆失败")
        }
        message?.let { item("operation_message") { MemoryWorkspaceCaption(it) } }
    }
}

private fun MemoryEntry.inMemoryLayerSelection(layer: MemoryWorkspaceLayer, subject: String?, drawing: Boolean): Boolean =
    workspaceLayer() == layer && when {
        drawing -> topic.startsWith("绘画 · ")
        subject == EXPERIENCE_DOMAIN -> this.layer == "experience" || domain.equals("experience", ignoreCase = true)
        subject != null && layer != MemoryWorkspaceLayer.Personal && layer != MemoryWorkspaceLayer.Episodic -> scope == subject
        else -> true
    }

private fun LazyListScope.memoryHome(
    layers: Map<MemoryWorkspaceLayer?, List<MemoryEntry>>,
    conflictCount: Int,
    skillRecommendationCount: Int,
    persona: Result<String>?,
    vectorStatus: MemoryVectorIndexStatus?,
    vectorLoadFailed: Boolean,
    vectorBackfilling: Boolean,
    onBackfillVectors: () -> Unit,
    onRetryVectorStatus: () -> Unit,
    onOpenLocalModels: () -> Unit,
    open: (MemoryPage) -> Unit,
    selectLayer: (MemoryWorkspaceLayer) -> Unit,
) {
    item("memory") {
        NexoSettingsSmallTitle("记忆")
        MemoryWorkspaceChromeCard {
            MemoryWorkspaceLayer.entries.forEachIndexed { index, layer ->
                if (index > 0) NotebookDivider()
                DetailListRow(
                    title = layer.title,
                    subtitle = layer.summary,
                    icon = layer.icon,
                    value = "${layers[layer]?.size ?: 0} 条",
                    tone = layer.noteTone(),
                ) { selectLayer(layer) }
            }
            NotebookDivider()
            DetailListRow(
                title = "冲突收件箱",
                subtitle = "核对自动提取与已有记忆的差异",
                icon = Icons.Rounded.CompareArrows,
                value = if (conflictCount > 0) "$conflictCount 条待处理" else "无冲突",
                tone = if (conflictCount > 0) NexoIconTone.RISK else NexoIconTone.MEMORY,
            ) { open(MemoryPage.Conflicts) }
            NotebookDivider()
            DetailListRow(
                title = "记忆关系图谱",
                subtitle = "探索记忆实体、项目与长期信息之间的关联",
                icon = Icons.Rounded.Hub,
                tone = NexoIconTone.MEMORY,
            ) { open(MemoryPage.Graph) }
            NotebookDivider()
            DetailListRow(
                title = "人格设定",
                subtitle = "称呼、语气与长期守则",
                icon = Icons.Rounded.Face,
                tone = NexoIconTone.AUTOMATION,
                value = persona?.getOrNull()?.let { if (it.isBlank()) "默认" else "已自定义" },
            ) { open(MemoryPage.Persona) }
            NotebookDivider()
            DetailListRow(
                title = "Skill 进化与版本",
                subtitle = "经验提炼与技能版本演进",
                icon = Icons.Rounded.AutoFixHigh,
                tone = NexoIconTone.MEMORY,
                value = if (skillRecommendationCount > 0) "$skillRecommendationCount 条建议" else null,
            ) { open(MemoryPage.Skills) }
        }
        Spacer(Modifier.size(6.dp))
        MemoryVectorIndexCard(
            status = vectorStatus,
            loadFailed = vectorLoadFailed,
            backfilling = vectorBackfilling,
            onBackfill = onBackfillVectors,
            onRetry = onRetryVectorStatus,
            onOpenLocalModels = onOpenLocalModels,
        )
    }
    item("knowledge") {
        NexoSettingsSmallTitle("知识库")
        MemoryWorkspaceChromeCard {
            DetailListRow(
                title = "本地知识库",
                subtitle = "管理文档与结构化记录，支持关键词和语义混合检索",
                icon = Icons.Rounded.LibraryBooks,
                tone = NexoIconTone.MEMORY,
            ) { open(MemoryPage.KnowledgeBase) }
            NotebookDivider()
            DetailListRow(
                title = "知识库图谱",
                subtitle = "浏览知识文档与主题之间的关联",
                icon = Icons.Rounded.Hub,
                tone = NexoIconTone.MEMORY,
            ) { open(MemoryPage.KnowledgeGraph) }
        }
    }
}

@Composable
private fun MemoryVectorIndexCard(
    status: MemoryVectorIndexStatus?,
    loadFailed: Boolean,
    backfilling: Boolean,
    onBackfill: () -> Unit,
    onRetry: () -> Unit,
    onOpenLocalModels: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val pillLabel = when {
        loadFailed -> "读取失败"
        status == null -> "检测中…"
        status.active -> "本地向量召回"
        else -> "词法检索回退"
    }
    val pillTone = when {
        loadFailed -> NexoStatusTone.Warning
        status?.active == true -> NexoStatusTone.Positive
        else -> NexoStatusTone.Neutral
    }
    MemoryWorkspaceChromeCard {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 13.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(
                    icon = Icons.Rounded.Psychology,
                    tone = NexoIconTone.MEMORY,
                    size = 34.dp,
                    glyphSize = 18.dp,
                    enabled = status?.active == true,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "本地向量语义索引",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val modelText = when {
                        loadFailed -> "读取失败"
                        status == null -> "检测中…"
                        status.active -> status.modelDisplayName ?: status.modelId ?: "本地 Embedding"
                        else -> "未配置本地 Embedding"
                    }
                    Text(
                        text = modelText,
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                NexoStatusPill(pillLabel, tone = pillTone)
            }
            NexoHairlineDivider()
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (status != null) {
                    val coverageText = buildString {
                        append("已索引 ${status.indexedCount} / ${status.totalActiveCount} 条活跃记忆")
                        if (status.active && status.missingCount > 0) {
                            append(" · 待补全 ${status.missingCount} 条")
                        }
                    }
                    Text(
                        text = coverageText,
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (loadFailed) {
                        NexoCompactAction(text = "重试", onClick = onRetry)
                    } else {
                        NexoCompactAction(
                            text = if (backfilling) "正在补全…" else "补全向量索引",
                            enabled = status?.active == true && !backfilling,
                            onClick = onBackfill,
                        )
                    }
                    NexoCompactAction(
                        text = "本地模型",
                        onClick = onOpenLocalModels,
                    )
                }
            }
        }
    }
}

private fun LazyListScope.memoryNotesStatus(result: Result<List<MemoryEntry>>?, layer: MemoryWorkspaceLayer, onRetry: (() -> Unit)?) {
    item("notes_status") {
        when {
            result == null -> MemoryWorkspaceCaption("正在读取记忆…")
            result.isFailure -> if (onRetry == null) MemoryWorkspaceCaption("读取记忆失败") else {
                MemoryWorkspaceChromeCard {
                    DetailListRow("读取失败，点击重试", icon = Icons.Rounded.Refresh, tone = layer.noteTone(), onClick = onRetry)
                }
            }
            else -> MemoryNotebookEmpty(layer, "暂无${layer.title}")
        }
    }
}

@Composable
private fun MemoryNoteDetail(
    entry: MemoryEntry,
    names: Map<String, String>,
    repository: MemoryReviewRepository,
    isPinned: Boolean,
    onTogglePin: () -> Unit,
    onForget: () -> Unit,
    editable: Boolean,
) {
    val revisions by produceState(emptyList<MemoryEntry>(), entry.id) {
        value = readMemoryWorkspace { repository.versions(entry.id) }.getOrDefault(emptyList())
    }
    var history by rememberSaveable(entry.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MemoryWorkspaceChromeCard {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(entry.topic, style = MiuixTheme.textStyles.title1, fontWeight = FontWeight.SemiBold)
                        Text(entry.content, style = MiuixTheme.textStyles.body1.copy(lineHeight = 27.sp))
                    }
                }
                HorizontalDivider(color = MiuixTheme.colorScheme.dividerLine.copy(alpha = .55f))
                val metaParts = buildList {
                    add(memoryScopeName(entry.scope, names))
                    add("${entry.resolvedTier().label}·${entry.resolvedDomain().label}")
                    if (entry.accessCount > 0) add("已召回 ${entry.accessCount} 次")
                    add(memoryDate(entry.updatedAt))
                    if (!editable) add(memoryStatus(entry))
                }
                Text(metaParts.joinToString(" · "), style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
        if (revisions.isNotEmpty()) MemoryWorkspaceChromeCard {
            DetailListRow(if (history) "收起历史版本" else "历史版本", value = "${revisions.size} 条", icon = Icons.Rounded.History) { history = !history }
            if (history) revisions.forEach { row ->
                NotebookDivider()
                DetailListRow(row.topic, preview = row.content, subtitle = memoryDate(row.updatedAt), icon = Icons.Rounded.Restore)
            }
        }
        if (editable) MemoryWorkspaceChromeCard {
            DetailListRow(
                title = if (isPinned) "取消核心置顶" else "置顶为核心记忆 (L0)",
                icon = Icons.Rounded.PushPin,
                tone = NexoIconTone.MODEL,
                onClick = onTogglePin,
            )
            NotebookDivider()
            DetailListRow("忘记这条记忆", icon = Icons.Rounded.DeleteOutline, tone = NexoIconTone.RISK, onClick = onForget)
        }
    }
}

@Composable
private fun MemoryNoteEdit(entry: MemoryEntry, busy: Boolean, onSave: (String, String) -> Unit) {
    var topic by remember(entry.id) { mutableStateOf(entry.topic) }
    var body by remember(entry.id) { mutableStateOf(entry.content) }
    MemoryWorkspaceChromeCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NexoTextField(topic, { topic = it.take(100) }, label = "标题", modifier = Modifier.fillMaxWidth())
            NexoTextField(body, { body = it.take(1200) }, label = "正文", modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp))
            NexoTextButton("保存", onClick = { onSave(topic, body) }, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(), enabled = !busy && topic.isNotBlank() && body.isNotBlank() && (topic != entry.topic || body != entry.content))
        }
    }
}

@Composable
private fun MemoryNotebookEmpty(layer: MemoryWorkspaceLayer, text: String) {
    MemoryWorkspaceChromeCard {
        Column(Modifier.fillMaxWidth().padding(vertical = 34.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NexoIconTile(layer.icon, tone = layer.noteTone(), size = 52.dp, glyphSize = 26.dp)
            Text(text, style = MiuixTheme.textStyles.body1)
        }
    }
}

private fun MemoryWorkspaceLayer.noteTone() = when (this) {
    MemoryWorkspaceLayer.Personal -> NexoIconTone.MODEL
    MemoryWorkspaceLayer.Project -> NexoIconTone.MEMORY
    MemoryWorkspaceLayer.Episodic -> NexoIconTone.AUTOMATION
    MemoryWorkspaceLayer.Working -> NexoIconTone.TOOL
}

@Composable
private fun NotebookDivider() = NexoHairlineDivider(Modifier.padding(start = 56.dp, end = 14.dp))

internal fun memoryDate(value: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(value))
internal fun memoryLayerName(layer: String): String = when (layer) {
    "core" -> "核心"; "long_term" -> "长期"; "project" -> "项目"; "task" -> "任务"; "working" -> "临时"; "experience" -> "经验"; "episodic" -> "情景"; else -> "其他"
}
internal fun memoryStatus(entry: MemoryEntry): String = when {
    entry.status == "superseded" -> "历史版本"
    entry.status == "active" && entry.expiresAt?.let { it <= System.currentTimeMillis() } == true -> "已过期"
    entry.status == "active" -> "已生效"
    else -> "已归档"
}
internal fun memoryScopeName(key: String, names: Map<String, String> = emptyMap()): String {
    if (key == "global") return "个人记忆"
    names[key]?.takeIf(String::isNotBlank)?.let { return it }
    val type = when (key.substringBefore(':')) { "project" -> "项目"; "conversation" -> "会话"; "meeting" -> "会议"; "task" -> "任务"; "character" -> "角色"; else -> "局部" }
    return "$type · ${key.substringAfter(':').takeLast(8)}"
}
