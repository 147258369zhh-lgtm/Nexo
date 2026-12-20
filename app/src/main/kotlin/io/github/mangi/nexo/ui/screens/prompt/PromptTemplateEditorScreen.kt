package io.github.mangi.nexo.ui.screens.prompt

import io.github.mangi.nexo.agent.prompt.writePromptExportText
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.prompt.PromptAnalysisReport
import io.github.mangi.nexo.agent.prompt.PromptBlock
import io.github.mangi.nexo.agent.prompt.PromptBlockPosition
import io.github.mangi.nexo.agent.prompt.PromptComposition
import io.github.mangi.nexo.agent.prompt.PromptPresetResources
import io.github.mangi.nexo.agent.prompt.PromptTemplateStore
import io.github.mangi.nexo.agent.prompt.PromptIssueLevel
import io.github.mangi.nexo.agent.prompt.PromptModuleMeta
import io.github.mangi.nexo.agent.prompt.PromptModulePackCodec
import io.github.mangi.nexo.agent.prompt.PromptStage
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

private val PromptBlocksSaver = Saver<MutableState<List<PromptBlock>>, String>(
    save = { state -> JSONArray(state.value.map(PromptBlock::toJson)).toString() },
    restore = { raw ->
        val restored = runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let(PromptBlock::fromJson)
            }
        }.getOrDefault(emptyList())
        mutableStateOf(restored)
    },
)

private val PromptModuleMetaSaver = Saver<MutableState<PromptModuleMeta>, String>(
    save = { state -> state.value.toJson().toString() },
    restore = { raw ->
        val restored = runCatching { PromptModuleMeta.fromJson(JSONObject(raw)) }
            .getOrDefault(PromptModuleMeta())
        mutableStateOf(restored)
    },
)

private val PresetSaver = Saver<MutableState<PromptPresetResources>, String>(
    save = { it.value.json().toString() },
    restore = { mutableStateOf(PromptPresetResources.fromJson(JSONObject(it))) },
)

private val CompositionSaver = Saver<MutableState<PromptComposition?>, String>(
    save = { it.value?.json()?.toString().orEmpty() },
    restore = { mutableStateOf(PromptComposition.fromJson(if (it.isBlank()) null else JSONObject(it))) },
)

@Composable
internal fun PromptTemplateEditorScreen(
    template: PromptTemplate,
    store: PromptInjectionUiStore,
    onBack: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val baselineBlocks = remember(template.id, template.blocks) {
        template.blocks.sortedWith(PromptTemplate.BLOCK_ORDER)
    }
    var name by rememberSaveable(template.id) { mutableStateOf(template.name) }
    var description by rememberSaveable(template.id) { mutableStateOf(template.description) }
    var enabled by rememberSaveable(template.id) { mutableStateOf(template.enabled) }
    var rawMode by rememberSaveable(template.id) { mutableStateOf(template.rawMode) }
    var module by rememberSaveable(template.id, saver = PromptModuleMetaSaver) { mutableStateOf(template.module) }
    var blocks by rememberSaveable(template.id, saver = PromptBlocksSaver) { mutableStateOf(baselineBlocks) }
    var preset by rememberSaveable(template.id, saver = PresetSaver) { mutableStateOf(template.preset) }
    var composition by rememberSaveable(template.id, saver = CompositionSaver) { mutableStateOf(template.composition) }
    var error by rememberSaveable(template.id) { mutableStateOf<String?>(null) }
    var saving by remember(template.id) { mutableStateOf(false) }
    var showDiscard by rememberSaveable(template.id) { mutableStateOf(false) }
    var selectedTab by rememberSaveable(template.id) { mutableIntStateOf(0) }
    val metadataListState = rememberLazyListState()
    val blocksListState = rememberLazyListState()
    val regexListState = rememberLazyListState()
    val compositionListState = rememberLazyListState()
    val setBlocks: (List<PromptBlock>) -> Unit = { next -> blocks = next }

    val buildDraft: () -> PromptTemplate = {
        val normalized = blocks.mapIndexed { index, block ->
            block.copy(
                title = block.title.trim().take(PromptTemplateStore.MAX_BLOCK_TITLE_CHARS),
                content = block.content.trim().take(PromptTemplateStore.MAX_BLOCK_CHARS),
                order = index * 10,
            )
        }
        template.copy(
            name = name.trim().take(PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS),
            description = description.trim().take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            enabled = enabled,
            rawMode = rawMode,
            blocks = normalized,
            module = module.normalized(),
            preset = preset,
            composition = composition?.normalized(normalized),
        )
    }
    val exportModuleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            val draft = buildDraft()
            scope.launch {
                val res = runCatching {
                    val raw = withContext(Dispatchers.IO) { PromptModulePackCodec.exportModuleJson(draft) }
                    writePromptExportText(context, uri, raw)
                }
                if (res.isSuccess) {
                    store.report("已导出模型模组 JSON：${draft.name.ifBlank { "未命名模组" }}")
                } else {
                    error = "导出模组失败，请重试"
                }
            }
        }
    }

    val dirty = name != template.name || description != template.description ||
        enabled != template.enabled || rawMode != template.rawMode ||
        module != template.module || blocks != baselineBlocks || composition != template.composition || preset != template.preset
    val analysis: PromptAnalysisReport = remember(name, description, enabled, rawMode, module, blocks, composition, preset) {
        store.analyzeTemplate(buildDraft())
    }
    val nameRequired = stringResource(R.string.prompt_injection_name_required)
    val saveFailed = stringResource(R.string.prompt_injection_save_failed)
    val saveSuccess = stringResource(R.string.prompt_injection_save_success)
    val requestBack: () -> Unit = {
        if (dirty && !saving) showDiscard = true else if (!saving) onBack()
    }
    val save: () -> Unit = {
        if (!saving) {
            if (name.isBlank()) {
                error = nameRequired
            } else {
                error = null
                saving = true
                val next = buildDraft()
                scope.launch {
                    val succeeded = store.saveTemplate(next)
                    saving = false
                    if (succeeded) {
                        val warning = store.status?.takeIf(String::isNotBlank)
                        store.report(if (warning != null) "$saveSuccess（注意：$warning）" else saveSuccess)
                        onSaved()
                    } else {
                        error = store.validationError ?: saveFailed
                    }
                }
            }
        }
    }

    EntryBackHandler { requestBack() }
    MiuixScaffoldPage(
        title = if (template.name.isBlank()) {
            stringResource(R.string.prompt_injection_new)
        } else {
            stringResource(R.string.prompt_injection_edit_template)
        },
        onBack = requestBack,
        listState = when (selectedTab) {
            1 -> blocksListState
            2 -> regexListState
            3 -> compositionListState
            else -> metadataListState
        },
        aboveContent = {
            NexoSettingsTabs(
                tabs = listOf(
                    stringResource(R.string.prompt_injection_template_info),
                    stringResource(R.string.prompt_injection_blocks),
                    "正则 (${module.regexRules.size})",
                    "积木编排",
                ),
                selectedTab = selectedTab,
                onTabSelected = { selectedTab = it },
            )
        },
        actions = {
            TextButton(
                text = if (saving) stringResource(R.string.prompt_injection_saving) else stringResource(R.string.prompt_injection_save),
                enabled = !saving && name.isNotBlank(),
                onClick = save,
            )
        },
    ) {
        error?.let { message ->
            item(key = "editor_error") {
                PromptInlineStatus(
                    text = message,
                    isError = true,
                    modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp),
                )
            }
        }
        if (selectedTab == 0) {
            item(key = "editor_meta") {
                Column {
                    SmallTitle(stringResource(R.string.prompt_injection_template_info))
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                        insideMargin = PaddingValues(0.dp),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                TextField(
                                    value = name,
                                    onValueChange = {
                                        name = it.take(PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS)
                                        error = null
                                    },
                                    label = stringResource(R.string.prompt_injection_name),
                                    useLabelAsPlaceholder = true,
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                TextField(
                                    value = description,
                                    onValueChange = { description = it.take(PromptTemplateStore.MAX_DESCRIPTION_CHARS) },
                                    label = stringResource(R.string.prompt_injection_description),
                                    useLabelAsPlaceholder = true,
                                    minLines = 2,
                                    maxLines = 4,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            SwitchPreference(
                                title = stringResource(R.string.prompt_injection_template_enabled),
                                summary = stringResource(R.string.prompt_injection_template_enabled_summary),
                                checked = enabled,
                                onCheckedChange = { enabled = it },
                            )
                            SwitchPreference(
                                title = "原生直注模式（去除包装标签）",
                                summary = "直接发送原始指令文本，不包裹 <nexo_prompt_template> 标签并保留未展开宏",
                                checked = rawMode,
                                onCheckedChange = { rawMode = it },
                            )
                            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.prompt_injection_editor_stats,
                                        blocks.size,
                                        promptCount(blocks.filter(PromptBlock::enabled).sumOf { it.content.length }),
                                    ),
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                PromptEditorAnalysis(analysis)
                            }
                        }
                    }
                }
            }
            item(key = "editor_preset") {
                PromptPresetResourcesEditor(value = preset, onChange = { preset = it })
            }
            item(key = "editor_module_meta") {
                PromptModuleMetaCard(
                    templateId = template.id,
                    module = module,
                    providers = store.providers,
                    onChange = { module = it },
                    onExportModuleJson = {
                        val safe = name.trim().ifBlank { "module" }
                            .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-")
                            .take(60)
                        exportModuleLauncher.launch("nexo-module-$safe.json")
                    },
                )
            }
        }
        if (selectedTab == 3) {
            promptCompositionEditor(
                draft = buildDraft(),
                store = store,
                state = compositionListState,
                horizontal = pageHorizontal,
                onComposition = { composition = it },
                onEnabled = { id, on -> blocks = blocks.map { if (it.id == id) it.copy(enabled = on) else it } },
                onEdit = { id ->
                    selectedTab = 1
                    val index = blocks.indexOfFirst { it.id == id }
                    if (index >= 0) scope.launch { blocksListState.scrollToItem(index + 1) }
                },
                onAdd = { position ->
                    val newBlock = PromptBlock(title = "", content = "", position = position, order = blocks.size * 10)
                    blocks = blocks + newBlock
                    composition = (composition ?: PromptComposition()).normalized(blocks)
                    selectedTab = 1
                    scope.launch { blocksListState.scrollToItem(blocks.size) }
                },
            )
        }
        if (selectedTab == 2) {
            item(key = "editor_regex_header") {
                Column {
                    SmallTitle("正则变换管线（兼容 SillyTavern regex_scripts）")
                    PromptSectionNote("在用户输入、模型输出、工具结果环节自动执行正则清洗或替换，支持 /pattern/gi 与 \$1 捕获组。")
                }
            }
            module.regexRules.forEachIndexed { idx, rule ->
                item(key = "editor_regex_${rule.id}") {
                    PromptRegexRuleCard(
                        index = idx,
                        rule = rule,
                        onChange = { updated ->
                            val next = module.regexRules.toMutableList().also { it[idx] = updated }
                            module = module.copy(regexRules = next)
                        },
                        onDelete = {
                            module = module.copy(regexRules = module.regexRules.filterNot { it.id == rule.id })
                        },
                    )
                }
            }
            item(key = "editor_add_regex") {
                TextButton(
                    text = "+ 新增正则变换规则",
                    onClick = {
                        module = module.copy(regexRules = module.regexRules + newEmptyRegexRule())
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
                )
            }
        }
        if (selectedTab == 1) {
            item(key = "editor_blocks_header") {
                Column {
                    SmallTitle(stringResource(R.string.prompt_injection_blocks))
                    PromptSectionNote(stringResource(R.string.prompt_injection_blocks_note))
                }
            }
            blocks.forEachIndexed { index, block ->
                item(key = "editor_block_${block.id}") {
                    PromptBlockEditor(
                        index = index,
                        block = block,
                        initiallyExpanded = index == 0 || blocks.size <= 2,
                        canMoveUp = index > 0,
                        canMoveDown = index < blocks.lastIndex,
                        onChange = { updated ->
                            setBlocks(blocks.toMutableList().also { it[index] = updated })
                        },
                        onMoveUp = {
                            if (index > 0) {
                                setBlocks(blocks.toMutableList().also {
                                    val previous = it[index - 1]
                                    it[index - 1] = it[index]
                                    it[index] = previous
                                })
                            }
                        },
                        onMoveDown = {
                            if (index < blocks.lastIndex) {
                                setBlocks(blocks.toMutableList().also {
                                    val next = it[index + 1]
                                    it[index + 1] = it[index]
                                    it[index] = next
                                })
                            }
                        },
                        onDelete = { setBlocks(blocks.filterNot { it.id == block.id }) },
                    )
                }
            }
            item(key = "editor_add_block") {
                TextButton(
                    text = stringResource(R.string.prompt_injection_add_block),
                    onClick = {
                        setBlocks(
                            blocks + PromptBlock(
                                id = UUID.randomUUID().toString(),
                                title = "",
                                content = "",
                                order = blocks.size * 10,
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
                )
            }
        }
    }

    if (showDiscard) {
        WindowDialog(
            show = true,
            title = stringResource(R.string.prompt_injection_discard_title),
            summary = stringResource(R.string.prompt_injection_discard_body),
            onDismissRequest = { showDiscard = false },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.prompt_injection_discard),
                destructive = true,
                onCancel = { showDiscard = false },
                onConfirm = {
                    showDiscard = false
                    onBack()
                },
            )
        }
    }
}

@Composable
private fun PromptEditorAnalysis(report: PromptAnalysisReport) {
    val visible = (report.errors + report.warnings + report.issues.filter { it.level == PromptIssueLevel.INFO })
        .distinctBy { it.code to it.message }
        .take(4)
    if (visible.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        visible.forEach { issue ->
            val color = when (issue.level) {
                PromptIssueLevel.ERROR -> MiuixTheme.colorScheme.error
                PromptIssueLevel.WARNING -> StatusWarning
                PromptIssueLevel.INFO -> MiuixTheme.colorScheme.onSurfaceVariantSummary
            }
            Text(
                text = issue.message,
                style = MiuixTheme.textStyles.footnote2,
                color = color,
            )
        }
    }
}

@Composable
private fun PromptBlockEditor(
    index: Int,
    block: PromptBlock,
    initiallyExpanded: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onChange: (PromptBlock) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val colors = MiuixTheme.colorScheme
    var expanded by rememberSaveable(block.id) { mutableStateOf(initiallyExpanded) }
    var triggersExpanded by rememberSaveable(block.id) {
        mutableStateOf(block.stages.isNotEmpty() || block.trigger.keywords.isNotEmpty())
    }
    val chevron by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(160),
        label = "block-chevron",
    )
    val positions = PromptBlockPosition.entries
    val positionLabel = if (block.position == PromptBlockPosition.HISTORY_DEPTH) {
        "${block.position.label} (@${block.depth})"
    } else {
        block.position.label
    }
    val triggerSummary = remember(block.stages, block.trigger.keywords) {
        val stagePart = if (block.stages.isEmpty()) "全部阶段" else block.stages.joinToString("·") { it.title }
        val kwPart = if (block.trigger.keywords.isEmpty()) "始终触发" else "${block.trigger.keywords.size} 个关键词"
        "$stagePart · $kwPart"
    }

    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Collapsible header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PromptPill(
                    text = stringResource(R.string.prompt_injection_block_number, index + 1),
                    tone = if (block.enabled) PromptPillTone.Accent else PromptPillTone.Neutral,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = block.title.ifBlank { positionLabel },
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "$positionLabel · ${promptCount(block.content.length)} 字",
                        style = MiuixTheme.textStyles.footnote2,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = block.enabled,
                    onCheckedChange = { onChange(block.copy(enabled = it)) },
                )
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = colors.onSurfaceVariantSummary,
                    modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = chevron },
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(170)) + fadeIn(tween(140)),
                exit = shrinkVertically(tween(150)) + fadeOut(tween(120)),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    NexoSettingsDropdownPreference(
                        title = stringResource(R.string.prompt_injection_position),
                        summary = positionLabel,
                        items = positions.map { it.label },
                        selectedIndex = positions.indexOf(block.position).coerceAtLeast(0),
                        onSelectedIndexChange = { idx ->
                            val pos = positions.getOrNull(idx) ?: return@NexoSettingsDropdownPreference
                            onChange(block.copy(position = pos))
                        },
                    )
                    PromptBlockRoleDropdown(block = block, onChange = onChange)
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TextField(
                            value = block.title,
                            onValueChange = { onChange(block.copy(title = it.take(PromptTemplateStore.MAX_BLOCK_TITLE_CHARS))) },
                            label = stringResource(R.string.prompt_injection_block_title),
                            useLabelAsPlaceholder = true,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (block.position == PromptBlockPosition.HISTORY_DEPTH) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.surfaceContainerHigh.copy(alpha = 0.5f))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "注入深度 @${block.depth}（距末尾 ${block.depth} 条）",
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = colors.onSurface,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        TextButton(
                                            text = "-1",
                                            enabled = block.depth > 0,
                                            onClick = { onChange(block.copy(depth = (block.depth - 1).coerceAtLeast(0))) },
                                        )
                                        TextButton(
                                            text = "+1",
                                            enabled = block.depth < PromptBlock.MAX_DEPTH,
                                            onClick = { onChange(block.copy(depth = (block.depth + 1).coerceAtMost(PromptBlock.MAX_DEPTH))) },
                                        )
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(0, 1, 2, 4, 6, 8).forEach { preset ->
                                        NexoChoiceChip(
                                            text = "@$preset",
                                            selected = block.depth == preset,
                                            onClick = { onChange(block.copy(depth = preset)) },
                                        )
                                    }
                                }
                            }
                        } else if (block.position == PromptBlockPosition.ASSISTANT_PREFILL) {
                            Text(
                                text = "以纯助手前缀发送，原生支持 Anthropic、Gemini 与 DeepSeek(prefix:true)；可在「协议与兼容策略」开启自动拼回正文。",
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                        PromptBlockPositionExtras(block = block, onChange = onChange)
                        if (block.position != PromptBlockPosition.DIALOGUE_PAIR) {
                            TextField(
                                value = block.content,
                                onValueChange = { onChange(block.copy(content = it.take(PromptTemplateStore.MAX_BLOCK_CHARS))) },
                                label = stringResource(R.string.prompt_injection_block_content),
                                useLabelAsPlaceholder = true,
                                minLines = 4,
                                maxLines = 14,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        // Collapsible triggers & stages sub-section
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.surfaceContainerHigh.copy(alpha = 0.42f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { triggersExpanded = !triggersExpanded }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = "触发条件与生效阶段",
                                        style = MiuixTheme.textStyles.footnote1,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.onSurface,
                                    )
                                    Text(
                                        text = triggerSummary,
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = colors.onSurfaceVariantSummary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = if (triggersExpanded) "收起" else "展开",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = colors.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            AnimatedVisibility(visible = triggersExpanded) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = "生效阶段（空选为全部阶段）",
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = colors.onSurfaceVariantSummary,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        NexoChoiceChip(
                                            text = "全部阶段",
                                            selected = block.stages.isEmpty(),
                                            onClick = { onChange(block.copy(stages = emptySet())) },
                                        )
                                        PromptStage.entries
                                            .filter { it != PromptStage.AUTO && it != PromptStage.UNSUPPORTED }
                                            .forEach { stage ->
                                                NexoChoiceChip(
                                                    text = stage.title,
                                                    selected = stage in block.stages,
                                                    onClick = {
                                                        val nextStages = if (stage in block.stages) {
                                                            block.stages - stage
                                                        } else {
                                                            block.stages + stage
                                                        }
                                                        onChange(block.copy(stages = nextStages))
                                                    },
                                                )
                                            }
                                    }
                                    PromptBlockTriggerInputs(block = block, onChange = onChange)
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.prompt_injection_char_count, promptCount(block.content.length)),
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceVariantSummary,
                            )
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = onMoveUp, enabled = canMoveUp) {
                                Icon(Icons.Rounded.ArrowUpward, contentDescription = stringResource(R.string.prompt_injection_move_up))
                            }
                            IconButton(onClick = onMoveDown, enabled = canMoveDown) {
                                Icon(Icons.Rounded.ArrowDownward, contentDescription = stringResource(R.string.prompt_injection_move_down))
                            }
                            IconButton(onClick = onDelete) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = stringResource(R.string.prompt_injection_remove_block),
                                    tint = colors.error,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
