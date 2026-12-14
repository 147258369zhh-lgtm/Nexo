package io.github.mangi.nexo.ui.screens.prompt

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.prompt.PromptScopeType
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoInteractiveRow
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.UnifiedCollapsedModelPickerContent
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelPickerGroup
import io.github.mangi.nexo.ui.components.UnifiedModelPickerItem
import io.github.mangi.nexo.ui.components.UnifiedModelSearchBar
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.nexoRippleIndication
import io.github.mangi.nexo.ui.components.providerBrandLogoRes
import io.github.mangi.nexo.ui.components.rememberNexoInteractionSource
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.NumberFormat
import java.util.Locale

internal enum class PromptPillTone { Neutral, Accent, Success, Warning, Danger }

@Composable
internal fun PromptPill(
    text: String,
    tone: PromptPillTone = PromptPillTone.Neutral,
    modifier: Modifier = Modifier,
    expanded: Boolean = false,
) {
    val colors = MiuixTheme.colorScheme
    val tint = when (tone) {
        PromptPillTone.Neutral -> colors.onSurfaceVariantSummary
        PromptPillTone.Accent -> colors.primary
        PromptPillTone.Success -> StatusSuccess
        PromptPillTone.Warning -> StatusWarning
        PromptPillTone.Danger -> StatusError
    }
    val fill = when (tone) {
        PromptPillTone.Neutral -> colors.surfaceContainerHigh
        else -> tint.copy(alpha = 0.12f)
    }
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
        fontWeight = if (tone == PromptPillTone.Neutral) FontWeight.Normal else FontWeight.Medium,
        color = tint,
        maxLines = if (expanded) 2 else 1,
        overflow = TextOverflow.Ellipsis,
        modifier = (if (expanded) modifier else modifier.widthIn(max = 240.dp))
            .clip(RoundedCornerShape(8.dp))
            .background(fill)
            .padding(horizontal = 8.dp, vertical = 3.5.dp),
    )
}

@Composable
internal fun PromptIconBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tone: NexoIconTone = NexoIconTone.MODEL,
    tint: Color? = null,
) {
    NexoIconTile(
        icon = icon,
        modifier = modifier,
        tone = tone,
        accentColor = tint,
        size = 36.dp,
        glyphSize = 19.dp,
    )
}

@Composable
internal fun PromptInlineStatus(
    text: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
) {
    val colors = MiuixTheme.colorScheme
    val tint = if (isError) colors.error else colors.onSurfaceVariantSummary
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = tint,
        modifier = modifier
            .fillMaxWidth()
            .nexoGlassSurface(
                cornerRadius = 12.dp,
                accent = if (isError) colors.error else colors.primary,
                selected = isError,
                shadowElevation = 0.dp,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

@Composable
internal fun PromptMetaRow(
    items: List<String>,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items.forEach { item -> PromptPill(item) }
    }
}

@Composable
internal fun PromptSectionNote(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = modifier.padding(horizontal = 20.dp, vertical = 4.dp),
    )
}

@Composable
internal fun PromptKeyValueRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.widthIn(min = 76.dp),
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun PromptEmptyState(
    title: String,
    summary: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PromptIconBadge(icon)
        Text(
            text = title,
            style = MiuixTheme.textStyles.body1,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Text(
            text = summary,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
        )
        action?.invoke()
    }
}

/**
 * Single-select model picker bottom sheet shared across Prompt Injection screens.
 * Strictly filters via [UnifiedModelPickerCatalog.filterUsableGroups] and reuses
 * [UnifiedCollapsedModelPickerContent] so every model picker looks and behaves identically.
 */
@Composable
internal fun PromptSingleModelPickerSheet(
    show: Boolean,
    title: String,
    providers: List<ProviderSetting>,
    selectedProviderId: String?,
    selectedModelId: String?,
    onDismiss: () -> Unit,
    onSelect: (UnifiedModelPickerItem) -> Unit,
) {
    if (!show) return
    val groups = remember(providers) { UnifiedModelPickerCatalog.filterUsableGroups(providers) }
    NexoWindowBottomSheet(
        show = true,
        title = title,
        onDismissRequest = onDismiss,
    ) {
        UnifiedCollapsedModelPickerContent(
            groups = groups,
            selectedProviderId = selectedProviderId,
            selectedModelId = selectedModelId,
            onSelect = { item ->
                onSelect(item)
                onDismiss()
            },
            emptyMessage = "暂无已启用的可用模型，请先在模型提供商中配置",
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = 540.dp),
        )
    }
}

/**
 * Multi-select collapsed-provider model picker bottom sheet shared by Behavior Lab and
 * Model Module visual model matching. Eliminates flat chip walls and 24-model truncation.
 */
@Composable
internal fun PromptMultiModelPickerSheet(
    show: Boolean,
    title: String,
    providers: List<ProviderSetting>,
    initialSelectedKeys: Set<String>,
    keyOf: (UnifiedModelPickerItem) -> String,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>, List<UnifiedModelPickerItem>) -> Unit,
    subtitle: String? = null,
) {
    if (!show) return
    val groups = remember(providers) { UnifiedModelPickerCatalog.filterUsableGroups(providers) }
    var selectedKeys by remember(show, initialSelectedKeys) { mutableStateOf(initialSelectedKeys) }
    var query by remember(show) { mutableStateOf("") }
    val expandedByProvider = remember(show) { mutableStateMapOf<String, Boolean>() }
    val selectedUpstreamByProvider = remember(show) { mutableStateMapOf<String, String>() }
    val filteredGroups = remember(groups, query) { UnifiedModelPickerCatalog.filterByQuery(groups, query) }
    val allItemsByKey = remember(groups) {
        groups.flatMap { it.models }.associateBy(keyOf)
    }
    val hasSearch = query.isNotBlank()
    val singleProvider = filteredGroups.size == 1

    NexoWindowBottomSheet(
        show = true,
        title = title,
        endAction = {
            NexoTextButton(
                text = if (selectedKeys.isEmpty()) "完成" else "完成 (${selectedKeys.size})",
                onClick = {
                    val chosenItems = selectedKeys.mapNotNull { allItemsByKey[it] }
                    onConfirm(selectedKeys, chosenItems)
                    onDismiss()
                },
            )
        },
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 260.dp, max = 560.dp),
        ) {
            UnifiedModelSearchBar(
                query = query,
                onQueryChange = { query = it },
                placeholder = "搜索服务商或模型",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 6.dp),
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                )
            }
            if (selectedKeys.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "已勾选 ${selectedKeys.size} 个模型",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "清空已选",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.clickable { selectedKeys = emptySet() },
                    )
                }
            }
            LazyColumn(
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (filteredGroups.isEmpty()) {
                    item(key = "multi_picker_empty") {
                        Text(
                            text = "未找到匹配的可用模型",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp),
                        )
                    }
                } else {
                    filteredGroups.forEach { group ->
                        item(key = "multi_group_${group.providerId}") {
                            val expanded = hasSearch || singleProvider || (expandedByProvider[group.providerId] == true)
                            val selectedInGroup = group.models.count { keyOf(it) in selectedKeys }
                            val upstreams = remember(group.models) {
                                group.models.mapNotNull { it.upstreamProviderName?.takeIf(String::isNotBlank) }.distinct()
                            }
                            val activeUpstream = selectedUpstreamByProvider[group.providerId]?.takeIf { it in upstreams }
                            val visibleModels = remember(group.models, activeUpstream) {
                                if (activeUpstream != null) {
                                    group.models.filter { it.upstreamProviderName == activeUpstream }
                                } else {
                                    group.models
                                }
                            }
                            PromptMultiSelectProviderCard(
                                group = group,
                                expanded = expanded,
                                selectedInGroup = selectedInGroup,
                                upstreams = upstreams,
                                activeUpstream = activeUpstream,
                                visibleModels = visibleModels,
                                isSelected = { keyOf(it) in selectedKeys },
                                onToggleExpand = {
                                    if (!hasSearch && !singleProvider) {
                                        expandedByProvider[group.providerId] = !(expandedByProvider[group.providerId] == true)
                                    }
                                },
                                onSelectUpstream = { chosen ->
                                    if (chosen == null) selectedUpstreamByProvider.remove(group.providerId)
                                    else selectedUpstreamByProvider[group.providerId] = chosen
                                },
                                onToggleModel = { item ->
                                    val k = keyOf(item)
                                    selectedKeys = if (k in selectedKeys) selectedKeys - k else selectedKeys + k
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PromptMultiSelectProviderCard(
    group: UnifiedModelPickerGroup,
    expanded: Boolean,
    selectedInGroup: Int,
    upstreams: List<String>,
    activeUpstream: String?,
    visibleModels: List<UnifiedModelPickerItem>,
    isSelected: (UnifiedModelPickerItem) -> Boolean,
    onToggleExpand: () -> Unit,
    onSelectUpstream: (String?) -> Unit,
    onToggleModel: (UnifiedModelPickerItem) -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val chevron by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(160),
        label = "multi-chevron",
    )
    val interaction = rememberNexoInteractionSource()
    val chipShape = remember { smoothShape(10.dp) }
    val logoRes = remember(group.providerLogoRes, group.providerSourceType) {
        group.providerLogoRes ?: providerBrandLogoRes(group.providerSourceType)
    }
    NexoSettingsCard(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            NexoInteractiveRow(
                interactionSource = interaction,
                enabled = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp)
                    .clickable(interactionSource = interaction, indication = nexoRippleIndication(), onClick = onToggleExpand)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                UnifiedBrandAvatar(
                    logoRes = logoRes,
                    fallbackIcon = Icons.Rounded.Dns,
                    tint = scheme.primary,
                    size = 26.dp,
                    cornerRadius = 8.dp,
                )
                Text(
                    text = group.providerName,
                    style = MiuixTheme.textStyles.body2.copy(fontSize = 14.5.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(chipShape)
                        .background(if (selectedInGroup > 0) scheme.primary.copy(alpha = 0.13f) else scheme.surfaceContainerHigh)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = if (selectedInGroup > 0) "已选 $selectedInGroup/${group.models.size}" else "${group.models.size} 个",
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                        fontWeight = FontWeight.Medium,
                        color = if (selectedInGroup > 0) scheme.primary else scheme.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariantSummary.copy(alpha = 0.78f),
                    modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = chevron },
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(160)) + fadeIn(tween(140)),
                exit = shrinkVertically(tween(140)) + fadeOut(tween(120)),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (upstreams.size >= 2) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 14.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            (listOf("全部" to null) + upstreams.map { it to it }).forEach { (label, value) ->
                                val active = activeUpstream == value
                                Box(
                                    modifier = Modifier
                                        .clip(chipShape)
                                        .background(if (active) scheme.primary.copy(alpha = 0.14f) else scheme.surfaceContainerHigh)
                                        .clickable { onSelectUpstream(value) }
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = label,
                                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (active) scheme.primary else scheme.onSurfaceVariantSummary,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    visibleModels.forEachIndexed { idx, item ->
                        NexoHairlineDivider(startInset = if (idx == 0) 14.dp else 20.dp, endInset = 14.dp)
                        val checked = isSelected(item)
                        val rowInteraction = rememberNexoInteractionSource()
                        NexoInteractiveRow(
                            interactionSource = rowInteraction,
                            enabled = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .background(if (checked) scheme.primary.copy(alpha = 0.06f) else Color.Transparent)
                                .clickable(
                                    interactionSource = rowInteraction,
                                    indication = nexoRippleIndication(),
                                    onClick = { onToggleModel(item) },
                                )
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = item.displayName,
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (checked) scheme.primary else scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val meta = listOfNotNull(
                                    item.upstreamProviderName?.takeIf(String::isNotBlank),
                                    item.modelId.takeUnless { it.equals(item.displayName, ignoreCase = true) },
                                ).joinToString(" · ")
                                if (meta.isNotBlank()) {
                                    Text(
                                        text = meta,
                                        style = MiuixTheme.textStyles.footnote2,
                                        color = scheme.onSurfaceVariantSummary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(if (checked) scheme.primary else scheme.surfaceContainerHigh),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (checked) {
                                    Icon(Icons.Rounded.Check, "已勾选", Modifier.size(13.dp), scheme.onPrimary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun promptCount(value: Int): String =
    NumberFormat.getIntegerInstance(Locale.getDefault()).format(value)

internal fun PromptScopeType.titleRes(): Int = when (this) {
    PromptScopeType.GLOBAL -> R.string.prompt_injection_global
    PromptScopeType.PROVIDER -> R.string.prompt_injection_scope_model
    PromptScopeType.MODEL -> R.string.prompt_injection_scope_model
    PromptScopeType.PROJECT -> R.string.prompt_injection_scope_project
    PromptScopeType.CONVERSATION -> R.string.prompt_injection_scope_conversation
    PromptScopeType.SUBAGENT -> R.string.prompt_injection_scope_subagent
    PromptScopeType.MEETING -> R.string.prompt_injection_scope_meeting
    PromptScopeType.MEETING_PARTICIPANT -> R.string.prompt_injection_scope_participant
    PromptScopeType.CHARACTER -> R.string.prompt_injection_scope_character
    PromptScopeType.AUTOMATION -> R.string.prompt_injection_scope_automation
}

@Composable
internal fun PromptScopeType.titleText(): String = when (this) {
    PromptScopeType.PROVIDER -> "服务商"
    else -> stringResource(titleRes())
}

internal fun PromptScopeType.icon(): ImageVector = when (this) {
    PromptScopeType.GLOBAL -> Icons.Rounded.Public
    PromptScopeType.PROVIDER -> Icons.Rounded.Dns
    PromptScopeType.MODEL -> Icons.Rounded.Memory
    PromptScopeType.PROJECT -> Icons.Rounded.FolderOpen
    PromptScopeType.CONVERSATION -> Icons.Rounded.Forum
    PromptScopeType.SUBAGENT -> Icons.Rounded.SupportAgent
    PromptScopeType.MEETING -> Icons.Rounded.Groups
    PromptScopeType.MEETING_PARTICIPANT -> Icons.Rounded.Person
    PromptScopeType.CHARACTER -> Icons.Rounded.Face
    PromptScopeType.AUTOMATION -> Icons.Rounded.Schedule
}

internal fun PromptScopeType.iconTone(): NexoIconTone = when (this) {
    PromptScopeType.GLOBAL -> NexoIconTone.SYSTEM
    PromptScopeType.PROVIDER -> NexoIconTone.TOOL
    PromptScopeType.MODEL -> NexoIconTone.MODEL
    PromptScopeType.PROJECT -> NexoIconTone.DATA
    PromptScopeType.CONVERSATION -> NexoIconTone.MODEL
    PromptScopeType.SUBAGENT -> NexoIconTone.TOOL
    PromptScopeType.MEETING -> NexoIconTone.SYSTEM
    PromptScopeType.MEETING_PARTICIPANT -> NexoIconTone.MEMORY
    PromptScopeType.CHARACTER -> NexoIconTone.MEMORY
    PromptScopeType.AUTOMATION -> NexoIconTone.AUTOMATION
}

@Composable
internal fun promptTargetLabel(
    store: PromptInjectionUiStore,
    target: PromptTarget,
    fallback: String = "",
): String = if (target.type == PromptScopeType.GLOBAL) {
    stringResource(R.string.prompt_injection_global)
} else {
    store.targetTitle(target).ifBlank { fallback }
}
