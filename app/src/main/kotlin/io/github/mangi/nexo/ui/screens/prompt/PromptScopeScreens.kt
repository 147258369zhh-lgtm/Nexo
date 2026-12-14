package io.github.mangi.nexo.ui.screens.prompt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.prompt.PromptInheritance
import io.github.mangi.nexo.agent.prompt.PromptScopeType
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.UnifiedCollapsedModelPickerContent
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelSearchBar
import io.github.mangi.nexo.ui.components.providerBrandLogoRes
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog

@Composable
internal fun PromptScopeTargetsScreen(
    type: PromptScopeType,
    store: PromptInjectionUiStore,
    onBack: () -> Unit,
    onPick: (PromptTarget) -> Unit,
) {
    if (type == PromptScopeType.MODEL) {
        PromptModelScopeTargetsScreen(store = store, onBack = onBack, onPick = onPick)
        return
    }
    val scope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    var query by rememberSaveable(type) { mutableStateOf("") }
    val allTargets = store.targets(type)
    val targets = allTargets.filter { target ->
        query.isBlank() || target.title.contains(query, ignoreCase = true) ||
            target.detail.contains(query, ignoreCase = true)
    }
    val boundCount = allTargets.count { store.bindingFor(it.target) != null }
    val unbindSuccess = stringResource(R.string.prompt_injection_unbind_success)
    val unbindFailed = stringResource(R.string.prompt_injection_unbind_failed)

    EntryBackHandler { onBack() }
    MiuixScaffoldPage(
        title = type.titleText(),
        onBack = onBack,
    ) {
        item(key = "scope_targets_summary") {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.prompt_injection_scope_count, allTargets.size, boundCount),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.prompt_injection_targets_note),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        if (allTargets.size > 6) {
            item(key = "scope_targets_search") {
                UnifiedModelSearchBar(
                    query = query,
                    onQueryChange = { query = it.take(120) },
                    placeholder = stringResource(R.string.prompt_injection_search_targets),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = pageHorizontal, vertical = 4.dp),
                )
            }
        }
        if (targets.isEmpty()) {
            item(key = "scope_targets_empty") {
                PromptEmptyState(
                    title = stringResource(R.string.prompt_injection_no_targets),
                    summary = stringResource(R.string.prompt_injection_no_targets_summary),
                    icon = type.icon(),
                )
            }
        } else {
            item(key = "scope_targets_header") {
                SmallTitle(stringResource(R.string.prompt_injection_choose_target))
            }
            targets.forEach { target ->
                item(key = "scope_target_${target.target.key}") {
                    val binding = store.bindingFor(target.target)
                    val template = store.template(binding?.templateId)
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                        onClick = { onPick(target.target) },
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                PromptIconBadge(type.icon(), tone = type.iconTone())
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = target.title.ifBlank { target.target.primaryId },
                                        style = MiuixTheme.textStyles.body1,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    target.detail.takeIf(String::isNotBlank)?.let { detail ->
                                        Text(
                                            text = detail,
                                            style = MiuixTheme.textStyles.footnote1,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp).padding(top = 2.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (binding != null) {
                                    PromptPill(
                                        text = stringResource(
                                            R.string.prompt_injection_bound_to,
                                            template?.name ?: stringResource(R.string.prompt_injection_missing_template),
                                        ),
                                        tone = PromptPillTone.Accent,
                                        expanded = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    if (!target.enabled) {
                                        PromptPill(
                                            text = stringResource(R.string.prompt_injection_target_disabled),
                                            tone = PromptPillTone.Warning,
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        TextButton(
                                            text = stringResource(R.string.prompt_injection_unbind),
                                            onClick = {
                                                scope.launch {
                                                    store.report(
                                                        if (store.unbind(target.target)) unbindSuccess else unbindFailed,
                                                    )
                                                }
                                            },
                                        )
                                    }
                                } else {
                                    PromptPill(stringResource(R.string.prompt_injection_unbound))
                                    if (!target.enabled) {
                                        PromptPill(
                                            text = stringResource(R.string.prompt_injection_target_disabled),
                                            tone = PromptPillTone.Warning,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Clean collapsed-provider model binding screen for [PromptScopeType.MODEL].
 * Shows existing bindings (including disabled/orphaned targets so they remain removable)
 * above the unified ColorOS-style collapsed-provider picker.
 */
@Composable
private fun PromptModelScopeTargetsScreen(
    store: PromptInjectionUiStore,
    onBack: () -> Unit,
    onPick: (PromptTarget) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val groups = remember(store.providers) { UnifiedModelPickerCatalog.filterUsableGroups(store.providers) }
    val usableModelCount = remember(groups) { groups.sumOf { it.models.size } }
    val providerById = remember(store.providers) { store.providers.associateBy { it.id } }
    val boundTargets = remember(store.config.bindings, store.providers) {
        store.targets(PromptScopeType.MODEL).filter { store.bindingFor(it.target) != null }
    }
    val autoModules = remember(store.config.templates) {
        store.config.templates.filter { it.enabled && it.module.autoMatchModel }
    }
    val unbindSuccess = stringResource(R.string.prompt_injection_unbind_success)
    val unbindFailed = stringResource(R.string.prompt_injection_unbind_failed)

    EntryBackHandler { onBack() }
    MiuixScaffoldPage(
        title = PromptScopeType.MODEL.titleText(),
        onBack = onBack,
    ) {
        item(key = "model_scope_summary") {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = stringResource(R.string.prompt_injection_scope_count, usableModelCount, boundTargets.size),
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (autoModules.isNotEmpty()) {
                            "按服务商折叠展示可用模型，点击即可绑定或替换方案；另有 ${autoModules.size} 个自动匹配模组会在对话时按规则叠加生效。"
                        } else {
                            "按服务商折叠展示可用模型，点击任意模型即可为其单独绑定行为方案。"
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }

        if (boundTargets.isNotEmpty()) {
            item(key = "model_scope_bound_title") {
                SmallTitle("已绑定模型（${boundTargets.size}）")
            }
            boundTargets.forEach { target ->
                item(key = "model_scope_bound_${target.target.key}") {
                    val binding = store.bindingFor(target.target)
                    val template = store.template(binding?.templateId)
                    val provider = providerById[target.target.primaryId]
                    val logoRes = remember(provider) { provider?.let(::providerBrandLogoRes) }
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                        onClick = { onPick(target.target) },
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                UnifiedBrandAvatar(
                                    logoRes = logoRes,
                                    fallbackIcon = Icons.Rounded.Dns,
                                    tint = MiuixTheme.colorScheme.primary,
                                    size = 32.dp,
                                    cornerRadius = 9.dp,
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = target.title.ifBlank { target.target.secondaryId },
                                        style = MiuixTheme.textStyles.body1,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = target.detail.ifBlank { provider?.name ?: target.target.primaryId },
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PromptPill(
                                    text = stringResource(
                                        R.string.prompt_injection_bound_to,
                                        template?.name ?: stringResource(R.string.prompt_injection_missing_template),
                                    ),
                                    tone = PromptPillTone.Accent,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (!target.enabled) {
                                    PromptPill(
                                        text = stringResource(R.string.prompt_injection_target_disabled),
                                        tone = PromptPillTone.Warning,
                                    )
                                }
                                TextButton(
                                    text = stringResource(R.string.prompt_injection_unbind),
                                    onClick = {
                                        scope.launch {
                                            store.report(
                                                if (store.unbind(target.target)) unbindSuccess else unbindFailed,
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "model_scope_picker_title") {
            SmallTitle("选择模型绑定方案")
        }
        if (groups.isEmpty()) {
            item(key = "model_scope_empty") {
                PromptEmptyState(
                    title = "暂无可用模型",
                    summary = "请先在模型提供商中配置并启用至少一个服务商和模型。",
                    icon = PromptScopeType.MODEL.icon(),
                )
            }
        } else {
            item(key = "model_scope_picker") {
                UnifiedCollapsedModelPickerContent(
                    groups = groups,
                    selectedProviderId = null,
                    selectedModelId = null,
                    onSelect = { item ->
                        onPick(PromptTarget.model(item.providerId, item.modelId))
                    },
                    searchPlaceholder = "搜索服务商、上游路线或模型",
                    emptyMessage = "未找到匹配的可用模型",
                    horizontalPadding = pageHorizontal,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 240.dp, max = 580.dp),
                )
            }
        }
    }
}

@Composable
internal fun PromptScopePickerScreen(
    target: PromptTarget,
    store: PromptInjectionUiStore,
    onBack: () -> Unit,
    onBound: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val currentBinding = store.bindingFor(target)
    val currentTemplate = store.template(currentBinding?.templateId)
    var inheritanceName by rememberSaveable(target.key) {
        mutableStateOf(currentBinding?.inheritance?.name ?: PromptInheritance.APPEND.name)
    }
    val inheritance = PromptInheritance.fromWire(inheritanceName)
    val targetLabel = promptTargetLabel(store, target, target.primaryId)
    var pendingReplacement by remember { mutableStateOf<Pair<PromptTemplate, PromptTemplate>?>(null) }
    val templates = store.config.templates.sortedWith(
        compareByDescending<PromptTemplate> { it.enabled }.thenBy { it.name.lowercase() },
    )
    val bindSuccess = stringResource(R.string.prompt_injection_bind_success)
    val bindFailed = stringResource(R.string.prompt_injection_bind_failed)
    val unbindSuccess = stringResource(R.string.prompt_injection_unbind_success)
    val unbindFailed = stringResource(R.string.prompt_injection_unbind_failed)
    val bindNow: (PromptTemplate) -> Unit = { template ->
        scope.launch {
            val succeeded = store.bind(template.id, target, inheritance)
            store.report(if (succeeded) bindSuccess else bindFailed)
            if (succeeded) onBound()
        }
    }

    EntryBackHandler { onBack() }
    MiuixScaffoldPage(
        title = stringResource(R.string.prompt_injection_choose_template),
        onBack = onBack,
    ) {
        item(key = "picker_target") {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PromptKeyValueRow(
                        label = stringResource(R.string.prompt_injection_scope),
                        value = target.type.titleText(),
                    )
                    PromptKeyValueRow(
                        label = stringResource(R.string.prompt_injection_target),
                        value = targetLabel,
                    )
                    PromptKeyValueRow(
                        label = stringResource(R.string.prompt_injection_current_binding),
                        value = currentTemplate?.name ?: stringResource(R.string.prompt_injection_unbound),
                    )
                    Text(
                        text = stringResource(R.string.prompt_injection_picker_note),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        item(key = "picker_inheritance") {
            val entries = PromptInheritance.entries
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                insideMargin = PaddingValues(0.dp),
            ) {
                NexoSettingsDropdownPreference(
                    title = "继承方式",
                    summary = "仅控制模板叠加方式，不会削弱角色卡或真实工具权限边界",
                    items = entries.map { it.title },
                    selectedIndex = entries.indexOf(inheritance).coerceAtLeast(0),
                    onSelectedIndexChange = { idx ->
                        val mode = entries.getOrNull(idx) ?: return@NexoSettingsDropdownPreference
                        inheritanceName = mode.name
                        currentBinding?.let { binding ->
                            scope.launch {
                                store.report(if (store.bind(binding.templateId, target, mode)) "继承方式已应用" else bindFailed)
                            }
                        }
                    },
                )
            }
        }
        if (currentBinding != null) {
            item(key = "picker_unbind") {
                TextButton(
                    text = stringResource(R.string.prompt_injection_unbind),
                    onClick = {
                        scope.launch {
                            val succeeded = store.unbind(target)
                            store.report(if (succeeded) unbindSuccess else unbindFailed)
                            if (succeeded) onBound()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                )
            }
        }
        if (templates.isEmpty()) {
            item(key = "picker_empty") {
                PromptEmptyState(
                    title = stringResource(R.string.prompt_injection_no_templates),
                    summary = stringResource(R.string.prompt_injection_no_templates_summary),
                    icon = Icons.Rounded.Search,
                )
            }
        } else {
            item(key = "picker_templates_header") {
                SmallTitle(stringResource(R.string.prompt_injection_choose_template))
            }
            templates.forEach { template ->
                item(key = "picker_template_${template.id}") {
                    val selected = currentBinding?.templateId == template.id
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp),
                        onClick = {
                            when {
                                selected -> Unit
                                currentTemplate != null -> pendingReplacement = currentTemplate to template
                                else -> bindNow(template)
                            }
                        },
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(11.dp),
                            ) {
                                PromptIconBadge(
                                    icon = Icons.Rounded.CheckCircle,
                                    tint = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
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
                                    template.description.takeIf(String::isNotBlank)?.let { description ->
                                        Text(
                                            text = description,
                                            style = MiuixTheme.textStyles.footnote1,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (selected) {
                                    PromptPill(
                                        text = stringResource(R.string.prompt_injection_current),
                                        tone = PromptPillTone.Accent,
                                    )
                                }
                            }
                            PromptMetaRow(
                                items = buildList {
                                    add(stringResource(R.string.prompt_injection_block_count, template.blocks.size))
                                    add(stringResource(R.string.prompt_injection_char_count, promptCount(template.characterCount)))
                                    if (!template.enabled) {
                                        add(stringResource(R.string.prompt_injection_disabled))
                                    }
                                },
                            )
                            if (!template.enabled) {
                                Text(
                                    text = stringResource(R.string.prompt_injection_template_disabled_hint),
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingReplacement?.let { (previous, next) ->
        WindowDialog(
            show = true,
            title = stringResource(R.string.prompt_injection_replace_title),
            summary = stringResource(
                R.string.prompt_injection_replace_body,
                targetLabel,
                previous.name,
                next.name,
            ),
            onDismissRequest = { pendingReplacement = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.prompt_injection_replace_confirm),
                onCancel = { pendingReplacement = null },
                onConfirm = {
                    pendingReplacement = null
                    bindNow(next)
                },
            )
        }
    }
}
