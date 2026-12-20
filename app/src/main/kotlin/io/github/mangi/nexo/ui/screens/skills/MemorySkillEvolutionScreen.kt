package io.github.mangi.nexo.ui.screens.skills

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import io.github.mangi.nexo.ui.components.toolDisplayName
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillEvolutionEngine
import io.github.mangi.nexo.agent.skill.SkillEvolutionOverviewItem
import io.github.mangi.nexo.agent.skill.SkillExperience
import io.github.mangi.nexo.agent.skill.SkillRecipe
import io.github.mangi.nexo.agent.skill.SkillRecipeVersion
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDiffDraft
import io.github.zhh_lgtm.nexo.kernel.api.SkillImmutableVersion
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.*
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.unit.dp

private val inactiveSkillStates = setOf("rejected", "merged", "conflict")

@Composable
internal fun MemorySkillEvolutionScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val dao = remember(context) { LearningDatabase.get(context).skillEvolutionDao() }
    val observed by dao.observe().collectAsStateWithLifecycle(initialValue = null)
    val recipes = observed.orEmpty()
    val listState = rememberLazyListState()
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var notice by remember(context) { mutableStateOf(SkillEvolution.notice(context)) }
    val scope = rememberCoroutineScope()
    var diffRefresh by remember { mutableIntStateOf(0) }
    var activeDraft by remember { mutableStateOf<SkillEvolutionDiffDraft?>(null) }
    var activeHistoryTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var activeDraftVersions by remember { mutableStateOf<List<SkillImmutableVersion>>(emptyList()) }
    var diffBusy by remember { mutableStateOf(false) }
    val pendingDrafts by produceState<List<SkillEvolutionDiffDraft>>(emptyList(), recipes, diffRefresh) {
        value = withContext(Dispatchers.IO) { SkillEvolution.pendingDiffDrafts(context) }
    }
    val trackedSkills by produceState<List<SkillEvolutionOverviewItem>>(emptyList(), recipes, diffRefresh) {
        value = SkillEvolutionEngine.listTrackedSkills(context)
    }
    val evolvedInstalled = remember(trackedSkills, recipes) {
        filterEvolvedInstalledSkills(trackedSkills, recipes.mapTo(mutableSetOf()) { it.id })
    }
    val sheetSkillId = activeDraft?.skillId ?: activeHistoryTarget?.first
    val sheetSkillTitle = activeDraft?.title ?: activeHistoryTarget?.second.orEmpty()
    LaunchedEffect(sheetSkillId, diffRefresh) {
        activeDraftVersions = if (sheetSkillId == null) emptyList() else withContext(Dispatchers.IO) {
            SkillEvolution.immutableVersions(context, sheetSkillId)
        }
    }
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val published = remember(recipes) { recipes.filter { it.version > 0 } }
    val learning = remember(recipes) { recipes.filter { it.version == 0 && it.state !in inactiveSkillStates } }
    val closed = remember(recipes) { recipes.filter { it.version == 0 && it.state in inactiveSkillStates } }
    LaunchedEffect(recipes) { notice = SkillEvolution.notice(context) }

    val target = recipes.firstOrNull { it.id == selectedId }
    if (target != null) {
        key(target.id) {
            MemorySkillRecipeDetail(target, recipes, onBack = { selectedId = null })
        }
        return
    }
    MiuixScaffoldPage(
        title = "Skill 进化与版本",
        onBack = onBack,
        compactTitle = true,
        listState = listState,
        overlay = {
            if (sheetSkillId != null) {
                SkillEvolutionDiffSheet(
                    show = true,
                    skillTitle = sheetSkillTitle,
                    draft = activeDraft,
                    versions = activeDraftVersions,
                    busy = diffBusy,
                    onAdoptDraft = { targetDraft ->
                        if (diffBusy) return@SkillEvolutionDiffSheet
                        diffBusy = true
                        scope.launch {
                            val res = SkillEvolution.adoptDiffDraft(context, targetDraft.draftId)
                            notice = res.message
                            if (res.ok) {
                                activeHistoryTarget = targetDraft.skillId to targetDraft.title
                                activeDraft = null
                            }
                            diffRefresh++
                            diffBusy = false
                        }
                    },
                    onDismissDraft = { targetDraft ->
                        if (diffBusy) return@SkillEvolutionDiffSheet
                        notice = SkillEvolution.dismissDiffDraft(context, targetDraft.draftId).message
                        activeDraft = null
                        diffRefresh++
                    },
                    onRollbackVersion = { ver ->
                        if (diffBusy) return@SkillEvolutionDiffSheet
                        diffBusy = true
                        scope.launch {
                            notice = SkillEvolution.rollbackImmutableVersion(context, sheetSkillId, ver.version).message
                            diffRefresh++
                            diffBusy = false
                        }
                    },
                    onDismissRequest = {
                        activeDraft = null
                        activeHistoryTarget = null
                    },
                )
            }
        },
    ) {
        if (pendingDrafts.isNotEmpty()) {
            item("heading:diff-drafts") { NexoSettingsSmallTitle("证据驱动 Diff 提案 · ${pendingDrafts.size}") }
            item("card:diff-drafts") {
                SkillCard {
                    pendingDrafts.forEachIndexed { index, draft ->
                        if (index > 0) SkillDivider(inset = 58.dp)
                        SkillEvolutionPendingDraftRow(draft = draft, onClick = {
                            activeHistoryTarget = draft.skillId to draft.title
                            activeDraft = draft
                        })
                    }
                }
            }
        }
        skillEvolvedInstalledSection(evolvedInstalled) { item ->
            activeDraft = pendingDrafts.firstOrNull { it.skillId == item.skillId }
            activeHistoryTarget = item.skillId to item.title.ifBlank { item.skillId }
        }
        notice?.let { current ->
            item("notice") {
                SkillCard {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(current, Modifier.weight(1f).padding(vertical = 8.dp), style = MiuixTheme.textStyles.body2)
                        NexoIconButton(
                            onClick = {
                                SkillEvolution.dismissNotice(context)
                                notice = null
                            },
                            minWidth = 44.dp,
                            minHeight = 44.dp,
                        ) {
                            Icon(NexoIcons.Close, contentDescription = "关闭通知")
                        }
                    }
                }
            }
        }
        if (observed == null) item("loading") { SkillMessage("正在读取 Skill 进化与版本") }
        else if (recipes.isEmpty() && evolvedInstalled.isEmpty()) item("empty") {
            SkillCard { ListEmptyState(title = "暂无 Skill 进化与版本记录", summary = "完成任务或采纳 Diff 提案后将在此保留不可变版本历史，也可在会话中要求生成 Skill。", icon = NexoIcons.AutoAwesome) }
        }
        memorySkillGroup("published", "已发布", published, glass) { selectedId = it }
        memorySkillGroup("learning", "学习中", learning, glass) { selectedId = it }
        memorySkillGroup("closed", "已结束", closed, glass) { selectedId = it }
    }
}

private fun LazyListScope.memorySkillGroup(
    key: String,
    title: String,
    recipes: List<SkillRecipe>,
    glass: Boolean,
    onOpen: (String) -> Unit,
) {
    if (recipes.isEmpty()) return
    item("heading:$key") { NexoSettingsSmallTitle(title) }
    if (glass) {
        item("group-card:$key") {
            SkillCard {
                recipes.forEachIndexed { index, recipe ->
                    if (index > 0) SkillDivider(inset = 58.dp)
                    MemorySkillRecipeRow(recipe = recipe, onOpen = onOpen)
                }
            }
        }
    } else {
        itemsIndexed(recipes, key = { _, recipe -> "skill:${recipe.id}" }) { index, recipe ->
            NexoPreferenceGroupItem(isFirst = index == 0, isLast = index == recipes.lastIndex) {
                MemorySkillRecipeRow(recipe = recipe, onOpen = onOpen)
            }
        }
    }
}

@Composable
private fun MemorySkillRecipeRow(
    recipe: SkillRecipe,
    onOpen: (String) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val sources by produceState<Result<Int>?>(null, recipe.id, recipe.updatedAt) {
        value = null
        value = loadSkillData { SkillEvolution.evidenceForDraft(context, recipe).size }
    }
    val sourceLabel = when {
        sources == null -> "正在读取验证来源"
        sources?.isFailure == true -> "验证来源暂不可读"
        else -> sourceCountLabel(sources?.getOrNull() ?: 0, recipe)
    }
    DetailListRow(
        title = recipe.title,
        preview = recipe.description.ifBlank { null },
        subtitle = "${memorySkillState(recipe)} · $sourceLabel",
        icon = if (recipe.state == "conflict") NexoIcons.Warning else NexoIcons.AutoAwesome,
        tone = if (recipe.state == "conflict") NexoIconTone.RISK else NexoIconTone.MEMORY,
        value = versionLabel(recipe),
        onClick = { onOpen(recipe.id) },
    )
}

private data class SkillInspection(
    val sources: List<SkillExperience>,
    val versions: List<SkillRecipeVersion>,
    val eligibleSources: Int,
)

@Composable
private fun MemorySkillRecipeDetail(recipe: SkillRecipe, recipes: List<SkillRecipe>, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val dao = remember(context) { LearningDatabase.get(context).skillEvolutionDao() }
    var retry by remember { mutableIntStateOf(0) }
    val inspection = key(recipe.updatedAt, retry) {
        produceState<Result<SkillInspection>?>(null) {
            value = loadSkillData {
                SkillInspection(dao.evidence(recipe.id), dao.versions(recipe.id), SkillEvolution.evidenceForDraft(context, recipe).size)
            }
        }.value
    }
    val loaded = inspection?.getOrNull()
    var showBody by rememberSaveable { mutableStateOf(false) }
    var showProof by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable(recipe.updatedAt) { mutableStateOf(false) }
    var body by rememberSaveable(recipe.updatedAt) { mutableStateOf(recipe.body) }
    var selectedVersion by rememberSaveable(recipe.updatedAt) { mutableStateOf<Int?>(null) }
    var showDiffSheet by remember { mutableStateOf(false) }
    var detailDiffRefresh by remember { mutableIntStateOf(0) }
    val detailDrafts by produceState<List<SkillEvolutionDiffDraft>>(emptyList(), recipe.id, recipe.updatedAt, detailDiffRefresh) {
        value = withContext(Dispatchers.IO) { SkillEvolution.pendingDiffDrafts(context, recipe.id) }
    }
    val immutableVersions by produceState<List<SkillImmutableVersion>>(emptyList(), recipe.id, recipe.updatedAt, detailDiffRefresh) {
        value = withContext(Dispatchers.IO) { SkillEvolution.immutableVersions(context, recipe.id) }
    }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var awaitingRevision by remember { mutableStateOf<Long?>(null) }
    val actionsEnabled = !busy && awaitingRevision != recipe.updatedAt
    val publishable = recipe.state !in inactiveSkillStates && recipe.state != "locked" &&
        loaded != null && loaded.eligibleSources >= SkillEvolution.evidenceRequired(recipe)
    val canEdit = recipe.state !in inactiveSkillStates && recipe.state != "locked"
    val publishLabel = when {
        recipe.state == "paused" && recipe.version > 0 -> "重新启用"
        recipe.version == 0 -> "启用 Skill"
        else -> "发布更新"
    }
    val canPause = recipe.state !in inactiveSkillStates && recipe.state != "paused"
    val canLock = recipe.version > 0 && recipe.state in setOf("active", "locked")
    val canReject = recipe.version == 0 && recipe.state !in inactiveSkillStates
    val mergeTargets = remember(recipe, recipes) {
        if (!canReject || recipe.state == "user_draft") emptyList()
        else recipes.filter { target ->
            target.id != recipe.id && target.scope == recipe.scope &&
                target.tools.lines().toSet() == recipe.tools.lines().toSet() &&
                target.state !in inactiveSkillStates && target.state !in setOf("locked", "user_draft")
        }
    }
    val version = loaded?.versions?.firstOrNull { it.version == selectedVersion }
    val returnToList = { if (!busy) onBack() }
    EntryBackHandler(onBack = returnToList)

    fun action(block: suspend () -> String) {
        if (!actionsEnabled || busy) return
        busy = true
        scope.launch {
            try {
                message = withContext(Dispatchers.IO) { block() }
                awaitingRevision = recipe.updatedAt
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = failure.message ?: "操作未完成，请重试"
                retry++
            } finally {
                busy = false
            }
        }
    }

    MiuixScaffoldPage(
        title = "Skill 详情",
        onBack = returnToList,
        compactTitle = true,
        overlay = {
            if (showDiffSheet) {
                SkillEvolutionDiffSheet(
                    show = true,
                    skillTitle = recipe.title,
                    draft = detailDrafts.firstOrNull(),
                    versions = immutableVersions,
                    busy = busy,
                    onAdoptDraft = { draft ->
                        if (busy) return@SkillEvolutionDiffSheet
                        busy = true
                        scope.launch {
                            try {
                                val res = SkillEvolution.adoptDiffDraft(context, draft.draftId)
                                message = res.message
                                detailDiffRefresh++
                                if (res.ok) showDiffSheet = false
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                message = failure.message ?: "采纳失败，请重试"
                            } finally {
                                busy = false
                            }
                        }
                    },
                    onDismissDraft = { draft ->
                        if (busy) return@SkillEvolutionDiffSheet
                        message = SkillEvolution.dismissDiffDraft(context, draft.draftId).message
                        detailDiffRefresh++
                        if (detailDrafts.size <= 1) showDiffSheet = false
                    },
                    onRollbackVersion = { ver ->
                        if (busy) return@SkillEvolutionDiffSheet
                        busy = true
                        scope.launch {
                            try {
                                val res = SkillEvolution.rollbackImmutableVersion(context, recipe.id, ver.version)
                                message = res.message
                                detailDiffRefresh++
                                if (res.ok) showDiffSheet = false
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                message = failure.message ?: "回滚失败，请重试"
                            } finally {
                                busy = false
                            }
                        }
                    },
                    onDismissRequest = { showDiffSheet = false },
                )
            }
            if (version != null) {
                val restoreAllowed = canRestore(recipe, version.version)
                NexoWindowDialog(
                    show = true,
                    title = "版本 v${version.version}",
                    onDismissRequest = { selectedVersion = null },
                ) {
                    Column(Modifier.heightIn(max = 270.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (version.description.isNotBlank()) Text(version.description, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                        SelectionContainer { Text(version.body, style = MiuixTheme.textStyles.body2) }
                    }
                    if (restoreAllowed) {
                        Text("恢复会生成新版本，保留历史。", Modifier.padding(vertical = 8.dp), style = MiuixTheme.textStyles.body2)
                        MiuixDialogActions(
                            confirmText = "恢复为新版本",
                            cancelText = "关闭",
                            confirmEnabled = actionsEnabled,
                            onCancel = { selectedVersion = null },
                            onConfirm = {
                                selectedVersion = null
                                action { SkillEvolution.restoreVersion(context, recipe.id, recipe.updatedAt, version.version) }
                            },
                        )
                    } else {
                        NexoTextButton("关闭", onClick = { selectedVersion = null }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                    }
                }
            }
        },
    ) {
        item("overview") {
            SkillCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = recipe.title,
                            style = MiuixTheme.textStyles.title2,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        NexoStatusPill(
                            text = memorySkillState(recipe),
                            tone = when (recipe.state) {
                                "conflict" -> NexoStatusTone.Danger
                                "active", "butler_approved", "update_butler_approved" -> NexoStatusTone.Positive
                                else -> NexoStatusTone.Neutral
                            },
                        )
                    }
                    Text(recipe.description.ifBlank { "暂无用途说明" }, style = MiuixTheme.textStyles.body1)
                    Text(
                        text = "${versionLabel(recipe)} · ${skillScopeLabel(recipe.scope)}",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (publishable && !editing) {
                        SkillPrimaryAction(publishLabel, actionsEnabled) {
                            action { SkillEvolution.publish(context, recipe.id, recipe.updatedAt, recipe.body) }
                        }
                    } else if (recipe.state == "paused" && loaded != null && !publishable) {
                        Text(
                            text = "符合发布条件后可重新启用。",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        message?.let { item("detail-message") { SkillMessage(it) } }
        item("body") {
            SkillCard {
                DetailListRow(
                    title = "技能正文",
                    icon = NexoIcons.Description,
                    tone = NexoIconTone.MEMORY,
                    value = if (showBody) "收起" else "展开",
                    onClick = { if (!editing) showBody = !showBody },
                )
                if (showBody) {
                    SkillDivider(inset = 16.dp)
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (editing && canEdit) {
                            NexoTextField(
                                value = body,
                                onValueChange = { body = it },
                                label = "技能正文",
                                minLines = 5,
                                maxLines = 14,
                                enabled = actionsEnabled,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            SkillPrimaryAction(publishLabel, actionsEnabled && publishable && body.isNotBlank()) {
                                action { SkillEvolution.publish(context, recipe.id, recipe.updatedAt, body) }
                            }
                            NexoTextButton("放弃修改", enabled = actionsEnabled, onClick = { body = recipe.body; editing = false })
                        } else {
                            SelectionContainer { Text(recipe.body.ifBlank { "暂无正文" }, style = MiuixTheme.textStyles.body2) }
                            if (publishable) NexoTextButton("编辑后发布", enabled = actionsEnabled, onClick = { editing = true })
                        }
                    }
                }
            }
        }
        item("proof") {
            val summary = when {
                inspection == null -> "正在读取验证来源"
                loaded == null -> "验证来源读取失败"
                else -> sourceCountLabel(loaded.eligibleSources, recipe)
            }
            SkillCard {
                DetailListRow(
                    title = "验证与来源",
                    subtitle = summary,
                    icon = NexoIcons.MirroredFactCheck,
                    tone = NexoIconTone.MEMORY,
                    value = if (showProof) "收起" else "展开",
                    onClick = { showProof = !showProof },
                )
                if (showProof) {
                    SkillDivider(inset = 16.dp)
                    when {
                        inspection?.isFailure == true -> NexoTextButton("重试", modifier = Modifier.padding(12.dp), onClick = { retry++ })
                        loaded != null -> SkillProofContent(recipe, loaded.sources)
                    }
                }
            }
        }
        item("versions") {
            SkillCard {
                SkillImmutableHistoryEntryRow(
                    pendingDraftCount = detailDrafts.size,
                    versionCount = immutableVersions.size,
                    onClick = { showDiffSheet = true },
                )
                SkillDivider(inset = 58.dp)
                DetailListRow(
                    title = "版本记录",
                    icon = NexoIcons.History,
                    tone = NexoIconTone.MEMORY,
                    value = loaded?.versions?.size?.takeIf { it > 0 }?.let { "${it} 个版本" },
                    showChevron = false,
                )
                when {
                    inspection == null -> SkillCaption("正在读取版本")
                    loaded == null -> NexoTextButton("重试", modifier = Modifier.padding(12.dp), onClick = { retry++ })
                    loaded.versions.isEmpty() -> SkillCaption("暂无历史版本")
                    else -> loaded.versions.forEach { entry ->
                        val isCurrent = entry.version == recipe.version
                        val badgeTone = if (isCurrent) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
                        SkillDivider(inset = 58.dp)
                        DetailListRow(
                            title = "v${entry.version}",
                            subtitle = entry.description.ifBlank { null },
                            leading = {
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .background(
                                            color = badgeTone.copy(alpha = if (isCurrent) 0.14f else 0.08f),
                                            shape = smoothShape(8.dp),
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "${entry.version}",
                                        style = MiuixTheme.textStyles.footnote1,
                                        fontWeight = FontWeight.SemiBold,
                                        color = badgeTone,
                                    )
                                }
                            },
                            value = if (isCurrent) "当前" else null,
                            enabled = !busy,
                            onClick = { selectedVersion = entry.version },
                        )
                    }
                }
            }
        }
        if (canPause || canLock || canReject || mergeTargets.isNotEmpty()) item("manage") {
            NexoSettingsSmallTitle("管理")
            SkillCard {
                if (canLock) {
                    val locked = recipe.state == "locked"
                    SkillActionRow(if (locked) "解锁版本" else "锁定当前版本", if (locked) NexoIcons.LockOpen else NexoIcons.Lock, actionsEnabled) {
                        action { SkillEvolution.setLocked(context, recipe.id, recipe.updatedAt, !locked) }
                    }
                }
                if (canPause) {
                    SkillActionRow("暂停 Skill", NexoIcons.PauseCircleOutline, actionsEnabled) {
                        action { SkillEvolution.pause(context, recipe.id, recipe.updatedAt); "已暂停" }
                    }
                }
                if (mergeTargets.isNotEmpty()) {
                    NexoSettingsDropdownPreference(
                        title = "合并重复候选",
                        items = listOf("选择目标 Skill") + mergeTargets.map { it.title },
                        selectedIndex = 0,
                        enabled = actionsEnabled,
                        onSelectedIndexChange = { index ->
                            mergeTargets.getOrNull(index - 1)?.let { target ->
                                action { SkillEvolution.merge(context, recipe.id, target.id, recipe.updatedAt); "已合并到 ${target.title}" }
                            }
                        },
                    )
                }
                if (canReject) SkillActionRow("拒绝候选", NexoIcons.Block, actionsEnabled, NexoIconTone.RISK) {
                    action { SkillEvolution.reject(context, recipe.id, recipe.updatedAt); "已拒绝" }
                }
            }
        }
    }
}

@Composable
private fun SkillProofContent(recipe: SkillRecipe, sources: List<SkillExperience>) {
    val recipeTools = recipe.tools.lines().map(String::trim).filter(String::isNotEmpty).distinct()
    if (recipeTools.isEmpty()) SkillCaption("文字指引，无已验证工具")
    else recipeTools.forEach { name ->
        DetailListRow(toolDisplayName(name), icon = iconForTool(name), tone = NexoIconTone.TOOL)
    }
    if (sources.isEmpty()) SkillCaption("暂无来源记录")
    else {
        SkillCaption("来源记录 · ${sources.size} 条" + if (sources.size > 20) "（最近 20 条）" else "")
        sources.take(20).forEach { source ->
            val proof = runCatching { JSONObject(source.digest) }.getOrNull()
            val sourceRun = proof?.optString("context_run").orEmpty()
            val label = when (source.state) {
                "accepted" -> when {
                    sourceRun.isNotBlank() -> "原任务有工具回执"
                    SkillEvolution.isUserDraft(source) -> "用户要求生成"
                    else -> "成功执行证据"
                }
                "used_success" -> "调用后完成"
                "used_failure" -> "调用后未完成"
                else -> "来源记录"
            }
            val receipt = proof?.optJSONArray("context_tools")
            val tools = receipt?.let { array -> (0 until array.length()).map { array.optString(it) }.filter(String::isNotBlank) }.orEmpty()
            SkillDivider(inset = 14.dp)
            DetailListRow(
                title = label,
                preview = proof?.optString("task").orEmpty().ifBlank { source.detail }.ifBlank { null },
                subtitle = if (tools.isEmpty()) sourceRun.ifBlank { source.runId } else tools.map { toolDisplayName(it) }.joinToString("、"),
                icon = NexoIcons.MirroredReceiptLong,
                tone = NexoIconTone.MEMORY,
            )
        }
        SkillCaption("原任务回执不代表 Skill 已试跑，也不授予权限。")
    }
}

@Composable
private fun SkillPrimaryAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    NexoTextButton(
        text = label,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.textButtonColors(color = MiuixTheme.colorScheme.primary),
        onClick = onClick,
    )
}

@Composable
private fun SkillActionRow(title: String, icon: ImageVector, enabled: Boolean, tone: NexoIconTone = NexoIconTone.MEMORY, onClick: () -> Unit) {
    DetailListRow(title, icon = icon, tone = tone, enabled = enabled, onClick = onClick)
}

@Composable
private fun SkillCard(content: @Composable ColumnScope.() -> Unit) {
    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        insideMargin = PaddingValues(0.dp),
        content = content,
    )
}

@Composable
private fun SkillDivider(inset: Dp = 0.dp) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = inset, end = 16.dp)
            .height(0.5.dp)
            .background(MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.55f)),
    )
}

@Composable
private fun SkillCaption(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        style = MiuixTheme.textStyles.body2,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}

@Composable
private fun SkillMessage(text: String) {
    SkillCard { Text(text, Modifier.padding(14.dp), style = MiuixTheme.textStyles.body2) }
}

private fun sourceCountLabel(count: Int, recipe: SkillRecipe): String = when {
    recipe.state == "user_draft" -> "文字草稿，未验证工具"
    recipe.version > 0 && recipe.state in setOf("active", "locked") && count == 0 -> "已发布 · 可查看来源"
    else -> "合格来源 $count / ${SkillEvolution.evidenceRequired(recipe)}"
}

private fun versionLabel(recipe: SkillRecipe): String = if (recipe.version > 0) "v${recipe.version}" else "未发布"

private fun memorySkillState(recipe: SkillRecipe): String = when (recipe.state) {
    "user_draft" -> "草稿"
    "review" -> "验证中"
    "butler_approved" -> "已验证"
    "update_collecting" -> "积累更新"
    "update_review" -> "验证更新"
    "update_butler_approved" -> "更新已验证"
    "update_rejected" -> "更新未通过"
    "active" -> "已启用"
    "locked" -> "已锁定"
    "paused" -> "已暂停"
    "conflict" -> "版本冲突 · 已停用"
    "rejected" -> "已拒绝"
    "merged" -> "已合并"
    else -> "积累中"
}

private fun canRestore(recipe: SkillRecipe, version: Int): Boolean =
    version in 1 until recipe.version && recipe.state !in inactiveSkillStates && recipe.state != "paused"

private suspend fun <T> loadSkillData(read: suspend () -> T): Result<T> = try {
    Result.success(withContext(Dispatchers.IO) { read() })
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}
