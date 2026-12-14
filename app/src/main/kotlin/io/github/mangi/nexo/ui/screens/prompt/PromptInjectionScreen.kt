package io.github.mangi.nexo.ui.screens.prompt

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.prompt.ModelPatternMatcher
import io.github.mangi.nexo.agent.prompt.PromptImportPreview
import io.github.mangi.nexo.agent.prompt.PromptImportResult
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.PromptIssueLevel
import io.github.mangi.nexo.agent.prompt.PromptScopeType
import io.github.mangi.nexo.agent.prompt.PromptSelfCheckProbe
import io.github.mangi.nexo.agent.prompt.PromptSelfCheckStatus
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelSearchBar
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.mangi.nexo.ui.screens.skills.BoundaryToolsScreen
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.launch
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

private const val TAB_TEMPLATES = 0
private const val TAB_BINDINGS = 1
private const val TAB_TRANSFER = 2
private const val TAB_GOVERNANCE = 3

private const val FILTER_ALL = "all"
private const val FILTER_AUTO = "auto"

private sealed interface PromptPage {
    data object Library : PromptPage
    data class Editor(val template: PromptTemplate, val fromAudit: Boolean = false) : PromptPage
    data class Targets(val type: PromptScopeType) : PromptPage
    data class Picker(val target: PromptTarget) : PromptPage
    data object Boundary : PromptPage
    data object Audit : PromptPage
    data object Preview : PromptPage
    data object BehaviorLab : PromptPage
}

private data class PromptLibraryViewport(
    val tab: Int,
    val index: Int,
    val offset: Int,
    val firstKey: Any?,
)

private val PromptPageSaver = Saver<MutableState<PromptPage>, String>(
    save = { state -> promptPageToWire(state.value) },
    restore = { raw -> mutableStateOf(promptPageFromWire(raw)) },
)

private fun promptPageToWire(page: PromptPage): String = when (page) {
    PromptPage.Library -> JSONObject().put("page", "library").toString()
    is PromptPage.Editor -> {
        val persisted = PromptInjectionStore.template(page.template.id)
        JSONObject().put("page", "editor").put("fromAudit", page.fromAudit).apply {
            if (persisted != null) put("template_id", page.template.id)
            else put("template", page.template.toJson())
        }.toString()
    }
    is PromptPage.Targets -> JSONObject()
        .put("page", "targets")
        .put("type", page.type.wireValue)
        .toString()
    is PromptPage.Picker -> JSONObject()
        .put("page", "picker")
        .put("target", page.target.toJson())
        .toString()
    PromptPage.Boundary -> JSONObject().put("page", "boundary").toString()
    PromptPage.Audit -> JSONObject().put("page", "audit").toString()
    PromptPage.Preview -> JSONObject().put("page", "preview").toString()
    PromptPage.BehaviorLab -> JSONObject().put("page", "behavior_lab").toString()
}

private fun promptPageFromWire(raw: String): PromptPage = runCatching {
    val json = JSONObject(raw)
    when (json.optString("page")) {
        "editor" -> {
            val template = json.optString("template_id").takeIf(String::isNotBlank)
                ?.let(PromptInjectionStore::template)
                ?: json.optJSONObject("template")?.let(PromptTemplate::fromJson)
            template?.let {
                PromptPage.Editor(it, fromAudit = json.optBoolean("fromAudit"))
            } ?: PromptPage.Library
        }
        "targets" -> PromptScopeType.fromWire(json.optString("type"))
            ?.let(PromptPage::Targets)
            ?: PromptPage.Library
        "picker" -> json.optJSONObject("target")
            ?.let(PromptTarget::fromJson)
            ?.let(PromptPage::Picker)
            ?: PromptPage.Library
        "boundary" -> PromptPage.Boundary
        "audit" -> PromptPage.Audit
        "preview" -> PromptPage.Preview
        "behavior_lab" -> PromptPage.BehaviorLab
        else -> PromptPage.Library
    }
}.getOrDefault(PromptPage.Library)

@Composable
internal fun PromptInjectionScreen(
    onOpenCharacters: (() -> Unit)? = null,
    storeOverride: PromptInjectionUiStore? = null,
    onLibraryState: ((LazyListState) -> Unit)? = null,
    topHeader: (@Composable () -> Unit)? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val ownedStore = remember(context.applicationContext) {
        PromptInjectionUiStore(context.applicationContext)
    }
    val store = storeOverride ?: ownedStore
    var tab by rememberSaveable { mutableIntStateOf(TAB_TEMPLATES) }
    var page by rememberSaveable(saver = PromptPageSaver) { mutableStateOf<PromptPage>(PromptPage.Library) }
    val templateListState = rememberLazyListState()
    val bindingsListState = rememberLazyListState()
    val transferListState = rememberLazyListState()
    val governanceListState = rememberLazyListState()
    val libraryStates = listOf(templateListState, bindingsListState, transferListState, governanceListState)
    val libraryStateHolder = rememberSaveableStateHolder()
    var returnViewport by remember { mutableStateOf<PromptLibraryViewport?>(null) }
    val openFromLibrary: (PromptPage) -> Unit = { destination ->
        val currentState = libraryStates[tab]
        returnViewport = PromptLibraryViewport(
            tab,
            currentState.firstVisibleItemIndex,
            currentState.firstVisibleItemScrollOffset,
            currentState.layoutInfo.visibleItemsInfo.firstOrNull()?.key,
        )
        page = destination
    }
    LaunchedEffect(page, returnViewport) {
        val viewport = returnViewport
        if (page == PromptPage.Library && viewport != null) {
            withFrameNanos { }
            val restoredState = libraryStates[viewport.tab]
            val anchor = restoredState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == viewport.firstKey }
            restoredState.scrollToItem(anchor?.index ?: viewport.index, viewport.offset)
            returnViewport = null
        }
    }
    SideEffect { onLibraryState?.invoke(libraryStates[tab]) }
    LaunchedEffect(store) { store.refresh() }
    val finishPicker: (PromptTarget) -> Unit = { target ->
        if (target.type == PromptScopeType.GLOBAL) {
            tab = TAB_BINDINGS
            page = PromptPage.Library
        } else {
            page = PromptPage.Targets(target.type)
        }
    }

    EntryBackHandler(enabled = page != PromptPage.Library) {
        page = when (val current = page) {
            is PromptPage.Editor -> if (current.fromAudit) PromptPage.Audit else PromptPage.Library
            is PromptPage.Picker -> if (current.target.type == PromptScopeType.GLOBAL) {
                tab = TAB_BINDINGS
                PromptPage.Library
            } else {
                PromptPage.Targets(current.target.type)
            }
            else -> PromptPage.Library
        }
    }

    when (val current = page) {
        PromptPage.Library -> libraryStateHolder.SaveableStateProvider("prompt-library") {
            PromptLibraryScaffold(
                store = store,
                tab = tab,
                listState = when (tab) {
                    TAB_BINDINGS -> bindingsListState
                    TAB_TRANSFER -> transferListState
                    TAB_GOVERNANCE -> governanceListState
                    else -> templateListState
                },
                onTabChange = { tab = it },
                onBack = onBack,
                onEdit = { openFromLibrary(PromptPage.Editor(it)) },
                onOpenTargets = { openFromLibrary(PromptPage.Targets(it)) },
                onOpenGlobal = { openFromLibrary(PromptPage.Picker(PromptTarget.GLOBAL)) },
                onOpenBoundary = { openFromLibrary(PromptPage.Boundary) },
                onOpenAudit = { openFromLibrary(PromptPage.Audit) },
                onOpenPreview = { openFromLibrary(PromptPage.Preview) },
                onOpenBehaviorLab = { openFromLibrary(PromptPage.BehaviorLab) },
                onOpenCharacters = onOpenCharacters,
                topHeader = topHeader,
            )
        }
        PromptPage.BehaviorLab -> PromptBehaviorLabScreen(
            store = store,
            onBack = { page = PromptPage.Library },
        )
        PromptPage.Boundary -> BoundaryToolsScreen(onBack = { page = PromptPage.Library })
        PromptPage.Audit -> PromptAssemblyAuditScreen(
            store = store,
            onEdit = { page = PromptPage.Editor(it, fromAudit = true) },
            onBack = { page = PromptPage.Library },
        )
        PromptPage.Preview -> PromptAssemblyPreviewScreen(store, onBack = { page = PromptPage.Library })
        is PromptPage.Editor -> {
            val backTarget = if (current.fromAudit) PromptPage.Audit else PromptPage.Library
            PromptTemplateEditorScreen(
                template = current.template,
                store = store,
                onBack = { page = backTarget },
                onSaved = {
                    if (!current.fromAudit) tab = TAB_TEMPLATES
                    page = backTarget
                },
            )
        }
        is PromptPage.Targets -> {
            PromptScopeTargetsScreen(
                type = current.type,
                store = store,
                onBack = { page = PromptPage.Library },
                onPick = { target -> page = PromptPage.Picker(target) },
            )
        }
        is PromptPage.Picker -> {
            PromptScopePickerScreen(
                target = current.target,
                store = store,
                onBack = { finishPicker(current.target) },
                onBound = { finishPicker(current.target) },
            )
        }
    }
}

@Suppress("UNUSED_PARAMETER")
@Composable
private fun PromptLibraryScaffold(
    store: PromptInjectionUiStore,
    tab: Int,
    listState: LazyListState,
    onTabChange: (Int) -> Unit,
    onBack: () -> Unit,
    onEdit: (PromptTemplate) -> Unit,
    onOpenTargets: (PromptScopeType) -> Unit,
    onOpenGlobal: () -> Unit,
    onOpenBoundary: () -> Unit,
    onOpenAudit: () -> Unit,
    onOpenPreview: () -> Unit,
    onOpenBehaviorLab: () -> Unit,
    onOpenCharacters: (() -> Unit)?,
    topHeader: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var selectedFilter by rememberSaveable { mutableStateOf(FILTER_ALL) }
    val transferState = remember { PromptTransferPanelState() }
    var deleteTarget by remember { mutableStateOf<PromptTemplate?>(null) }
    var exportTarget by remember { mutableStateOf<PromptTemplate?>(null) }
    var showCreateSheet by remember { mutableStateOf(false) }
    var pendingQuickImport by remember { mutableStateOf<PromptImportPreview?>(null) }

    val duplicateSuccess = stringResource(R.string.prompt_injection_duplicate_success)
    val deleteSuccess = stringResource(R.string.prompt_injection_delete_success)
    val saveFailed = stringResource(R.string.prompt_injection_save_failed)
    val deleteFailed = stringResource(R.string.prompt_injection_delete_failed)
    val importFailed = stringResource(R.string.prompt_injection_import_failed)

    val quickImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                when (val result = inspectPromptImportUri(context, uri)) {
                    is PromptImportResult.Success -> pendingQuickImport = result.preview
                    is PromptImportResult.Failure -> store.report(result.message.ifBlank { importFailed })
                }
            }
        }
    }

    val usableModelGroups = remember(store.providers) {
        UnifiedModelPickerCatalog.filterUsableGroups(store.providers)
    }

    MiuixScaffoldPage(
        title = "指令注入",
        onBack = onBack,
        listState = listState,
        aboveContent = {
            Column(Modifier.fillMaxWidth()) {
                topHeader?.invoke()
                NexoSettingsTabs(
                    tabs = listOf(
                        stringResource(R.string.prompt_injection_tab_templates),
                        stringResource(R.string.prompt_injection_tab_bindings),
                        "导入与导出",
                        stringResource(R.string.settings_tab_governance),
                    ),
                    selectedTab = tab,
                    onTabSelected = onTabChange,
                )
            }
        },
        actions = {
            if (tab == TAB_TEMPLATES) {
                NexoGlassIconButton(
                    onClick = { showCreateSheet = true },
                    size = 38.dp,
                    modifier = Modifier.padding(end = 6.dp),
                ) {
                    NexoSculptedIcon(
                        icon = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.prompt_injection_new),
                        tint = MiuixTheme.colorScheme.onSurface,
                        size = 20.dp,
                    )
                }
            }
        },
    ) {
        if (tab == TAB_GOVERNANCE) item(key = "behavior_modules") {
            val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp)) {
                DetailListRow(
                    title = "真实工具边界",
                    subtitle = "编辑全局结构化权限；与本轮、Agent 及审批策略取交集",
                    icon = Icons.Rounded.Shield,
                    tone = NexoIconTone.RISK,
                    onClick = onOpenBoundary,
                )
                NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = "本轮生效记录",
                    subtitle = "查看实际请求的来源、阶段、位置、继承、预算省略与公开工具",
                    icon = Icons.Rounded.History,
                    tone = NexoIconTone.SYSTEM,
                    onClick = onOpenAudit,
                )
                NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = "组装预览",
                    subtitle = "选择模型、范围对象与阶段，查看完整片段与真实协议 Wire JSON",
                    icon = Icons.Rounded.Visibility,
                    tone = NexoIconTone.TOOL,
                    onClick = onOpenPreview,
                )
                NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = "模型行为与鲁棒性实验室",
                    subtitle = "隔离沙箱多模型 A/B 评测（间接工具注入、指令层级与记忆隔离）",
                    icon = Icons.Rounded.Science,
                    tone = NexoIconTone.MODEL,
                    onClick = onOpenBehaviorLab,
                )
            }
        }
        if (store.status != null) {
            item(key = "prompt_status") {
                PromptInlineStatus(
                    text = store.status.orEmpty(),
                    modifier = Modifier.padding(
                        horizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal,
                        vertical = 4.dp,
                    ),
                )
            }
        }
        if (tab == TAB_TEMPLATES) item(key = "prompt_library_hero") {
            PromptLibraryHero(store = store)
        }
        when (tab) {
            TAB_TEMPLATES -> templateLibraryItems(
                store = store,
                query = query,
                selectedFilter = selectedFilter,
                usableModelGroups = usableModelGroups,
                onQueryChange = { query = it },
                onFilterChange = { selectedFilter = it },
                onCreate = { showCreateSheet = true },
                onEdit = onEdit,
                onExport = { exportTarget = it },
                onDuplicate = { template ->
                    scope.launch {
                        val duplicate = duplicateTemplate(template, store.config.templates)
                        store.report(if (store.saveTemplate(duplicate)) duplicateSuccess else saveFailed)
                    }
                },
                onToggle = { template, enabled ->
                    scope.launch {
                        store.report(
                            if (store.saveTemplate(template.copy(enabled = enabled))) null else saveFailed,
                        )
                    }
                },
                onDelete = { deleteTarget = it },
            )
            TAB_BINDINGS -> bindingOverviewItems(
                store = store,
                onOpenTargets = onOpenTargets,
                onOpenGlobal = onOpenGlobal,
            )
            TAB_TRANSFER -> item(key = "prompt_transfer") {
                PromptTransferPanel(
                    store = store,
                    state = transferState,
                    scope = scope,
                )
            }
            TAB_GOVERNANCE -> governanceItems(store)
        }
    }

    PromptCreateTemplateSheet(
        show = showCreateSheet,
        onDismiss = { showCreateSheet = false },
        onCreateTemplate = { draft -> onEdit(draft) },
        onRequestImportFile = {
            quickImportLauncher.launch(
                arrayOf(
                    "application/json",
                    "application/zip",
                    "application/x-zip-compressed",
                    "application/octet-stream",
                    "text/markdown",
                    "text/plain",
                    "text/*",
                ),
            )
        },
    )

    PromptSingleExportSheet(
        template = exportTarget,
        onDismiss = { exportTarget = null },
        onResult = { msg, _ -> store.report(msg) },
    )

    PromptImportConfirmDialog(
        preview = pendingQuickImport,
        store = store,
        onDismiss = { pendingQuickImport = null },
        onResult = { msg, _ -> store.report(msg) },
    )

    deleteTarget?.let { template ->
        val bindingCount = store.bindingsFor(template.id).size
        WindowDialog(
            show = true,
            title = stringResource(R.string.prompt_injection_delete_title),
            summary = stringResource(
                R.string.prompt_injection_delete_body,
                template.name.ifBlank { stringResource(R.string.prompt_injection_untitled_template) },
                bindingCount,
            ),
            onDismissRequest = { deleteTarget = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.prompt_injection_delete),
                destructive = true,
                onCancel = { deleteTarget = null },
                onConfirm = {
                    deleteTarget = null
                    scope.launch {
                        store.report(if (store.deleteTemplate(template.id)) deleteSuccess else deleteFailed)
                    }
                },
            )
        }
    }
}

private fun LazyListScope.templateLibraryItems(
    store: PromptInjectionUiStore,
    query: String,
    selectedFilter: String,
    usableModelGroups: List<io.github.mangi.nexo.ui.components.UnifiedModelPickerGroup>,
    onQueryChange: (String) -> Unit,
    onFilterChange: (String) -> Unit,
    onCreate: () -> Unit,
    onEdit: (PromptTemplate) -> Unit,
    onExport: (PromptTemplate) -> Unit,
    onDuplicate: (PromptTemplate) -> Unit,
    onToggle: (PromptTemplate, Boolean) -> Unit,
    onDelete: (PromptTemplate) -> Unit,
) {
    val allTemplates = store.config.templates
    val templates = allTemplates
        .filter { template ->
            val filterMatch = when (selectedFilter) {
                FILTER_ALL -> true
                FILTER_AUTO -> template.module.autoMatchModel
                else -> template.module.family.equals(selectedFilter, ignoreCase = true)
            }
            val queryMatch = query.isBlank() ||
                template.name.contains(query, ignoreCase = true) ||
                template.description.contains(query, ignoreCase = true) ||
                template.module.family.contains(query, ignoreCase = true) ||
                template.module.targetModelPatterns.any { it.contains(query, ignoreCase = true) }
            filterMatch && queryMatch
        }
        .sortedWith(compareByDescending<PromptTemplate> { it.updatedAt })

    if (allTemplates.isNotEmpty() || query.isNotBlank()) {
        item(key = "prompt_search") {
            val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
            UnifiedModelSearchBar(
                query = query,
                onQueryChange = { onQueryChange(it.take(120)) },
                placeholder = stringResource(R.string.prompt_injection_search_templates),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = pageHorizontal)
                    .padding(top = 4.dp, bottom = 4.dp),
            )
        }
        item(key = "prompt_family_filters") {
            PromptFamilyFilterStrip(
                templates = allTemplates,
                selectedFilter = selectedFilter,
                onSelect = onFilterChange,
            )
        }
    }

    if (templates.isNotEmpty()) {
        templates.forEach { template ->
            item(key = "prompt_template_${template.id}") {
                val matchedModelCount = remember(template.module, usableModelGroups) {
                    if (!template.module.autoMatchModel || template.module.targetModelPatterns.isEmpty()) {
                        0
                    } else {
                        usableModelGroups.sumOf { group ->
                            group.models.count { item ->
                                ModelPatternMatcher.matches(
                                    patterns = template.module.targetModelPatterns,
                                    providerId = item.providerId,
                                    providerSourceType = item.providerSourceType,
                                    modelId = item.modelId,
                                    displayName = item.displayName,
                                )
                            }
                        }
                    }
                }
                PromptTemplateCard(
                    template = template,
                    boundCount = store.bindingsFor(template.id).size,
                    matchedModelCount = matchedModelCount,
                    onToggle = { enabled -> onToggle(template, enabled) },
                    onEdit = { onEdit(template) },
                    onExport = { onExport(template) },
                    onDuplicate = { onDuplicate(template) },
                    onDelete = { onDelete(template) },
                )
            }
        }
    } else if (store.loading) {
        item(key = "prompt_loading") {
            PromptInlineStatus(
                text = stringResource(R.string.prompt_injection_loading),
                modifier = Modifier.padding(
                    horizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal,
                    vertical = 8.dp,
                ),
            )
        }
    } else {
        item(key = "prompt_empty") {
            PromptEmptyState(
                title = if (query.isBlank() && selectedFilter == FILTER_ALL) {
                    stringResource(R.string.prompt_injection_empty_title)
                } else {
                    stringResource(R.string.prompt_injection_search_empty)
                },
                summary = if (selectedFilter == FILTER_ALL) {
                    stringResource(R.string.prompt_injection_empty_summary)
                } else {
                    "当前筛选分组暂无行为方案，可切换分组或点右上角 + 新建/导入模组。"
                },
                icon = Icons.Rounded.Tune,
                action = if (query.isBlank()) {
                    {
                        TextButton(
                            text = stringResource(R.string.prompt_injection_new),
                            onClick = onCreate,
                        )
                    }
                } else {
                    null
                },
            )
        }
    }
}

@Composable
private fun PromptFamilyFilterStrip(
    templates: List<PromptTemplate>,
    selectedFilter: String,
    onSelect: (String) -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val scheme = MiuixTheme.colorScheme
    val chipShape = remember { smoothShape(10.dp) }
    val autoCount = remember(templates) { templates.count { it.module.autoMatchModel } }
    val pinnedFamilies = remember { setOf("claude", "gemini", "deepseek", "openai", "universal") }
    val filterItems = remember(templates) {
        buildList {
            add(FILTER_ALL to "全部 (${templates.size})")
            if (autoCount > 0) add(FILTER_AUTO to "自动匹配 ($autoCount)")
            ModelPatternMatcher.FAMILIES.forEach { family ->
                val count = templates.count { it.module.family.equals(family.id, ignoreCase = true) }
                if (count > 0 || family.id in pinnedFamilies) {
                    val label = if (count > 0) "${family.label} ($count)" else family.label
                    add(family.id to label)
                }
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = pageHorizontal, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        filterItems.forEach { (id, label) ->
            val active = selectedFilter == id
            Box(
                modifier = Modifier
                    .clip(chipShape)
                    .background(if (active) scheme.primary.copy(alpha = 0.14f) else scheme.surfaceContainerHigh)
                    .clickable { onSelect(id) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = label,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (active) scheme.primary else scheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun PromptLibraryHero(store: PromptInjectionUiStore) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val report = store.analyzeLibrary()
    val enabled = store.config.templates.count { it.enabled }
    val autoModuleCount = store.config.templates.count { it.enabled && it.module.autoMatchModel }
    val issues = report.errors.size + report.warnings.size
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = pageHorizontal, vertical = 5.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 15.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                NexoIconTile(
                    icon = Icons.Rounded.Tune,
                    tone = NexoIconTone.AUTOMATION,
                    size = 40.dp,
                    glyphSize = 20.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "指令与模型模组",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "统一管理行为方案、按模型自动匹配模组与正则管线",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                NexoStatusPill(
                    text = when {
                        report.errors.isNotEmpty() -> "需处理"
                        issues > 0 -> "有提示"
                        else -> "已就绪"
                    },
                    tone = when {
                        report.errors.isNotEmpty() -> NexoStatusTone.Danger
                        issues > 0 -> NexoStatusTone.Warning
                        else -> NexoStatusTone.Positive
                    },
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TagChip("$enabled 个启用")
                if (autoModuleCount > 0) {
                    TagChip("$autoModuleCount 个自动匹配", tone = TagChipTone.Emphasized)
                }
                TagChip("${store.boundScopeCount()} 个作用域")
                TagChip(if (issues == 0) "结构正常" else "$issues 项提示")
            }
        }
    }
}

@Composable
private fun PromptTemplateCard(
    template: PromptTemplate,
    boundCount: Int,
    matchedModelCount: Int,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onExport: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = pageHorizontal, vertical = 4.dp),
        onClick = onEdit,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                PromptIconBadge(
                    icon = Icons.Rounded.Layers,
                    tone = if (template.enabled) NexoIconTone.MODEL else NexoIconTone.DATA,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = template.name.ifBlank {
                            stringResource(R.string.prompt_injection_untitled_template)
                        },
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = template.blocks.firstOrNull { it.enabled }?.content?.take(140)
                            ?.takeIf(String::isNotBlank) ?: template.description.ifBlank {
                                stringResource(R.string.prompt_injection_no_description)
                            },
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(checked = template.enabled, onCheckedChange = onToggle)
            }

            val hasModuleBadges = template.module.family.isNotBlank() ||
                template.module.autoMatchModel ||
                template.module.regexRules.isNotEmpty() ||
                template.rawMode
            if (hasModuleBadges) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (template.module.family.isNotBlank()) {
                        TagChip(ModelPatternMatcher.familyLabel(template.module.family), tone = TagChipTone.Emphasized)
                    }
                    if (template.module.autoMatchModel) {
                        val matchText = if (matchedModelCount > 0) "自动匹配 · 命中 $matchedModelCount 模型" else "自动匹配模型"
                        TagChip(matchText, tone = TagChipTone.Emphasized)
                    }
                    if (template.module.regexRules.isNotEmpty()) {
                        TagChip("${template.module.regexRules.size} 条正则")
                    }
                    if (template.rawMode) {
                        TagChip("原生直注")
                    }
                }
            }

            val stages = remember(template.blocks) {
                val enabled = template.blocks.filter { it.enabled }
                if (enabled.isEmpty()) "无启用块"
                else if (enabled.any { it.stages.isEmpty() }) "所有阶段"
                else enabled.flatMap { it.stages }.distinct().joinToString(" · ") { it.title }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    "$stages · ${template.blocks.size} 条指令 · $boundCount 处应用",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onExport, minWidth = 34.dp, minHeight = 34.dp) {
                    Icon(
                        imageVector = Icons.Rounded.Upload,
                        contentDescription = "导出方案",
                        tint = colors.onSurfaceVariantSummary,
                    )
                }
                IconButton(onClick = onDuplicate, minWidth = 34.dp, minHeight = 34.dp) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.prompt_injection_duplicate),
                        tint = colors.onSurfaceVariantSummary,
                    )
                }
                IconButton(onClick = onDelete, minWidth = 34.dp, minHeight = 34.dp) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = stringResource(R.string.prompt_injection_delete),
                        tint = colors.error,
                    )
                }
            }
        }
    }
}

private fun LazyListScope.governanceItems(store: PromptInjectionUiStore) {
    val report = store.analyzeLibrary()
    val selfCheck = PromptSelfCheckProbe.run(PromptInjectionStore.load())
    item(key = "prompt_governance_overview") {
        SmallTitle("指令治理")
        CardMaterialMetric(
            title = "运行装配检查",
            value = when {
                report.errors.isNotEmpty() -> "${report.errors.size} 个阻断问题"
                report.warnings.isNotEmpty() -> "${report.warnings.size} 个风险提示"
                else -> "结构正常"
            },
            summary = "检查空模板、重复绑定、失效绑定、权限绕过措辞和上下文预算风险。",
            hasError = report.errors.isNotEmpty(),
            hasWarning = report.warnings.isNotEmpty(),
        )
    }
    item(key = "prompt_governance_self_check") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        SmallTitle("自检断言探针（通过 ${selfCheck.passCount}/${selfCheck.items.size}）")
        Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
            selfCheck.items.forEachIndexed { idx, check ->
                if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = check.title,
                    subtitle = check.detail,
                    icon = when (check.status) {
                        PromptSelfCheckStatus.PASS -> Icons.Rounded.CheckCircle
                        PromptSelfCheckStatus.WARN -> Icons.Rounded.WarningAmber
                        PromptSelfCheckStatus.FAIL -> Icons.Rounded.ErrorOutline
                    },
                    tone = when (check.status) {
                        PromptSelfCheckStatus.PASS -> NexoIconTone.SYSTEM
                        PromptSelfCheckStatus.WARN -> NexoIconTone.AUTOMATION
                        PromptSelfCheckStatus.FAIL -> NexoIconTone.RISK
                    },
                )
            }
        }
    }
    item(key = "prompt_governance_issues") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        SmallTitle("检查结果")
        Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
            val visible = report.issues
                .sortedBy { it.level.ordinal }
                .take(8)
            if (visible.isEmpty()) {
                DetailListRow(
                    title = "未发现结构问题",
                    subtitle = "指令将按全局、服务商、模型、角色、会话和子 Agent 等作用域逐层装配。",
                    icon = Icons.Rounded.CheckCircle,
                    tone = NexoIconTone.SYSTEM,
                )
            } else {
                visible.forEachIndexed { idx, issue ->
                    if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                    DetailListRow(
                        title = when (issue.level) {
                            PromptIssueLevel.ERROR -> "阻断"
                            PromptIssueLevel.WARNING -> "风险"
                            PromptIssueLevel.INFO -> "提示"
                        },
                        subtitle = issue.message,
                        icon = when (issue.level) {
                            PromptIssueLevel.ERROR -> Icons.Rounded.ErrorOutline
                            PromptIssueLevel.WARNING -> Icons.Rounded.WarningAmber
                            PromptIssueLevel.INFO -> Icons.Rounded.Info
                        },
                        tone = when (issue.level) {
                            PromptIssueLevel.ERROR -> NexoIconTone.RISK
                            PromptIssueLevel.WARNING -> NexoIconTone.AUTOMATION
                            PromptIssueLevel.INFO -> NexoIconTone.MODEL
                        },
                    )
                }
            }
        }
    }
    item(key = "prompt_governance_pipeline") {
        SmallTitle("装配顺序")
        PromptSectionNote(
            "固定安全与工具合同 → 全局 → 服务商 → 模型（含自动匹配模组）→ 会议室 → 角色 → 子 Agent → 自动化 → 会话 → 参与者 → 当前用户输入。" +
                "越具体的范围只能调整表达和工作重点，不能增加 Root、文件、网络或工具权限。",
        )
    }
    item(key = "prompt_governance_channels") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        SmallTitle("覆盖通道")
        Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
            val channels = listOf(
                Triple("普通对话", "会话级指令、角色指令、服务商与模型指令共同生效", Icons.Rounded.Forum to NexoIconTone.MODEL),
                Triple("会议室", "主持人与参与者可分别绑定，不混用身份", Icons.Rounded.Groups to NexoIconTone.SYSTEM),
                Triple("子 Agent", "按 Profile 继承并可追加独立指令", Icons.Rounded.SupportAgent to NexoIconTone.TOOL),
                Triple("角色与剧情", "角色卡主指令、后置规则和世界书分开记录", Icons.Rounded.Face to NexoIconTone.MEMORY),
                Triple("自动任务", "任务触发时只加载该自动化作用域指令", Icons.Rounded.Schedule to NexoIconTone.AUTOMATION),
            )
            channels.forEachIndexed { idx, (title, summary, iconPair) ->
                if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = title,
                    subtitle = summary,
                    icon = iconPair.first,
                    tone = iconPair.second,
                )
            }
        }
    }
}

@Composable
private fun CardMaterialMetric(
    title: String,
    value: String,
    summary: String,
    hasError: Boolean,
    hasWarning: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
            Text(
                value,
                style = MiuixTheme.textStyles.title3,
                color = when {
                    hasError -> StatusError
                    hasWarning -> StatusWarning
                    else -> colors.onSurface
                },
                fontWeight = FontWeight.SemiBold,
            )
            Text(summary, style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
        }
    }
}

private fun LazyListScope.bindingOverviewItems(
    store: PromptInjectionUiStore,
    onOpenTargets: (PromptScopeType) -> Unit,
    onOpenGlobal: () -> Unit,
) {
    item(key = "binding_overview") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.prompt_injection_bindings_overview, store.boundScopeCount()),
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.prompt_injection_bindings_note),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
    item(key = "binding_priority") {
        Column {
            SmallTitle(stringResource(R.string.prompt_injection_priority_title))
            PromptSectionNote("全局 → 服务商 → 模型（含自动匹配模组）→ 会议 → 角色 → 子 Agent → 自动任务 → 会话 → 成员/主持。相同指令模板仅注入一次；具体范围优先分配完整指令块预算。")
        }
    }
    item(key = "binding_global") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        Column {
            SmallTitle(stringResource(R.string.prompt_injection_global))
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                DetailListRow(
                    title = stringResource(R.string.prompt_injection_global),
                    subtitle = stringResource(R.string.prompt_injection_global_summary),
                    icon = Icons.Rounded.Public,
                    tone = NexoIconTone.SYSTEM,
                    value = store.bindingFor(PromptTarget.GLOBAL)?.let { binding ->
                        store.template(binding.templateId)?.name
                            ?: stringResource(R.string.prompt_injection_missing_template)
                    } ?: stringResource(R.string.prompt_injection_unbound),
                    onClick = onOpenGlobal,
                )
            }
        }
    }
    val editableScopes = listOf(
        PromptScopeType.PROVIDER,
        PromptScopeType.MODEL,
        PromptScopeType.CONVERSATION,
        PromptScopeType.SUBAGENT,
        PromptScopeType.MEETING,
        PromptScopeType.MEETING_PARTICIPANT,
        PromptScopeType.CHARACTER,
        PromptScopeType.AUTOMATION,
    )
    item(key = "binding_scopes") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        Column {
            SmallTitle(stringResource(R.string.prompt_injection_scope_targets))
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                editableScopes.forEachIndexed { idx, type ->
                    if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                    val targets = store.targets(type)
                    val bound = targets.count { store.bindingFor(it.target) != null }
                    DetailListRow(
                        title = type.titleText(),
                        subtitle = when (type) {
                            PromptScopeType.PROVIDER -> "作用于该服务商下的全部模型，优先级介于全局与单模型之间。"
                            PromptScopeType.MODEL -> stringResource(R.string.prompt_injection_scope_model_summary)
                            PromptScopeType.CONVERSATION -> stringResource(R.string.prompt_injection_scope_conversation_summary)
                            PromptScopeType.SUBAGENT -> stringResource(R.string.prompt_injection_scope_subagent_summary)
                            PromptScopeType.MEETING -> stringResource(R.string.prompt_injection_scope_meeting_summary)
                            PromptScopeType.MEETING_PARTICIPANT -> stringResource(R.string.prompt_injection_scope_participant_summary)
                            PromptScopeType.CHARACTER, PromptScopeType.AUTOMATION ->
                                stringResource(R.string.prompt_injection_targets_note)
                            else -> ""
                        },
                        icon = type.icon(),
                        tone = type.iconTone(),
                        value = stringResource(R.string.prompt_injection_scope_count, targets.size, bound),
                        onClick = { onOpenTargets(type) },
                    )
                }
            }
        }
    }
}

private fun duplicateTemplate(template: PromptTemplate, existing: List<PromptTemplate>): PromptTemplate {
    val baseName = template.name.ifBlank { "Prompt template" }
    var index = 1
    var candidate = "$baseName (copy)"
    val names = existing.mapTo(hashSetOf(), PromptTemplate::name)
    while (candidate in names) {
        index += 1
        candidate = "$baseName (copy $index)"
    }
    val now = System.currentTimeMillis()
    return template.copy(
        id = UUID.randomUUID().toString(),
        name = candidate.take(PromptInjectionStore.MAX_TEMPLATE_NAME_CHARS),
        createdAt = now,
        updatedAt = now,
        source = "duplicate",
        blocks = template.blocks.map { block -> block.copy(id = UUID.randomUUID().toString()) },
    )
}
