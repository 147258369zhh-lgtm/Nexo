package io.github.mangi.nexo.ui.screens.skills

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.capability.SkillSourceStore
import io.github.mangi.nexo.agent.capability.SkillSourceTrust
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillPackageExportService
import io.github.mangi.nexo.agent.skill.SkillRecipe
import io.github.mangi.nexo.agent.skill.SkillRecipeVersion
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDiffDraft
import io.github.zhh_lgtm.nexo.kernel.api.SkillImmutableVersion
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.mangi.nexo.ui.app.AgentSkillsStore
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoDocumentBody
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoInteractiveRow
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoPreferenceGroupItem
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.NexoWindowListPopup
import io.github.mangi.nexo.ui.components.NexoTypography
import io.github.mangi.nexo.ui.components.NexoUiMetrics
import io.github.mangi.nexo.ui.components.PreferenceIcon
import io.github.mangi.nexo.ui.components.nexoGlassDropdownColors
import io.github.mangi.nexo.ui.components.nexoGlassSwitchColors
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.rememberNexoInteractionSource
import io.github.mangi.nexo.ui.model.SkillItemUi
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class WorkshopSkillOrigin(val label: String, val tone: NexoIconTone) {
    LEARNED("自学习", NexoIconTone.MEMORY),
    BUILT_IN("内置", NexoIconTone.MODEL),
    OFFICIAL("官方来源", NexoIconTone.MODEL),
    CURATED("精选来源", NexoIconTone.AUTOMATION),
    IMPORTED("导入", NexoIconTone.TOOL),
    LOCAL("本地 · 来源未记录", NexoIconTone.SYSTEM);

    val badgeIcon get() = when (this) {
        LEARNED -> NexoIcons.AutoAwesome
        BUILT_IN -> NexoIcons.Android
        OFFICIAL -> NexoIcons.VerifiedUser
        CURATED -> NexoIcons.Star
        IMPORTED -> NexoIcons.FileDownload
        LOCAL -> NexoIcons.FolderOpen
    }
}

internal data class WorkshopSkill(
    val item: SkillItemUi,
    val origin: WorkshopSkillOrigin,
    val version: String?,
    val recipe: SkillRecipe?,
    val revision: String?,
    val detachedRecipe: Boolean,
) {
    val id get() = item.id
    val name get() = item.name
    val status get() = when {
        detachedRecipe || recipe?.state == "conflict" -> "版本冲突"
        recipe?.state in setOf("rejected", "merged") -> "已停用"
        recipe?.state == "paused" -> "已暂停"
        !item.enabled -> "已停用"
        item.setupRequired -> "需配置"
        recipe?.state == "locked" -> "已启用 · 已锁定"
        else -> "已启用"
    }
    val canToggle: Boolean get() = !detachedRecipe && recipe?.state !in setOf("paused", "conflict", "rejected", "merged")
    val isEnabled: Boolean get() = item.enabled && canToggle
    val canEdit: Boolean get() = !detachedRecipe && revision != null && when (origin) {
        WorkshopSkillOrigin.BUILT_IN, WorkshopSkillOrigin.OFFICIAL, WorkshopSkillOrigin.CURATED -> false
        WorkshopSkillOrigin.LEARNED -> recipe?.let(SkillEvolution::canEditPublishedBody) == true
        else -> true
    }
}

internal class CapabilitySkillWorkshopState(
    val context: Context,
    val scope: CoroutineScope,
    val store: AgentSkillsStore,
    selected: MutableState<String?>,
    private val drafts: WorkshopDraftStore,
    val onFind: () -> Unit,
    val onUpdates: () -> Unit,
    val onSources: () -> Unit,
    val onImport: () -> Unit,
    val onChooseExport: (String) -> Unit,
) {
    var rows by mutableStateOf<List<WorkshopSkill>?>(null)
    var loadFailed by mutableStateOf(false)
    var selectedId by selected
    var draft by mutableStateOf<WorkshopDraft?>(null)
        private set
    var exportChooser by mutableStateOf(false)
    var exporting by mutableStateOf(false)
    var managingRecipe by mutableStateOf(false)
    var notice by mutableStateOf<Pair<String, String>?>(null)
    var refreshGeneration by mutableIntStateOf(0)
    var pendingDiffDrafts by mutableStateOf<List<SkillEvolutionDiffDraft>>(emptyList())
    var diffSheetTarget by mutableStateOf<Pair<String, String>?>(null)
    var diffSheetDraft by mutableStateOf<SkillEvolutionDiffDraft?>(null)
    var diffSheetVersions by mutableStateOf<List<SkillImmutableVersion>>(emptyList())
    var diffBusy by mutableStateOf(false)
    var diffRefresh by mutableIntStateOf(0)
    val busy: Boolean get() = exporting || managingRecipe || diffBusy || store.skillsState.busySkillId != null || store.skillsState.isImporting
    val showingPage: Boolean get() = selectedId != null || exportChooser
    val hasNotice: Boolean get() = notice != null || store.skillsState.replacement != null || store.skillsState.notice != null

    fun openEvolutionSheet(skillId: String, skillTitle: String, draft: SkillEvolutionDiffDraft?) {
        diffSheetTarget = skillId to skillTitle
        diffSheetDraft = draft
        diffRefresh++
    }

    fun closeEvolutionSheet() {
        if (diffBusy) return
        diffSheetTarget = null
        diffSheetDraft = null
        diffSheetVersions = emptyList()
    }

    fun refresh() {
        if (store.skillsState.notice?.title == context.getString(R.string.state_unable_to_read_skills_599082)) {
            store.dismissSkillNotice()
        }
        refreshGeneration++
        store.refreshSkills()
    }

    fun closePage() {
        if (busy) return
        when {
            draft != null -> finishEditing()
            exportChooser -> exportChooser = false
            else -> {
                drafts.clear()
                selectedId = null
            }
        }
    }

    fun edit(value: WorkshopDraft) {
        val opening = draft == null
        drafts.write(value)
        draft = value
        if (opening && value.base.recipeUpdatedAt == null) store.openEditor(value.base.skillId)
    }

    fun restoreEditor(base: WorkshopEditBase?) {
        if (draft != null) return
        draft = drafts.restore(base)?.also {
            if (it.base.recipeUpdatedAt == null) store.openEditor(it.base.skillId)
        }
    }

    private fun finishEditing() {
        drafts.clear()
        draft = null
        store.closeEditor()
    }

    fun saveInstalled(value: WorkshopDraft) {
        val editor = store.skillsState.editor ?: return
        if (busy || editor.id != value.base.skillId || editor.revision != value.base.revision) return
        store.saveEditor(editor.id, value.name ?: return, value.body, editor.revision)
        scope.launch {
            val settled = snapshotFlow { store.skillsState }.first { it.busySkillId == null }
            // The store closes the editor only after the revision-checked write succeeds.
            if (settled.editor == null && draft === value) {
                finishEditing()
                refreshGeneration++
            }
        }
    }

    fun changeRecipe(successTitle: String, closeEditor: Boolean = false, action: suspend () -> String) {
        if (busy) return
        managingRecipe = true
        scope.launch {
            try {
                val result = action()
                if (closeEditor) finishEditing()
                notice = successTitle to result
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = "无法更新 Skill" to "请检查正文或重新打开以获取当前版本。"
            } finally {
                managingRecipe = false
            }
        }
    }
}

@Composable
internal fun rememberCapabilitySkillWorkshop(
    active: Boolean = true,
    onFind: () -> Unit,
    onUpdates: () -> Unit,
    onSources: () -> Unit,
): CapabilitySkillWorkshopState {
    val context = LocalContext.current.applicationContext
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val store = remember(context, scope) { AgentSkillsStore(context, scope) }
    val selected = rememberSaveable { mutableStateOf<String?>(null) }
    val draftSession = rememberSaveable { UUID.randomUUID().toString() }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    val find by rememberUpdatedState(onFind)
    val updates by rememberUpdatedState(onUpdates)
    val sources by rememberUpdatedState(onSources)
    val holder = remember { WorkshopStateHolder() }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) store.importSkillZip(uri.toString())
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val id = exportId
        exportId = null
        val state = holder.state
        if (uri == null || id == null || state == null || state.busy) return@rememberLauncherForActivityResult
        scope.launch {
            state.exporting = true
            try {
                val result = withContext(Dispatchers.IO) {
                    val staging = File.createTempFile("skill-workshop-", ".zip", context.cacheDir)
                    try {
                        val exported = SkillPackageExportService(context).export(id, staging) { !isActive }
                        check(isActive) { "导出已取消" }
                        val output = checkNotNull(resolver.openOutputStream(uri, "w"))
                        output.use { destination -> staging.inputStream().buffered().use { it.copyTo(destination) } }
                        exported
                    } finally {
                        staging.delete()
                    }
                }
                state.exportChooser = false
                state.notice = "已导出 Skill" to "共 ${result.fileCount} 个文件"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                state.notice = "无法导出 Skill" to "请检查目标文件是否可写，然后重试。"
            } finally {
                state.exporting = false
            }
        }
    }
    val state = remember(context, scope, store, importPicker, exportPicker) {
        CapabilitySkillWorkshopState(
            context, scope, store, selected,
            WorkshopDraftStore(context.getSharedPreferences("skill_workshop_drafts", Context.MODE_PRIVATE), draftSession),
            { find() }, { updates() }, { sources() },
            onImport = { importPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
            onChooseExport = { id ->
                exportId = id
                exportPicker.launch("$id.zip")
            },
        )
    }
    SideEffect { holder.state = state }
    var recipes by remember(context) { mutableStateOf<List<SkillRecipe>?>(null) }
    var recipeReadFailed by remember(context) { mutableStateOf(false) }
    LaunchedEffect(context, active) {
        if (active) store.refreshSkills()
    }
    LaunchedEffect(context, active, state.refreshGeneration) {
        if (!active) return@LaunchedEffect
        recipeReadFailed = false
        try {
            SkillEvolution.observePublishedRecipes(context).collect {
                if (recipes != null && recipes?.map(SkillRecipe::id) != it.map(SkillRecipe::id)) store.refreshSkills()
                recipes = it
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            recipeReadFailed = true
        }
    }
    val skillsState = store.skillsState
    val listUnavailable = skillsState.notice?.title == context.getString(R.string.state_unable_to_read_skills_599082)
    LaunchedEffect(active, skillsState.skills, skillsState.isLoading, listUnavailable, recipes, recipeReadFailed, state.refreshGeneration) {
        if (!active || skillsState.isLoading) return@LaunchedEffect
        if (recipeReadFailed || listUnavailable) {
            state.loadFailed = true
            return@LaunchedEffect
        }
        val currentRecipes = recipes ?: return@LaunchedEffect
        state.loadFailed = false
        try {
            state.rows = withContext(Dispatchers.IO) { workshopRows(context, skillsState.skills, currentRecipes) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            state.loadFailed = true
        }
    }
    LaunchedEffect(active, state.refreshGeneration, state.diffRefresh) {
        if (!active) return@LaunchedEffect
        state.pendingDiffDrafts = runCatching {
            withContext(Dispatchers.IO) { SkillEvolution.pendingDiffDrafts(context) }
        }.getOrDefault(emptyList())
    }
    LaunchedEffect(state.diffSheetTarget?.first, state.diffRefresh) {
        val targetId = state.diffSheetTarget?.first
        state.diffSheetVersions = if (targetId == null) {
            emptyList()
        } else {
            runCatching { withContext(Dispatchers.IO) { SkillEvolution.immutableVersions(context, targetId) } }
                .getOrDefault(emptyList())
        }
    }
    return state
}

private class WorkshopStateHolder { var state: CapabilitySkillWorkshopState? = null }

private fun workshopRows(context: Context, skills: List<SkillItemUi>, recipes: List<SkillRecipe>): List<WorkshopSkill> {
    val sources = SkillSourceStore(context).load().associateBy { it.id }
    val recipesById = recipes.associateBy { it.id }
    val itemsById = skills.associateBy { it.id }
    val index = SkillRuntime.createIndexService(context)
    val installed = index.withMutationLock {
        index.listSkillsForManagement().filter { it.installed }.map { entry ->
            // Only installed bytes that match a published recipe may be shown as learned.
            val revision = if (entry.id in recipesById || entry.source == "user") index.installedSkillRevision(entry) else null
            entry to revision
        }
    }
    return installed.map { (entry, revision) ->
        val recorded = recipesById[entry.id]
        val recipe = recorded?.takeIf { revision != null && it.revision == revision }
        val provenance = entry.provenance
        val source = provenance?.let { record -> sources[record.sourceId]?.takeIf { it.type == record.sourceType } }
        val origin = when {
            entry.source == "builtin" -> WorkshopSkillOrigin.BUILT_IN
            recipe != null -> WorkshopSkillOrigin.LEARNED
            source?.trust == SkillSourceTrust.OFFICIAL -> WorkshopSkillOrigin.OFFICIAL
            source?.trust == SkillSourceTrust.CURATED -> WorkshopSkillOrigin.CURATED
            provenance != null -> WorkshopSkillOrigin.IMPORTED
            else -> WorkshopSkillOrigin.LOCAL
        }
        val displayTitle = when {
            recorded != null && recorded.title.isNotBlank() && (entry.name == entry.id || entry.name.startsWith("auto-")) -> recorded.title
            else -> entry.name
        }
        val item = itemsById[entry.id]?.copy(name = displayTitle, description = entry.description, enabled = entry.enabled)
            ?: SkillItemUi(entry.id, displayTitle, entry.description, entry.source, entry.enabled, true, emptyList())
        WorkshopSkill(
            item = item,
            origin = origin,
            version = recipe?.version?.toString() ?: (entry.declaration.version ?: item.version)?.lineSequence()?.firstOrNull()?.trim()?.take(40),
            recipe = recipe,
            revision = revision,
            detachedRecipe = recorded != null && recipe == null,
        )
    }.sortedWith(compareBy<WorkshopSkill, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
}

@Composable
internal fun CapabilitySkillWorkshopScreen(
    state: CapabilitySkillWorkshopState,
    onBack: () -> Unit,
    aboveContent: @Composable () -> Unit = {},
    centerActions: List<Pair<String, () -> Unit>> = emptyList(),
) {
    val listState = rememberLazyListState()
    if (state.showingPage) {
        CapabilitySkillWorkshopPage(state)
        return
    }
    MiuixScaffoldPage(
        title = "扩展中心",
        compactTitle = true,
        listState = listState,
        onBack = onBack,
        actions = { CapabilitySkillWorkshopActions(state, centerActions) },
        aboveContent = aboveContent,
        overlay = { CapabilitySkillWorkshopOverlays(state) },
    ) { skillWorkshopContent(state) }
}

@Composable
internal fun CapabilitySkillWorkshopActions(
    state: CapabilitySkillWorkshopState,
    centerActions: List<Pair<String, () -> Unit>>,
) {
    WorkshopMenu(
        label = "Skill 管理",
        enabled = !state.busy,
        items = listOf(
            DropdownItem(text = "导入 ZIP", onClick = state.onImport),
            DropdownItem(text = "导出 Skill", enabled = state.rows.orEmpty().isNotEmpty(), onClick = { state.exportChooser = true }),
            DropdownItem(text = "检查更新", onClick = state.onUpdates),
            DropdownItem(text = "下载与更新来源", onClick = state.onSources),
        ) + centerActions.map { (label, action) -> DropdownItem(text = label, onClick = action) },
    )
}

internal fun LazyListScope.skillWorkshopContent(state: CapabilitySkillWorkshopState) {
    val installed = state.rows
    if (state.store.skillsState.isImporting) item("skill-workshop:importing") { WorkshopProgress() }
    if (state.loadFailed) item("skill-workshop:error") {
        ListEmptyState(title = "无法读取 Skill", action = { NexoTextButton("重试", onClick = state::refresh) })
    }
    skillWorkshopPendingDiffsSection(
        drafts = state.pendingDiffDrafts,
        onOpenDraft = { draft -> state.openEvolutionSheet(draft.skillId, draft.title, draft) },
    )
    if (installed == null) {
        if (!state.loadFailed) item("skill-workshop:loading") { WorkshopProgress() }
        return
    }
    if (installed.isEmpty()) {
        if (!state.loadFailed) item("skill-workshop:empty") {
            ListEmptyState(title = "还没有安装 Skill", icon = NexoIcons.AutoAwesome,
                action = { NexoTextButton("发现 Skill", enabled = !state.busy, onClick = state.onFind) })
        }
        return
    }
    val pendingBySkill = state.pendingDiffDrafts.groupingBy { it.skillId }.eachCount()
    item("skill-workshop:header") {
        val pageHorizontal = io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens.current.spacing.pageHorizontal
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pageHorizontal)
                .padding(top = 12.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "已安装 · ${installed.size}",
                style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onBackgroundVariant,
            )
            NexoCompactAction(
                text = "发现 Skill",
                icon = NexoIcons.Search,
                selected = true,
                enabled = !state.busy,
                onClick = state.onFind,
            )
        }
    }
    itemsIndexed(installed, key = { _, skill -> "skill-workshop:installed:${skill.id}" }) { index, skill ->
        NexoPreferenceGroupItem(
            isFirst = index == 0,
            isLast = index == installed.lastIndex,
        ) {
            InstalledSkillRow(
                skill = skill,
                pendingDraftCount = pendingBySkill[skill.id] ?: 0,
                enabled = !state.busy,
                toggleEnabled = !state.busy && !state.loadFailed && !state.store.skillsState.isLoading && skill.canToggle,
                onOpen = { state.selectedId = skill.id },
                onToggle = { state.store.toggleSkill(skill.id, it) },
            )
        }
    }
}

@Composable
private fun InstalledSkillRow(
    skill: WorkshopSkill,
    pendingDraftCount: Int = 0,
    enabled: Boolean,
    toggleEnabled: Boolean,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val interaction = rememberNexoInteractionSource()
    val colors = MiuixTheme.colorScheme
    val description = remember(skill.item.description) {
        skill.item.description.lineSequence().map(String::trim).filter(String::isNotBlank).joinToString(" ")
    }
    Row(
        Modifier.fillMaxWidth().padding(end = NexoUiMetrics.cardPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NexoInteractiveRow(
            interactionSource = interaction,
            enabled = enabled,
            modifier = Modifier.weight(1f)
                .clickable(
                    enabled = enabled, interactionSource = interaction, indication = nexoRippleIndication(),
                    role = Role.Button, onClickLabel = "打开 Skill 详情", onClick = onOpen,
                )
                .padding(start = NexoUiMetrics.cardPadding, top = 12.dp, bottom = 12.dp),
        ) {
            PreferenceIcon(
                icon = when (skill.origin) {
                    WorkshopSkillOrigin.LEARNED -> NexoIcons.AutoAwesome
                    WorkshopSkillOrigin.BUILT_IN, WorkshopSkillOrigin.OFFICIAL -> NexoIcons.VerifiedUser
                    else -> NexoIcons.Description
                },
                tone = skill.origin.tone,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        skill.name,
                        Modifier.weight(1f),
                        style = MiuixTheme.textStyles.body2.copy(
                            fontSize = NexoTypography.rowTitleSize,
                            lineHeight = NexoTypography.rowTitleLineHeight,
                        ),
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            skill.origin.badgeIcon,
                            contentDescription = "来源：${skill.origin.label}",
                            modifier = Modifier.size(13.dp),
                            tint = skill.origin.tone.accent,
                        )
                        Text(
                            text = skill.origin.label,
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                            color = skill.origin.tone.accent,
                            maxLines = 1,
                        )
                    }
                    SkillWorkshopPendingDiffBadge(pendingDraftCount)
                }
                if (description.isNotBlank()) {
                    Text(description, style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Switch(
            checked = skill.isEnabled,
            enabled = toggleEnabled,
            onCheckedChange = onToggle,
            colors = nexoGlassSwitchColors(),
            modifier = Modifier.semantics {
                contentDescription = "启用 Skill：${skill.name}"
                stateDescription = skill.status
            },
        )
    }
}

private fun LazyListScope.workshopSkillRows(
    rows: List<WorkshopSkill>,
    keyPrefix: String,
    enabled: () -> Boolean,
    open: (WorkshopSkill) -> Unit,
) {
    itemsIndexed(rows, key = { _, row -> "skill-workshop:$keyPrefix:${row.id}" }) { i, row ->
        NexoPreferenceGroupItem(isFirst = i == 0, isLast = i == rows.lastIndex) {
            DetailListRow(
                title = row.name,
                subtitle = listOfNotNull(row.origin.label, row.version?.let(::workshopVersion), row.status).joinToString(" · "),
                icon = when (row.origin) {
                    WorkshopSkillOrigin.LEARNED -> NexoIcons.AutoAwesome
                    WorkshopSkillOrigin.BUILT_IN, WorkshopSkillOrigin.OFFICIAL -> NexoIcons.VerifiedUser
                    else -> NexoIcons.Description
                },
                tone = row.origin.tone,
                enabled = enabled(),
                onClick = { open(row) },
            )
        }
    }
}

@Composable
internal fun CapabilitySkillWorkshopPage(state: CapabilitySkillWorkshopState) {
    EntryBackHandler(onBack = state::closePage)
    if (state.exportChooser) {
        MiuixScaffoldPage(title = "导出 Skill", onBack = state::closePage, compactTitle = true,
            overlay = { CapabilitySkillWorkshopOverlays(state) }) {
            if (state.exporting) item("skill-workshop:exporting") { WorkshopProgress() }
            else workshopSkillRows(state.rows.orEmpty(), "export", { !state.busy }) { state.onChooseExport(it.id) }
        }
        return
    }
    val skill = state.rows?.firstOrNull { it.id == state.selectedId }
    if (skill == null) {
        MiuixScaffoldPage(title = "Skill 详情", onBack = state::closePage, compactTitle = true,
            overlay = { CapabilitySkillWorkshopOverlays(state) }) {
            item("skill-workshop:missing") {
                if (state.rows == null && !state.loadFailed) WorkshopProgress()
                else ListEmptyState(title = "此 Skill 已不可用")
            }
        }
        return
    }
    key(skill.id) { WorkshopDetail(state, skill) }
}

private data class WorkshopDocument(
    val body: String,
    val base: WorkshopEditBase?,
    val name: String? = null,
    val history: List<SkillRecipeVersion> = emptyList(),
)

@Composable
private fun WorkshopDetail(state: CapabilitySkillWorkshopState, skill: WorkshopSkill) {
    var document by remember(skill.id, skill.revision, skill.recipe?.updatedAt, state.refreshGeneration) {
        mutableStateOf<Result<WorkshopDocument>?>(null)
    }
    LaunchedEffect(skill.id, skill.revision, skill.recipe?.updatedAt, skill.canEdit, state.refreshGeneration) {
        document = try {
            Result.success(withContext(Dispatchers.IO) {
                if (skill.recipe != null) {
                    val versions = SkillEvolution.publishedVersions(state.context, skill.id)
                    val current = versions.firstOrNull { it.version == skill.recipe.version } ?: error("Published version unavailable")
                    WorkshopDocument(current.body, skill.revision?.let { WorkshopEditBase(skill.id, it, skill.recipe.updatedAt) },
                        history = versions.filter { it.version < current.version })
                } else {
                    val current = SkillRuntime.createIndexService(state.context).readForEdit(skill.id)
                    WorkshopDocument(current.body, WorkshopEditBase(skill.id, current.revision, null), name = current.name)
                }
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        document?.getOrNull()?.let { state.restoreEditor(it.base.takeIf { skill.canEdit }) }
    }
    val editor = state.store.skillsState.editor?.takeIf { it.id == skill.id }
    val loaded = document?.getOrNull()
    val draft = state.draft?.takeIf { it.base.skillId == skill.id }
    val editing = draft != null
    val stale = draft != null && (skill.revision != draft.base.revision || skill.recipe?.updatedAt != draft.base.recipeUpdatedAt ||
        (editor != null && editor.revision != draft.base.revision))
    val canSave = draft != null && loaded != null && draft.base == loaded.base && !state.busy &&
        !stale && !state.loadFailed && skill.canEdit && (draft.name == null || editor != null && draft.name.isNotBlank()) &&
        draft.body.isNotBlank() && (draft.name != loaded.name || draft.body != loaded.body)
    val save: () -> Unit = {
        if (canSave && draft != null) {
            val stamp = draft.base.recipeUpdatedAt
            if (stamp == null) state.saveInstalled(draft)
            else state.changeRecipe("Skill 已保存", closeEditor = true) {
                SkillEvolution.editPublishedBody(state.context, skill.id, stamp, draft.body)
            }
        }
    }
    val source = loaded?.body
    var translatable by remember(source) { mutableStateOf(false) }
    var showChinese by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source) {
        translatable = source?.let { SkillMarkdownTranslation.isEnglish(it) } == true
        if (translatable && !editing) showChinese = true
    }
    // Automatic display is on-device. Only an explicit tap can send prose to the configured model.
    var translationAttempt by remember(source) { mutableIntStateOf(0) }
    var translation by remember(source) { mutableStateOf<String?>(null) }
    var translationFailed by remember(source) { mutableStateOf(false) }
    val translating = showChinese && translation == null && !translationFailed && !editing
    LaunchedEffect(source, showChinese, editing, translationAttempt) {
        if (source == null || !showChinese || editing || translation != null) return@LaunchedEffect
        translationFailed = false
        translation = try {
            SkillMarkdownTranslation.toChinese(state.context, source, allowConfiguredModel = translationAttempt > 0)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        translationFailed = translation == null
    }
    var history by rememberSaveable(skill.id) { mutableStateOf(false) }
    var restoreVersion by remember(skill.id) { mutableStateOf<SkillRecipeVersion?>(null) }
    val generalHistory = if (skill.recipe == null && !skill.detachedRecipe) skill.item.versions else emptyList()
    var immutableVersions by remember(skill.id) { mutableStateOf<List<SkillImmutableVersion>>(emptyList()) }
    LaunchedEffect(skill.id, state.refreshGeneration, state.diffRefresh) {
        immutableVersions = runCatching {
            withContext(Dispatchers.IO) { SkillEvolution.immutableVersions(state.context, skill.id) }
        }.getOrDefault(emptyList())
    }
    val skillPendingDrafts = remember(state.pendingDiffDrafts, skill.id) {
        state.pendingDiffDrafts.filter { it.skillId == skill.id }
    }
    var restoreBackupId by remember(skill.id) { mutableStateOf<String?>(null) }
    var confirmUninstall by remember { mutableStateOf(false) }
    val edit: () -> Unit = {
        showChinese = false
        loaded?.base?.let { state.edit(WorkshopDraft(it, loaded.name, loaded.body)) }
    }
    MiuixScaffoldPage(
        title = "Skill 详情",
        onBack = state::closePage,
        compactTitle = true,
        actions = {
            if (editing) {
                NexoTextButton("取消", onClick = state::closePage, enabled = !state.busy)
                NexoCompactAction("保存", onClick = save, enabled = canSave, selected = true)
            } else {
                WorkshopMenu("管理此 Skill", !state.busy, buildList {
                    add(DropdownItem(text = "导出 ZIP", onClick = { state.onChooseExport(skill.id) }))
                    if (state.store.skillsState.skills.any { it.id == skill.id && it.source == "user" }) {
                        add(DropdownItem(text = "卸载", onClick = { confirmUninstall = true }))
                    }
                })
            }
        },
        overlay = {
            CapabilitySkillWorkshopOverlays(state)
            if (confirmUninstall && !state.hasNotice) {
                NexoWindowDialog(show = true, title = "卸载 Skill？", summary = skill.name,
                    onDismissRequest = { confirmUninstall = false }) {
                    MiuixDialogActions("卸载", destructive = true, confirmEnabled = !state.busy,
                        onCancel = { confirmUninstall = false }, onConfirm = {
                            confirmUninstall = false
                            state.store.deleteSkill(skill.id)
                        })
                }
            }
            if ((restoreVersion != null || restoreBackupId != null) && !state.hasNotice) {
                NexoWindowDialog(show = true, title = "恢复 Skill 版本", summary = "会替换当前正文。",
                    onDismissRequest = { restoreVersion = null; restoreBackupId = null }) {
                    MiuixDialogActions(confirmText = "恢复", confirmEnabled = !state.busy,
                        onCancel = { restoreVersion = null; restoreBackupId = null }, onConfirm = {
                            val version = restoreVersion
                            val backupId = restoreBackupId
                            restoreVersion = null
                            restoreBackupId = null
                            if (version != null && skill.recipe != null) {
                                state.changeRecipe("版本已恢复") {
                                    SkillEvolution.restoreVersion(state.context, skill.id, skill.recipe.updatedAt, version.version)
                                }
                            } else if (backupId != null) state.store.restoreSkillVersion(skill.id, backupId)
                        })
                }
            }
        },
    ) {
        item("skill-workshop:identity") {
            NexoSettingsGroup {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(skill.name, style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.SemiBold)
                    Text(listOfNotNull(skill.origin.label, skill.version?.let(::workshopVersion), skill.status).joinToString(" · "),
                        style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    skill.item.description.takeIf(String::isNotBlank)?.let { Text(it, style = MiuixTheme.textStyles.body2) }
                }
            }
        }
        item("skill-workshop:body") {
            Row(Modifier.fillMaxWidth().padding(end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                NexoSettingsSmallTitle("Skill 正文", modifier = Modifier.weight(1f).semantics { heading() })
                if (!editing) {
                    if (translating) InfiniteProgressIndicator(size = 16.dp)
                    NexoIconButton(onClick = {
                        if (translationFailed && showChinese) {
                            translationFailed = false
                            translationAttempt++
                        } else {
                            showChinese = !showChinese
                            if (showChinese && translation == null) translationAttempt++
                        }
                    }, enabled = translatable, holdDownState = showChinese && translation != null,
                        minWidth = 44.dp, minHeight = 44.dp) {
                        Icon(NexoIcons.Translate, when {
                            !translatable -> "没有可翻译的正文"
                            translating -> "取消翻译"
                            translationFailed && showChinese -> "重试中文翻译"
                            showChinese && translation != null -> "查看原文"
                            else -> "显示中文"
                        }, modifier = Modifier.size(19.dp))
                    }
                }
                if (!editing && skill.canEdit && loaded != null && !state.loadFailed) {
                    NexoIconButton(onClick = edit, enabled = !state.busy, minWidth = 44.dp, minHeight = 44.dp) {
                        Icon(NexoIcons.Edit, "编辑正文", modifier = Modifier.size(19.dp))
                    }
                }
            }
            when {
                draft != null -> NexoSettingsGroup {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (stale) Text("版本已变化，请重新打开编辑", style = MiuixTheme.textStyles.body2)
                        // Text fields may save their own editing buffer in the LazyColumn's registry.
                        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                            if (draft.name != null) NexoTextField(draft.name, { name ->
                                state.draft?.let { state.edit(it.copy(name = name.take(100))) }
                            }, label = "显示名", singleLine = true, enabled = !state.busy, modifier = Modifier.fillMaxWidth())
                            NexoTextField(draft.body, { body -> state.draft?.let { state.edit(it.copy(body = body)) } },
                                label = "Skill 正文", minLines = 14, textStyle = MiuixTheme.textStyles.body2,
                                enabled = !state.busy, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
                loaded != null -> NexoSettingsGroup {
                    if (showChinese && translationFailed) {
                        Text("翻译未完成，仍显示原文", Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                            style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                    NexoDocumentBody(
                        body = (if (showChinese) translation ?: loaded.body else loaded.body).ifBlank { "暂无正文" },
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    )
                }
                document == null -> WorkshopProgress()
                else -> ListEmptyState(title = "无法读取正文", action = { NexoTextButton("重试", onClick = state::refresh) })
            }
        }
        if (!editing) item("skill-workshop:settings") {
            NexoSettingsSmallTitle("设置")
            NexoSettingsGroup {
                NexoSettingsSwitchPreference(
                    checked = skill.isEnabled,
                    title = "启用 Skill",
                    summary = skill.item.prerequisiteLabel,
                    startAction = {
                        PreferenceIcon(
                            icon = when (skill.origin) {
                                WorkshopSkillOrigin.LEARNED -> NexoIcons.AutoAwesome
                                WorkshopSkillOrigin.BUILT_IN, WorkshopSkillOrigin.OFFICIAL -> NexoIcons.VerifiedUser
                                else -> NexoIcons.Description
                            },
                            tone = skill.origin.tone,
                        )
                    },
                    enabled = !state.busy && !state.loadFailed && !state.store.skillsState.isLoading && skill.canToggle,
                    onCheckedChange = { state.store.toggleSkill(skill.id, it) },
                )
                if (skill.origin != WorkshopSkillOrigin.BUILT_IN || skillPendingDrafts.isNotEmpty() || immutableVersions.isNotEmpty()) {
                    NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
                    SkillImmutableHistoryEntryRow(
                        pendingDraftCount = skillPendingDrafts.size,
                        versionCount = immutableVersions.size,
                        onClick = {
                            state.openEvolutionSheet(skill.id, skill.name, skillPendingDrafts.firstOrNull())
                        },
                    )
                }
                val recipe = skill.recipe
                if (recipe != null && recipe.state in setOf("active", "locked")) {
                    NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
                    val locked = recipe.state == "locked"
                    DetailListRow(if (locked) "允许自动更新" else "锁定此版本", icon = NexoIcons.Lock,
                        enabled = !state.busy, onClick = {
                            state.changeRecipe("Skill 已更新") {
                                SkillEvolution.setLocked(state.context, skill.id, recipe.updatedAt, !locked)
                            }
                        })
                }
                if (generalHistory.isNotEmpty() || loaded?.history?.isNotEmpty() == true) {
                    NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
                    DetailListRow(if (history) "收起版本记录" else "版本记录", icon = NexoIcons.History,
                        onClick = { history = !history })
                    if (history) {
                        for (version in loaded?.history.orEmpty()) {
                            DetailListRow("v${version.version}", workshopDateLabel(version.createdAt), icon = NexoIcons.History,
                                enabled = !state.busy && skill.recipe?.state !in setOf("paused", "conflict"),
                                onClick = { restoreVersion = version })
                        }
                        for (backup in generalHistory) {
                            DetailListRow(backup.version?.let(::workshopVersion) ?: "更新前版本", workshopDateLabel(backup.createdAt),
                                icon = NexoIcons.History, enabled = !state.busy, onClick = { restoreBackupId = backup.id })
                        }
                    }
                }
            }
        }
    }
}
